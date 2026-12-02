using System;
using System.Diagnostics;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.IO;
using System.Runtime.InteropServices;
using System.Threading;
using System.Threading.Tasks;
using System.Windows;
using System.Windows.Interop;
using Microsoft.Win32;
using Forms = System.Windows.Forms;

namespace HaloPC
{
    public static class Program
    {
        private static Mutex _singleInstance;
        private static EventWaitHandle _wakeEvent;
        private static Forms.NotifyIcon _tray;

        [STAThread]
        public static void Main(string[] args)
        {
            // Enable native Windows DPI awareness so high-DPI (125%/150%/200%) screens render razor-sharp
            // and WinForms/Win32 screen bounds match WPF DIPs with zero off-center double-scaling!
            try { SetProcessDPIAware(); } catch { }

            if (HasArg(args, "--uninstall"))
            {
                StopOtherInstances();
                AppInstaller.UninstallApp();
                return;
            }

            if (HasArg(args, "--install"))
            {
                StopOtherInstances();
                if (AppInstaller.InstallApp(true, true))
                {
                    HaloConfig icfg = HaloConfig.Load();
                    icfg.StartWithWindows = true;
                    icfg.Save();
                    try
                    {
                        Process.Start(new ProcessStartInfo(AppInstaller.InstalledExePath, "--settings") { UseShellExecute = true });
                    }
                    catch { }
                }
                return;
            }

            const string wakeName = "Local\\LONERXONE_HaloPC_WakeEvent";
            bool createdNew;
            _singleInstance = new Mutex(true, "Local\\LONERXONE_HaloPC_SingleInstance", out createdNew);
            if (!createdNew)
            {
                // Already running quietly in the background: wake it up to show Settings & reveal the island!
                try
                {
                    using (var ev = EventWaitHandle.OpenExisting(wakeName))
                    {
                        ev.Set();
                    }
                }
                catch { }
                return;
            }

            // Prevent WPF D3D9 GPU surface loss from ever turning transparent layered windows into a solid black box!
            try { System.Windows.Media.RenderOptions.ProcessRenderMode = RenderMode.SoftwareOnly; } catch { }

            // Global crash guardrails so Halo stays alive 24/7 in the background
            AppDomain.CurrentDomain.UnhandledException += delegate(object s, UnhandledExceptionEventArgs e)
            {
                LogGuardrail("DomainUnhandled", e.ExceptionObject as Exception);
            };
            TaskScheduler.UnobservedTaskException += delegate(object s, UnobservedTaskExceptionEventArgs e)
            {
                LogGuardrail("TaskUnobserved", e.Exception);
                e.SetObserved();
            };

            var app = new Application();
            app.ShutdownMode = ShutdownMode.OnExplicitShutdown;
            app.DispatcherUnhandledException += delegate(object s, System.Windows.Threading.DispatcherUnhandledExceptionEventArgs e)
            {
                LogGuardrail("DispatcherUnhandled", e.Exception);
                e.Handled = true;
            };

            bool firstRun = !System.IO.File.Exists(HaloConfig.FilePath);
            HaloConfig cfg = HaloConfig.Load();
            if (firstRun) cfg.Save();

            var media = new MediaMonitor();
            var audio = new AudioController();
            var telemetry = new SystemTelemetry();

            SettingsWindow settings = null;
            IslandWindow island = null;

            Action quit = delegate
            {
                CleanupHandles();
                app.Shutdown();
            };

            Action openSettings = delegate
            {
                if (settings != null) settings.OpenToPage(0);
            };

            island = new IslandWindow(cfg, media, audio, telemetry, openSettings);
            settings = new SettingsWindow(cfg, island, quit);

            SetupTray(island, settings, quit);

            // Background wake listener: re-opening HaloPC.exe wakes the existing background app cleanly
            try
            {
                _wakeEvent = new EventWaitHandle(false, EventResetMode.AutoReset, wakeName);
                var wakeThread = new Thread(delegate()
                {
                    try
                    {
                        while (_wakeEvent.WaitOne())
                        {
                            app.Dispatcher.BeginInvoke(new Action(delegate
                            {
                                if (settings != null) settings.OpenToPage(0);
                                if (island != null) island.ShowPreviewCompact();
                            }));
                        }
                    }
                    catch { }
                });
                wakeThread.IsBackground = true;
                wakeThread.Start();
            }
            catch { }

            // Auto-recover after sleep, lock/unlock, or display changes so Halo never disappears!
            SystemEvents.PowerModeChanged += delegate(object s, PowerModeChangedEventArgs e)
            {
                if (e.Mode == PowerModes.Resume)
                {
                    app.Dispatcher.BeginInvoke(new Action(delegate
                    {
                        if (island != null) island.RecoverAfterSystemChange();
                    }));
                }
            };
            SystemEvents.DisplaySettingsChanged += delegate
            {
                app.Dispatcher.BeginInvoke(new Action(delegate
                {
                    if (island != null) island.RecoverAfterSystemChange();
                }));
            };
            SystemEvents.SessionSwitch += delegate(object s, SessionSwitchEventArgs e)
            {
                if (e.Reason == SessionSwitchReason.SessionUnlock)
                {
                    app.Dispatcher.BeginInvoke(new Action(delegate
                    {
                        if (island != null) island.RecoverAfterSystemChange();
                    }));
                }
            };

            island.Show();

            bool startBackground = HasArg(args, "--background");
            bool wantsSettings = firstRun || !startBackground || HasArg(args, "--settings");

            if (wantsSettings)
            {
                settings.OpenToPage(0);
                island.ShowPreviewCompact();
            }
            else
            {
                island.ShowSavedPop("Halo Ready");
            }

            app.Run();
        }

        public static void LogGuardrail(string source, Exception ex)
        {
            try
            {
                Directory.CreateDirectory(HaloConfig.DirPath);
                string logPath = Path.Combine(HaloConfig.DirPath, "halo.log");
                string line = DateTime.Now.ToString("yyyy-MM-dd HH:mm:ss") + " [" + source + "] " + (ex != null ? (ex.GetType().Name + ": " + ex.Message) : "unknown") + Environment.NewLine;
                File.AppendAllText(logPath, line);
            }
            catch { }
        }

        public static void LaunchInstalledAndExit()
        {
            CleanupHandles();
            try
            {
                Process.Start(new ProcessStartInfo(AppInstaller.InstalledExePath, "--settings") { UseShellExecute = true });
            }
            catch { }
            try
            {
                if (Application.Current != null) Application.Current.Shutdown();
            }
            catch { }
        }

        private static void CleanupHandles()
        {
            try
            {
                if (_wakeEvent != null) { _wakeEvent.Close(); _wakeEvent = null; }
            }
            catch { }
            try
            {
                if (_singleInstance != null)
                {
                    try { _singleInstance.ReleaseMutex(); } catch { }
                    _singleInstance.Close();
                    _singleInstance = null;
                }
            }
            catch { }
            try
            {
                if (_tray != null)
                {
                    _tray.Visible = false;
                    _tray.Dispose();
                    _tray = null;
                }
            }
            catch { }
        }

        private static bool HasArg(string[] args, string flag)
        {
            if (args == null) return false;
            for (int i = 0; i < args.Length; i++)
            {
                if (string.Equals(args[i], flag, StringComparison.OrdinalIgnoreCase)) return true;
            }
            return false;
        }

        private static void StopOtherInstances()
        {
            int me = Process.GetCurrentProcess().Id;
            string[] names = new string[] { "Halo", "HaloPC" };
            for (int n = 0; n < names.Length; n++)
            {
                try
                {
                    var procs = Process.GetProcessesByName(names[n]);
                    for (int i = 0; i < procs.Length; i++)
                    {
                        if (procs[i].Id == me) continue;
                        try
                        {
                            procs[i].Kill();
                            procs[i].WaitForExit(1500);
                        }
                        catch { }
                    }
                }
                catch { }
            }
        }

        private static void SetupTray(IslandWindow island, SettingsWindow settings, Action quit)
        {
            _tray = new Forms.NotifyIcon();
            _tray.Text = "Halo for PC (Running in background)";
            _tray.Icon = BuildHaloTrayIcon();
            _tray.Visible = true;

            var menu = new Forms.ContextMenuStrip();
            menu.Items.Add("Open Halo Settings", null, delegate { settings.OpenToPage(0); });
            menu.Items.Add("Show / Hide Island", null, delegate { island.ToggleVisibleManual(); });
            menu.Items.Add("Expand Island", null, delegate { island.ShowPreviewExpanded(); });
            menu.Items.Add(new Forms.ToolStripSeparator());
            menu.Items.Add("Check for Updates", null, delegate { settings.OpenToPage(4); });
            menu.Items.Add(new Forms.ToolStripSeparator());
            menu.Items.Add("Quit Halo PC", null, delegate { quit(); });
            _tray.ContextMenuStrip = menu;

            _tray.MouseClick += delegate(object s, Forms.MouseEventArgs e)
            {
                if (e.Button == Forms.MouseButtons.Left)
                {
                    settings.OpenToPage(0);
                }
            };
        }

        private static Icon BuildHaloTrayIcon()
        {
            using (var bmp = new Bitmap(32, 32))
            using (var g = Graphics.FromImage(bmp))
            {
                g.SmoothingMode = SmoothingMode.AntiAlias;
                g.Clear(Color.Transparent);

                using (var haloPen = new Pen(Color.White, 2.2f))
                {
                    g.DrawEllipse(haloPen, 6, 4, 20, 6);
                }
                using (var pillPath = RoundedRect(new RectangleF(5, 13, 22, 13), 6.5f))
                using (var fill = new SolidBrush(Color.FromArgb(240, 12, 12, 16)))
                using (var stroke = new Pen(Color.White, 1.8f))
                {
                    g.FillPath(fill, pillPath);
                    g.DrawPath(stroke, pillPath);
                }
                using (var dot = new SolidBrush(Color.White))
                {
                    g.FillEllipse(dot, 20, 17, 4, 4);
                }

                IntPtr hIcon = bmp.GetHicon();
                return Icon.FromHandle(hIcon);
            }
        }

        private static GraphicsPath RoundedRect(RectangleF r, float radius)
        {
            float d = radius * 2f;
            var path = new GraphicsPath();
            path.AddArc(r.X, r.Y, d, d, 180, 90);
            path.AddArc(r.Right - d, r.Y, d, d, 270, 90);
            path.AddArc(r.Right - d, r.Bottom - d, d, d, 0, 90);
            path.AddArc(r.X, r.Bottom - d, d, d, 90, 90);
            path.CloseFigure();
            return path;
        }

        [DllImport("user32.dll")]
        private static extern bool SetProcessDPIAware();
    }
}
