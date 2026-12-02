using System;
using System.Diagnostics;
using System.IO;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using System.Windows.Media;
using System.Windows.Media.Animation;
using System.Windows.Media.Imaging;
using Microsoft.Win32;

namespace HaloPC
{
    public sealed class SettingsWindow : Window
    {
        private readonly HaloConfig _cfg;
        private readonly IslandWindow _island;
        private readonly Action _quitApp;

        private readonly Border[] _navBtns = new Border[6];
        private readonly Border _windowOuter;
        private readonly ScaleTransform _winScale;
        private readonly TranslateTransform _winSlide;
        private readonly ScrollViewer _contentScroll;
        private readonly StackPanel _pageHost;
        private int _currentPage = 0;
        private bool _cameraCalibrating = false;
        private bool _hidingAnim = false;

        private UpdateRelease _latestRelease;
        private string _updateStatus = "Ready to check GitHub Releases";
        private bool _checkingUpdate = false;
        private bool _downloadingUpdate = false;
        private int _downloadPct = 0;
        private readonly System.Windows.Threading.DispatcherTimer _saveDebounce;

        public SettingsWindow(HaloConfig cfg, IslandWindow island, Action quitApp)
        {
            _cfg = cfg;
            _island = island;
            _quitApp = quitApp;

            _saveDebounce = new System.Windows.Threading.DispatcherTimer();
            _saveDebounce.Interval = TimeSpan.FromMilliseconds(180);
            _saveDebounce.Tick += delegate
            {
                _saveDebounce.Stop();
                _cfg.Save();
            };

            Title = "Halo for PC";
            Width = 840;
            Height = 600;
            MinWidth = 760;
            MinHeight = 520;
            WindowStartupLocation = WindowStartupLocation.CenterScreen;
            WindowStyle = WindowStyle.None;
            AllowsTransparency = true;
            Background = Brushes.Transparent;
            ResizeMode = ResizeMode.CanMinimize;

            var outer = new Border();
            outer.Background = HaloTheme.Brush(HaloTheme.Black);
            outer.CornerRadius = new CornerRadius(22);
            outer.BorderBrush = HaloTheme.Brush(HaloTheme.IslandEdge);
            outer.BorderThickness = new Thickness(1);
            outer.ClipToBounds = true;
            _winScale = new ScaleTransform(1.0, 1.0);
            _winSlide = new TranslateTransform(0.0, 0.0);
            var winTg = new TransformGroup();
            winTg.Children.Add(_winScale);
            winTg.Children.Add(_winSlide);
            outer.RenderTransformOrigin = new Point(0.5, 0.5);
            outer.RenderTransform = winTg;
            _windowOuter = outer;

            var rootGrid = new Grid();
            rootGrid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(210) });
            rootGrid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });

            // --- LEFT SIDEBAR ---
            var sideBorder = new Border();
            sideBorder.Background = HaloTheme.Brush(HaloTheme.Surface0);
            sideBorder.BorderBrush = HaloTheme.Brush(HaloTheme.SubtleBorder);
            sideBorder.BorderThickness = new Thickness(0, 0, 1, 0);

            var sideGrid = new Grid();
            sideGrid.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
            sideGrid.RowDefinitions.Add(new RowDefinition { Height = new GridLength(1, GridUnitType.Star) });
            sideGrid.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });

            var brand = new StackPanel();
            brand.Orientation = Orientation.Horizontal;
            brand.Margin = new Thickness(18, 22, 16, 20);
            brand.Background = Brushes.Transparent;
            brand.MouseLeftButtonDown += delegate(object s, MouseButtonEventArgs e)
            {
                if (e.ButtonState == MouseButtonState.Pressed) DragMove();
            };
            brand.Children.Add(HaloTheme.HaloLogo(34));

            var brandText = new StackPanel();
            brandText.Margin = new Thickness(10, 0, 0, 0);
            brandText.VerticalAlignment = VerticalAlignment.Center;
            var nameTb = new TextBlock();
            nameTb.Text = "Halo";
            nameTb.Foreground = HaloTheme.Brush(HaloTheme.Ink);
            nameTb.FontFamily = new FontFamily("Segoe UI Semibold");
            nameTb.FontSize = 18;
            brandText.Children.Add(nameTb);

            var verTb = new TextBlock();
            verTb.Text = "Windows  ·  v" + HaloTheme.AppVersion;
            verTb.Foreground = HaloTheme.Brush(HaloTheme.TextSecondary);
            verTb.FontFamily = new FontFamily("Segoe UI");
            verTb.FontSize = 11;
            brandText.Children.Add(verTb);
            brand.Children.Add(brandText);

            Grid.SetRow(brand, 0);
            sideGrid.Children.Add(brand);

            var navStack = new StackPanel();
            navStack.Margin = new Thickness(12, 2, 12, 12);
            _navBtns[0] = MakeNavItem(0, HaloTheme.IcGrid, "Home");
            _navBtns[1] = MakeNavItem(1, HaloTheme.IcBell, "Behavior");
            _navBtns[2] = MakeNavItem(2, HaloTheme.IcPalette, "Customization");
            _navBtns[3] = MakeNavItem(3, HaloTheme.IcCamera, "Features");
            _navBtns[4] = MakeNavItem(4, HaloTheme.IcUpdate, "Updates");
            _navBtns[5] = MakeNavItem(5, HaloTheme.IcInfo, "About");
            for (int i = 0; i < _navBtns.Length; i++) navStack.Children.Add(_navBtns[i]);

            Grid.SetRow(navStack, 1);
            sideGrid.Children.Add(navStack);

            var quitWrap = new StackPanel();
            quitWrap.Margin = new Thickness(14, 0, 14, 16);
            quitWrap.Children.Add(MakePillButton("Quit Halo PC", false, delegate
            {
                if (_quitApp != null) _quitApp();
            }));
            Grid.SetRow(quitWrap, 2);
            sideGrid.Children.Add(quitWrap);

            sideBorder.Child = sideGrid;
            Grid.SetColumn(sideBorder, 0);
            rootGrid.Children.Add(sideBorder);

            // --- RIGHT MAIN CONTENT ---
            var rightGrid = new Grid();
            rightGrid.RowDefinitions.Add(new RowDefinition { Height = new GridLength(48) });
            rightGrid.RowDefinitions.Add(new RowDefinition { Height = new GridLength(1, GridUnitType.Star) });

            var titleBar = new Grid();
            titleBar.Background = Brushes.Transparent;
            titleBar.MouseLeftButtonDown += delegate(object s, MouseButtonEventArgs e)
            {
                if (e.ButtonState == MouseButtonState.Pressed) DragMove();
            };

            var winBtns = new StackPanel();
            winBtns.Orientation = Orientation.Horizontal;
            winBtns.HorizontalAlignment = HorizontalAlignment.Right;
            winBtns.VerticalAlignment = VerticalAlignment.Center;
            winBtns.Margin = new Thickness(0, 0, 16, 0);
            winBtns.Children.Add(MakeTitleBtn("Hide to Tray", delegate
            {
                StopCameraCalibration();
                HideAnimated();
            }));
            titleBar.Children.Add(winBtns);
            Grid.SetRow(titleBar, 0);
            rightGrid.Children.Add(titleBar);

            _contentScroll = new ScrollViewer();
            _contentScroll.VerticalScrollBarVisibility = ScrollBarVisibility.Auto;
            _contentScroll.HorizontalScrollBarVisibility = ScrollBarVisibility.Disabled;
            _contentScroll.Padding = new Thickness(28, 2, 28, 30);

            _pageHost = new StackPanel();
            _pageHost.Orientation = Orientation.Vertical;
            _contentScroll.Content = _pageHost;
            Grid.SetRow(_contentScroll, 1);
            rightGrid.Children.Add(_contentScroll);

            Grid.SetColumn(rightGrid, 1);
            rootGrid.Children.Add(rightGrid);

            outer.Child = rootGrid;
            Content = outer;

            Closing += delegate(object s, System.ComponentModel.CancelEventArgs e)
            {
                e.Cancel = true;
                StopCameraCalibration();
                HideAnimated();
            };

            SelectPage(0);
        }

        public void OpenToPage(int idx)
        {
            _hidingAnim = false;
            SelectPage(idx);
            bool wasHidden = !IsVisible;
            Show();
            WindowState = WindowState.Normal;
            Topmost = true;
            Topmost = false;
            Activate();
            Focus();
            if (wasHidden)
            {
                PlayWindowOpenAnim();
            }
        }

        private void PlayWindowOpenAnim()
        {
            var fadeEase = new CubicEase { EasingMode = EasingMode.EaseOut };
            var popEase = new BackEase { EasingMode = EasingMode.EaseOut, Amplitude = 0.22 };
            var dur = TimeSpan.FromMilliseconds(220);

            _windowOuter.BeginAnimation(OpacityProperty, new DoubleAnimation(0.0, 1.0, TimeSpan.FromMilliseconds(150)) { EasingFunction = fadeEase });
            _winScale.BeginAnimation(ScaleTransform.ScaleXProperty, new DoubleAnimation(0.94, 1.0, dur) { EasingFunction = popEase });
            _winScale.BeginAnimation(ScaleTransform.ScaleYProperty, new DoubleAnimation(0.94, 1.0, dur) { EasingFunction = popEase });
            _winSlide.BeginAnimation(TranslateTransform.YProperty, new DoubleAnimation(14.0, 0.0, dur) { EasingFunction = fadeEase });
        }

        private void HideAnimated()
        {
            if (_hidingAnim || !IsVisible) { Hide(); return; }
            _hidingAnim = true;
            var ease = new CubicEase { EasingMode = EasingMode.EaseIn };
            var dur = TimeSpan.FromMilliseconds(135);
            var fade = new DoubleAnimation(1.0, 0.0, dur) { EasingFunction = ease };
            fade.Completed += delegate
            {
                _hidingAnim = false;
                Hide();
                _windowOuter.BeginAnimation(OpacityProperty, null);
                _windowOuter.Opacity = 1.0;
                _winScale.BeginAnimation(ScaleTransform.ScaleXProperty, null);
                _winScale.BeginAnimation(ScaleTransform.ScaleYProperty, null);
                _winScale.ScaleX = 1.0;
                _winScale.ScaleY = 1.0;
                _winSlide.BeginAnimation(TranslateTransform.YProperty, null);
                _winSlide.Y = 0.0;
            };
            _windowOuter.BeginAnimation(OpacityProperty, fade);
            _winScale.BeginAnimation(ScaleTransform.ScaleXProperty, new DoubleAnimation(1.0, 0.95, dur) { EasingFunction = ease });
            _winScale.BeginAnimation(ScaleTransform.ScaleYProperty, new DoubleAnimation(1.0, 0.95, dur) { EasingFunction = ease });
            _winSlide.BeginAnimation(TranslateTransform.YProperty, new DoubleAnimation(0.0, 10.0, dur) { EasingFunction = ease });
        }

        private void StopCameraCalibration()
        {
            if (_cameraCalibrating)
            {
                _cameraCalibrating = false;
                _island.SetCameraCalibrationMode(false);
            }
        }

        private Border MakeNavItem(int idx, string iconPath, string title)
        {
            var b = new Border();
            b.CornerRadius = new CornerRadius(12);
            b.Padding = new Thickness(12, 10, 12, 10);
            b.Margin = new Thickness(0, 0, 0, 4);
            b.Cursor = Cursors.Hand;

            var sp = new StackPanel();
            sp.Orientation = Orientation.Horizontal;
            sp.VerticalAlignment = VerticalAlignment.Center;
            var ic = new ContentControl();
            ic.Tag = iconPath;
            ic.Margin = new Thickness(0, 0, 10, 0);
            var tb = new TextBlock();
            tb.Text = title;
            tb.FontFamily = new FontFamily("Segoe UI Semibold");
            tb.FontSize = 13;
            tb.VerticalAlignment = VerticalAlignment.Center;
            sp.Children.Add(ic);
            sp.Children.Add(tb);
            b.Child = sp;

            b.MouseLeftButtonDown += delegate(object s, MouseButtonEventArgs e)
            {
                SelectPage(idx);
                e.Handled = true;
            };
            AttachTactileHoverPress(b, 1.02, 0.95);
            return b;
        }

        private void SelectPage(int idx)
        {
            if (idx != 3) StopCameraCalibration();
            bool switched = _currentPage != idx || _pageHost.Children.Count == 0;
            _currentPage = idx;
            for (int i = 0; i < _navBtns.Length; i++)
            {
                bool active = i == idx;
                var b = _navBtns[i];
                b.Background = HaloTheme.Brush(active ? HaloTheme.Ink : Colors.Transparent);
                var sp = b.Child as StackPanel;
                if (sp != null && sp.Children.Count == 2)
                {
                    var ic = sp.Children[0] as ContentControl;
                    var tb = sp.Children[1] as TextBlock;
                    if (ic != null) ic.Content = HaloTheme.Icon((string)ic.Tag, 15, active ? HaloTheme.Black : HaloTheme.TextSecondary);
                    if (tb != null) tb.Foreground = HaloTheme.Brush(active ? HaloTheme.Black : HaloTheme.TextPrimary);
                }
            }
            RenderCurrentPage(switched);
            _contentScroll.ScrollToTop();
        }

        private void RenderCurrentPage() { RenderCurrentPage(false); }

        private void RenderCurrentPage(bool cascadeCards)
        {
            _pageHost.Children.Clear();
            if (_currentPage == 0) BuildHomePage();
            else if (_currentPage == 1) BuildBehaviorPage();
            else if (_currentPage == 2) BuildCustomizationPage();
            else if (_currentPage == 3) BuildFeaturesPage();
            else if (_currentPage == 4) BuildUpdatesPage();
            else BuildAboutPage();

            if (cascadeCards)
            {
                var fadeEase = new CubicEase { EasingMode = EasingMode.EaseOut };
                var slideEase = new BackEase { EasingMode = EasingMode.EaseOut, Amplitude = 0.22 };
                for (int i = 0; i < _pageHost.Children.Count; i++)
                {
                    var child = _pageHost.Children[i] as FrameworkElement;
                    if (child == null) continue;
                    var tg = new TransformGroup();
                    var sc = new ScaleTransform(0.985, 0.985);
                    var tr = new TranslateTransform(0.0, 13.0);
                    tg.Children.Add(sc);
                    tg.Children.Add(tr);
                    child.RenderTransformOrigin = new Point(0.5, 0.0);
                    child.RenderTransform = tg;
                    child.Opacity = 0.0;

                    var delay = TimeSpan.FromMilliseconds(i * 26);
                    var dur = TimeSpan.FromMilliseconds(220);
                    child.BeginAnimation(OpacityProperty, new DoubleAnimation(0.0, 1.0, TimeSpan.FromMilliseconds(160)) { BeginTime = delay, EasingFunction = fadeEase });
                    tr.BeginAnimation(TranslateTransform.YProperty, new DoubleAnimation(13.0, 0.0, dur) { BeginTime = delay, EasingFunction = slideEase });
                    sc.BeginAnimation(ScaleTransform.ScaleXProperty, new DoubleAnimation(0.985, 1.0, dur) { BeginTime = delay, EasingFunction = fadeEase });
                    sc.BeginAnimation(ScaleTransform.ScaleYProperty, new DoubleAnimation(0.985, 1.0, dur) { BeginTime = delay, EasingFunction = fadeEase });
                }
            }
        }

        private static void AttachTactileHoverPress(FrameworkElement el, double hoverScale, double pressScale)
        {
            var sc = new ScaleTransform(1.0, 1.0);
            el.RenderTransformOrigin = new Point(0.5, 0.5);
            el.RenderTransform = sc;
            bool inside = false;
            el.MouseEnter += delegate
            {
                inside = true;
                var up = new DoubleAnimation(hoverScale, TimeSpan.FromMilliseconds(120))
                {
                    EasingFunction = new CubicEase { EasingMode = EasingMode.EaseOut }
                };
                sc.BeginAnimation(ScaleTransform.ScaleXProperty, up);
                sc.BeginAnimation(ScaleTransform.ScaleYProperty, up);
            };
            el.MouseLeave += delegate
            {
                inside = false;
                var back = new DoubleAnimation(1.0, TimeSpan.FromMilliseconds(150))
                {
                    EasingFunction = new CubicEase { EasingMode = EasingMode.EaseOut }
                };
                sc.BeginAnimation(ScaleTransform.ScaleXProperty, back);
                sc.BeginAnimation(ScaleTransform.ScaleYProperty, back);
            };
            el.PreviewMouseLeftButtonDown += delegate
            {
                var down = new DoubleAnimation(pressScale, TimeSpan.FromMilliseconds(55))
                {
                    EasingFunction = new CubicEase { EasingMode = EasingMode.EaseOut }
                };
                sc.BeginAnimation(ScaleTransform.ScaleXProperty, down);
                sc.BeginAnimation(ScaleTransform.ScaleYProperty, down);
            };
            el.PreviewMouseLeftButtonUp += delegate
            {
                var release = new DoubleAnimation(inside ? hoverScale : 1.0, TimeSpan.FromMilliseconds(190))
                {
                    EasingFunction = new BackEase { EasingMode = EasingMode.EaseOut, Amplitude = 0.42 }
                };
                sc.BeginAnimation(ScaleTransform.ScaleXProperty, release);
                sc.BeginAnimation(ScaleTransform.ScaleYProperty, release);
            };
        }

        // =====================================================================
        // Page 0: Home
        // =====================================================================
        private void BuildHomePage()
        {
            AddPageHeader("Halo for PC", "Pure black dynamic island resting quietly at the top of your screen");

            var hero = MakeCard();
            var heroStack = new StackPanel();

            var topRow = new StackPanel();
            topRow.Orientation = Orientation.Horizontal;
            topRow.VerticalAlignment = VerticalAlignment.Center;
            topRow.Children.Add(HaloTheme.HaloLogo(46));

            var info = new StackPanel();
            info.Margin = new Thickness(14, 0, 0, 0);
            info.VerticalAlignment = VerticalAlignment.Center;
            info.Children.Add(MakeLabel("Halo is active in the background", 15.5, true, HaloTheme.Ink));
            info.Children.Add(MakeLabel("Trigger: " + _cfg.TriggerMode + " (" + _cfg.WiggleSensitivity + ")   ·   Shape: " + _cfg.IslandStyle, 12, false, HaloTheme.TextSecondary, 3));
            topRow.Children.Add(info);
            heroStack.Children.Add(topRow);

            var btnRow = new StackPanel();
            btnRow.Orientation = Orientation.Horizontal;
            btnRow.Margin = new Thickness(0, 16, 0, 0);
            var showBtn = MakePillButton("Show Island", true, delegate { _island.ShowPreviewCompact(); });
            showBtn.Margin = new Thickness(0, 0, 8, 0);
            var expBtn = MakePillButton("Expand Island", false, delegate { _island.ShowPreviewExpanded(); });
            expBtn.Margin = new Thickness(0, 0, 8, 0);
            var popBtn = MakePillButton("Test Moment Pop", false, delegate { _island.ShowSavedPop("Halo Ready"); });
            btnRow.Children.Add(showBtn);
            btnRow.Children.Add(expBtn);
            btnRow.Children.Add(popBtn);
            heroStack.Children.Add(btnRow);

            hero.Child = heroStack;
            _pageHost.Children.Add(hero);

            var tips = MakeCard();
            var tipStack = new StackPanel();
            tipStack.Children.Add(MakeSectionTitle("Quick gestures"));
            tipStack.Children.Add(MakeBullet("Press Alt + H anywhere", "Summon, expand, or tuck Halo away immediately from any full app or desktop."));
            tipStack.Children.Add(MakeBullet("Wiggle over the island spot", "Give your mouse a quick left right flick directly over where the island sits. Other top areas like browser tabs stay untouched."));
            tipStack.Children.Add(MakeBullet("Drag files to the island", "Pull any file up into the island spot to spring open the File Shelf and stash it for later."));
            tipStack.Children.Add(MakeBullet("Scroll wheel control", "Scroll over the compact pill to adjust volume, or scroll over the open card to flip between active sections."));
            tips.Child = tipStack;
            _pageHost.Children.Add(tips);

            var appCard = MakeCard();
            var appStack = new StackPanel();
            appStack.Children.Add(MakeSectionTitle("Windows Desktop App"));
            if (AppInstaller.IsRunningFromInstallLocation())
            {
                var instRow = new StackPanel();
                instRow.Orientation = Orientation.Horizontal;
                instRow.VerticalAlignment = VerticalAlignment.Center;
                var dot = new System.Windows.Shapes.Ellipse();
                dot.Width = 8;
                dot.Height = 8;
                dot.Fill = HaloTheme.Brush(HaloTheme.Green);
                dot.Margin = new Thickness(0, 0, 8, 0);
                instRow.Children.Add(dot);
                instRow.Children.Add(MakeLabel("Installed in Windows Apps & Start Menu", 13, true, HaloTheme.Ink));
                appStack.Children.Add(instRow);
                appStack.Children.Add(MakeLabel("Halo runs as a native installed app from your Start Menu and stays alive quietly in the background.", 11.5, false, HaloTheme.TextSecondary, 4));

                var unRow = new StackPanel();
                unRow.Orientation = Orientation.Horizontal;
                unRow.Margin = new Thickness(0, 12, 0, 0);
                unRow.Children.Add(MakePillButton("Uninstall Halo", false, delegate
                {
                    var res = MessageBox.Show(
                        "Remove Halo from Windows Start Menu, Installed Apps, and startup?",
                        "Uninstall Halo",
                        MessageBoxButton.YesNo,
                        MessageBoxImage.Question);
                    if (res == MessageBoxResult.Yes)
                    {
                        AppInstaller.UninstallApp();
                        if (_quitApp != null) _quitApp();
                    }
                }));
                appStack.Children.Add(unRow);
            }
            else
            {
                appStack.Children.Add(MakeLabel("Running as a portable file", 13, true, HaloTheme.Ink));
                appStack.Children.Add(MakeLabel("Install Halo as a real Windows app with a Start Menu icon, Desktop shortcut, Windows Installed Apps entry, and automatic background startup.", 11.5, false, HaloTheme.TextSecondary, 4));
                var installRow = new StackPanel();
                installRow.Orientation = Orientation.Horizontal;
                installRow.Margin = new Thickness(0, 12, 0, 0);
                installRow.Children.Add(MakePillButton("Install Halo as Windows App", true, delegate
                {
                    if (AppInstaller.InstallApp(true, true))
                    {
                        _cfg.StartWithWindows = true;
                        _cfg.Save();
                        Program.LaunchInstalledAndExit();
                    }
                    else
                    {
                        MessageBox.Show("Could not finish installing Halo right now.", "Halo", MessageBoxButton.OK, MessageBoxImage.Warning);
                    }
                }));
                appStack.Children.Add(installRow);
            }
            appCard.Child = appStack;
            _pageHost.Children.Add(appCard);
        }

        // =====================================================================
        // Page 1: Behavior & Triggers
        // =====================================================================
        private void BuildBehaviorPage()
        {
            AddPageHeader("Behavior & Triggers", "Control how Halo activates inside the island touch area, fullscreen apps, and startup");

            var trigCard = MakeCard();
            var trigStack = new StackPanel();
            trigStack.Children.Add(MakeSectionTitle("Activation & island touch zone"));
            trigStack.Children.Add(MakeChoiceRow(
                new string[] { "Wiggle", "Hover", "Smart", "Always" },
                new string[] { "Wiggle over island", "Hover island", "Smart auto", "Always on" },
                _cfg.TriggerMode,
                delegate(string val)
                {
                    _cfg.TriggerMode = val;
                    SaveAndApply(true);
                    RenderCurrentPage();
                }));
            trigStack.Children.Add(MakeLabel(DescribeTrigger(_cfg.TriggerMode), 11.5, false, HaloTheme.TextSecondary, 10));

            if (_cfg.TriggerMode != "Always")
            {
                trigStack.Children.Add(MakeDivider());
                trigStack.Children.Add(MakeLabel("Wiggle responsiveness", 12.5, true, HaloTheme.TextPrimary));
                trigStack.Children.Add(MakeChoiceRow(
                    new string[] { "Snappy", "Balanced", "Gentle" },
                    new string[] { "Snappy", "Balanced", "Gentle" },
                    _cfg.WiggleSensitivity,
                    delegate(string val)
                    {
                        _cfg.WiggleSensitivity = val;
                        SaveAndApply(false);
                        RenderCurrentPage();
                    }));
                trigStack.Children.Add(MakeLabel("Activation stays tightly matched to the island's exact width and position so browser tabs and window buttons stay untouched.", 11.5, false, HaloTheme.TextSecondary, 8));
            }
            trigCard.Child = trigStack;
            _pageHost.Children.Add(trigCard);

            var winCard = MakeCard();
            var winStack = new StackPanel();
            winStack.Children.Add(MakeSectionTitle("Window & interaction"));
            winStack.Children.Add(MakeToggleRow("Hide in fullscreen apps", "Tuck Halo away automatically during fullscreen games and movies", _cfg.HideInFullscreen, delegate(bool v)
            {
                _cfg.HideInFullscreen = v;
                SaveAndApply(false);
            }));
            winStack.Children.Add(MakeDivider());
            winStack.Children.Add(MakeToggleRow("Scroll wheel switches tabs", "Scroll over the expanded card to cycle through enabled sections", _cfg.ScrollToSwitchTabs, delegate(bool v)
            {
                _cfg.ScrollToSwitchTabs = v;
                SaveAndApply(false);
            }));
            if (_cfg.TriggerMode != "Always")
            {
                winStack.Children.Add(MakeDivider());
                winStack.Children.Add(MakeHaloSlider("Auto hide delay", _cfg.AutoHideSeconds, 2, 15, "s", delegate(int v)
                {
                    _cfg.AutoHideSeconds = v;
                    SaveAndApply(false);
                }));
            }
            winCard.Child = winStack;
            _pageHost.Children.Add(winCard);

            var sysCard = MakeCard();
            var sysStack = new StackPanel();
            sysStack.Children.Add(MakeSectionTitle("System & startup"));
            sysStack.Children.Add(MakeToggleRow("Start with Windows", "Launch Halo quietly in the background when you sign in", _cfg.StartWithWindows, delegate(bool v)
            {
                _cfg.StartWithWindows = v;
                SaveAndApply(false);
            }));

            int monCount = SystemTelemetry.MonitorCount();
            if (monCount > 1)
            {
                sysStack.Children.Add(MakeDivider());
                sysStack.Children.Add(MakeLabel("Display monitor", 12.5, true, HaloTheme.TextPrimary, 2));
                string[] vals = new string[monCount];
                string[] labels = new string[monCount];
                for (int i = 0; i < monCount; i++)
                {
                    vals[i] = i.ToString();
                    labels[i] = "Display " + (i + 1);
                }
                sysStack.Children.Add(MakeChoiceRow(vals, labels, _cfg.MonitorIndex.ToString(), delegate(string val)
                {
                    int idx;
                    if (int.TryParse(val, out idx))
                    {
                        _cfg.MonitorIndex = idx;
                        SaveAndApply(true);
                        RenderCurrentPage();
                    }
                }));
            }
            sysCard.Child = sysStack;
            _pageHost.Children.Add(sysCard);
        }

        // =====================================================================
        // Page 2: Customization (Pure matte black, custom wallpaper, motion, sizing + Return to Default Settings!)
        // =====================================================================
        private void BuildCustomizationPage()
        {
            var headRow = new Grid();
            headRow.Margin = new Thickness(0, 0, 0, 16);
            var titles = new StackPanel();
            titles.Children.Add(MakeLabel("Customization", 22, true, HaloTheme.Ink));
            titles.Children.Add(MakeLabel("Pure matte black look, custom island wallpaper, spring motion, and exact sizing", 12.5, false, HaloTheme.TextSecondary, 3));
            headRow.Children.Add(titles);

            var resetTop = MakePillButton("Return to default settings", false, delegate
            {
                _cfg.ResetCustomizationToDefaults();
                SaveAndApply(true);
                _island.ShowSavedPop("Defaults restored");
                RenderCurrentPage();
            });
            resetTop.HorizontalAlignment = HorizontalAlignment.Right;
            resetTop.VerticalAlignment = VerticalAlignment.Center;
            headRow.Children.Add(resetTop);
            _pageHost.Children.Add(headRow);

            // Island Wallpaper card
            var picCard = MakeCard();
            var picStack = new StackPanel();
            picStack.Children.Add(MakeSectionTitle("Island wallpaper"));

            var picRow = new Grid();
            picRow.Margin = new Thickness(0, 4, 0, 12);
            picRow.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
            picRow.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
            picRow.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });

            var thumbBox = new Border();
            thumbBox.Width = 76;
            thumbBox.Height = 46;
            thumbBox.CornerRadius = new CornerRadius(12);
            thumbBox.ClipToBounds = true;
            thumbBox.Background = HaloTheme.Brush(HaloTheme.TileIdle);
            thumbBox.BorderBrush = HaloTheme.Brush(HaloTheme.SubtleBorder);
            thumbBox.BorderThickness = new Thickness(1);
            if (!string.IsNullOrWhiteSpace(_cfg.IslandPicPath) && File.Exists(_cfg.IslandPicPath))
            {
                try
                {
                    var img = new Image();
                    img.Stretch = Stretch.UniformToFill;
                    var bi = new BitmapImage();
                    bi.BeginInit();
                    bi.CacheOption = BitmapCacheOption.OnLoad;
                    bi.DecodePixelWidth = 180;
                    bi.UriSource = new Uri(_cfg.IslandPicPath, UriKind.Absolute);
                    bi.EndInit();
                    img.Source = bi;
                    thumbBox.Child = img;
                }
                catch { thumbBox.Child = HaloTheme.Icon(HaloTheme.IcImage, 20, HaloTheme.TextSecondary); }
            }
            else
            {
                thumbBox.Child = HaloTheme.Icon(HaloTheme.IcImage, 20, HaloTheme.TextSecondary);
            }
            Grid.SetColumn(thumbBox, 0);
            picRow.Children.Add(thumbBox);

            var picInfo = new StackPanel();
            picInfo.Margin = new Thickness(12, 0, 12, 0);
            picInfo.VerticalAlignment = VerticalAlignment.Center;
            picInfo.Children.Add(MakeLabel(
                string.IsNullOrWhiteSpace(_cfg.IslandPicPath) ? "Pure matte black (default)" : Path.GetFileName(_cfg.IslandPicPath),
                13, true, HaloTheme.TextPrimary));
            picInfo.Children.Add(MakeLabel("Fill inside the island pill and expanded card with your own picture", 11.5, false, HaloTheme.TextSecondary, 2));
            Grid.SetColumn(picInfo, 1);
            picRow.Children.Add(picInfo);

            var picBtns = new StackPanel();
            picBtns.Orientation = Orientation.Horizontal;
            picBtns.VerticalAlignment = VerticalAlignment.Center;
            picBtns.Children.Add(MakePillButton("Choose", true, delegate
            {
                var dlg = new OpenFileDialog();
                dlg.Filter = "Images|*.png;*.jpg;*.jpeg;*.webp;*.bmp";
                dlg.Title = "Choose Halo Island Wallpaper";
                if (dlg.ShowDialog() == true)
                {
                    _cfg.IslandPicPath = dlg.FileName;
                    SaveAndApply(true);
                    RenderCurrentPage();
                }
            }));

            if (!string.IsNullOrWhiteSpace(_cfg.IslandPicPath))
            {
                var clearBtn = MakePillButton("Clear", false, delegate
                {
                    _cfg.IslandPicPath = "";
                    SaveAndApply(true);
                    RenderCurrentPage();
                });
                clearBtn.Margin = new Thickness(6, 0, 0, 0);
                picBtns.Children.Add(clearBtn);
            }
            Grid.SetColumn(picBtns, 2);
            picRow.Children.Add(picBtns);
            picStack.Children.Add(picRow);

            picStack.Children.Add(MakeHaloSlider("Wallpaper dim", _cfg.PicDim, 0, 90, "%", delegate(int v)
            {
                _cfg.PicDim = v;
                SaveAndApply(false);
                _island.ShowPreviewExpanded();
            }));
            picStack.Children.Add(MakeDivider());
            picStack.Children.Add(MakeToggleRow("Album art colour wash", "Add a subtle blurred cover wash behind the music player", _cfg.AlbumArtBackdrop, delegate(bool v)
            {
                _cfg.AlbumArtBackdrop = v;
                SaveAndApply(false);
            }));
            picCard.Child = picStack;
            _pageHost.Children.Add(picCard);

            // Shape & Surface card
            var surfaceCard = MakeCard();
            var surfaceStack = new StackPanel();
            surfaceStack.Children.Add(MakeSectionTitle("Shape & surface"));
            surfaceStack.Children.Add(MakeLabel("Island style", 12.5, true, HaloTheme.TextPrimary, 2));
            surfaceStack.Children.Add(MakeChoiceRow(
                new string[] { "Floating", "Notch" },
                new string[] { "Floating pill", "Docked top notch" },
                _cfg.IslandStyle,
                delegate(string val)
                {
                    _cfg.IslandStyle = val;
                    SaveAndApply(true);
                    _island.ShowPreviewCompact();
                    RenderCurrentPage();
                }));
            surfaceStack.Children.Add(MakeDivider());
            surfaceStack.Children.Add(MakeToggleRow("Liquid Glass", "Use see through frosted glass tiles, specular rim, and top sheen so your wallpaper shines through", _cfg.LiquidGlass, delegate(bool v)
            {
                _cfg.LiquidGlass = v;
                SaveAndApply(false);
                _island.ShowPreviewExpanded();
                RenderCurrentPage();
            }));
            if (_cfg.LiquidGlass)
            {
                surfaceStack.Children.Add(MakeHaloSlider("Glass strength", _cfg.GlassStrength, 0, 100, "%", delegate(int v)
                {
                    _cfg.GlassStrength = v;
                    SaveAndApply(false);
                    _island.ShowPreviewExpanded();
                }));
            }
            surfaceCard.Child = surfaceStack;
            _pageHost.Children.Add(surfaceCard);

            // Fine Sizing & Position card (adapts island layout & touch footprint live!)
            var sizeCard = MakeCard();
            var sizeStack = new StackPanel();
            sizeStack.Children.Add(MakeSectionTitle("Size & position"));
            sizeStack.Children.Add(MakeLabel("Inner layout, typography, and touch area adapt automatically as you adjust these sliders.", 11.5, false, HaloTheme.TextSecondary, 0));

            sizeStack.Children.Add(MakeHaloSlider("Compact pill width", _cfg.CompactWidth, 104, 190, "px", delegate(int v)
            {
                _cfg.CompactWidth = v;
                SaveAndApply(false);
                _island.ShowPreviewCompact();
            }));
            sizeStack.Children.Add(MakeHaloSlider("Compact pill height", _cfg.CompactHeight, 24, 38, "px", delegate(int v)
            {
                _cfg.CompactHeight = v;
                SaveAndApply(false);
                _island.ShowPreviewCompact();
            }));
            sizeStack.Children.Add(MakeHaloSlider("Expanded card width", _cfg.ExpandedWidth, 340, 450, "px", delegate(int v)
            {
                _cfg.ExpandedWidth = v;
                SaveAndApply(false);
                _island.ShowPreviewExpanded();
            }));
            sizeStack.Children.Add(MakeHaloSlider("Horizontal offset", _cfg.OffsetX, -300, 300, "px", delegate(int v)
            {
                _cfg.CameraPosition = "Custom";
                _cfg.OffsetX = v;
                SaveAndApply(false);
                _island.ShowPreviewCompact();
            }));
            if (_cfg.IslandStyle != "Notch")
            {
                sizeStack.Children.Add(MakeHaloSlider("Top margin", _cfg.OffsetY, 0, 32, "px", delegate(int v)
                {
                    _cfg.OffsetY = v;
                    SaveAndApply(false);
                    _island.ShowPreviewCompact();
                }));
            }
            sizeCard.Child = sizeStack;
            _pageHost.Children.Add(sizeCard);

            // Motion Physics & Reset card
            var motionCard = MakeCard();
            var motionStack = new StackPanel();
            motionStack.Children.Add(MakeSectionTitle("Motion physics"));
            motionStack.Children.Add(MakeLabel("Motion speed", 12.5, true, HaloTheme.TextPrimary, 2));
            motionStack.Children.Add(MakeChoiceRow(
                new string[] { "0", "1", "2" },
                new string[] { "Relaxed", "Normal", "Quick" },
                _cfg.MotionSpeed.ToString(),
                delegate(string val)
                {
                    _cfg.MotionSpeed = int.Parse(val);
                    SaveAndApply(true);
                    RenderCurrentPage();
                }));
            motionStack.Children.Add(MakeLabel("Motion bounce", 12.5, true, HaloTheme.TextPrimary, 12));
            motionStack.Children.Add(MakeChoiceRow(
                new string[] { "0", "1", "2" },
                new string[] { "Subtle", "Normal", "Bouncy" },
                _cfg.MotionBounce.ToString(),
                delegate(string val)
                {
                    _cfg.MotionBounce = int.Parse(val);
                    SaveAndApply(true);
                    RenderCurrentPage();
                }));

            motionStack.Children.Add(MakeDivider());
            var resetRow = new Grid();
            var resetHint = MakeLabel("Reset shape, wallpaper, motion, size, and position back to Halo defaults", 11.5, false, HaloTheme.TextSecondary);
            resetHint.VerticalAlignment = VerticalAlignment.Center;
            resetRow.Children.Add(resetHint);
            var resetBottom = MakePillButton("Return to default settings", false, delegate
            {
                _cfg.ResetCustomizationToDefaults();
                SaveAndApply(true);
                _island.ShowSavedPop("Defaults restored");
                RenderCurrentPage();
            });
            resetBottom.HorizontalAlignment = HorizontalAlignment.Right;
            resetRow.Children.Add(resetBottom);
            motionStack.Children.Add(resetRow);

            motionCard.Child = motionStack;
            _pageHost.Children.Add(motionCard);
        }

        // =====================================================================
        // Page 3: Features & Camera Detection!
        // =====================================================================
        private void BuildFeaturesPage()
        {
            AddPageHeader("Features", "Camera alignment, privacy indicators, media controls, and desktop tools");

            // NEW: Detect where the camera is!
            var camStatus = SystemTelemetry.DetectCameraAndPrivacy();
            var camCard = MakeCard();
            var camStack = new StackPanel();
            camStack.Children.Add(MakeSectionTitle("Detect where the camera is"));

            var statusRow = new StackPanel();
            statusRow.Orientation = Orientation.Horizontal;
            statusRow.Margin = new Thickness(0, 2, 0, 10);
            statusRow.VerticalAlignment = VerticalAlignment.Center;
            var statusDot = new System.Windows.Shapes.Ellipse();
            statusDot.Width = 8;
            statusDot.Height = 8;
            statusDot.Fill = HaloTheme.Brush(camStatus.HardwareFound ? HaloTheme.Green : HaloTheme.TextSecondary);
            statusDot.Margin = new Thickness(0, 0, 8, 0);
            statusRow.Children.Add(statusDot);
            statusRow.Children.Add(MakeLabel(
                camStatus.HardwareFound ? ("Camera found: " + camStatus.CameraName) : "No built in camera detected (you can still align manually)",
                12.5, true, HaloTheme.TextPrimary));
            camStack.Children.Add(statusRow);

            camStack.Children.Add(MakeToggleRow("Align Halo beneath your webcam", "Position the island directly under your screen's physical camera lens", _cfg.CameraDetectAlign, delegate(bool v)
            {
                _cfg.CameraDetectAlign = v;
                SaveAndApply(true);
                RenderCurrentPage();
            }));

            if (_cfg.CameraDetectAlign)
            {
                camStack.Children.Add(MakeLabel("Camera bezel location", 12, true, HaloTheme.TextPrimary, 12));
                camStack.Children.Add(MakeChoiceRow(
                    new string[] { "Left", "Center", "Right", "Custom" },
                    new string[] { "Top Left", "Top Center", "Top Right", "Custom" },
                    _cfg.CameraPosition,
                    delegate(string val)
                    {
                        _cfg.CameraPosition = val;
                        if (val == "Center") _cfg.OffsetX = 0;
                        SaveAndApply(true);
                        RenderCurrentPage();
                    }));

                var calRow = new StackPanel();
                calRow.Orientation = Orientation.Horizontal;
                calRow.Margin = new Thickness(0, 12, 0, 0);
                var calBtn = MakePillButton(_cameraCalibrating ? "Done aligning" : "Detect & Align Camera", true, delegate
                {
                    _cameraCalibrating = !_cameraCalibrating;
                    if (_cameraCalibrating)
                    {
                        var detected = SystemTelemetry.DetectCameraAndPrivacy();
                        if (detected.HardwareFound && _cfg.CameraPosition != "Custom")
                        {
                            _cfg.MonitorIndex = 0;
                            _cfg.CameraPosition = "Center";
                            _cfg.OffsetX = 0;
                            SaveAndApply(false);
                        }
                    }
                    _island.SetCameraCalibrationMode(_cameraCalibrating);
                    RenderCurrentPage();
                });
                calRow.Children.Add(calBtn);

                var rescanBtn = MakePillButton("Rescan hardware", false, delegate
                {
                    var fresh = SystemTelemetry.DetectCameraAndPrivacy();
                    _island.ShowSavedPop(fresh.HardwareFound ? "Camera Found" : "No Camera");
                    RenderCurrentPage();
                });
                rescanBtn.Margin = new Thickness(8, 0, 0, 0);
                calRow.Children.Add(rescanBtn);
                camStack.Children.Add(calRow);

                if (_cameraCalibrating)
                {
                    camStack.Children.Add(MakeLabel("Look at the top of your screen and slide Horizontal alignment until the green arrow sits directly beneath your webcam lens.", 11.5, false, HaloTheme.Green, 10));
                    camStack.Children.Add(MakeHaloSlider("Camera horizontal alignment", _cfg.OffsetX, -300, 300, "px", delegate(int v)
                    {
                        _cfg.CameraPosition = "Custom";
                        _cfg.OffsetX = v;
                        SaveAndApply(false);
                    }));
                }
            }

            camStack.Children.Add(MakeDivider());
            camStack.Children.Add(MakeToggleRow("Camera & microphone privacy dot", "Show a glowing green dot for active webcam and orange dot for active microphone", _cfg.ShowPrivacyIndicator, delegate(bool v)
            {
                _cfg.ShowPrivacyIndicator = v;
                SaveAndApply(false);
            }));

            camCard.Child = camStack;
            _pageHost.Children.Add(camCard);

            // Category 2: Island Sections (live tab selector adapts immediately!)
            var sectionsCard = MakeCard();
            var secStack = new StackPanel();
            secStack.Children.Add(MakeSectionTitle("Island sections"));
            secStack.Children.Add(MakeToggleRow("Now Playing & Media Scrubber", "Live Spotify, YouTube, Chrome, Edge and VLC cover art, seekable progress bar, and live beat bars", _cfg.ShowMedia, delegate(bool v)
            {
                _cfg.ShowMedia = v;
                SaveAndApply(false);
                RenderCurrentPage();
            }));
            if (_cfg.ShowMedia)
            {
                secStack.Children.Add(MakeDivider());
                secStack.Children.Add(MakeToggleRow(
                    "Keep pill visible while music plays",
                    "Off: pops in for " + _cfg.AutoHideSeconds + "s when a song starts or changes, then tucks away. On: stays visible the entire time music plays.",
                    _cfg.KeepMusicOnScreen,
                    delegate(bool v)
                    {
                        _cfg.KeepMusicOnScreen = v;
                        SaveAndApply(false);
                    }));
            }
            secStack.Children.Add(MakeDivider());
            secStack.Children.Add(MakeToggleRow("Drag & Drop File Shelf", "Drag files into the island area to stash and drag into any app later", _cfg.ShowFileShelf, delegate(bool v)
            {
                _cfg.ShowFileShelf = v;
                SaveAndApply(false);
            }));
            secStack.Children.Add(MakeDivider());
            secStack.Children.Add(MakeToggleRow("Clipboard Vault", "Keep recent copied images, files, links, and text ready for one click reuse", _cfg.ShowClipboard, delegate(bool v)
            {
                _cfg.ShowClipboard = v;
                SaveAndApply(false);
            }));
            secStack.Children.Add(MakeDivider());
            secStack.Children.Add(MakeToggleRow("System Telemetry in Hub", "Show live CPU, RAM, power, and camera metrics inside the Quick Hub", _cfg.ShowSystemStats, delegate(bool v)
            {
                _cfg.ShowSystemStats = v;
                SaveAndApply(false);
            }));
            sectionsCard.Child = secStack;
            _pageHost.Children.Add(sectionsCard);

            // Category 3: Live System Moments
            var momentsCard = MakeCard();
            var momStack = new StackPanel();
            momStack.Children.Add(MakeSectionTitle("Live system moments"));
            momStack.Children.Add(MakeToggleRow("Volume & Mute HUD", "Pop out a compact volume bar whenever system volume or mute changes", _cfg.ShowVolumeHud, delegate(bool v)
            {
                _cfg.ShowVolumeHud = v;
                SaveAndApply(false);
            }));
            momStack.Children.Add(MakeDivider());
            momStack.Children.Add(MakeToggleRow("Charging & Battery Moments", "Pop out with a green bolt when plugged in, unplugged, or low on battery", _cfg.ShowBatteryPops, delegate(bool v)
            {
                _cfg.ShowBatteryPops = v;
                SaveAndApply(false);
            }));
            momentsCard.Child = momStack;
            _pageHost.Children.Add(momentsCard);
        }

        // =====================================================================
        // Page 4: Updates
        // =====================================================================
        private void BuildUpdatesPage()
        {
            AddPageHeader("Updates", "Check GitHub Releases for the latest Halo PC build");

            bool upToDate = _latestRelease != null && _latestRelease.IsAlreadyInstalled;
            bool hasNewUpdate = _latestRelease != null && !upToDate && !string.IsNullOrWhiteSpace(_latestRelease.ExeUrl);

            var card = MakeCard();
            var st = new StackPanel();
            string verLine = "Installed version: v" + HaloTheme.AppVersion;
            if (!string.IsNullOrWhiteSpace(_cfg.InstalledReleaseTag))
                verLine += " (" + _cfg.InstalledReleaseTag + ")";
            st.Children.Add(MakeLabel(verLine, 14, true, HaloTheme.Ink));
            st.Children.Add(MakeLabel(_updateStatus, 12.5, false, upToDate ? HaloTheme.Green : HaloTheme.TextSecondary, 4));

            if (_latestRelease != null && !string.IsNullOrWhiteSpace(_latestRelease.Tag))
            {
                var relBox = new Border();
                relBox.CornerRadius = new CornerRadius(12);
                relBox.Background = HaloTheme.Brush(HaloTheme.TileIdle);
                relBox.Padding = new Thickness(12);
                relBox.Margin = new Thickness(0, 12, 0, 0);
                var rs = new StackPanel();
                rs.Children.Add(MakeLabel(
                    upToDate ? ("Current build: " + _latestRelease.Tag + " (Up to date)") : ("Latest release: " + _latestRelease.Tag),
                    13, true, upToDate ? HaloTheme.Green : HaloTheme.Ink));
                if (!string.IsNullOrWhiteSpace(_latestRelease.Notes))
                {
                    var notes = MakeLabel(_latestRelease.Notes.Trim(), 12, false, HaloTheme.White70, 6);
                    notes.TextWrapping = TextWrapping.Wrap;
                    rs.Children.Add(notes);
                }
                relBox.Child = rs;
                st.Children.Add(relBox);
            }

            if (_downloadingUpdate)
            {
                var track = new Border();
                track.Height = 6;
                track.CornerRadius = new CornerRadius(3);
                track.Background = HaloTheme.Brush(HaloTheme.TileHover);
                track.Margin = new Thickness(0, 14, 0, 0);
                var fill = new Border();
                fill.Height = 6;
                fill.CornerRadius = new CornerRadius(3);
                fill.Background = HaloTheme.Brush(HaloTheme.Green);
                fill.HorizontalAlignment = HorizontalAlignment.Left;
                fill.Width = 420.0 * Math.Max(0, Math.Min(100, _downloadPct)) / 100.0;
                track.Child = fill;
                st.Children.Add(track);
            }

            var btnRow = new StackPanel();
            btnRow.Orientation = Orientation.Horizontal;
            btnRow.Margin = new Thickness(0, 16, 0, 0);

            if (hasNewUpdate && !_downloadingUpdate)
            {
                var dlBtn = MakePillButton("Download & Install Update", true, delegate { RunUpdateDownload(); });
                dlBtn.Margin = new Thickness(0, 0, 8, 0);
                btnRow.Children.Add(dlBtn);
            }

            btnRow.Children.Add(MakePillButton(_checkingUpdate ? "Checking..." : "Check for updates", !hasNewUpdate, delegate
            {
                if (!_checkingUpdate && !_downloadingUpdate) RunUpdateCheck();
            }));

            var openRel = MakePillButton("Open GitHub Releases", false, delegate { OpenUrl(HaloTheme.RepoUrl + "/releases/latest"); });
            openRel.Margin = new Thickness(8, 0, 0, 0);
            btnRow.Children.Add(openRel);

            st.Children.Add(btnRow);
            card.Child = st;
            _pageHost.Children.Add(card);
        }

        private async void RunUpdateCheck()
        {
            _checkingUpdate = true;
            _updateStatus = "Contacting GitHub Releases...";
            RenderCurrentPage();
            var rel = await HaloUpdater.CheckLatestAsync(_cfg.InstalledReleaseTag);
            _checkingUpdate = false;
            if (rel == null || string.IsNullOrWhiteSpace(rel.Tag))
            {
                _updateStatus = "Could not reach GitHub. Check your internet connection.";
            }
            else
            {
                _latestRelease = rel;
                if (rel.IsAlreadyInstalled)
                {
                    if (_cfg.InstalledReleaseTag != rel.Tag)
                    {
                        _cfg.InstalledReleaseTag = rel.Tag;
                        _cfg.Save();
                    }
                    _updateStatus = "You're already on the latest Halo PC build (" + rel.Tag + ").";
                }
                else if (!string.IsNullOrWhiteSpace(rel.ExeUrl))
                {
                    _updateStatus = "New update " + rel.Tag + " is ready to install.";
                }
                else
                {
                    _updateStatus = "Found " + rel.Tag + " on GitHub Releases.";
                }
            }
            RenderCurrentPage();
        }

        private async void RunUpdateDownload()
        {
            if (_latestRelease == null || string.IsNullOrWhiteSpace(_latestRelease.ExeUrl)) return;
            _downloadingUpdate = true;
            _downloadPct = 0;
            _updateStatus = "Downloading HaloPC.exe...";
            RenderCurrentPage();

            bool ok = await HaloUpdater.DownloadAndInstallAsync(_latestRelease.ExeUrl, delegate(int pct)
            {
                Dispatcher.Invoke(delegate
                {
                    _downloadPct = pct;
                    _updateStatus = "Downloading HaloPC.exe (" + pct + "%)...";
                    if (_currentPage == 4) RenderCurrentPage();
                });
            });

            if (ok)
            {
                _cfg.InstalledReleaseTag = _latestRelease.Tag;
                _cfg.Save();
                _updateStatus = "Installing update and restarting Halo PC...";
                RenderCurrentPage();
                if (_quitApp != null) _quitApp();
            }
            else
            {
                _downloadingUpdate = false;
                _updateStatus = "Download failed. You can also download directly from GitHub Releases.";
                RenderCurrentPage();
            }
        }

        // =====================================================================
        // Page 5: About
        // =====================================================================
        private void BuildAboutPage()
        {
            AddPageHeader("About Halo", "Built from scratch for Android and Windows");

            var card = MakeCard();
            var st = new StackPanel();
            var head = new StackPanel();
            head.Orientation = Orientation.Horizontal;
            head.Children.Add(HaloTheme.HaloLogo(54));
            var txt = new StackPanel();
            txt.Margin = new Thickness(14, 0, 0, 0);
            txt.VerticalAlignment = VerticalAlignment.Center;
            txt.Children.Add(MakeLabel("Halo for Windows PC", 17, true, HaloTheme.Ink));
            txt.Children.Add(MakeLabel("Version " + HaloTheme.AppVersion + "  ·  Made by LONERXONE", 12.5, false, HaloTheme.TextSecondary, 2));
            head.Children.Add(txt);
            st.Children.Add(head);

            var desc = MakeLabel(
                "Halo brings mobile Halo's pure black aesthetic, closed form spring physics, custom wallpapers, camera alignment, live media scrubber, File Shelf, and system moments natively to Windows.",
                12.5, false, HaloTheme.White70, 14);
            desc.TextWrapping = TextWrapping.Wrap;
            st.Children.Add(desc);

            var links = new StackPanel();
            links.Orientation = Orientation.Horizontal;
            links.Margin = new Thickness(0, 16, 0, 0);
            var haloBtn = MakePillButton("Halo GitHub", true, delegate { OpenUrl(HaloTheme.RepoUrl); });
            var siphonBtn = MakePillButton("SIPHON App", false, delegate { OpenUrl(HaloTheme.SiphonUrl); });
            siphonBtn.Margin = new Thickness(8, 0, 0, 0);
            var launcherBtn = MakePillButton("Halo Launcher", false, delegate { OpenUrl(HaloTheme.LauncherUrl); });
            launcherBtn.Margin = new Thickness(8, 0, 0, 0);
            links.Children.Add(haloBtn);
            links.Children.Add(siphonBtn);
            links.Children.Add(launcherBtn);
            st.Children.Add(links);

            card.Child = st;
            _pageHost.Children.Add(card);
        }

        // =====================================================================
        // Redesigned Pure Matte Black UI Primitives (Custom Halo Sliders & Switches!)
        // =====================================================================

        private void SaveAndApply(bool replay)
        {
            // Apply instantaneously in memory (zero disk/registry lag during slider drag!) and persist cleanly via debounce
            _island.ApplyConfig(_cfg, replay);
            _saveDebounce.Stop();
            _saveDebounce.Start();
        }

        private string DescribeTrigger(string mode)
        {
            if (mode == "Wiggle") return "Hidden until you wiggle your cursor directly over the island spot at the top of your screen.";
            if (mode == "Hover") return "Hidden until your cursor rests directly inside the island footprint at the top edge.";
            if (mode == "Smart") return "Hidden when idle, peeks for " + _cfg.AutoHideSeconds + "s when music starts or changes, and wakes when you touch the island spot.";
            return "Compact sleek pill stays visible at the top of your monitor.";
        }

        private void AddPageHeader(string title, string sub)
        {
            _pageHost.Children.Add(MakeLabel(title, 22, true, HaloTheme.Ink));
            var subTb = MakeLabel(sub, 12.5, false, HaloTheme.TextSecondary, 3);
            subTb.Margin = new Thickness(0, 3, 0, 16);
            _pageHost.Children.Add(subTb);
        }

        private Border MakeCard()
        {
            var b = new Border();
            b.CornerRadius = new CornerRadius(18);
            b.Background = HaloTheme.Brush(HaloTheme.CardBg);
            b.BorderBrush = HaloTheme.Brush(HaloTheme.SubtleBorder);
            b.BorderThickness = new Thickness(1);
            b.Padding = new Thickness(18, 16, 18, 16);
            b.Margin = new Thickness(0, 0, 0, 12);
            return b;
        }

        private TextBlock MakeSectionTitle(string text)
        {
            var tb = MakeLabel(text, 13.5, true, HaloTheme.Ink);
            tb.Margin = new Thickness(0, 0, 0, 8);
            return tb;
        }

        private TextBlock MakeLabel(string text, double size, bool bold, Color color, double topMargin = 0)
        {
            var tb = new TextBlock();
            tb.Text = text;
            tb.FontFamily = new FontFamily(bold ? "Segoe UI Semibold" : "Segoe UI");
            tb.FontSize = size;
            tb.Foreground = HaloTheme.Brush(color);
            if (topMargin > 0) tb.Margin = new Thickness(0, topMargin, 0, 0);
            return tb;
        }

        private UIElement MakeBullet(string title, string desc)
        {
            var sp = new StackPanel();
            sp.Margin = new Thickness(0, 0, 0, 8);
            sp.Children.Add(MakeLabel(title, 12.5, true, HaloTheme.TextPrimary));
            var d = MakeLabel(desc, 11.5, false, HaloTheme.TextSecondary, 2);
            d.TextWrapping = TextWrapping.Wrap;
            sp.Children.Add(d);
            return sp;
        }

        private Border MakeDivider()
        {
            var b = new Border();
            b.Height = 1;
            b.Background = HaloTheme.Brush(HaloTheme.SubtleBorder);
            b.Margin = new Thickness(0, 12, 0, 12);
            return b;
        }

        private Border MakePillButton(string label, bool primary, Action onClick)
        {
            var b = new Border();
            b.CornerRadius = new CornerRadius(15);
            b.Background = HaloTheme.Brush(primary ? HaloTheme.Ink : HaloTheme.TileIdle);
            b.Padding = new Thickness(14, 8, 14, 8);
            b.Cursor = Cursors.Hand;
            var tb = new TextBlock();
            tb.Text = label;
            tb.FontFamily = new FontFamily("Segoe UI Semibold");
            tb.FontSize = 12;
            tb.Foreground = HaloTheme.Brush(primary ? HaloTheme.Black : HaloTheme.Ink);
            tb.HorizontalAlignment = HorizontalAlignment.Center;
            b.Child = tb;
            b.MouseEnter += delegate { b.Background = HaloTheme.Brush(primary ? Color.FromRgb(225, 225, 230) : HaloTheme.TileHover); };
            b.MouseLeave += delegate { b.Background = HaloTheme.Brush(primary ? HaloTheme.Ink : HaloTheme.TileIdle); };
            b.MouseLeftButtonDown += delegate(object s, MouseButtonEventArgs e)
            {
                if (onClick != null) onClick();
                e.Handled = true;
            };
            AttachTactileHoverPress(b, 1.028, 0.94);
            return b;
        }

        private Border MakeTitleBtn(string text, Action onClick)
        {
            var b = new Border();
            b.CornerRadius = new CornerRadius(12);
            b.Background = HaloTheme.Brush(HaloTheme.TileIdle);
            b.Padding = new Thickness(11, 5, 11, 5);
            b.Cursor = Cursors.Hand;
            var tb = new TextBlock();
            tb.Text = text;
            tb.FontFamily = new FontFamily("Segoe UI Semibold");
            tb.FontSize = 11.5;
            tb.Foreground = HaloTheme.Brush(HaloTheme.White70);
            b.Child = tb;
            b.MouseEnter += delegate { b.Background = HaloTheme.Brush(HaloTheme.TileHover); };
            b.MouseLeave += delegate { b.Background = HaloTheme.Brush(HaloTheme.TileIdle); };
            b.MouseLeftButtonDown += delegate(object s, MouseButtonEventArgs e)
            {
                if (onClick != null) onClick();
                e.Handled = true;
            };
            AttachTactileHoverPress(b, 1.03, 0.94);
            return b;
        }

        private UIElement MakeToggleRow(string title, string sub, bool value, Action<bool> onChanged)
        {
            var g = new Grid();
            g.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
            g.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });

            var left = new StackPanel();
            left.VerticalAlignment = VerticalAlignment.Center;
            left.Margin = new Thickness(0, 0, 14, 0);
            left.Children.Add(MakeLabel(title, 13, true, HaloTheme.TextPrimary));
            var s = MakeLabel(sub, 11.5, false, HaloTheme.TextSecondary, 2);
            s.TextWrapping = TextWrapping.Wrap;
            left.Children.Add(s);
            Grid.SetColumn(left, 0);
            g.Children.Add(left);

            bool state = value;
            var track = new Border();
            track.Width = 44;
            track.Height = 24;
            track.CornerRadius = new CornerRadius(12);
            track.VerticalAlignment = VerticalAlignment.Center;
            track.Cursor = Cursors.Hand;

            var knob = new Border();
            knob.Width = 18;
            knob.Height = 18;
            knob.CornerRadius = new CornerRadius(9);
            knob.HorizontalAlignment = HorizontalAlignment.Left;
            knob.VerticalAlignment = VerticalAlignment.Center;
            knob.RenderTransformOrigin = new Point(0.5, 0.5);
            var knobSc = new ScaleTransform(1.0, 1.0);
            var tr = new TranslateTransform(state ? 23.0 : 3.0, 0.0);
            var knobTg = new TransformGroup();
            knobTg.Children.Add(knobSc);
            knobTg.Children.Add(tr);
            knob.RenderTransform = knobTg;
            track.Child = knob;

            Action<bool> paint = delegate(bool animate)
            {
                track.Background = HaloTheme.Brush(state ? HaloTheme.Ink : HaloTheme.TileHover);
                knob.Background = HaloTheme.Brush(state ? HaloTheme.Black : HaloTheme.Ink);
                double toX = state ? 23.0 : 3.0;
                if (animate)
                {
                    var anim = new DoubleAnimation(toX, TimeSpan.FromMilliseconds(210))
                    {
                        EasingFunction = new BackEase { EasingMode = EasingMode.EaseOut, Amplitude = 0.42 }
                    };
                    tr.BeginAnimation(TranslateTransform.XProperty, anim);
                    var stretch = new DoubleAnimation(1.24, 1.0, TimeSpan.FromMilliseconds(210))
                    {
                        EasingFunction = new CubicEase { EasingMode = EasingMode.EaseOut }
                    };
                    knobSc.BeginAnimation(ScaleTransform.ScaleXProperty, stretch);
                }
                else
                {
                    tr.X = toX;
                }
            };
            paint(false);

            track.MouseLeftButtonDown += delegate(object sender, MouseButtonEventArgs e)
            {
                state = !state;
                paint(true);
                if (onChanged != null) onChanged(state);
                e.Handled = true;
            };
            Grid.SetColumn(track, 1);
            g.Children.Add(track);
            return g;
        }

        private UIElement MakeChoiceRow(string[] values, string[] labels, string current, Action<string> onPick)
        {
            var g = new Grid();
            g.Margin = new Thickness(0, 6, 0, 0);
            for (int i = 0; i < values.Length; i++)
            {
                if (i > 0) g.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(6) });
                g.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });

                string val = values[i];
                bool picked = val == current;
                var b = new Border();
                b.CornerRadius = new CornerRadius(12);
                b.Background = HaloTheme.Brush(picked ? HaloTheme.Ink : HaloTheme.TileIdle);
                b.Padding = new Thickness(10, 8, 10, 8);
                b.Cursor = Cursors.Hand;

                var tb = new TextBlock();
                tb.Text = labels[i];
                tb.FontFamily = new FontFamily("Segoe UI Semibold");
                tb.FontSize = 12;
                tb.Foreground = HaloTheme.Brush(picked ? HaloTheme.Black : HaloTheme.White70);
                tb.HorizontalAlignment = HorizontalAlignment.Center;
                b.Child = tb;

                b.MouseEnter += delegate { if (!picked) b.Background = HaloTheme.Brush(HaloTheme.TileHover); };
                b.MouseLeave += delegate { if (!picked) b.Background = HaloTheme.Brush(HaloTheme.TileIdle); };
                b.MouseLeftButtonDown += delegate(object s, MouseButtonEventArgs e)
                {
                    if (onPick != null) onPick(val);
                    e.Handled = true;
                };
                AttachTactileHoverPress(b, 1.022, 0.94);
                Grid.SetColumn(b, i * 2);
                g.Children.Add(b);
            }
            return g;
        }

        /// <summary>
        /// Custom pure-black Halo monochrome pill slider (replaces ugly default Windows WPF sliders).
        /// </summary>
        private UIElement MakeHaloSlider(string title, int initial, int min, int max, string unit, Action<int> onChanged)
        {
            var sp = new StackPanel();
            sp.Margin = new Thickness(0, 7, 0, 7);

            var top = new Grid();
            top.Children.Add(MakeLabel(title, 12.5, true, HaloTheme.TextPrimary));
            var valTb = MakeLabel(initial + unit, 12, true, HaloTheme.White70);
            valTb.HorizontalAlignment = HorizontalAlignment.Right;
            top.Children.Add(valTb);
            sp.Children.Add(top);

            int curVal = Math.Max(min, Math.Min(max, initial));
            bool dragging = false;

            var host = new Grid();
            host.Height = 24;
            host.Margin = new Thickness(0, 4, 0, 0);
            host.Background = Brushes.Transparent;
            host.Cursor = Cursors.Hand;

            var track = new Border();
            track.Height = 6;
            track.CornerRadius = new CornerRadius(3);
            track.Background = HaloTheme.Brush(HaloTheme.TileHover);
            track.VerticalAlignment = VerticalAlignment.Center;
            host.Children.Add(track);

            var fill = new Border();
            fill.Height = 6;
            fill.CornerRadius = new CornerRadius(3);
            fill.Background = HaloTheme.Brush(HaloTheme.Ink);
            fill.HorizontalAlignment = HorizontalAlignment.Left;
            fill.VerticalAlignment = VerticalAlignment.Center;
            host.Children.Add(fill);

            var thumb = new Border();
            thumb.Width = 16;
            thumb.Height = 16;
            thumb.CornerRadius = new CornerRadius(8);
            thumb.Background = HaloTheme.Brush(HaloTheme.Ink);
            thumb.BorderBrush = HaloTheme.Brush(HaloTheme.Black);
            thumb.BorderThickness = new Thickness(2);
            thumb.HorizontalAlignment = HorizontalAlignment.Left;
            thumb.VerticalAlignment = VerticalAlignment.Center;
            thumb.RenderTransformOrigin = new Point(0.5, 0.5);
            var thumbSc = new ScaleTransform(1.0, 1.0);
            var thumbTr = new TranslateTransform(0, 0);
            var thumbTg = new TransformGroup();
            thumbTg.Children.Add(thumbSc);
            thumbTg.Children.Add(thumbTr);
            thumb.RenderTransform = thumbTg;
            host.Children.Add(thumb);

            Action layoutSlider = delegate
            {
                double w = host.ActualWidth;
                if (w <= 16) return;
                double frac = (max == min) ? 0.0 : (double)(curVal - min) / (double)(max - min);
                double usable = w - 16.0;
                double x = usable * frac;
                fill.Width = x + 8.0;
                thumbTr.X = x;
            };

            Action<Point> applyPoint = delegate(Point p)
            {
                double w = host.ActualWidth;
                if (w <= 16) return;
                double frac = Math.Max(0.0, Math.Min(1.0, (p.X - 8.0) / (w - 16.0)));
                int nextVal = min + (int)Math.Round(frac * (max - min));
                if (nextVal != curVal)
                {
                    curVal = nextVal;
                    valTb.Text = curVal + unit;
                    layoutSlider();
                    if (onChanged != null) onChanged(curVal);
                }
            };

            host.SizeChanged += delegate { layoutSlider(); };
            host.Loaded += delegate { layoutSlider(); };
            host.MouseLeftButtonDown += delegate(object s, MouseButtonEventArgs e)
            {
                dragging = true;
                host.CaptureMouse();
                var grow = new DoubleAnimation(1.26, TimeSpan.FromMilliseconds(140))
                {
                    EasingFunction = new BackEase { EasingMode = EasingMode.EaseOut, Amplitude = 0.45 }
                };
                thumbSc.BeginAnimation(ScaleTransform.ScaleXProperty, grow);
                thumbSc.BeginAnimation(ScaleTransform.ScaleYProperty, grow);
                applyPoint(e.GetPosition(host));
                e.Handled = true;
            };
            host.MouseMove += delegate(object s, MouseEventArgs e)
            {
                if (dragging) applyPoint(e.GetPosition(host));
            };
            host.MouseLeftButtonUp += delegate(object s, MouseButtonEventArgs e)
            {
                if (dragging)
                {
                    dragging = false;
                    host.ReleaseMouseCapture();
                    var settle = new DoubleAnimation(1.0, TimeSpan.FromMilliseconds(180))
                    {
                        EasingFunction = new BackEase { EasingMode = EasingMode.EaseOut, Amplitude = 0.35 }
                    };
                    thumbSc.BeginAnimation(ScaleTransform.ScaleXProperty, settle);
                    thumbSc.BeginAnimation(ScaleTransform.ScaleYProperty, settle);
                    e.Handled = true;
                }
            };

            sp.Children.Add(host);
            return sp;
        }

        private static void OpenUrl(string url)
        {
            try { Process.Start(new ProcessStartInfo(url) { UseShellExecute = true }); } catch { }
        }
    }
}
