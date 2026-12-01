using System;
using System.Diagnostics;
using System.Net.NetworkInformation;
using System.Runtime.InteropServices;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using System.Windows.Media;
using System.Windows.Media.Animation;
using System.Windows.Media.Effects;
using System.Windows.Shapes;
using System.Windows.Threading;
using Microsoft.Win32;
using WinForms = System.Windows.Forms;
using Drawing = System.Drawing;

namespace HaloPC
{
    public class HaloIslandWindow : Window
    {
        [DllImport("user32.dll")]
        private static extern void keybd_event(byte bVk, byte bScan, uint dwFlags, UIntPtr dwExtraInfo);

        [DllImport("user32.dll")]
        private static extern bool LockWorkStation();

        private const byte VK_VOLUME_MUTE = 0xAD;
        private const byte VK_VOLUME_DOWN = 0xAE;
        private const byte VK_VOLUME_UP = 0xAF;
        private const byte VK_MEDIA_NEXT_TRACK = 0xB0;
        private const byte VK_MEDIA_PREV_TRACK = 0xB1;
        private const byte VK_MEDIA_PLAY_PAUSE = 0xB3;
        private const uint KEYEVENTF_KEYUP = 0x0002;

        private const double CompactWidth = 220;
        private const double CompactHeight = 38;
        private const double HoverWidth = 248;
        private const double ExpandedWidth = 430;
        private const double ExpandedHeight = 278;

        private readonly Border pillBorder;
        private readonly Grid rootGrid;
        private readonly Grid compactView;
        private readonly StackPanel expandedView;

        private readonly TextBlock compactClock;
        private readonly TextBlock compactRight;
        private readonly Ellipse compactDot;

        private readonly TextBlock expandedClock;
        private readonly TextBlock expandedStatus;
        private readonly TextBlock timerDisplay;
        private readonly TextBlock clipPreview;

        private readonly DispatcherTimer clockTimer;
        private readonly DispatcherTimer popTimer;
        private readonly WinForms.NotifyIcon trayIcon;

        private bool isExpanded = false;
        private bool wasCharging = false;
        private int timerSecondsLeft = 0;
        private bool timerRunning = false;
        private string popMessage = null;
        private bool forceExit = false;

        public HaloIslandWindow()
        {
            Title = "HALO";
            WindowStyle = WindowStyle.None;
            AllowsTransparency = true;
            Background = Brushes.Transparent;
            Topmost = true;
            ShowInTaskbar = false;
            ResizeMode = ResizeMode.NoResize;
            Width = ExpandedWidth + 40;
            Height = ExpandedHeight + 40;

            PositionTopCenter();

            rootGrid = new Grid
            {
                HorizontalAlignment = HorizontalAlignment.Center,
                VerticalAlignment = VerticalAlignment.Top,
                Margin = new Thickness(0, 8, 0, 0)
            };

            pillBorder = new Border
            {
                Width = CompactWidth,
                Height = CompactHeight,
                CornerRadius = new CornerRadius(19),
                Background = new SolidColorBrush(Color.FromArgb(245, 10, 10, 12)),
                BorderBrush = new SolidColorBrush(Color.FromArgb(52, 255, 255, 255)),
                BorderThickness = new Thickness(1),
                Effect = new DropShadowEffect
                {
                    Color = Colors.Black,
                    BlurRadius = 22,
                    ShadowDepth = 6,
                    Opacity = 0.65
                },
                ClipToBounds = true
            };

            var contentHost = new Grid();

            // ---------------- Compact Pill View ----------------
            compactView = new Grid
            {
                Margin = new Thickness(14, 0, 14, 0),
                VerticalAlignment = VerticalAlignment.Center
            };
            compactView.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
            compactView.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
            compactView.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });

            var leftCluster = new StackPanel { Orientation = Orientation.Horizontal, VerticalAlignment = VerticalAlignment.Center };
            compactDot = new Ellipse
            {
                Width = 7,
                Height = 7,
                Fill = new SolidColorBrush(Color.FromRgb(92, 196, 138)),
                Margin = new Thickness(0, 0, 8, 0),
                VerticalAlignment = VerticalAlignment.Center
            };
            compactClock = new TextBlock
            {
                Text = DateTime.Now.ToString("HH:mm"),
                Foreground = new SolidColorBrush(Color.FromRgb(245, 245, 247)),
                FontFamily = new FontFamily("Segoe UI"),
                FontSize = 13,
                FontWeight = FontWeights.SemiBold,
                VerticalAlignment = VerticalAlignment.Center
            };
            leftCluster.Children.Add(compactDot);
            leftCluster.Children.Add(compactClock);
            Grid.SetColumn(leftCluster, 0);
            compactView.Children.Add(leftCluster);

            compactRight = new TextBlock
            {
                Text = GetBatterySummary(),
                Foreground = new SolidColorBrush(Color.FromRgb(180, 180, 188)),
                FontFamily = new FontFamily("Segoe UI"),
                FontSize = 12,
                FontWeight = FontWeights.Medium,
                VerticalAlignment = VerticalAlignment.Center,
                HorizontalAlignment = HorizontalAlignment.Right
            };
            Grid.SetColumn(compactRight, 2);
            compactView.Children.Add(compactRight);

            // ---------------- Expanded Island Card ----------------
            expandedView = new StackPanel
            {
                Margin = new Thickness(18, 14, 18, 16),
                Visibility = Visibility.Collapsed,
                Opacity = 0
            };

            // Header row
            var headerGrid = new Grid();
            headerGrid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
            headerGrid.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });

            var titleStack = new StackPanel();
            expandedClock = new TextBlock
            {
                Text = DateTime.Now.ToString("HH:mm  ·  ddd, MMM d"),
                Foreground = new SolidColorBrush(Color.FromRgb(245, 245, 247)),
                FontFamily = new FontFamily("Segoe UI"),
                FontSize = 16,
                FontWeight = FontWeights.Bold
            };
            expandedStatus = new TextBlock
            {
                Text = "HALO PC  ·  LONERXONE",
                Foreground = new SolidColorBrush(Color.FromRgb(154, 154, 163)),
                FontFamily = new FontFamily("Segoe UI"),
                FontSize = 11.5,
                Margin = new Thickness(0, 2, 0, 0)
            };
            titleStack.Children.Add(expandedClock);
            titleStack.Children.Add(expandedStatus);
            Grid.SetColumn(titleStack, 0);
            headerGrid.Children.Add(titleStack);

            var collapseBtn = MakePillButton("Close", false, () => Collapse());
            collapseBtn.Padding = new Thickness(12, 5, 12, 5);
            collapseBtn.VerticalAlignment = VerticalAlignment.Top;
            Grid.SetColumn(collapseBtn, 1);
            headerGrid.Children.Add(collapseBtn);
            expandedView.Children.Add(headerGrid);

            // Media & Volume Controls
            var mediaBar = new Border
            {
                Background = new SolidColorBrush(Color.FromRgb(21, 21, 24)),
                BorderBrush = new SolidColorBrush(Color.FromArgb(35, 255, 255, 255)),
                BorderThickness = new Thickness(1),
                CornerRadius = new CornerRadius(18),
                Padding = new Thickness(10, 8, 10, 8),
                Margin = new Thickness(0, 12, 0, 0)
            };
            var mediaGrid = new UniformGridCompat(6);
            mediaGrid.Add(MakeIconAction("Prev", () => SendKey(VK_MEDIA_PREV_TRACK)));
            mediaGrid.Add(MakeIconAction("Play", () => SendKey(VK_MEDIA_PLAY_PAUSE), true));
            mediaGrid.Add(MakeIconAction("Next", () => SendKey(VK_MEDIA_NEXT_TRACK)));
            mediaGrid.Add(MakeIconAction("Mute", () => SendKey(VK_VOLUME_MUTE)));
            mediaGrid.Add(MakeIconAction("Vol -", () => SendKey(VK_VOLUME_DOWN)));
            mediaGrid.Add(MakeIconAction("Vol +", () => SendKey(VK_VOLUME_UP)));
            mediaBar.Child = mediaGrid;
            expandedView.Children.Add(mediaBar);

            // Quick Actions + Timer row
            var quickRow = new UniformGridCompat(4) { Margin = new Thickness(0, 10, 0, 0) };
            quickRow.Add(MakePillButton("Snip", false, () => LaunchSnippingTool()));
            quickRow.Add(MakePillButton("+5m Timer", false, () => AddTimerMinutes(5)));
            quickRow.Add(MakePillButton("Copy Clip", false, () => RefreshClipboardPreview(true)));
            quickRow.Add(MakePillButton("Lock PC", false, () => { Collapse(); LockWorkStation(); }));
            expandedView.Children.Add(quickRow);

            // Timer + Clipboard footer
            var footerRow = new Grid { Margin = new Thickness(2, 12, 2, 0) };
            footerRow.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
            footerRow.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });

            clipPreview = new TextBlock
            {
                Text = "Clipboard ready",
                Foreground = new SolidColorBrush(Color.FromRgb(140, 140, 148)),
                FontFamily = new FontFamily("Segoe UI"),
                FontSize = 11.5,
                TextTrimming = TextTrimming.CharacterEllipsis,
                VerticalAlignment = VerticalAlignment.Center
            };
            Grid.SetColumn(clipPreview, 0);
            footerRow.Children.Add(clipPreview);

            timerDisplay = new TextBlock
            {
                Text = "",
                Foreground = new SolidColorBrush(Color.FromRgb(245, 245, 247)),
                FontFamily = new FontFamily("Segoe UI"),
                FontSize = 12,
                FontWeight = FontWeights.Bold,
                VerticalAlignment = VerticalAlignment.Center,
                Margin = new Thickness(10, 0, 0, 0),
                Cursor = Cursors.Hand
            };
            timerDisplay.MouseLeftButtonUp += (s, e) =>
            {
                if (timerSecondsLeft > 0)
                {
                    timerRunning = !timerRunning;
                    UpdateStatusDisplay();
                }
            };
            Grid.SetColumn(timerDisplay, 1);
            footerRow.Children.Add(timerDisplay);
            expandedView.Children.Add(footerRow);

            contentHost.Children.Add(compactView);
            contentHost.Children.Add(expandedView);
            pillBorder.Child = contentHost;
            rootGrid.Children.Add(pillBorder);
            Content = rootGrid;

            // Interactions
            pillBorder.MouseEnter += (s, e) =>
            {
                if (!isExpanded) AnimateSize(HoverWidth, CompactHeight, 19, 180);
            };
            pillBorder.MouseLeave += (s, e) =>
            {
                if (!isExpanded) AnimateSize(CompactWidth, CompactHeight, 19, 220);
            };
            pillBorder.MouseLeftButtonUp += (s, e) =>
            {
                if (!isExpanded) Expand();
            };
            Deactivated += (s, e) =>
            {
                if (isExpanded) Collapse();
            };
            KeyDown += (s, e) =>
            {
                if (e.Key == Key.Escape && isExpanded) Collapse();
            };

            // System Tray Icon
            trayIcon = new WinForms.NotifyIcon
            {
                Icon = Drawing.SystemIcons.Application,
                Visible = true,
                Text = "HALO Dynamic Island (LONERXONE)"
            };
            var trayMenu = new WinForms.ContextMenuStrip();
            trayMenu.Items.Add("Expand Island", null, (s, e) => Dispatcher.Invoke(() => { Show(); Activate(); Expand(); }));
            trayMenu.Items.Add("Show / Hide", null, (s, e) => Dispatcher.Invoke(() => { if (IsVisible) Hide(); else { Show(); PositionTopCenter(); } }));
            var startupItem = new WinForms.ToolStripMenuItem("Start with Windows") { Checked = IsStartupEnabled() };
            startupItem.Click += (s, e) =>
            {
                bool next = !startupItem.Checked;
                SetStartupEnabled(next);
                startupItem.Checked = next;
            };
            trayMenu.Items.Add(startupItem);
            trayMenu.Items.Add(new WinForms.ToolStripSeparator());
            trayMenu.Items.Add("Quit HALO", null, (s, e) =>
            {
                forceExit = true;
                trayIcon.Visible = false;
                trayIcon.Dispose();
                Application.Current.Shutdown();
            });
            trayIcon.ContextMenuStrip = trayMenu;
            trayIcon.DoubleClick += (s, e) => Dispatcher.Invoke(() => { Show(); Activate(); Expand(); });

            Closing += (s, e) =>
            {
                if (!forceExit)
                {
                    e.Cancel = true;
                    Hide();
                }
            };

            wasCharging = IsCharging();

            popTimer = new DispatcherTimer { Interval = TimeSpan.FromSeconds(3.2) };
            popTimer.Tick += (s, e) =>
            {
                popTimer.Stop();
                popMessage = null;
                UpdateStatusDisplay();
                if (!isExpanded) AnimateSize(CompactWidth, CompactHeight, 19, 240);
            };

            clockTimer = new DispatcherTimer { Interval = TimeSpan.FromSeconds(1) };
            clockTimer.Tick += (s, e) => OnTick();
            clockTimer.Start();

            UpdateStatusDisplay();
        }

        private void PositionTopCenter()
        {
            var work = SystemParameters.WorkArea;
            Left = work.Left + (work.Width - Width) / 2.0;
            Top = work.Top;
        }

        private void OnTick()
        {
            if (timerRunning && timerSecondsLeft > 0)
            {
                timerSecondsLeft--;
                if (timerSecondsLeft == 0)
                {
                    timerRunning = false;
                    ShowPop("Timer finished", Color.FromRgb(227, 182, 91));
                    System.Media.SystemSounds.Exclamation.Play();
                }
            }

            bool nowCharging = IsCharging();
            if (nowCharging != wasCharging)
            {
                wasCharging = nowCharging;
                ShowPop(nowCharging ? "Charging " + GetBatterySummary() : "On battery " + GetBatterySummary(),
                    nowCharging ? Color.FromRgb(92, 196, 138) : Color.FromRgb(227, 182, 91));
            }

            UpdateStatusDisplay();
        }

        private void ShowPop(string msg, Color dotColor)
        {
            popMessage = msg;
            compactDot.Fill = new SolidColorBrush(dotColor);
            UpdateStatusDisplay();
            if (!isExpanded) AnimateSize(272, CompactHeight, 19, 220);
            popTimer.Stop();
            popTimer.Start();
        }

        private void UpdateStatusDisplay()
        {
            var now = DateTime.Now;
            compactClock.Text = now.ToString("HH:mm");
            expandedClock.Text = now.ToString("HH:mm  ·  ddd, MMM d");

            string net = NetworkInterface.GetIsNetworkAvailable() ? "Online" : "Offline";
            string bat = GetBatterySummary();
            expandedStatus.Text = string.Format("HALO PC  ·  {0}  ·  {1}", net, bat);

            if (!string.IsNullOrEmpty(popMessage))
            {
                compactRight.Text = popMessage;
            }
            else if (timerSecondsLeft > 0)
            {
                var ts = TimeSpan.FromSeconds(timerSecondsLeft);
                string tStr = ts.TotalHours >= 1 ? ts.ToString(@"h\:mm\:ss") : ts.ToString(@"m\:ss");
                compactRight.Text = tStr;
                timerDisplay.Text = (timerRunning ? "Timer " : "Paused ") + tStr;
            }
            else
            {
                compactRight.Text = bat;
                timerDisplay.Text = "";
                compactDot.Fill = new SolidColorBrush(
                    IsCharging() ? Color.FromRgb(92, 196, 138)
                    : NetworkInterface.GetIsNetworkAvailable() ? Color.FromRgb(245, 245, 247)
                    : Color.FromRgb(229, 114, 110));
            }
        }

        private void Expand()
        {
            if (isExpanded) return;
            isExpanded = true;
            RefreshClipboardPreview(false);
            compactView.Visibility = Visibility.Collapsed;
            expandedView.Visibility = Visibility.Visible;
            AnimateSize(ExpandedWidth, ExpandedHeight, 30, 280);
            var fade = new DoubleAnimation(0, 1, TimeSpan.FromMilliseconds(220)) { EasingFunction = new CubicEase { EasingMode = EasingMode.EaseOut } };
            expandedView.BeginAnimation(OpacityProperty, fade);
            Activate();
        }

        private void Collapse()
        {
            if (!isExpanded) return;
            isExpanded = false;
            expandedView.Visibility = Visibility.Collapsed;
            compactView.Visibility = Visibility.Visible;
            AnimateSize(CompactWidth, CompactHeight, 19, 240);
        }

        private void AnimateSize(double w, double h, double radius, double ms)
        {
            var dur = TimeSpan.FromMilliseconds(ms);
            var ease = new CubicEase { EasingMode = EasingMode.EaseOut };
            pillBorder.BeginAnimation(WidthProperty, new DoubleAnimation(w, dur) { EasingFunction = ease });
            pillBorder.BeginAnimation(HeightProperty, new DoubleAnimation(h, dur) { EasingFunction = ease });
            pillBorder.CornerRadius = new CornerRadius(radius);
        }

        private void AddTimerMinutes(int mins)
        {
            timerSecondsLeft += mins * 60;
            timerRunning = true;
            UpdateStatusDisplay();
        }

        private void RefreshClipboardPreview(bool showToast)
        {
            try
            {
                if (Clipboard.ContainsText())
                {
                    string txt = Clipboard.GetText().Replace("\r", " ").Replace("\n", " ").Trim();
                    if (txt.Length > 48) txt = txt.Substring(0, 48) + "...";
                    clipPreview.Text = string.IsNullOrEmpty(txt) ? "Clipboard empty" : "Clip: " + txt;
                    if (showToast) ShowPop("Clipboard refreshed", Color.FromRgb(245, 245, 247));
                }
                else
                {
                    clipPreview.Text = "Clipboard ready";
                }
            }
            catch
            {
                clipPreview.Text = "Clipboard ready";
            }
        }

        private void LaunchSnippingTool()
        {
            Collapse();
            try
            {
                Process.Start(new ProcessStartInfo("ms-screenclip:") { UseShellExecute = true });
            }
            catch
            {
                try { Process.Start("snippingtool.exe"); } catch { }
            }
        }

        private static void SendKey(byte vk)
        {
            keybd_event(vk, 0, 0, UIntPtr.Zero);
            keybd_event(vk, 0, KEYEVENTF_KEYUP, UIntPtr.Zero);
        }

        private static bool IsCharging()
        {
            var ps = WinForms.SystemInformation.PowerStatus;
            return ps.PowerLineStatus == WinForms.PowerLineStatus.Online;
        }

        private static string GetBatterySummary()
        {
            var ps = WinForms.SystemInformation.PowerStatus;
            if (ps.BatteryChargeStatus == WinForms.BatteryChargeStatus.NoSystemBattery) return "AC Power";
            int pct = (int)Math.Round(ps.BatteryLifePercent * 100);
            return ps.PowerLineStatus == WinForms.PowerLineStatus.Online ? (pct + "% ⚡") : (pct + "%");
        }

        private Border MakePillButton(string label, bool primary, Action onClick)
        {
            var b = new Border
            {
                Background = new SolidColorBrush(primary ? Color.FromRgb(245, 245, 247) : Color.FromRgb(26, 26, 30)),
                BorderBrush = new SolidColorBrush(Color.FromArgb(primary ? (byte)0 : (byte)42, 255, 255, 255)),
                BorderThickness = new Thickness(1),
                CornerRadius = new CornerRadius(14),
                Padding = new Thickness(10, 8, 10, 8),
                Margin = new Thickness(3, 0, 3, 0),
                Cursor = Cursors.Hand
            };
            b.Child = new TextBlock
            {
                Text = label,
                Foreground = new SolidColorBrush(primary ? Color.FromRgb(10, 10, 12) : Color.FromRgb(245, 245, 247)),
                FontFamily = new FontFamily("Segoe UI"),
                FontSize = 11.5,
                FontWeight = FontWeights.SemiBold,
                HorizontalAlignment = HorizontalAlignment.Center,
                VerticalAlignment = VerticalAlignment.Center
            };
            b.MouseLeftButtonUp += (s, e) => { e.Handled = true; onClick(); };
            return b;
        }

        private Border MakeIconAction(string label, Action onClick, bool primary = false)
        {
            return MakePillButton(label, primary, onClick);
        }

        private static bool IsStartupEnabled()
        {
            try
            {
                using (var key = Registry.CurrentUser.OpenSubKey(@"SOFTWARE\Microsoft\Windows\CurrentVersion\Run", false))
                {
                    return key != null && key.GetValue("HaloPC") != null;
                }
            }
            catch { return false; }
        }

        private static void SetStartupEnabled(bool enable)
        {
            try
            {
                using (var key = Registry.CurrentUser.OpenSubKey(@"SOFTWARE\Microsoft\Windows\CurrentVersion\Run", true))
                {
                    if (key == null) return;
                    if (enable) key.SetValue("HaloPC", "\"" + Process.GetCurrentProcess().MainModule.FileName + "\"");
                    else key.DeleteValue("HaloPC", false);
                }
            }
            catch { }
        }

        private class UniformGridCompat : Grid
        {
            private int colIndex = 0;
            public UniformGridCompat(int cols)
            {
                for (int i = 0; i < cols; i++)
                    ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
            }
            public void Add(UIElement el)
            {
                Grid.SetColumn(el, colIndex++);
                Children.Add(el);
            }
        }

        [STAThread]
        public static void Main()
        {
            var app = new Application();
            app.Run(new HaloIslandWindow());
        }
    }
}
