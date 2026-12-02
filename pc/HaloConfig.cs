using System;
using System.Diagnostics;
using System.IO;
using System.Net;
using System.Security.Cryptography;
using System.Text;
using System.Text.RegularExpressions;
using System.Threading.Tasks;
using Microsoft.Win32;

namespace HaloPC
{
    public sealed class HaloConfig
    {
        // Trigger & Behavior
        public string TriggerMode = "Wiggle";      // Wiggle, Hover, Smart, Always
        public string WiggleSensitivity = "Snappy";// Snappy, Balanced, Gentle
        public string IslandStyle = "Floating";    // Floating, Notch
        public bool HideInFullscreen = true;
        public bool ScrollToSwitchTabs = true;
        public int MonitorIndex = 0;
        public int AutoHideSeconds = 5;

        // Look & Feel (pure matte black or translucent Liquid Glass + custom wallpaper & spring physics)
        public string IslandPicPath = "";
        public int PicDim = 45;                    // 0..90
        public bool LiquidGlass = true;            // Toggle translucent frosted tiles, glass sheen & rim
        public int GlassStrength = 38;             // 0..100 when LiquidGlass is enabled
        public bool AlbumArtBackdrop = true;
        public int MotionSpeed = 1;                // 0 Relaxed, 1 Normal, 2 Quick
        public int MotionBounce = 1;               // 0 Subtle, 1 Normal, 2 Bouncy

        // Fine Sizing & Position (ONE unified ultra-compact pill style across music and idle!)
        public int CompactWidth = 124;             // 104..190
        public int CompactHeight = 28;             // 24..38
        public int ExpandedWidth = 372;            // 340..450
        public int OffsetX = 0;                    // -320..320
        public int OffsetY = 8;                    // 0..34

        // Features & Modules (including Camera Detection & Privacy Indicator!)
        public bool CameraDetectAlign = true;
        public string CameraPosition = "Center";   // Left, Center, Right, Custom
        public bool ShowPrivacyIndicator = true;
        public bool ShowMedia = true;
        public bool KeepMusicOnScreen = false;
        public bool ShowVolumeHud = true;
        public bool ShowBatteryPops = true;
        public bool ShowFileShelf = true;
        public bool ShowClipboard = true;
        public bool ShowSystemStats = true;
        public bool StartWithWindows = false;
        public string InstalledReleaseTag = "";

        public static string DirPath
        {
            get { return Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData), "HaloPC"); }
        }

        public static string FilePath
        {
            get { return Path.Combine(DirPath, "settings.json"); }
        }

        public static HaloConfig Load()
        {
            var cfg = new HaloConfig();
            try
            {
                if (!File.Exists(FilePath)) return cfg;
                string raw = File.ReadAllText(FilePath, Encoding.UTF8);
                cfg.TriggerMode = ReadStr(raw, "TriggerMode", cfg.TriggerMode);
                cfg.WiggleSensitivity = ReadStr(raw, "WiggleSensitivity", cfg.WiggleSensitivity);
                cfg.IslandStyle = ReadStr(raw, "IslandStyle", cfg.IslandStyle);
                cfg.HideInFullscreen = ReadBool(raw, "HideInFullscreen", cfg.HideInFullscreen);
                cfg.ScrollToSwitchTabs = ReadBool(raw, "ScrollToSwitchTabs", cfg.ScrollToSwitchTabs);
                cfg.MonitorIndex = ReadInt(raw, "MonitorIndex", cfg.MonitorIndex, 0, 8);
                cfg.AutoHideSeconds = ReadInt(raw, "AutoHideSeconds", cfg.AutoHideSeconds, 2, 30);

                cfg.IslandPicPath = ReadStr(raw, "IslandPicPath", cfg.IslandPicPath);
                cfg.PicDim = ReadInt(raw, "PicDim", cfg.PicDim, 0, 90);
                cfg.LiquidGlass = ReadBool(raw, "LiquidGlass", cfg.LiquidGlass);
                cfg.GlassStrength = ReadInt(raw, "GlassStrength", cfg.GlassStrength, 0, 100);
                cfg.AlbumArtBackdrop = ReadBool(raw, "AlbumArtBackdrop", cfg.AlbumArtBackdrop);
                cfg.MotionSpeed = ReadInt(raw, "MotionSpeed", cfg.MotionSpeed, 0, 2);
                cfg.MotionBounce = ReadInt(raw, "MotionBounce", cfg.MotionBounce, 0, 2);

                cfg.CompactWidth = ReadInt(raw, "CompactWidth", cfg.CompactWidth, 104, 190);
                cfg.CompactHeight = ReadInt(raw, "CompactHeight", cfg.CompactHeight, 24, 38);
                cfg.ExpandedWidth = ReadInt(raw, "ExpandedWidth", cfg.ExpandedWidth, 340, 450);
                cfg.OffsetX = ReadInt(raw, "OffsetX", cfg.OffsetX, -320, 320);
                cfg.OffsetY = ReadInt(raw, "OffsetY", cfg.OffsetY, 0, 34);

                cfg.CameraDetectAlign = ReadBool(raw, "CameraDetectAlign", cfg.CameraDetectAlign);
                cfg.CameraPosition = ReadStr(raw, "CameraPosition", cfg.CameraPosition);
                cfg.ShowPrivacyIndicator = ReadBool(raw, "ShowPrivacyIndicator", cfg.ShowPrivacyIndicator);
                cfg.ShowMedia = ReadBool(raw, "ShowMedia", cfg.ShowMedia);
                cfg.KeepMusicOnScreen = ReadBool(raw, "KeepMusicOnScreen", cfg.KeepMusicOnScreen);
                cfg.ShowVolumeHud = ReadBool(raw, "ShowVolumeHud", cfg.ShowVolumeHud);
                cfg.ShowBatteryPops = ReadBool(raw, "ShowBatteryPops", cfg.ShowBatteryPops);
                cfg.ShowFileShelf = ReadBool(raw, "ShowFileShelf", cfg.ShowFileShelf);
                cfg.ShowClipboard = ReadBool(raw, "ShowClipboard", cfg.ShowClipboard);
                cfg.ShowSystemStats = ReadBool(raw, "ShowSystemStats", cfg.ShowSystemStats);
                cfg.StartWithWindows = ReadBool(raw, "StartWithWindows", cfg.StartWithWindows);
                cfg.InstalledReleaseTag = ReadStr(raw, "InstalledReleaseTag", cfg.InstalledReleaseTag);
            }
            catch { }
            return cfg;
        }

        public void Save()
        {
            try
            {
                Directory.CreateDirectory(DirPath);
                var sb = new StringBuilder();
                sb.AppendLine("{");
                AppendStr(sb, "TriggerMode", TriggerMode, true);
                AppendStr(sb, "WiggleSensitivity", WiggleSensitivity, true);
                AppendStr(sb, "IslandStyle", IslandStyle, true);
                AppendBool(sb, "HideInFullscreen", HideInFullscreen, true);
                AppendBool(sb, "ScrollToSwitchTabs", ScrollToSwitchTabs, true);
                AppendInt(sb, "MonitorIndex", MonitorIndex, true);
                AppendInt(sb, "AutoHideSeconds", AutoHideSeconds, true);

                AppendStr(sb, "IslandPicPath", IslandPicPath, true);
                AppendInt(sb, "PicDim", PicDim, true);
                AppendBool(sb, "LiquidGlass", LiquidGlass, true);
                AppendInt(sb, "GlassStrength", GlassStrength, true);
                AppendBool(sb, "AlbumArtBackdrop", AlbumArtBackdrop, true);
                AppendInt(sb, "MotionSpeed", MotionSpeed, true);
                AppendInt(sb, "MotionBounce", MotionBounce, true);

                AppendInt(sb, "CompactWidth", CompactWidth, true);
                AppendInt(sb, "CompactHeight", CompactHeight, true);
                AppendInt(sb, "ExpandedWidth", ExpandedWidth, true);
                AppendInt(sb, "OffsetX", OffsetX, true);
                AppendInt(sb, "OffsetY", OffsetY, true);

                AppendBool(sb, "CameraDetectAlign", CameraDetectAlign, true);
                AppendStr(sb, "CameraPosition", CameraPosition, true);
                AppendBool(sb, "ShowPrivacyIndicator", ShowPrivacyIndicator, true);
                AppendBool(sb, "ShowMedia", ShowMedia, true);
                AppendBool(sb, "KeepMusicOnScreen", KeepMusicOnScreen, true);
                AppendBool(sb, "ShowVolumeHud", ShowVolumeHud, true);
                AppendBool(sb, "ShowBatteryPops", ShowBatteryPops, true);
                AppendBool(sb, "ShowFileShelf", ShowFileShelf, true);
                AppendBool(sb, "ShowClipboard", ShowClipboard, true);
                AppendBool(sb, "ShowSystemStats", ShowSystemStats, true);
                AppendBool(sb, "StartWithWindows", StartWithWindows, true);
                AppendStr(sb, "InstalledReleaseTag", InstalledReleaseTag, false);
                sb.AppendLine("}");
                File.WriteAllText(FilePath, sb.ToString(), Encoding.UTF8);
                ApplyStartupRegistry(StartWithWindows);
            }
            catch { }
        }

        /// <summary>
        /// Restores every customization, look, motion, sizing, and position option back to clean factory defaults.
        /// </summary>
        public void ResetCustomizationToDefaults()
        {
            IslandStyle = "Floating";
            IslandPicPath = "";
            PicDim = 45;
            LiquidGlass = true;
            GlassStrength = 38;
            AlbumArtBackdrop = true;
            MotionSpeed = 1;
            MotionBounce = 1;
            CompactWidth = 124;
            CompactHeight = 28;
            ExpandedWidth = 372;
            OffsetX = 0;
            OffsetY = 8;
            CameraPosition = "Center";
        }

        public static void ApplyStartupRegistry(bool enable)
        {
            try
            {
                string exe = AppInstaller.IsInstalled()
                    ? AppInstaller.InstalledExePath
                    : Process.GetCurrentProcess().MainModule.FileName;
                AppInstaller.ApplyStartupForPath(exe, enable);
            }
            catch { }
        }

        private static string Escape(string s)
        {
            if (s == null) return "";
            return s.Replace("\\", "\\\\").Replace("\"", "\\\"").Replace("\r", "").Replace("\n", "");
        }

        private static void AppendStr(StringBuilder sb, string k, string v, bool comma)
        {
            sb.Append("  \"").Append(k).Append("\": \"").Append(Escape(v)).Append("\"").AppendLine(comma ? "," : "");
        }

        private static void AppendInt(StringBuilder sb, string k, int v, bool comma)
        {
            sb.Append("  \"").Append(k).Append("\": ").Append(v).AppendLine(comma ? "," : "");
        }

        private static void AppendBool(StringBuilder sb, string k, bool v, bool comma)
        {
            sb.Append("  \"").Append(k).Append("\": ").Append(v ? "true" : "false").AppendLine(comma ? "," : "");
        }

        private static string ReadStr(string json, string key, string def)
        {
            var m = Regex.Match(json, "\"" + key + "\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"");
            if (!m.Success) return def;
            return m.Groups[1].Value.Replace("\\\"", "\"").Replace("\\\\", "\\");
        }

        private static int ReadInt(string json, string key, int def, int min, int max)
        {
            var m = Regex.Match(json, "\"" + key + "\"\\s*:\\s*(-?\\d+)");
            if (!m.Success) return def;
            int v;
            if (!int.TryParse(m.Groups[1].Value, out v)) return def;
            if (v < min) return min;
            if (v > max) return max;
            return v;
        }

        private static bool ReadBool(string json, string key, bool def)
        {
            var m = Regex.Match(json, "\"" + key + "\"\\s*:\\s*(true|false)");
            if (!m.Success) return def;
            return m.Groups[1].Value == "true";
        }
    }

    public sealed class UpdateRelease
    {
        public string Tag;
        public string Notes;
        public string ExeUrl;
        public string PageUrl;
        public string Sha256;
        public long SizeBytes;
        public bool IsAlreadyInstalled;
    }

    public static class HaloUpdater
    {
        public static string ComputeCurrentExeSha256()
        {
            try
            {
                string path = Process.GetCurrentProcess().MainModule.FileName;
                using (var fs = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.ReadWrite))
                using (var sha = SHA256.Create())
                {
                    byte[] hash = sha.ComputeHash(fs);
                    var sb = new StringBuilder(64);
                    for (int i = 0; i < hash.Length; i++) sb.Append(hash[i].ToString("x2"));
                    return sb.ToString();
                }
            }
            catch { return ""; }
        }

        public static Task<UpdateRelease> CheckLatestAsync(string installedTag)
        {
            return Task.Run(delegate
            {
                try
                {
                    ServicePointManager.SecurityProtocol = SecurityProtocolType.Tls12;
                    var req = (HttpWebRequest)WebRequest.Create(HaloTheme.RepoApiLatest);
                    req.UserAgent = "HaloPC/" + HaloTheme.AppVersion;
                    req.Timeout = 8000;
                    using (var resp = (HttpWebResponse)req.GetResponse())
                    using (var reader = new StreamReader(resp.GetResponseStream(), Encoding.UTF8))
                    {
                        string json = reader.ReadToEnd();
                        var rel = new UpdateRelease();
                        rel.Tag = MatchJsonStr(json, "tag_name");
                        rel.Notes = MatchJsonStr(json, "body").Replace("\\r\\n", "\n").Replace("\\n", "\n");
                        rel.PageUrl = MatchJsonStr(json, "html_url");

                        var exeMatch = Regex.Match(json, "\"browser_download_url\"\\s*:\\s*\"([^\"]*HaloPC[^\"]*\\.exe)\"", RegexOptions.IgnoreCase);
                        if (exeMatch.Success) rel.ExeUrl = exeMatch.Groups[1].Value;

                        var assetMatch = Regex.Match(json, "\"name\"\\s*:\\s*\"HaloPC[^\"]*\\.exe\"[\\s\\S]{0,1600}?\"browser_download_url\"", RegexOptions.IgnoreCase);
                        string assetChunk = assetMatch.Success ? assetMatch.Value : json;

                        var sizeMatch = Regex.Match(assetChunk, "\"size\"\\s*:\\s*(\\d+)", RegexOptions.IgnoreCase);
                        if (sizeMatch.Success)
                        {
                            long sz;
                            if (long.TryParse(sizeMatch.Groups[1].Value, out sz)) rel.SizeBytes = sz;
                        }

                        var shaMatch = Regex.Match(assetChunk, "\"digest\"\\s*:\\s*\"sha256:([0-9a-fA-F]{64})\"", RegexOptions.IgnoreCase);
                        if (shaMatch.Success) rel.Sha256 = shaMatch.Groups[1].Value.ToLowerInvariant();

                        string localSha = ComputeCurrentExeSha256();
                        if (!string.IsNullOrEmpty(rel.Sha256) && !string.IsNullOrEmpty(localSha))
                        {
                            rel.IsAlreadyInstalled = string.Equals(rel.Sha256, localSha, StringComparison.OrdinalIgnoreCase);
                        }
                        else if (!string.IsNullOrEmpty(installedTag) && !string.IsNullOrEmpty(rel.Tag))
                        {
                            rel.IsAlreadyInstalled = string.Equals(rel.Tag, installedTag, StringComparison.OrdinalIgnoreCase);
                        }
                        // Never offer to downgrade if the running build is newer than the latest published release!
                        if (!rel.IsAlreadyInstalled && !string.IsNullOrEmpty(rel.Notes))
                        {
                            var vm = Regex.Match(rel.Notes, @"v(\d+\.\d+\.\d+)");
                            if (vm.Success)
                            {
                                try
                                {
                                    var remoteVer = new Version(vm.Groups[1].Value);
                                    var localVer = new Version(HaloTheme.AppVersion);
                                    if (localVer > remoteVer) rel.IsAlreadyInstalled = true;
                                }
                                catch { }
                            }
                        }
                        return rel;
                    }
                }
                catch
                {
                    return null;
                }
            });
        }

        public static Task<bool> DownloadAndInstallAsync(string exeUrl, Action<int> onPercent)
        {
            return Task.Run(delegate
            {
                try
                {
                    ServicePointManager.SecurityProtocol = SecurityProtocolType.Tls12;
                    string currentExe = Process.GetCurrentProcess().MainModule.FileName;
                    string tempNew = Path.Combine(Path.GetTempPath(), "HaloPC_update.exe");
                    var req = (HttpWebRequest)WebRequest.Create(exeUrl);
                    req.UserAgent = "HaloPC/" + HaloTheme.AppVersion;
                    req.Timeout = 15000;

                    using (var resp = (HttpWebResponse)req.GetResponse())
                    using (var stream = resp.GetResponseStream())
                    using (var fs = File.Create(tempNew))
                    {
                        long total = resp.ContentLength;
                        byte[] buf = new byte[16384];
                        long readTotal = 0;
                        int n;
                        while ((n = stream.Read(buf, 0, buf.Length)) > 0)
                        {
                            fs.Write(buf, 0, n);
                            readTotal += n;
                            if (total > 0 && onPercent != null)
                            {
                                int pct = (int)((readTotal * 100L) / total);
                                if (pct > 100) pct = 100;
                                onPercent(pct);
                            }
                        }
                    }

                    string batPath = Path.Combine(Path.GetTempPath(), "halo_pc_swap.bat");
                    string bat =
                        "@echo off\r\n" +
                        "set RETRIES=0\r\n" +
                        ":retry\r\n" +
                        "timeout /t 1 /nobreak >nul\r\n" +
                        "copy /y \"" + tempNew + "\" \"" + currentExe + "\" >nul 2>&1\r\n" +
                        "if errorlevel 1 (\r\n" +
                        "  set /a RETRIES+=1\r\n" +
                        "  if %RETRIES% LSS 10 goto retry\r\n" +
                        ")\r\n" +
                        "start \"\" \"" + currentExe + "\" --settings\r\n" +
                        "del /f /q \"" + tempNew + "\" >nul 2>&1\r\n" +
                        "del /f /q \"%~f0\" >nul 2>&1\r\n";
                    File.WriteAllText(batPath, bat, Encoding.ASCII);

                    var psi = new ProcessStartInfo("cmd.exe", "/c \"" + batPath + "\"");
                    psi.CreateNoWindow = true;
                    psi.UseShellExecute = false;
                    Process.Start(psi);
                    return true;
                }
                catch
                {
                    return false;
                }
            });
        }

        private static string MatchJsonStr(string json, string field)
        {
            var m = Regex.Match(json, "\"" + field + "\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"");
            if (!m.Success) return "";
            return m.Groups[1].Value.Replace("\\\"", "\"").Replace("\\\\", "\\");
        }
    }
}
