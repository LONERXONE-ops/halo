using System;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.Threading;
using System.Windows;
using Forms = System.Windows.Forms;

namespace HaloPC
{
    public static class Program
    {
        private static Mutex _singleInstance;
        private static Forms.NotifyIcon _tray;

        [STAThread]
        public static void Main(string[] args)
        {
            bool createdNew;
            _singleInstance = new Mutex(true, "Global\\LONERXONE_HaloPC_SingleInstance", out createdNew);
            if (!createdNew)
            {
                return;
            }

            var app = new Application();
            app.ShutdownMode = ShutdownMode.OnExplicitShutdown;
            app.DispatcherUnhandledException += delegate(object s, System.Windows.Threading.DispatcherUnhandledExceptionEventArgs e)
            {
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
                try
                {
                    if (_tray != null)
                    {
                        _tray.Visible = false;
                        _tray.Dispose();
                    }
                }
                catch { }
                app.Shutdown();
            };

            Action openSettings = delegate
            {
                if (settings != null) settings.OpenToPage(0);
            };

            island = new IslandWindow(cfg, media, audio, telemetry, openSettings);
            settings = new SettingsWindow(cfg, island, quit);

            SetupTray(island, settings, quit);

            island.Show();

            bool wantsSettings = firstRun;
            if (args != null)
            {
                for (int i = 0; i < args.Length; i++)
                {
                    if (string.Equals(args[i], "--settings", StringComparison.OrdinalIgnoreCase))
                        wantsSettings = true;
                }
            }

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

        private static void SetupTray(IslandWindow island, SettingsWindow settings, Action quit)
        {
            _tray = new Forms.NotifyIcon();
            _tray.Text = "Halo for PC (Click for Settings)";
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

        /// <summary>
        /// Draws mobile Halo's angel-halo-over-pill mark natively as a crisp 32x32 taskbar tray icon.
        /// </summary>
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
    }
}
