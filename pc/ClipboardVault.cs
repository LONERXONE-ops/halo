using System;
using System.Collections.Generic;
using System.Collections.Specialized;
using System.IO;
using System.Runtime.InteropServices;
using System.Threading.Tasks;
using System.Windows;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using Windows.ApplicationModel.DataTransfer;
using Windows.Storage.Streams;
using WpfClip = System.Windows.Clipboard;

namespace HaloPC
{
    public enum ClipKind { Text, Link, Image, Files }

    public sealed class ClipEntry
    {
        public ClipKind Kind;
        public string Text = "";
        public BitmapSource FullImage;
        public BitmapSource Thumb;
        public string[] Files;
        public string Title = "";
        public string Subtitle = "";
        public string DedupKey = "";
    }

    /// <summary>
    /// Rich Windows clipboard vault supporting Images/Screenshots, Files/Folders, Links, and Text,
    /// seeded directly from Windows 10/11 Clipboard History AND updated live via GetClipboardSequenceNumber.
    /// </summary>
    public sealed class ClipboardVault
    {
        private readonly List<ClipEntry> _items = new List<ClipEntry>();
        private uint _lastSeq = 0;
        private bool _seeded = false;
        private bool _seeding = false;

        public IList<ClipEntry> Items { get { return _items; } }

        public void Clear()
        {
            _items.Clear();
        }

        public async Task<bool> SeedFromWindowsHistoryAsync()
        {
            if (_seeding) return false;
            _seeding = true;
            bool changed = false;
            try
            {
                if (!Windows.ApplicationModel.DataTransfer.Clipboard.IsHistoryEnabled())
                {
                    _seeded = true;
                    return false;
                }
                var res = await MediaMonitor.ToTask(Windows.ApplicationModel.DataTransfer.Clipboard.GetHistoryItemsAsync());
                if (res != null && res.Items != null)
                {
                    var loaded = new List<ClipEntry>();
                    int max = Math.Min(10, res.Items.Count);
                    for (int i = 0; i < max; i++)
                    {
                        var item = res.Items[i];
                        if (item == null || item.Content == null) continue;
                        ClipEntry entry = await ReadWinRtContentAsync(item.Content, item.Id);
                        if (entry != null) loaded.Add(entry);
                    }
                    // Insert oldest-to-newest so newest stays at index 0
                    for (int i = loaded.Count - 1; i >= 0; i--)
                    {
                        if (UpsertEntry(loaded[i])) changed = true;
                    }
                }
                _seeded = true;
            }
            catch
            {
                _seeded = true;
            }
            finally
            {
                _seeding = false;
            }
            return changed;
        }

        public bool HasSeeded { get { return _seeded; } }

        /// <summary>
        /// Must be called on the WPF STA thread. Fast zero-cost sequence check; only inspects clipboard when changed.
        /// </summary>
        public bool PollLiveClipboard()
        {
            uint seq = GetClipboardSequenceNumber();
            if (seq == _lastSeq) return false;
            _lastSeq = seq;

            try
            {
                // 1. Files / Folders
                if (WpfClip.ContainsFileDropList())
                {
                    StringCollection col = WpfClip.GetFileDropList();
                    if (col != null && col.Count > 0)
                    {
                        string[] arr = new string[col.Count];
                        col.CopyTo(arr, 0);
                        string first = Path.GetFileName(arr[0]);
                        if (string.IsNullOrWhiteSpace(first)) first = arr[0];
                        var entry = new ClipEntry();
                        entry.Kind = ClipKind.Files;
                        entry.Files = arr;
                        entry.Title = arr.Length == 1 ? first : (first + " +" + (arr.Length - 1));
                        entry.Subtitle = arr.Length == 1 ? "File" : (arr.Length + " files");
                        entry.DedupKey = "F:" + string.Join("|", arr);
                        return UpsertEntry(entry);
                    }
                }

                // 2. Images / Screenshots
                if (WpfClip.ContainsImage())
                {
                    BitmapSource img = WpfClip.GetImage();
                    if (img != null && img.PixelWidth > 0 && img.PixelHeight > 0)
                    {
                        BitmapSource frozen = FreezeCopy(img);
                        BitmapSource thumb = MakeThumb(frozen, 96);
                        var entry = new ClipEntry();
                        entry.Kind = ClipKind.Image;
                        entry.FullImage = frozen;
                        entry.Thumb = thumb;
                        entry.Title = "Screenshot / Image";
                        entry.Subtitle = frozen.PixelWidth + " × " + frozen.PixelHeight;
                        entry.DedupKey = "I:" + frozen.PixelWidth + "x" + frozen.PixelHeight + ":" + seq;
                        return UpsertEntry(entry);
                    }
                }

                // 3. Text / Links
                if (WpfClip.ContainsText())
                {
                    string raw = (WpfClip.GetText() ?? "").Trim();
                    if (!string.IsNullOrEmpty(raw))
                    {
                        return UpsertEntry(BuildTextEntry(raw));
                    }
                }
            }
            catch { }
            return false;
        }

        public bool CopyBack(ClipEntry entry)
        {
            if (entry == null) return false;
            try
            {
                if (entry.Kind == ClipKind.Image && entry.FullImage != null)
                {
                    WpfClip.SetImage(entry.FullImage);
                }
                else if (entry.Kind == ClipKind.Files && entry.Files != null && entry.Files.Length > 0)
                {
                    var col = new StringCollection();
                    for (int i = 0; i < entry.Files.Length; i++) col.Add(entry.Files[i]);
                    WpfClip.SetFileDropList(col);
                }
                else if (!string.IsNullOrEmpty(entry.Text))
                {
                    WpfClip.SetText(entry.Text);
                }
                else
                {
                    return false;
                }
                _lastSeq = GetClipboardSequenceNumber();
                return true;
            }
            catch
            {
                return false;
            }
        }

        private async Task<ClipEntry> ReadWinRtContentAsync(DataPackageView content, string id)
        {
            try
            {
                if (content.Contains(StandardDataFormats.Bitmap))
                {
                    var bmpRef = await MediaMonitor.ToTask(content.GetBitmapAsync());
                    if (bmpRef != null)
                    {
                        byte[] bytes = await ReadStreamBytesAsync(bmpRef);
                        if (bytes != null && bytes.Length > 0)
                        {
                            BitmapSource full = DecodeBytes(bytes, 0);
                            if (full != null)
                            {
                                var e = new ClipEntry();
                                e.Kind = ClipKind.Image;
                                e.FullImage = full;
                                e.Thumb = MakeThumb(full, 96);
                                e.Title = "Screenshot / Image";
                                e.Subtitle = full.PixelWidth + " × " + full.PixelHeight;
                                e.DedupKey = "WH:" + (id ?? (full.PixelWidth + "x" + full.PixelHeight));
                                return e;
                            }
                        }
                    }
                }
                if (content.Contains(StandardDataFormats.Text))
                {
                    string txt = await MediaMonitor.ToTask(content.GetTextAsync());
                    if (!string.IsNullOrWhiteSpace(txt))
                    {
                        return BuildTextEntry(txt.Trim());
                    }
                }
            }
            catch { }
            return null;
        }

        private static ClipEntry BuildTextEntry(string raw)
        {
            bool isLink = raw.StartsWith("http://", StringComparison.OrdinalIgnoreCase) ||
                          raw.StartsWith("https://", StringComparison.OrdinalIgnoreCase);
            string single = raw.Replace("\r", " ").Replace("\n", " ");
            var entry = new ClipEntry();
            entry.Kind = isLink ? ClipKind.Link : ClipKind.Text;
            entry.Text = raw;
            entry.Title = single;
            entry.Subtitle = isLink ? "Link" : (raw.Length + " chars");
            entry.DedupKey = "T:" + raw;
            return entry;
        }

        private bool UpsertEntry(ClipEntry entry)
        {
            if (entry == null) return false;
            for (int i = 0; i < _items.Count; i++)
            {
                if (_items[i].DedupKey == entry.DedupKey)
                {
                    _items.RemoveAt(i);
                    break;
                }
            }
            _items.Insert(0, entry);
            while (_items.Count > 12) _items.RemoveAt(_items.Count - 1);
            return true;
        }

        private static async Task<byte[]> ReadStreamBytesAsync(RandomAccessStreamReference streamRef)
        {
            try
            {
                var stream = await MediaMonitor.ToTask(streamRef.OpenReadAsync());
                if (stream == null) return null;
                try
                {
                    ulong sz = stream.Size;
                    if (sz == 0 || sz > 12 * 1024 * 1024) return null;
                    uint len = (uint)sz;
                    var reader = new DataReader(stream.GetInputStreamAt(0));
                    uint loaded = await MediaMonitor.ToTask(reader.LoadAsync(len));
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
            catch { return null; }
        }

        private static BitmapSource DecodeBytes(byte[] bytes, int decodeW)
        {
            try
            {
                using (var ms = new MemoryStream(bytes))
                {
                    var bi = new BitmapImage();
                    bi.BeginInit();
                    bi.CacheOption = BitmapCacheOption.OnLoad;
                    if (decodeW > 0) bi.DecodePixelWidth = decodeW;
                    bi.StreamSource = ms;
                    bi.EndInit();
                    bi.Freeze();
                    return bi;
                }
            }
            catch { return null; }
        }

        private static BitmapSource FreezeCopy(BitmapSource src)
        {
            try
            {
                var wb = new WriteableBitmap(src);
                wb.Freeze();
                return wb;
            }
            catch { return src; }
        }

        private static BitmapSource MakeThumb(BitmapSource src, int maxW)
        {
            try
            {
                if (src == null || src.PixelWidth <= maxW) return src;
                double scale = (double)maxW / src.PixelWidth;
                var tb = new TransformedBitmap(src, new ScaleTransform(scale, scale));
                tb.Freeze();
                return tb;
            }
            catch { return src; }
        }

        [DllImport("user32.dll")]
        private static extern uint GetClipboardSequenceNumber();
    }
}
