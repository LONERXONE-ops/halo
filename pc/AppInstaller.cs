using System;
using System.Diagnostics;
using System.IO;
using System.Runtime.InteropServices;
using System.Runtime.InteropServices.ComTypes;
using System.Text;
using Microsoft.Win32;

namespace HaloPC
{
    /// <summary>
    /// Installs Halo PC as a real Windows Desktop App in %LOCALAPPDATA%\Programs\Halo\Halo.exe
    /// with Start Menu shortcut, Desktop shortcut, Windows Installed Apps entry, and Startup registration.
    /// Zero UAC / admin prompt required.
    /// </summary>
    public static class AppInstaller
    {
        public static string InstallDir
        {
            get { return Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "Programs", "Halo"); }
        }

        public static string InstalledExePath
        {
            get { return Path.Combine(InstallDir, "Halo.exe"); }
        }

        public static string StartMenuShortcutPath
        {
            get { return Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.Programs), "Halo.lnk"); }
        }

        public static string DesktopShortcutPath
        {
            get { return Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.DesktopDirectory), "Halo.lnk"); }
        }

        public static bool IsRunningFromInstallLocation()
        {
            try
            {
                string cur = Path.GetFullPath(Process.GetCurrentProcess().MainModule.FileName);
                string target = Path.GetFullPath(InstalledExePath);
                return string.Equals(cur, target, StringComparison.OrdinalIgnoreCase);
            }
            catch { return false; }
        }

        public static bool IsInstalled()
        {
            return File.Exists(InstalledExePath) && File.Exists(StartMenuShortcutPath);
        }

        public static bool InstallApp(bool createDesktopShortcut, bool enableStartup)
        {
            try
            {
                Directory.CreateDirectory(InstallDir);
                string currentExe = Path.GetFullPath(Process.GetCurrentProcess().MainModule.FileName);
                string targetExe = Path.GetFullPath(InstalledExePath);

                if (!string.Equals(currentExe, targetExe, StringComparison.OrdinalIgnoreCase))
                {
                    File.Copy(currentExe, targetExe, true);
                }

                CreateShortcut(StartMenuShortcutPath, targetExe, "Halo Dynamic Island for Windows");
                if (createDesktopShortcut)
                {
                    CreateShortcut(DesktopShortcutPath, targetExe, "Halo Dynamic Island for Windows");
                }

                RegisterUninstallEntry(targetExe);

                if (enableStartup)
                {
                    ApplyStartupForPath(targetExe, true);
                }
                return true;
            }
            catch
            {
                return false;
            }
        }

        public static void ApplyStartupForPath(string exePath, bool enable)
        {
            try
            {
                using (var key = Registry.CurrentUser.OpenSubKey(@"Software\Microsoft\Windows\CurrentVersion\Run", true))
                {
                    if (key == null) return;
                    if (enable)
                    {
                        key.SetValue("HaloPC", "\"" + exePath + "\" --background");
                    }
                    else
                    {
                        key.DeleteValue("HaloPC", false);
                    }
                }
            }
            catch { }
        }

        public static void UninstallApp()
        {
            try
            {
                ApplyStartupForPath(InstalledExePath, false);
                try { if (File.Exists(StartMenuShortcutPath)) File.Delete(StartMenuShortcutPath); } catch { }
                try { if (File.Exists(DesktopShortcutPath)) File.Delete(DesktopShortcutPath); } catch { }
                try
                {
                    Registry.CurrentUser.DeleteSubKeyTree(@"Software\Microsoft\Windows\CurrentVersion\Uninstall\HaloPC", false);
                }
                catch { }

                // Schedule cleanup of install folder after process exits
                string bat = Path.Combine(Path.GetTempPath(), "halo_uninstall.bat");
                string cmd =
                    "@echo off\r\n" +
                    "timeout /t 2 /nobreak >nul\r\n" +
                    "rmdir /s /q \"" + InstallDir + "\" >nul 2>&1\r\n" +
                    "del /f /q \"%~f0\" >nul 2>&1\r\n";
                File.WriteAllText(bat, cmd, Encoding.ASCII);
                var psi = new ProcessStartInfo("cmd.exe", "/c \"" + bat + "\"");
                psi.CreateNoWindow = true;
                psi.UseShellExecute = false;
                Process.Start(psi);
            }
            catch { }
        }

        private static void RegisterUninstallEntry(string exePath)
        {
            try
            {
                using (var key = Registry.CurrentUser.CreateSubKey(@"Software\Microsoft\Windows\CurrentVersion\Uninstall\HaloPC"))
                {
                    if (key == null) return;
                    key.SetValue("DisplayName", "Halo");
                    key.SetValue("DisplayVersion", HaloTheme.AppVersion);
                    key.SetValue("Publisher", "LONERXONE");
                    key.SetValue("DisplayIcon", exePath + ",0");
                    key.SetValue("InstallLocation", InstallDir);
                    key.SetValue("UninstallString", "\"" + exePath + "\" --uninstall");
                    key.SetValue("NoModify", 1, RegistryValueKind.DWord);
                    key.SetValue("NoRepair", 1, RegistryValueKind.DWord);
                    key.SetValue("URLInfoAbout", HaloTheme.RepoUrl);
                }
            }
            catch { }
        }

        private static void CreateShortcut(string shortcutPath, string targetExe, string description)
        {
            IShellLink link = (IShellLink)new ShellLink();
            link.SetDescription(description);
            link.SetPath(targetExe);
            link.SetWorkingDirectory(Path.GetDirectoryName(targetExe));
            link.SetIconLocation(targetExe, 0);
            IPersistFile file = (IPersistFile)link;
            file.Save(shortcutPath, false);
        }

        [ComImport, Guid("00021401-0000-0000-C000-000000000046")]
        private class ShellLink { }

        [ComImport, InterfaceType(ComInterfaceType.InterfaceIsIUnknown), Guid("000214F9-0000-0000-C000-000000000046")]
        private interface IShellLink
        {
            void GetPath([Out, MarshalAs(UnmanagedType.LPWStr)] StringBuilder pszFile, int cchMaxPath, out IntPtr pfd, int fFlags);
            void GetIDList(out IntPtr ppidl);
            void SetIDList(IntPtr pidl);
            void GetDescription([Out, MarshalAs(UnmanagedType.LPWStr)] StringBuilder pszName, int cchMaxName);
            void SetDescription([MarshalAs(UnmanagedType.LPWStr)] string pszName);
            void GetWorkingDirectory([Out, MarshalAs(UnmanagedType.LPWStr)] StringBuilder pszDir, int cchMaxPath);
            void SetWorkingDirectory([MarshalAs(UnmanagedType.LPWStr)] string pszDir);
            void GetArguments([Out, MarshalAs(UnmanagedType.LPWStr)] StringBuilder pszArgs, int cchMaxPath);
            void SetArguments([MarshalAs(UnmanagedType.LPWStr)] string pszArgs);
            void GetHotkey(out short pwHotkey);
            void SetHotkey(short wHotkey);
            void GetShowCmd(out int piShowCmd);
            void SetShowCmd(int iShowCmd);
            void GetIconLocation([Out, MarshalAs(UnmanagedType.LPWStr)] StringBuilder pszIconPath, int cchIconPath, out int piIcon);
            void SetIconLocation([MarshalAs(UnmanagedType.LPWStr)] string pszIconPath, int iIcon);
            void SetRelativePath([MarshalAs(UnmanagedType.LPWStr)] string pszPathRel, int dwReserved);
            void Resolve(IntPtr hwnd, int fFlags);
            void SetPath([MarshalAs(UnmanagedType.LPWStr)] string pszFile);
        }
    }
}
