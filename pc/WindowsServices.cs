using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.Net.NetworkInformation;
using System.Runtime.InteropServices;
using System.Threading.Tasks;
using System.Windows;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using Microsoft.Win32;
using Windows.Foundation;
using Windows.Media.Control;
using Windows.Storage.Streams;
using Forms = System.Windows.Forms;

namespace HaloPC
{
    public sealed class MediaState
    {
        public bool HasSession;
        public bool IsPlaying;
        public string Title = "";
        public string Artist = "";
        public string SourceApp = "";
        public BitmapSource AlbumArt;
        public BitmapSource BlurredAlbumArt;
        public Color AccentColor = Color.FromRgb(255, 255, 255);
        public TimeSpan Position = TimeSpan.Zero;
        public TimeSpan Duration = TimeSpan.Zero;
        public double PlaybackRate = 1.0;
        public DateTime LastUpdatedUtc = DateTime.UtcNow;
    }

    public sealed class CameraStatus
    {
        public bool HardwareFound;
        public string CameraName = "No camera detected";
        public bool CameraInUse;
        public string CameraApp = "";
        public bool MicInUse;
        public string MicApp = "";
    }

    public sealed class MediaMonitor
    {
        private GlobalSystemMediaTransportControlsSessionManager _mgr;
        private GlobalSystemMediaTransportControlsSession _current;
        private string _lastArtKey = "";
        private BitmapSource _cachedArt;
        private BitmapSource _cachedBlurArt;
        private Color _cachedAccent = Color.FromRgb(255, 255, 255);
        private bool _busy;

        // Calibrated timeline state (prevents stale SMTC Position snapshots from resetting the song timer!)
        private string _calTrackKey = "";
        private long _calRawPosTicks = -1;
        private DateTime _calRawTlUtc = DateTime.MinValue;
        private TimeSpan _calBasePos = TimeSpan.Zero;
        private DateTime _calAnchorUtc = DateTime.UtcNow;
        private bool _calWasPlaying = false;
        private double _calRate = 1.0;
        private long _seekLockUntilMs = 0;

        public MediaState Current = new MediaState();

        public static Task<TRes> ToTask<TRes>(IAsyncOperation<TRes> op)
        {
            var tcs = new TaskCompletionSource<TRes>();
            if (op == null)
            {
                tcs.TrySetResult(default(TRes));
                return tcs.Task;
            }
            op.Completed = delegate(IAsyncOperation<TRes> info, AsyncStatus status)
            {
                try
                {
                    if (status == AsyncStatus.Completed) tcs.TrySetResult(info.GetResults());
                    else tcs.TrySetResult(default(TRes));
                }
                catch
                {
                    tcs.TrySetResult(default(TRes));
                }
            };
            return tcs.Task;
        }

        public async Task PollAsync()
        {
            if (_busy) return;
            _busy = true;
            try
            {
                if (_mgr == null)
                {
                    _mgr = await ToTask(GlobalSystemMediaTransportControlsSessionManager.RequestAsync());
                }
                if (_mgr == null) return;

                var session = _mgr.GetCurrentSession();
                _current = session;
                if (session == null)
                {
                    Current = new MediaState();
                    return;
                }

                var playback = session.GetPlaybackInfo();
                bool playing = playback != null &&
                    playback.PlaybackStatus == GlobalSystemMediaTransportControlsSessionPlaybackStatus.Playing;
                double rate = 1.0;
                if (playback != null && playback.PlaybackRate.HasValue)
                {
                    double r = playback.PlaybackRate.Value;
                    if (r >= 0.25 && r <= 4.0) rate = r;
                }

                var timeline = session.GetTimelineProperties();
                TimeSpan rawPos = TimeSpan.Zero;
                TimeSpan dur = TimeSpan.Zero;
                DateTime rawTlUtc = DateTime.MinValue;
                if (timeline != null)
                {
                    dur = timeline.EndTime - timeline.StartTime;
                    rawPos = timeline.Position - timeline.StartTime;
                    if (dur < TimeSpan.Zero) dur = TimeSpan.Zero;
                    if (rawPos < TimeSpan.Zero) rawPos = TimeSpan.Zero;
                    if (dur > TimeSpan.Zero && rawPos > dur) rawPos = dur;
                    if (timeline.LastUpdatedTime != DateTimeOffset.MinValue && timeline.LastUpdatedTime.Year > 2000)
                        rawTlUtc = timeline.LastUpdatedTime.UtcDateTime;
                }

                var props = await ToTask(session.TryGetMediaPropertiesAsync());
                if (props == null)
                {
                    CalibrateTimeline(_calTrackKey, rawPos, dur, rawTlUtc, playing, rate);
                    Current.HasSession = true;
                    Current.IsPlaying = playing;
                    Current.Position = _calBasePos;
                    Current.Duration = dur;
                    Current.PlaybackRate = _calRate;
                    Current.LastUpdatedUtc = _calAnchorUtc;
                    return;
                }

                string title = props.Title ?? "";
                string artist = props.Artist ?? "";
                string app = session.SourceAppUserModelId ?? "";
                string artKey = title + "|" + artist + "|" + app;

                CalibrateTimeline(artKey, rawPos, dur, rawTlUtc, playing, rate);

                if (artKey != _lastArtKey)
                {
                    _lastArtKey = artKey;
                    _cachedArt = null;
                    _cachedBlurArt = null;
                    _cachedAccent = Color.FromRgb(255, 255, 255);
                    if (props.Thumbnail != null)
                    {
                        byte[] imgBytes = await ReadThumbnailBytesAsync(props.Thumbnail);
                        if (imgBytes != null && imgBytes.Length > 0)
                        {
                            BitmapSource bmp = DecodeBitmap(imgBytes);
                            if (bmp != null)
                            {
                                _cachedArt = bmp;
                                _cachedAccent = ExtractDominantColor(bmp);
                                _cachedBlurArt = CreateBlurredCover(bmp);
                            }
                        }
                    }
                }

                var next = new MediaState();
                next.HasSession = !string.IsNullOrWhiteSpace(title) || playing;
                next.IsPlaying = playing;
                next.Title = string.IsNullOrWhiteSpace(title) ? "Now Playing" : title.Trim();
                next.Artist = artist.Trim();
                next.SourceApp = CleanAppName(app);
                next.AlbumArt = _cachedArt;
                next.BlurredAlbumArt = _cachedBlurArt;
                next.AccentColor = _cachedAccent;
                next.Position = _calBasePos;
                next.Duration = dur;
                next.PlaybackRate = _calRate;
                next.LastUpdatedUtc = _calAnchorUtc;
                Current = next;
            }
            catch
            {
            }
            finally
            {
                _busy = false;
            }
        }

        private void CalibrateTimeline(string trackKey, TimeSpan rawPos, TimeSpan dur, DateTime rawTlUtc, bool playing, double rate)
        {
            DateTime now = DateTime.UtcNow;
            bool trackChanged = !string.Equals(trackKey, _calTrackKey, StringComparison.Ordinal);

            // Compute current live estimated position before mutating calibration state
            TimeSpan estPos = _calBasePos;
            if (_calWasPlaying)
            {
                double dtSec = (now - _calAnchorUtc).TotalSeconds * _calRate;
                if (dtSec > 0.0) estPos = estPos + TimeSpan.FromSeconds(dtSec);
                if (dur > TimeSpan.Zero && estPos > dur) estPos = dur;
            }

            // Respect fresh user scrub for 1200ms so stale SMTC polls never snap the thumb back
            if (!trackChanged && Environment.TickCount < _seekLockUntilMs)
            {
                _calRate = rate;
                _calWasPlaying = playing;
                return;
            }

            bool tlUtcValid = rawTlUtc != DateTime.MinValue
                && (now - rawTlUtc).TotalSeconds >= -3.0
                && (now - rawTlUtc).TotalSeconds <= Math.Max(30.0, dur.TotalSeconds + 30.0);

            bool tlUpdated = rawTlUtc != _calRawTlUtc || Math.Abs(rawPos.Ticks - _calRawPosTicks) > TimeSpan.FromMilliseconds(350).Ticks;

            if (trackChanged)
            {
                _calTrackKey = trackKey;
                _calRawPosTicks = rawPos.Ticks;
                _calRawTlUtc = rawTlUtc;
                _calRate = rate;
                _calWasPlaying = playing;
                _calBasePos = rawPos;
                _calAnchorUtc = (playing && tlUtcValid) ? rawTlUtc : now;
                return;
            }

            if (tlUpdated)
            {
                _calRawPosTicks = rawPos.Ticks;
                _calRawTlUtc = rawTlUtc;
                _calBasePos = rawPos;
                _calAnchorUtc = (playing && tlUtcValid) ? rawTlUtc : now;
                _calRate = rate;
                _calWasPlaying = playing;
                return;
            }

            // No new timeline snapshot from the player — handle play/pause/rate transitions smoothly
            if (_calWasPlaying && !playing)
            {
                // Just paused: freeze cleanly at current live position
                _calBasePos = estPos;
                _calAnchorUtc = now;
            }
            else if (!_calWasPlaying && playing)
            {
                // Just resumed without a fresh SMTC timestamp: resume smoothly from frozen position
                _calAnchorUtc = now;
            }
            else if (playing && Math.Abs(rate - _calRate) > 0.01)
            {
                // Playback speed changed (e.g. YouTube 1x -> 1.5x): re-anchor at current live position
                _calBasePos = estPos;
                _calAnchorUtc = now;
            }

            _calRate = rate;
            _calWasPlaying = playing;
        }

        public async void TogglePlayPause()
        {
            try
            {
                if (_current != null)
                {
                    await ToTask(_current.TryTogglePlayPauseAsync());
                    await Task.Delay(120);
                    await PollAsync();
                    return;
                }
            }
            catch { }
            SendMediaKey(0xB3);
        }

        public async void NextTrack()
        {
            try
            {
                if (_current != null)
                {
                    await ToTask(_current.TrySkipNextAsync());
                    await Task.Delay(180);
                    await PollAsync();
                    return;
                }
            }
            catch { }
            SendMediaKey(0xB0);
        }

        public async void PreviousTrack()
        {
            try
            {
                if (_current != null)
                {
                    await ToTask(_current.TrySkipPreviousAsync());
                    await Task.Delay(180);
                    await PollAsync();
                    return;
                }
            }
            catch { }
            SendMediaKey(0xB1);
        }

        public async void SeekToFraction(double fraction)
        {
            try
            {
                if (_current == null) return;
                var tl = _current.GetTimelineProperties();
                if (tl == null) return;
                TimeSpan dur = tl.EndTime - tl.StartTime;
                if (dur.TotalSeconds <= 1.0) return;
                double f = Math.Max(0.0, Math.Min(1.0, fraction));
                TimeSpan targetOffset = TimeSpan.FromTicks((long)(dur.Ticks * f));
                long targetTicks = tl.StartTime.Ticks + targetOffset.Ticks;
                _calBasePos = targetOffset;
                _calAnchorUtc = DateTime.UtcNow;
                _seekLockUntilMs = Environment.TickCount + 1200;
                Current.Position = targetOffset;
                Current.LastUpdatedUtc = _calAnchorUtc;
                await ToTask(_current.TryChangePlaybackPositionAsync(targetTicks));
            }
            catch { }
        }

        private static async Task<byte[]> ReadThumbnailBytesAsync(IRandomAccessStreamReference thumbRef)
        {
            try
            {
                var stream = await ToTask(thumbRef.OpenReadAsync());
                if (stream == null) return null;
                try
                {
                    ulong sz = stream.Size;
                    if (sz == 0 || sz > 4 * 1024 * 1024) return null;
                    uint len = (uint)sz;
                    var reader = new DataReader(stream.GetInputStreamAt(0));
                    uint loaded = await ToTask(reader.LoadAsync(len));
                    byte[] bytes = new byte[loaded];
                    reader.ReadBytes(bytes);
                    reader.Dispose();
                    return bytes;
                }
                finally
                {
                    stream.Dispose();
                }
            }
            catch
            {
                return null;
            }
        }

        private static BitmapSource DecodeBitmap(byte[] bytes)
        {
            try
            {
                using (var ms = new MemoryStream(bytes))
                {
                    var bi = new BitmapImage();
                    bi.BeginInit();
                    bi.CacheOption = BitmapCacheOption.OnLoad;
                    bi.DecodePixelWidth = 180;
                    bi.StreamSource = ms;
                    bi.EndInit();
                    bi.Freeze();
                    return bi;
                }
            }
            catch
            {
                return null;
            }
        }

        private static Color ExtractDominantColor(BitmapSource bmp)
        {
            try
            {
                var fmt = new FormatConvertedBitmap(bmp, PixelFormats.Bgra32, null, 0);
                int w = fmt.PixelWidth;
                int h = fmt.PixelHeight;
                if (w <= 0 || h <= 0) return Color.FromRgb(255, 255, 255);
                byte[] px = new byte[w * h * 4];
                fmt.CopyPixels(px, w * 4, 0);

                long rSum = 0, gSum = 0, bSum = 0, count = 0;
                int step = Math.Max(1, (w * h) / 256);
                for (int i = 0; i < w * h; i += step)
                {
                    int idx = i * 4;
                    byte b = px[idx];
                    byte g = px[idx + 1];
                    byte r = px[idx + 2];
                    int max = Math.Max(r, Math.Max(g, b));
                    int min = Math.Min(r, Math.Min(g, b));
                    if (max < 42) continue;
                    int weight = 1 + ((max - min) / 24);
                    rSum += r * weight;
                    gSum += g * weight;
                    bSum += b * weight;
                    count += weight;
                }
                if (count == 0) return Color.FromRgb(255, 255, 255);
                return Color.FromRgb((byte)(rSum / count), (byte)(gSum / count), (byte)(bSum / count));
            }
            catch
            {
                return Color.FromRgb(255, 255, 255);
            }
        }

        /// <summary>
        /// Fast box-blurred album cover (matching mobile Halo's BitmapFx.blur) for smooth music backdrop cross-fade.
        /// </summary>
        private static BitmapSource CreateBlurredCover(BitmapSource src)
        {
            try
            {
                int w = 48;
                int h = 48;
                var scaled = new TransformedBitmap(src, new ScaleTransform((double)w / src.PixelWidth, (double)h / src.PixelHeight));
                var fmt = new FormatConvertedBitmap(scaled, PixelFormats.Bgra32, null, 0);
                byte[] px = new byte[w * h * 4];
                fmt.CopyPixels(px, w * 4, 0);
                byte[] tmp = new byte[px.Length];

                // 3-pass separable radius-3 blur -> creamy Gaussian look in <1ms
                int r = 3;
                for (int pass = 0; pass < 3; pass++)
                {
                    // Horizontal
                    for (int y = 0; y < h; y++)
                    {
                        for (int x = 0; x < w; x++)
                        {
                            int sb = 0, sg = 0, sr = 0, cnt = 0;
                            for (int k = -r; k <= r; k++)
                            {
                                int xx = x + k;
                                if (xx < 0) xx = 0;
                                if (xx >= w) xx = w - 1;
                                int idx = (y * w + xx) * 4;
                                sb += px[idx]; sg += px[idx + 1]; sr += px[idx + 2]; cnt++;
                            }
                            int o = (y * w + x) * 4;
                            tmp[o] = (byte)(sb / cnt);
                            tmp[o + 1] = (byte)(sg / cnt);
                            tmp[o + 2] = (byte)(sr / cnt);
                            tmp[o + 3] = 255;
                        }
                    }
                    // Vertical
                    for (int y = 0; y < h; y++)
                    {
                        for (int x = 0; x < w; x++)
                        {
                            int sb = 0, sg = 0, sr = 0, cnt = 0;
                            for (int k = -r; k <= r; k++)
                            {
                                int yy = y + k;
                                if (yy < 0) yy = 0;
                                if (yy >= h) yy = h - 1;
                                int idx = (yy * w + x) * 4;
                                sb += tmp[idx]; sg += tmp[idx + 1]; sr += tmp[idx + 2]; cnt++;
                            }
                            int o = (y * w + x) * 4;
                            px[o] = (byte)(sb / cnt);
                            px[o + 1] = (byte)(sg / cnt);
                            px[o + 2] = (byte)(sr / cnt);
                            px[o + 3] = 255;
                        }
                    }
                }
                var wb = BitmapSource.Create(w, h, 96, 96, PixelFormats.Bgra32, null, px, w * 4);
                wb.Freeze();
                return wb;
            }
            catch
            {
                return null;
            }
        }

        private static string CleanAppName(string raw)
        {
            if (string.IsNullOrWhiteSpace(raw)) return "";
            string low = raw.ToLowerInvariant();
            if (low.Contains("spotify")) return "Spotify";
            if (low.Contains("chrome")) return "Chrome";
            if (low.Contains("msedge") || low.Contains("edge")) return "Edge";
            if (low.Contains("firefox")) return "Firefox";
            if (low.Contains("brave")) return "Brave";
            if (low.Contains("vlc")) return "VLC";
            if (low.Contains("applemusic")) return "Apple Music";
            if (low.Contains("music")) return "Media";
            int dot = raw.LastIndexOf('.');
            if (dot >= 0 && dot < raw.Length - 1) return raw.Substring(dot + 1);
            return raw;
        }

        [DllImport("user32.dll")]
        private static extern void keybd_event(byte bVk, byte bScan, uint dwFlags, UIntPtr dwExtraInfo);

        public static void SendMediaKey(byte vk)
        {
            keybd_event(vk, 0, 0, UIntPtr.Zero);
            keybd_event(vk, 0, 2, UIntPtr.Zero);
        }
    }

    public sealed class AudioController
    {
        private IAudioEndpointVolume _vol;
        private IAudioMeterInformation _meter;
        private bool _initialized;

        public void EnsureInit()
        {
            if (_initialized) return;
            _initialized = true;
            try
            {
                var enumerator = (IMMDeviceEnumerator)new MMDeviceEnumeratorComObject();
                IMMDevice device;
                int hr = enumerator.GetDefaultAudioEndpoint(0, 1, out device);
                if (hr == 0 && device != null)
                {
                    Guid iidVol = typeof(IAudioEndpointVolume).GUID;
                    object volObj;
                    if (device.Activate(ref iidVol, 23, IntPtr.Zero, out volObj) == 0)
                        _vol = volObj as IAudioEndpointVolume;

                    Guid iidMeter = typeof(IAudioMeterInformation).GUID;
                    object meterObj;
                    if (device.Activate(ref iidMeter, 23, IntPtr.Zero, out meterObj) == 0)
                        _meter = meterObj as IAudioMeterInformation;
                }
            }
            catch { }
        }

        public int GetVolumePercent()
        {
            EnsureInit();
            try
            {
                if (_vol != null)
                {
                    float scalar;
                    if (_vol.GetMasterVolumeLevelScalar(out scalar) == 0)
                    {
                        int p = (int)Math.Round(scalar * 100.0);
                        return Math.Max(0, Math.Min(100, p));
                    }
                }
            }
            catch { }
            return 50;
        }

        public bool IsMuted()
        {
            EnsureInit();
            try
            {
                if (_vol != null)
                {
                    bool m;
                    if (_vol.GetMute(out m) == 0) return m;
                }
            }
            catch { }
            return false;
        }

        public void SetVolumePercent(int pct)
        {
            EnsureInit();
            pct = Math.Max(0, Math.Min(100, pct));
            try
            {
                if (_vol != null)
                {
                    Guid ctx = Guid.Empty;
                    _vol.SetMasterVolumeLevelScalar((float)(pct / 100.0), ref ctx);
                    if (pct > 0 && IsMuted()) _vol.SetMute(false, ref ctx);
                }
            }
            catch { }
        }

        public void StepVolume(int delta) { SetVolumePercent(GetVolumePercent() + delta); }

        public void ToggleMute()
        {
            EnsureInit();
            try
            {
                if (_vol != null)
                {
                    Guid ctx = Guid.Empty;
                    _vol.SetMute(!IsMuted(), ref ctx);
                    return;
                }
            }
            catch { }
            MediaMonitor.SendMediaKey(0xAD);
        }

        public float GetAudioPeak()
        {
            EnsureInit();
            try
            {
                if (_meter != null)
                {
                    float peak;
                    if (_meter.GetPeakValue(out peak) == 0)
                        return Math.Max(0f, Math.Min(1f, peak));
                }
            }
            catch { }
            return 0f;
        }

        [ComImport, Guid("BCDE0395-E52F-467C-8E3D-C4579291692E")]
        private class MMDeviceEnumeratorComObject { }

        [ComImport, Guid("A95664D2-9614-4F35-A746-DE8DB63617E6"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
        private interface IMMDeviceEnumerator
        {
            int EnumAudioEndpoints(int dataFlow, int dwStateMask, out IntPtr ppDevices);
            int GetDefaultAudioEndpoint(int dataFlow, int role, out IMMDevice ppDevice);
        }

        [ComImport, Guid("D666063F-1587-4E43-81F1-B948E807363F"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
        private interface IMMDevice
        {
            int Activate(ref Guid iid, int dwClsCtx, IntPtr pActivationParams, [MarshalAs(UnmanagedType.IUnknown)] out object ppInterface);
        }

        [ComImport, Guid("5CDF2C82-841E-4546-9722-0CF74078229A"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
        private interface IAudioEndpointVolume
        {
            int RegisterControlChangeNotify(IntPtr pNotify);
            int UnregisterControlChangeNotify(IntPtr pNotify);
            int GetChannelCount(out uint pnChannelCount);
            int SetMasterVolumeLevel(float fLevelDB, ref Guid pguidEventContext);
            int SetMasterVolumeLevelScalar(float fLevel, ref Guid pguidEventContext);
            int GetMasterVolumeLevel(out float pfLevelDB);
            int GetMasterVolumeLevelScalar(out float pfLevel);
            int SetChannelVolumeLevel(uint nChannel, float fLevelDB, ref Guid pguidEventContext);
            int SetChannelVolumeLevelScalar(uint nChannel, float fLevel, ref Guid pguidEventContext);
            int GetChannelVolumeLevel(uint nChannel, out float pfLevelDB);
            int GetChannelVolumeLevelScalar(uint nChannel, out float pfLevel);
            int SetMute([MarshalAs(UnmanagedType.Bool)] bool bMute, ref Guid pguidEventContext);
            int GetMute(out bool pbMute);
        }

        [ComImport, Guid("C02216F6-8C67-4B5B-9D00-D008E73E0064"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
        private interface IAudioMeterInformation
        {
            int GetPeakValue(out float pfPeak);
        }
    }

    public sealed class SystemTelemetry
    {
        private ulong _prevIdle;
        private ulong _prevKernel;
        private ulong _prevUser;
        private int _cpuPct;

        // Ultra-responsive 120Hz cursor wiggle tracker (sliding sample window)
        private readonly Queue<WiggleSample> _samples = new Queue<WiggleSample>();
        private long _lastWiggleFireMs = 0;

        private struct WiggleSample
        {
            public int X;
            public long TimeMs;
        }

        public int CpuPercent { get { return _cpuPct; } }

        /// <summary>
        /// High-responsiveness 120Hz wiggle detector strictly constrained to the exact island footprint.
        /// </summary>
        public bool CheckTopWiggle(Forms.Screen mon, int centerXPx, int halfWidthPx, int maxBandPx, string sensitivity)
        {
            POINT pt;
            if (!GetCursorPos(out pt)) return false;
            var b = mon.Bounds;

            int minTravel = 18;
            int reqReversals = 1;
            int windowMs = 460;

            if (sensitivity == "Balanced")
            {
                minTravel = 26;
                reqReversals = 2;
                windowMs = 520;
            }
            else if (sensitivity == "Gentle")
            {
                minTravel = 38;
                reqReversals = 2;
                windowMs = 580;
            }

            // Strictly constrained to the island's own horizontal & vertical footprint!
            bool inBand = Math.Abs(pt.X - centerXPx) <= halfWidthPx
                && pt.Y >= b.Top
                && pt.Y <= b.Top + maxBandPx;
            long now = Environment.TickCount;

            if (!inBand)
            {
                _samples.Clear();
                return false;
            }

            // 650ms cooldown ensures one wrist flick triggers exactly one clean action (never strobe-cycling!)
            if ((now - _lastWiggleFireMs) < 650) return false;

            _samples.Enqueue(new WiggleSample { X = pt.X, TimeMs = now });
            while (_samples.Count > 0 && (now - _samples.Peek().TimeMs) > windowMs)
            {
                _samples.Dequeue();
            }

            if (_samples.Count < 4) return false;

            int dir = 0;
            int reversals = 0;
            int travel = 0;
            int legTravel = 0;
            int prevX = -1;

            foreach (var s in _samples)
            {
                if (prevX < 0)
                {
                    prevX = s.X;
                    continue;
                }
                int dx = s.X - prevX;
                prevX = s.X;
                if (Math.Abs(dx) < 2) continue;

                travel += Math.Abs(dx);
                int curDir = dx > 0 ? 1 : -1;
                if (dir == 0)
                {
                    dir = curDir;
                    legTravel = Math.Abs(dx);
                }
                else if (curDir == dir)
                {
                    legTravel += Math.Abs(dx);
                }
                else
                {
                    // Count as a real reversal once the prior leg moved at least 6px
                    if (legTravel >= 6)
                    {
                        reversals++;
                        dir = curDir;
                        legTravel = Math.Abs(dx);
                    }
                }
            }

            // Require at least reqReversals direction flips AND meaningful return motion (legTravel >= 6)
            if (reversals >= reqReversals && travel >= minTravel && legTravel >= 6)
            {
                _samples.Clear();
                _lastWiggleFireMs = now;
                return true;
            }
            return false;
        }

        /// <summary>
        /// Detects connected PC webcams AND live Windows camera / microphone active usage via Registry ConsentStore.
        /// </summary>
        public static CameraStatus DetectCameraAndPrivacy()
        {
            var st = new CameraStatus();
            try
            {
                string camName = FindCameraDeviceName();
                if (!string.IsNullOrEmpty(camName))
                {
                    st.HardwareFound = true;
                    st.CameraName = camName;
                }
            }
            catch { }

            try
            {
                string camApp = FindActiveConsentApp("webcam");
                if (!string.IsNullOrEmpty(camApp))
                {
                    st.CameraInUse = true;
                    st.CameraApp = camApp;
                    if (!st.HardwareFound)
                    {
                        st.HardwareFound = true;
                        st.CameraName = "System Camera";
                    }
                }
                string micApp = FindActiveConsentApp("microphone");
                if (!string.IsNullOrEmpty(micApp))
                {
                    st.MicInUse = true;
                    st.MicApp = micApp;
                }
            }
            catch { }

            return st;
        }

        private static string FindCameraDeviceName()
        {
            // Check Windows Imaging/Camera Device Interface class {65e8773d-8f56-11d0-a3b9-00a0c9223196} (KSCATEGORY_CAPTURE)
            string[] roots = new string[]
            {
                @"SYSTEM\CurrentControlSet\Control\DeviceClasses\{e5323777-f976-4f5b-9b55-b94699c46e44}",
                @"SYSTEM\CurrentControlSet\Control\DeviceClasses\{65e8773d-8f56-11d0-a3b9-00a0c9223196}"
            };
            for (int r = 0; r < roots.Length; r++)
            {
                using (var cls = Registry.LocalMachine.OpenSubKey(roots[r]))
                {
                    if (cls == null) continue;
                    string[] subNames = cls.GetSubKeyNames();
                    for (int i = 0; i < subNames.Length; i++)
                    {
                        using (var dev = cls.OpenSubKey(subNames[i]))
                        {
                            if (dev == null) continue;
                            using (var param = dev.OpenSubKey("#GLOBAL\\Device Parameters"))
                            {
                                string fn = param != null ? (param.GetValue("FriendlyName") as string) : null;
                                if (!string.IsNullOrWhiteSpace(fn)) return fn.Trim();
                            }
                            using (var param2 = dev.OpenSubKey("#\\Device Parameters"))
                            {
                                string fn2 = param2 != null ? (param2.GetValue("FriendlyName") as string) : null;
                                if (!string.IsNullOrWhiteSpace(fn2)) return fn2.Trim();
                            }
                        }
                    }
                }
            }
            return "";
        }

        private static string FindActiveConsentApp(string capability)
        {
            string basePath = @"SOFTWARE\Microsoft\Windows\CurrentVersion\CapabilityAccessManager\ConsentStore\" + capability;
            using (var root = Registry.CurrentUser.OpenSubKey(basePath))
            {
                if (root == null) return "";
                string found = ScanConsentSubkeys(root);
                if (!string.IsNullOrEmpty(found)) return found;
                using (var nonPack = root.OpenSubKey("NonPackaged"))
                {
                    if (nonPack != null) return ScanConsentSubkeys(nonPack);
                }
            }
            return "";
        }

        private static string ScanConsentSubkeys(RegistryKey parent)
        {
            string[] names = parent.GetSubKeyNames();
            for (int i = 0; i < names.Length; i++)
            {
                if (names[i] == "NonPackaged") continue;
                using (var sub = parent.OpenSubKey(names[i]))
                {
                    if (sub == null) continue;
                    object startObj = sub.GetValue("LastUsedTimeStart");
                    object stopObj = sub.GetValue("LastUsedTimeStop");
                    long start = startObj is long ? (long)startObj : 0L;
                    long stop = stopObj is long ? (long)stopObj : -1L;
                    if (start > 0 && stop == 0)
                    {
                        return CleanConsentAppName(names[i]);
                    }
                }
            }
            return "";
        }

        private static string CleanConsentAppName(string raw)
        {
            if (string.IsNullOrWhiteSpace(raw)) return "App";
            string s = raw.Replace("#", "\\");
            try
            {
                string file = Path.GetFileNameWithoutExtension(s);
                if (!string.IsNullOrWhiteSpace(file))
                {
                    int under = file.IndexOf('_');
                    if (under > 0) file = file.Substring(0, under);
                    int dot = file.LastIndexOf('.');
                    if (dot >= 0 && dot < file.Length - 1) file = file.Substring(dot + 1);
                    return file;
                }
            }
            catch { }
            return raw;
        }

        public int RamPercent()
        {
            try
            {
                var mem = new MEMORYSTATUSEX();
                mem.dwLength = (uint)Marshal.SizeOf(typeof(MEMORYSTATUSEX));
                if (GlobalMemoryStatusEx(ref mem)) return (int)mem.dwMemoryLoad;
            }
            catch { }
            return 0;
        }

        public void SampleCpu()
        {
            try
            {
                FILETIME idle, kernel, user;
                if (!GetSystemTimes(out idle, out kernel, out user)) return;
                ulong i = ToUlong(idle);
                ulong k = ToUlong(kernel);
                ulong u = ToUlong(user);
                if (_prevKernel > 0)
                {
                    ulong di = i - _prevIdle;
                    ulong dk = k - _prevKernel;
                    ulong du = u - _prevUser;
                    ulong total = dk + du;
                    if (total > 0)
                    {
                        int pct = (int)(((total - di) * 100UL) / total);
                        _cpuPct = Math.Max(0, Math.Min(100, pct));
                    }
                }
                _prevIdle = i;
                _prevKernel = k;
                _prevUser = u;
            }
            catch { }
        }

        public static void GetBattery(out int percent, out bool charging, out bool hasBattery)
        {
            percent = 100;
            charging = false;
            hasBattery = false;
            try
            {
                SYSTEM_POWER_STATUS s;
                if (GetSystemPowerStatus(out s))
                {
                    hasBattery = (s.BatteryFlag & 128) == 0 && s.BatteryLifePercent <= 100;
                    percent = s.BatteryLifePercent <= 100 ? s.BatteryLifePercent : 100;
                    charging = s.ACLineStatus == 1;
                }
            }
            catch { }
        }

        public static bool IsOnline()
        {
            try { return NetworkInterface.GetIsNetworkAvailable(); }
            catch { return true; }
        }

        public static Forms.Screen GetMonitor(int index)
        {
            var screens = Forms.Screen.AllScreens;
            if (screens == null || screens.Length == 0) return Forms.Screen.PrimaryScreen;
            if (index < 0 || index >= screens.Length) return Forms.Screen.PrimaryScreen;
            return screens[index];
        }

        public static int MonitorCount()
        {
            var screens = Forms.Screen.AllScreens;
            return screens == null ? 1 : screens.Length;
        }

        public static bool IsLeftMouseDown()
        {
            return (GetAsyncKeyState(0x01) & 0x8000) != 0;
        }

        public static Point GetCursorScreenPixels()
        {
            POINT pt;
            if (GetCursorPos(out pt)) return new Point(pt.X, pt.Y);
            return new Point(0, 0);
        }

        public static bool IsTopCenterHover(Forms.Screen mon, int centerXPx, int zoneHalfWidthPx, int topBandPx)
        {
            POINT pt;
            if (!GetCursorPos(out pt)) return false;
            var b = mon.Bounds;
            return pt.Y >= b.Top && pt.Y <= b.Top + topBandPx && Math.Abs(pt.X - centerXPx) <= zoneHalfWidthPx;
        }

        public static bool IsFullscreenActive(Forms.Screen mon, IntPtr ignoreHwnd)
        {
            try
            {
                // Native Windows check for exclusive D3D fullscreen games
                int qstate;
                if (SHQueryUserNotificationState(out qstate) == 0 && qstate == 3) return true;

                IntPtr fg = GetForegroundWindow();
                if (fg == IntPtr.Zero || fg == ignoreHwnd) return false;
                if (fg == GetDesktopWindow() || fg == GetShellWindow()) return false;

                var sb = new System.Text.StringBuilder(64);
                GetClassName(fg, sb, sb.Capacity);
                string cls = sb.ToString();
                if (cls == "Progman" || cls == "WorkerW" || cls == "Shell_TrayWnd" || cls == "NotifyIconOverflowWindow")
                    return false;

                // A normal maximized window (like Chrome, Edge, Explorer, VS Code) is NOT fullscreen!
                if (IsZoomed(fg)) return false;
                int style = GetWindowLong(fg, -16); // GWL_STYLE
                const int WS_CAPTION = 0x00C00000;
                const int WS_THICKFRAME = 0x00040000;
                if ((style & WS_CAPTION) == WS_CAPTION || (style & WS_THICKFRAME) != 0)
                    return false;

                RECT r;
                if (!GetWindowRect(fg, out r)) return false;
                var b = mon.Bounds;
                // Must truly cover the full monitor edge-to-edge (including taskbar area)
                return r.Left <= b.Left && r.Top <= b.Top && r.Right >= b.Right && r.Bottom >= b.Bottom;
            }
            catch
            {
                return false;
            }
        }

        public static void EnsureTopmost(IntPtr hwnd)
        {
            if (hwnd == IntPtr.Zero) return;
            try
            {
                // HWND_TOPMOST (-1), SWP_NOMOVE | SWP_NOSIZE | SWP_NOACTIVATE | SWP_SHOWWINDOW
                SetWindowPos(hwnd, new IntPtr(-1), 0, 0, 0, 0, 0x0001 | 0x0002 | 0x0010 | 0x0040);
            }
            catch { }
        }

        public static void LockWorkstation() { try { LockWorkStation(); } catch { } }
        public static void LaunchSnip() { try { Process.Start("explorer.exe", "ms-screenclip:"); } catch { } }

        private static ulong ToUlong(FILETIME ft) { return ((ulong)ft.dwHighDateTime << 32) | ft.dwLowDateTime; }

        [StructLayout(LayoutKind.Sequential)] private struct POINT { public int X; public int Y; }
        [StructLayout(LayoutKind.Sequential)] private struct RECT { public int Left; public int Top; public int Right; public int Bottom; }
        [StructLayout(LayoutKind.Sequential)] private struct FILETIME { public uint dwLowDateTime; public uint dwHighDateTime; }

        [StructLayout(LayoutKind.Sequential)]
        private struct SYSTEM_POWER_STATUS
        {
            public byte ACLineStatus;
            public byte BatteryFlag;
            public byte BatteryLifePercent;
            public byte SystemStatusFlag;
            public int BatteryLifeTime;
            public int BatteryFullLifeTime;
        }

        [StructLayout(LayoutKind.Sequential)]
        private struct MEMORYSTATUSEX
        {
            public uint dwLength;
            public uint dwMemoryLoad;
            public ulong ullTotalPhys;
            public ulong ullAvailPhys;
            public ulong ullTotalPageFile;
            public ulong ullAvailPageFile;
            public ulong ullTotalVirtual;
            public ulong ullAvailVirtual;
            public ulong ullAvailExtendedVirtual;
        }

        [DllImport("user32.dll")] private static extern bool GetCursorPos(out POINT lpPoint);
        [DllImport("user32.dll")] private static extern short GetAsyncKeyState(int vKey);
        [DllImport("user32.dll")] private static extern IntPtr GetForegroundWindow();
        [DllImport("user32.dll")] private static extern IntPtr GetDesktopWindow();
        [DllImport("user32.dll")] private static extern IntPtr GetShellWindow();
        [DllImport("user32.dll")] private static extern bool GetWindowRect(IntPtr hWnd, out RECT lpRect);
        [DllImport("user32.dll")] private static extern bool IsZoomed(IntPtr hWnd);
        [DllImport("user32.dll")] private static extern int GetWindowLong(IntPtr hWnd, int nIndex);
        [DllImport("user32.dll")] private static extern bool SetWindowPos(IntPtr hWnd, IntPtr hWndInsertAfter, int X, int Y, int cx, int cy, uint uFlags);
        [DllImport("shell32.dll")] private static extern int SHQueryUserNotificationState(out int pquns);
        [DllImport("user32.dll", CharSet = CharSet.Auto)] private static extern int GetClassName(IntPtr hWnd, System.Text.StringBuilder lpClassName, int nMaxCount);
        [DllImport("user32.dll")] private static extern bool LockWorkStation();
        [DllImport("kernel32.dll")] private static extern bool GetSystemTimes(out FILETIME lpIdleTime, out FILETIME lpKernelTime, out FILETIME lpUserTime);
        [DllImport("kernel32.dll")] private static extern bool GetSystemPowerStatus(out SYSTEM_POWER_STATUS lpSystemPowerStatus);
        [DllImport("kernel32.dll")] private static extern bool GlobalMemoryStatusEx(ref MEMORYSTATUSEX lpBuffer);
    }
}
