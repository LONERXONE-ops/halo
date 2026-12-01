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
        public Color AccentColor = Color.FromRgb(255, 255, 255);
    }

    public sealed class MediaMonitor
    {
        private GlobalSystemMediaTransportControlsSessionManager _mgr;
        private GlobalSystemMediaTransportControlsSession _current;
        private string _lastArtKey = "";
        private BitmapSource _cachedArt;
        private Color _cachedAccent = Color.FromRgb(255, 255, 255);
        private bool _busy;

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

        public static Task<uint> ToTaskUint(IAsyncOperation<uint> op)
        {
            return ToTask<uint>(op);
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

                var props = await ToTask(session.TryGetMediaPropertiesAsync());
                if (props == null)
                {
                    Current.HasSession = true;
                    Current.IsPlaying = playing;
                    return;
                }

                string title = props.Title ?? "";
                string artist = props.Artist ?? "";
                string app = session.SourceAppUserModelId ?? "";
                string artKey = title + "|" + artist + "|" + app;

                if (artKey != _lastArtKey)
                {
                    _lastArtKey = artKey;
                    _cachedArt = null;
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
                next.AccentColor = _cachedAccent;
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

        public async void TogglePlayPause()
        {
            try
            {
                if (_current != null)
                {
                    await ToTask(_current.TryTogglePlayPauseAsync());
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
                    return;
                }
            }
            catch { }
            SendMediaKey(0xB1);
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
                    bi.DecodePixelWidth = 160;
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
                    if (max < 40) continue; // skip near-black borders
                    int weight = 1 + ((max - min) / 32);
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

    /// <summary>
    /// Native Windows CoreAudio COM controller for real master volume, mute state, and live audio peak meter.
    /// </summary>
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
                int hr = enumerator.GetDefaultAudioEndpoint(0, 1, out device); // eRender, eMultimedia
                if (hr == 0 && device != null)
                {
                    Guid iidVol = typeof(IAudioEndpointVolume).GUID;
                    object volObj;
                    if (device.Activate(ref iidVol, 23, IntPtr.Zero, out volObj) == 0)
                    {
                        _vol = volObj as IAudioEndpointVolume;
                    }
                    Guid iidMeter = typeof(IAudioMeterInformation).GUID;
                    object meterObj;
                    if (device.Activate(ref iidMeter, 23, IntPtr.Zero, out meterObj) == 0)
                    {
                        _meter = meterObj as IAudioMeterInformation;
                    }
                }
            }
            catch
            {
            }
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
                        if (p < 0) p = 0;
                        if (p > 100) p = 100;
                        return p;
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
            if (pct < 0) pct = 0;
            if (pct > 100) pct = 100;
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

        public void StepVolume(int delta)
        {
            SetVolumePercent(GetVolumePercent() + delta);
        }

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
                    {
                        if (peak < 0f) peak = 0f;
                        if (peak > 1f) peak = 1f;
                        return peak;
                    }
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

    /// <summary>
    /// Detects cursor wiggle at the top edge, top-center hover, file drag near top, fullscreen apps, and CPU/RAM/Battery.
    /// </summary>
    public sealed class SystemTelemetry
    {
        private ulong _prevIdle;
        private ulong _prevKernel;
        private ulong _prevUser;
        private int _cpuPct;

        // Wiggle detector state
        private int _lastX = -1;
        private int _lastDir = 0;
        private int _flips = 0;
        private double _accumTravel = 0;
        private long _wiggleWindowStartMs = 0;
        private long _lastWiggleFireMs = 0;

        public int CpuPercent { get { return _cpuPct; } }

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
                        if (pct < 0) pct = 0;
                        if (pct > 100) pct = 100;
                        _cpuPct = pct;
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

        public static Point GetCursorScreenPixels()
        {
            POINT pt;
            if (GetCursorPos(out pt)) return new Point(pt.X, pt.Y);
            return new Point(0, 0);
        }

        public static bool IsLeftMouseDown()
        {
            return (GetAsyncKeyState(0x01) & 0x8000) != 0;
        }

        /// <summary>
        /// Returns true when the user wiggles the cursor left-right near the top of the selected monitor.
        /// </summary>
        public bool CheckTopWiggle(Forms.Screen mon)
        {
            POINT pt;
            if (!GetCursorPos(out pt)) return false;
            var b = mon.Bounds;
            bool inTopBand = pt.X >= b.Left && pt.X <= b.Right && pt.Y >= b.Top && pt.Y <= b.Top + 26;
            long now = Environment.TickCount;

            if (!inTopBand)
            {
                _flips = 0;
                _lastDir = 0;
                _accumTravel = 0;
                _lastX = -1;
                return false;
            }

            if (_lastX < 0)
            {
                _lastX = pt.X;
                _wiggleWindowStartMs = now;
                return false;
            }

            int dx = pt.X - _lastX;
            _lastX = pt.X;

            if (Math.Abs(dx) < 3) return false;
            if (now - _wiggleWindowStartMs > 650)
            {
                _flips = 0;
                _accumTravel = 0;
                _lastDir = 0;
                _wiggleWindowStartMs = now;
            }

            _accumTravel += Math.Abs(dx);
            int dir = dx > 0 ? 1 : -1;
            if (_lastDir != 0 && dir != _lastDir)
            {
                _flips++;
            }
            _lastDir = dir;

            if (_flips >= 2 && _accumTravel >= 42 && (now - _lastWiggleFireMs) > 700)
            {
                _flips = 0;
                _accumTravel = 0;
                _lastDir = 0;
                _lastWiggleFireMs = now;
                return true;
            }
            return false;
        }

        public static bool IsTopCenterHover(Forms.Screen mon, int zoneHalfWidth, int topBandPx)
        {
            POINT pt;
            if (!GetCursorPos(out pt)) return false;
            var b = mon.Bounds;
            int cx = b.Left + b.Width / 2;
            return pt.Y >= b.Top && pt.Y <= b.Top + topBandPx && Math.Abs(pt.X - cx) <= zoneHalfWidth;
        }

        public static bool IsFullscreenActive(Forms.Screen mon, IntPtr ignoreHwnd)
        {
            try
            {
                IntPtr fg = GetForegroundWindow();
                if (fg == IntPtr.Zero || fg == ignoreHwnd) return false;
                if (fg == GetDesktopWindow() || fg == GetShellWindow()) return false;

                var sb = new System.Text.StringBuilder(64);
                GetClassName(fg, sb, sb.Capacity);
                string cls = sb.ToString();
                if (cls == "Progman" || cls == "WorkerW" || cls == "Shell_TrayWnd" || cls == "NotifyIconOverflowWindow")
                    return false;

                RECT r;
                if (!GetWindowRect(fg, out r)) return false;
                var b = mon.Bounds;
                int w = r.Right - r.Left;
                int h = r.Bottom - r.Top;
                return r.Left <= b.Left + 2 && r.Top <= b.Top + 2 && w >= b.Width - 4 && h >= b.Height - 4;
            }
            catch
            {
                return false;
            }
        }

        public static void LockWorkstation()
        {
            try { LockWorkStation(); } catch { }
        }

        public static void LaunchSnip()
        {
            try { Process.Start("explorer.exe", "ms-screenclip:"); } catch { }
        }

        private static ulong ToUlong(FILETIME ft)
        {
            return ((ulong)ft.dwHighDateTime << 32) | ft.dwLowDateTime;
        }

        [StructLayout(LayoutKind.Sequential)]
        private struct POINT { public int X; public int Y; }

        [StructLayout(LayoutKind.Sequential)]
        private struct RECT { public int Left; public int Top; public int Right; public int Bottom; }

        [StructLayout(LayoutKind.Sequential)]
        private struct FILETIME { public uint dwLowDateTime; public uint dwHighDateTime; }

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
        [DllImport("user32.dll", CharSet = CharSet.Auto)] private static extern int GetClassName(IntPtr hWnd, System.Text.StringBuilder lpClassName, int nMaxCount);
        [DllImport("user32.dll")] private static extern bool LockWorkStation();
        [DllImport("kernel32.dll")] private static extern bool GetSystemTimes(out FILETIME lpIdleTime, out FILETIME lpKernelTime, out FILETIME lpUserTime);
        [DllImport("kernel32.dll")] private static extern bool GetSystemPowerStatus(out SYSTEM_POWER_STATUS lpSystemPowerStatus);
        [DllImport("kernel32.dll")] private static extern bool GlobalMemoryStatusEx(ref MEMORYSTATUSEX lpBuffer);
    }
}
