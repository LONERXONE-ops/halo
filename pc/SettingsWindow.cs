using System;
using System.Diagnostics;
using System.IO;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using System.Windows.Media;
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
        private readonly ScrollViewer _contentScroll;
        private readonly StackPanel _pageHost;
        private int _currentPage = 0;

        // Update state preserved across tab switches
        private UpdateRelease _latestRelease;
        private string _updateStatus = "Ready to check GitHub Releases";
        private bool _checkingUpdate = false;
        private bool _downloadingUpdate = false;
        private int _downloadPct = 0;

        public SettingsWindow(HaloConfig cfg, IslandWindow island, Action quitApp)
        {
            _cfg = cfg;
            _island = island;
            _quitApp = quitApp;

            Title = "Halo for PC";
            Width = 820;
            Height = 580;
            MinWidth = 740;
            MinHeight = 500;
            WindowStartupLocation = WindowStartupLocation.CenterScreen;
            WindowStyle = WindowStyle.None;
            AllowsTransparency = true;
            Background = Brushes.Transparent;
            ResizeMode = ResizeMode.CanMinimize;

            var outer = new Border();
            outer.Background = HaloTheme.Brush(HaloTheme.Black);
            outer.CornerRadius = new CornerRadius(20);
            outer.BorderBrush = HaloTheme.Brush(Color.FromArgb(38, 255, 255, 255));
            outer.BorderThickness = new Thickness(1);
            outer.ClipToBounds = true;

            var rootGrid = new Grid();
            rootGrid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(206) });
            rootGrid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });

            // --- LEFT SIDEBAR ---
            var sideBorder = new Border();
            sideBorder.Background = HaloTheme.Brush(Color.FromRgb(10, 10, 12));
            sideBorder.BorderBrush = HaloTheme.Brush(Color.FromArgb(20, 255, 255, 255));
            sideBorder.BorderThickness = new Thickness(0, 0, 1, 0);

            var sideGrid = new Grid();
            sideGrid.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
            sideGrid.RowDefinitions.Add(new RowDefinition { Height = new GridLength(1, GridUnitType.Star) });
            sideGrid.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });

            // Brand header (draggable)
            var brand = new StackPanel();
            brand.Orientation = Orientation.Horizontal;
            brand.Margin = new Thickness(18, 20, 16, 18);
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
            verTb.Text = "PC v" + HaloTheme.AppVersion;
            verTb.Foreground = HaloTheme.Brush(HaloTheme.TextSecondary);
            verTb.FontFamily = new FontFamily("Segoe UI");
            verTb.FontSize = 11;
            brandText.Children.Add(verTb);
            brand.Children.Add(brandText);

            Grid.SetRow(brand, 0);
            sideGrid.Children.Add(brand);

            // Navigation items
            var navStack = new StackPanel();
            navStack.Margin = new Thickness(12, 4, 12, 12);
            _navBtns[0] = MakeNavItem(0, HaloTheme.IcGrid, "Home");
            _navBtns[1] = MakeNavItem(1, HaloTheme.IcBell, "Behavior");
            _navBtns[2] = MakeNavItem(2, HaloTheme.IcPalette, "Look & Feel");
            _navBtns[3] = MakeNavItem(3, HaloTheme.IcNote, "Features");
            _navBtns[4] = MakeNavItem(4, HaloTheme.IcUpdate, "Updates");
            _navBtns[5] = MakeNavItem(5, HaloTheme.IcInfo, "About");
            for (int i = 0; i < _navBtns.Length; i++) navStack.Children.Add(_navBtns[i]);

            Grid.SetRow(navStack, 1);
            sideGrid.Children.Add(navStack);

            // Bottom Quit button
            var quitWrap = new StackPanel();
            quitWrap.Margin = new Thickness(14, 0, 14, 16);
            var quitBtn = MakePillButton("Quit Halo PC", false, delegate
            {
                if (_quitApp != null) _quitApp();
            });
            quitWrap.Children.Add(quitBtn);
            Grid.SetRow(quitWrap, 2);
            sideGrid.Children.Add(quitWrap);

            sideBorder.Child = sideGrid;
            Grid.SetColumn(sideBorder, 0);
            rootGrid.Children.Add(sideBorder);

            // --- RIGHT MAIN CONTENT ---
            var rightGrid = new Grid();
            rightGrid.RowDefinitions.Add(new RowDefinition { Height = new GridLength(46) });
            rightGrid.RowDefinitions.Add(new RowDefinition { Height = new GridLength(1, GridUnitType.Star) });

            // Top custom title bar (draggable)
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
            winBtns.Margin = new Thickness(0, 0, 14, 0);

            var hideBtn = MakeTitleBtn("Hide to Tray", delegate { Hide(); });
            winBtns.Children.Add(hideBtn);
            titleBar.Children.Add(winBtns);
            Grid.SetRow(titleBar, 0);
            rightGrid.Children.Add(titleBar);

            _contentScroll = new ScrollViewer();
            _contentScroll.VerticalScrollBarVisibility = ScrollBarVisibility.Auto;
            _contentScroll.HorizontalScrollBarVisibility = ScrollBarVisibility.Disabled;
            _contentScroll.Padding = new Thickness(26, 2, 26, 28);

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
                // Keep running quietly in the system tray unless explicitly quitting
                e.Cancel = true;
                Hide();
            };

            SelectPage(0);
        }

        public void OpenToPage(int idx)
        {
            SelectPage(idx);
            Show();
            WindowState = WindowState.Normal;
            Activate();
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
            return b;
        }

        private void SelectPage(int idx)
        {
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
            RenderCurrentPage();
            _contentScroll.ScrollToTop();
        }

        private void RenderCurrentPage()
        {
            _pageHost.Children.Clear();
            if (_currentPage == 0) BuildHomePage();
            else if (_currentPage == 1) BuildBehaviorPage();
            else if (_currentPage == 2) BuildLookPage();
            else if (_currentPage == 3) BuildFeaturesPage();
            else if (_currentPage == 4) BuildUpdatesPage();
            else BuildAboutPage();
        }

        // =====================================================================
        // Page 0: Home
        // =====================================================================
        private void BuildHomePage()
        {
            AddPageHeader("Halo for PC", "Sleek dynamic island living quietly at the top of your screen");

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
            info.Children.Add(MakeLabel("Current trigger: " + DescribeTrigger(_cfg.TriggerMode) + "   ·   Style: " + _cfg.IslandStyle, 12, false, HaloTheme.TextSecondary, 3));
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
            tipStack.Children.Add(MakeBullet("Wiggle at the top edge", "Move your mouse quickly left and right at the top of your screen to drop Halo down anytime."));
            tipStack.Children.Add(MakeBullet("Drag files to the top", "Drag any file from Explorer up to the top center to open the File Shelf and stash it."));
            tipStack.Children.Add(MakeBullet("Scroll wheel control", "Scroll over the compact pill to adjust volume, or scroll over the open card to switch tabs."));
            tips.Child = tipStack;
            _pageHost.Children.Add(tips);

            var boot = MakeCard();
            var bootStack = new StackPanel();
            bootStack.Children.Add(MakeToggleRow("Start with Windows", "Launch Halo quietly in the system tray when you sign in", _cfg.StartWithWindows, delegate(bool v)
            {
                _cfg.StartWithWindows = v;
                SaveAndApply(false);
            }));
            boot.Child = bootStack;
            _pageHost.Children.Add(boot);
        }

        // =====================================================================
        // Page 1: Behavior & Triggers
        // =====================================================================
        private void BuildBehaviorPage()
        {
            AddPageHeader("Behavior & Triggers", "Control when Halo appears, hides, and which display it lives on");

            var trigCard = MakeCard();
            var trigStack = new StackPanel();
            trigStack.Children.Add(MakeSectionTitle("How Halo appears"));
            trigStack.Children.Add(MakeChoiceRow(
                new string[] { "Wiggle", "Hover", "Smart", "Always" },
                new string[] { "Wiggle at top", "Top hover", "Smart auto", "Always on" },
                _cfg.TriggerMode,
                delegate(string val)
                {
                    _cfg.TriggerMode = val;
                    SaveAndApply(true);
                    RenderCurrentPage();
                }));
            trigStack.Children.Add(MakeLabel(DescribeTrigger(_cfg.TriggerMode), 11.5, false, HaloTheme.TextSecondary, 10));
            trigCard.Child = trigStack;
            _pageHost.Children.Add(trigCard);

            var styleCard = MakeCard();
            var styleStack = new StackPanel();
            styleStack.Children.Add(MakeSectionTitle("Island shape"));
            styleStack.Children.Add(MakeChoiceRow(
                new string[] { "Floating", "Notch" },
                new string[] { "Floating capsule", "Docked top notch" },
                _cfg.IslandStyle,
                delegate(string val)
                {
                    _cfg.IslandStyle = val;
                    SaveAndApply(true);
                    RenderCurrentPage();
                }));
            styleStack.Children.Add(MakeDivider());
            styleStack.Children.Add(MakeToggleRow("Hide in fullscreen apps", "Automatically tuck Halo away during fullscreen games and videos", _cfg.HideInFullscreen, delegate(bool v)
            {
                _cfg.HideInFullscreen = v;
                SaveAndApply(false);
            }));
            styleStack.Children.Add(MakeDivider());
            styleStack.Children.Add(MakeToggleRow("Scroll wheel switches tabs", "Use your mouse wheel over the open island to flip between Media, Shelf, Hub and Clip", _cfg.ScrollToSwitchTabs, delegate(bool v)
            {
                _cfg.ScrollToSwitchTabs = v;
                SaveAndApply(false);
            }));
            styleStack.Children.Add(MakeDivider());
            styleStack.Children.Add(MakeSliderRow("Auto hide delay", _cfg.AutoHideSeconds, 2, 15, "s", delegate(int v)
            {
                _cfg.AutoHideSeconds = v;
                SaveAndApply(false);
            }));
            styleCard.Child = styleStack;
            _pageHost.Children.Add(styleCard);

            int monCount = SystemTelemetry.MonitorCount();
            if (monCount > 1)
            {
                var monCard = MakeCard();
                var monStack = new StackPanel();
                monStack.Children.Add(MakeSectionTitle("Display monitor"));
                string[] vals = new string[monCount];
                string[] labels = new string[monCount];
                for (int i = 0; i < monCount; i++)
                {
                    vals[i] = i.ToString();
                    labels[i] = "Display " + (i + 1);
                }
                monStack.Children.Add(MakeChoiceRow(vals, labels, _cfg.MonitorIndex.ToString(), delegate(string val)
                {
                    int idx;
                    if (int.TryParse(val, out idx))
                    {
                        _cfg.MonitorIndex = idx;
                        SaveAndApply(true);
                        RenderCurrentPage();
                    }
                }));
                monCard.Child = monStack;
                _pageHost.Children.Add(monCard);
            }
        }

        // =====================================================================
        // Page 2: Look & Feel (Mobile Halo's exact customization!)
        // =====================================================================
        private void BuildLookPage()
        {
            AddPageHeader("Look & Feel", "Customize your island picture, Liquid Glass, spring physics, and exact sizing");

            // Pictures card (mobile Halo islandPic + picDim!)
            var picCard = MakeCard();
            var picStack = new StackPanel();
            picStack.Children.Add(MakeSectionTitle("Island wallpaper"));

            var picRow = new Grid();
            picRow.Margin = new Thickness(0, 6, 0, 12);
            picRow.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
            picRow.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
            picRow.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });

            var thumbBox = new Border();
            thumbBox.Width = 76;
            thumbBox.Height = 46;
            thumbBox.CornerRadius = new CornerRadius(12);
            thumbBox.ClipToBounds = true;
            thumbBox.Background = HaloTheme.Brush(HaloTheme.CardElevated);
            thumbBox.BorderBrush = HaloTheme.Brush(HaloTheme.StrokeHairline);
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
                string.IsNullOrWhiteSpace(_cfg.IslandPicPath) ? "Pure black (default)" : Path.GetFileName(_cfg.IslandPicPath),
                13, true, HaloTheme.TextPrimary));
            picInfo.Children.Add(MakeLabel("Any picture you choose fills inside the island pill and open card", 11.5, false, HaloTheme.TextSecondary, 2));
            Grid.SetColumn(picInfo, 1);
            picRow.Children.Add(picInfo);

            var picBtns = new StackPanel();
            picBtns.Orientation = Orientation.Horizontal;
            picBtns.VerticalAlignment = VerticalAlignment.Center;
            var pickBtn = MakePillButton("Choose", true, delegate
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
            });
            picBtns.Children.Add(pickBtn);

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

            picStack.Children.Add(MakeSliderRow("Wallpaper dim", _cfg.PicDim, 0, 90, "%", delegate(int v)
            {
                _cfg.PicDim = v;
                SaveAndApply(false);
            }));
            picCard.Child = picStack;
            _pageHost.Children.Add(picCard);

            // Glass & Motion card
            var glassCard = MakeCard();
            var glassStack = new StackPanel();
            glassStack.Children.Add(MakeSectionTitle("Liquid Glass & Motion"));
            glassStack.Children.Add(MakeSliderRow("Glass strength", _cfg.GlassStrength, 0, 100, "%", delegate(int v)
            {
                _cfg.GlassStrength = v;
                SaveAndApply(false);
            }));
            glassStack.Children.Add(MakeDivider());
            glassStack.Children.Add(MakeToggleRow("Album art colour wash", "Softly tint the island with the playing track's cover colour", _cfg.AlbumArtBackdrop, delegate(bool v)
            {
                _cfg.AlbumArtBackdrop = v;
                SaveAndApply(false);
            }));
            glassStack.Children.Add(MakeDivider());
            glassStack.Children.Add(MakeLabel("Motion speed", 12.5, true, HaloTheme.TextPrimary, 4));
            glassStack.Children.Add(MakeChoiceRow(
                new string[] { "0", "1", "2" },
                new string[] { "Relaxed", "Normal", "Quick" },
                _cfg.MotionSpeed.ToString(),
                delegate(string val)
                {
                    _cfg.MotionSpeed = int.Parse(val);
                    SaveAndApply(true);
                    RenderCurrentPage();
                }));
            glassStack.Children.Add(MakeLabel("Motion bounce", 12.5, true, HaloTheme.TextPrimary, 10));
            glassStack.Children.Add(MakeChoiceRow(
                new string[] { "0", "1", "2" },
                new string[] { "Subtle", "Normal", "Bouncy" },
                _cfg.MotionBounce.ToString(),
                delegate(string val)
                {
                    _cfg.MotionBounce = int.Parse(val);
                    SaveAndApply(true);
                    RenderCurrentPage();
                }));
            glassCard.Child = glassStack;
            _pageHost.Children.Add(glassCard);

            // Fine Sizing & Position card (mobile Halo's exact sliders!)
            var sizeCard = MakeCard();
            var sizeStack = new StackPanel();
            var sizeHeader = new Grid();
            sizeHeader.Children.Add(MakeSectionTitle("Fine sizing & position"));
            var resetBtn = MakePillButton("Reset defaults", false, delegate
            {
                _cfg.ResetLookAndSize();
                SaveAndApply(true);
                RenderCurrentPage();
            });
            resetBtn.HorizontalAlignment = HorizontalAlignment.Right;
            sizeHeader.Children.Add(resetBtn);
            sizeStack.Children.Add(sizeHeader);

            sizeStack.Children.Add(MakeSliderRow("Compact pill width", _cfg.CompactWidth, 148, 250, "px", delegate(int v)
            {
                _cfg.CompactWidth = v;
                SaveAndApply(false);
                _island.ShowPreviewCompact();
            }));
            sizeStack.Children.Add(MakeSliderRow("Compact pill height", _cfg.CompactHeight, 26, 42, "px", delegate(int v)
            {
                _cfg.CompactHeight = v;
                SaveAndApply(false);
                _island.ShowPreviewCompact();
            }));
            sizeStack.Children.Add(MakeSliderRow("Expanded card width", _cfg.ExpandedWidth, 340, 460, "px", delegate(int v)
            {
                _cfg.ExpandedWidth = v;
                SaveAndApply(false);
                _island.ShowPreviewExpanded();
            }));
            sizeStack.Children.Add(MakeSliderRow("Horizontal offset", _cfg.OffsetX, -260, 260, "px", delegate(int v)
            {
                _cfg.OffsetX = v;
                SaveAndApply(false);
                _island.ShowPreviewCompact();
            }));
            sizeStack.Children.Add(MakeSliderRow("Top margin", _cfg.OffsetY, 0, 32, "px", delegate(int v)
            {
                _cfg.OffsetY = v;
                SaveAndApply(false);
                _island.ShowPreviewCompact();
            }));
            sizeCard.Child = sizeStack;
            _pageHost.Children.Add(sizeCard);
        }

        // =====================================================================
        // Page 3: Features & Modules
        // =====================================================================
        private void BuildFeaturesPage()
        {
            AddPageHeader("Features & Modules", "Choose which live activities and desktop tools run inside Halo");

            var card = MakeCard();
            var st = new StackPanel();
            st.Children.Add(MakeToggleRow("Now Playing & Audio Visualizer", "Live Spotify, YouTube, Chrome, Edge and VLC track info, album art, and live beat bars", _cfg.ShowMedia, delegate(bool v)
            {
                _cfg.ShowMedia = v;
                SaveAndApply(false);
            }));
            st.Children.Add(MakeDivider());
            st.Children.Add(MakeToggleRow("Volume & Mute HUD", "Show a sleek compact pill whenever system volume or mute changes", _cfg.ShowVolumeHud, delegate(bool v)
            {
                _cfg.ShowVolumeHud = v;
                SaveAndApply(false);
            }));
            st.Children.Add(MakeDivider());
            st.Children.Add(MakeToggleRow("Charging & Battery Moments", "Pop out with a green bolt when plugged in, unplugged, or low on battery", _cfg.ShowBatteryPops, delegate(bool v)
            {
                _cfg.ShowBatteryPops = v;
                SaveAndApply(false);
            }));
            st.Children.Add(MakeDivider());
            st.Children.Add(MakeToggleRow("Drag & Drop File Shelf", "Drag files to the top of your screen to stash them and drag them into any app later", _cfg.ShowFileShelf, delegate(bool v)
            {
                _cfg.ShowFileShelf = v;
                SaveAndApply(false);
            }));
            st.Children.Add(MakeDivider());
            st.Children.Add(MakeToggleRow("Clipboard History", "Keep your recent copied text snippets ready for one click reuse", _cfg.ShowClipboard, delegate(bool v)
            {
                _cfg.ShowClipboard = v;
                SaveAndApply(false);
            }));
            st.Children.Add(MakeDivider());
            st.Children.Add(MakeToggleRow("System Telemetry", "Show live CPU, RAM, battery and connection readout inside the Quick Hub", _cfg.ShowSystemStats, delegate(bool v)
            {
                _cfg.ShowSystemStats = v;
                SaveAndApply(false);
            }));
            card.Child = st;
            _pageHost.Children.Add(card);
        }

        // =====================================================================
        // Page 4: Updates
        // =====================================================================
        private void BuildUpdatesPage()
        {
            AddPageHeader("Updates", "Check GitHub Releases for the latest Halo PC build");

            var card = MakeCard();
            var st = new StackPanel();
            st.Children.Add(MakeLabel("Installed version: v" + HaloTheme.AppVersion, 14, true, HaloTheme.Ink));
            st.Children.Add(MakeLabel(_updateStatus, 12.5, false, HaloTheme.TextSecondary, 4));

            if (_latestRelease != null && !string.IsNullOrWhiteSpace(_latestRelease.Tag))
            {
                var relBox = new Border();
                relBox.CornerRadius = new CornerRadius(12);
                relBox.Background = HaloTheme.Brush(Color.FromArgb(20, 255, 255, 255));
                relBox.Padding = new Thickness(12);
                relBox.Margin = new Thickness(0, 12, 0, 0);
                var rs = new StackPanel();
                rs.Children.Add(MakeLabel("Latest release: " + _latestRelease.Tag, 13, true, HaloTheme.Ink));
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
                track.Height = 7;
                track.CornerRadius = new CornerRadius(3.5);
                track.Background = HaloTheme.Brush(Color.FromArgb(35, 255, 255, 255));
                track.Margin = new Thickness(0, 14, 0, 0);
                var fill = new Border();
                fill.Height = 7;
                fill.CornerRadius = new CornerRadius(3.5);
                fill.Background = HaloTheme.Brush(HaloTheme.Green);
                fill.HorizontalAlignment = HorizontalAlignment.Left;
                fill.Width = 420.0 * Math.Max(0, Math.Min(100, _downloadPct)) / 100.0;
                track.Child = fill;
                st.Children.Add(track);
            }

            var btnRow = new StackPanel();
            btnRow.Orientation = Orientation.Horizontal;
            btnRow.Margin = new Thickness(0, 16, 0, 0);

            var checkBtn = MakePillButton(_checkingUpdate ? "Checking..." : "Check for updates", true, delegate
            {
                if (!_checkingUpdate && !_downloadingUpdate) RunUpdateCheck();
            });
            btnRow.Children.Add(checkBtn);

            if (_latestRelease != null && !string.IsNullOrWhiteSpace(_latestRelease.ExeUrl) && !_downloadingUpdate)
            {
                var dlBtn = MakePillButton("Download & Install HaloPC.exe", false, delegate
                {
                    RunUpdateDownload();
                });
                dlBtn.Margin = new Thickness(8, 0, 0, 0);
                btnRow.Children.Add(dlBtn);
            }

            var openRel = MakePillButton("Open GitHub Releases", false, delegate
            {
                OpenUrl(HaloTheme.RepoUrl + "/releases/latest");
            });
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
            var rel = await HaloUpdater.CheckLatestAsync();
            _checkingUpdate = false;
            if (rel == null || string.IsNullOrWhiteSpace(rel.Tag))
            {
                _updateStatus = "Could not reach GitHub. Check your internet connection.";
            }
            else
            {
                _latestRelease = rel;
                _updateStatus = !string.IsNullOrWhiteSpace(rel.ExeUrl)
                    ? ("Found " + rel.Tag + " with HaloPC.exe ready to install.")
                    : ("Found " + rel.Tag + " on GitHub Releases.");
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
                "Halo brings mobile Halo's closed form spring physics, Liquid Glass visuals, custom wallpapers, live media controls, File Shelf, and system moments natively to Windows.",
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
        // UI Primitives (Exact Mobile Halo Black-on-Black One UI Design)
        // =====================================================================

        private void SaveAndApply(bool replay)
        {
            _cfg.Save();
            _island.ApplyConfig(_cfg, replay);
        }

        private string DescribeTrigger(string mode)
        {
            if (mode == "Wiggle") return "Hidden until you wiggle your cursor left and right at the top of your screen.";
            if (mode == "Hover") return "Hidden until your cursor touches the top center edge of your monitor.";
            if (mode == "Smart") return "Hidden when idle, pops out automatically when music plays or you wiggle at the top.";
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
            b.BorderBrush = HaloTheme.Brush(HaloTheme.StrokeHairline);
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
            b.Background = HaloTheme.Brush(Color.FromArgb(18, 255, 255, 255));
            b.Margin = new Thickness(0, 12, 0, 12);
            return b;
        }

        private Border MakePillButton(string label, bool primary, Action onClick)
        {
            var b = new Border();
            b.CornerRadius = new CornerRadius(16);
            b.Background = HaloTheme.Brush(primary ? HaloTheme.Ink : HaloTheme.ClearBg);
            b.Padding = new Thickness(14, 8, 14, 8);
            b.Cursor = Cursors.Hand;
            var tb = new TextBlock();
            tb.Text = label;
            tb.FontFamily = new FontFamily("Segoe UI Semibold");
            tb.FontSize = 12;
            tb.Foreground = HaloTheme.Brush(primary ? HaloTheme.Black : HaloTheme.Ink);
            tb.HorizontalAlignment = HorizontalAlignment.Center;
            b.Child = tb;
            b.MouseEnter += delegate { b.Opacity = 0.86; };
            b.MouseLeave += delegate { b.Opacity = 1.0; };
            b.MouseLeftButtonDown += delegate(object s, MouseButtonEventArgs e)
            {
                if (onClick != null) onClick();
                e.Handled = true;
            };
            return b;
        }

        private Border MakeTitleBtn(string text, Action onClick)
        {
            var b = new Border();
            b.CornerRadius = new CornerRadius(12);
            b.Background = HaloTheme.Brush(HaloTheme.ClearBg);
            b.Padding = new Thickness(10, 5, 10, 5);
            b.Cursor = Cursors.Hand;
            var tb = new TextBlock();
            tb.Text = text;
            tb.FontFamily = new FontFamily("Segoe UI Semibold");
            tb.FontSize = 11.5;
            tb.Foreground = HaloTheme.Brush(HaloTheme.White70);
            b.Child = tb;
            b.MouseEnter += delegate { b.Background = HaloTheme.Brush(HaloTheme.ClearHover); };
            b.MouseLeave += delegate { b.Background = HaloTheme.Brush(HaloTheme.ClearBg); };
            b.MouseLeftButtonDown += delegate(object s, MouseButtonEventArgs e)
            {
                if (onClick != null) onClick();
                e.Handled = true;
            };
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
            track.Width = 42;
            track.Height = 24;
            track.CornerRadius = new CornerRadius(12);
            track.VerticalAlignment = VerticalAlignment.Center;
            track.Cursor = Cursors.Hand;

            var knob = new Border();
            knob.Width = 18;
            knob.Height = 18;
            knob.CornerRadius = new CornerRadius(9);
            knob.Margin = new Thickness(3);
            track.Child = knob;

            Action paint = delegate
            {
                track.Background = HaloTheme.Brush(state ? HaloTheme.Ink : Color.FromArgb(42, 255, 255, 255));
                knob.Background = HaloTheme.Brush(state ? HaloTheme.Black : HaloTheme.Ink);
                knob.HorizontalAlignment = state ? HorizontalAlignment.Right : HorizontalAlignment.Left;
            };
            paint();

            track.MouseLeftButtonDown += delegate(object sender, MouseButtonEventArgs e)
            {
                state = !state;
                paint();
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
                b.CornerRadius = new CornerRadius(13);
                b.Background = HaloTheme.Brush(picked ? HaloTheme.Ink : HaloTheme.ClearBg);
                b.Padding = new Thickness(10, 8, 10, 8);
                b.Cursor = Cursors.Hand;

                var tb = new TextBlock();
                tb.Text = labels[i];
                tb.FontFamily = new FontFamily("Segoe UI Semibold");
                tb.FontSize = 12;
                tb.Foreground = HaloTheme.Brush(picked ? HaloTheme.Black : HaloTheme.White70);
                tb.HorizontalAlignment = HorizontalAlignment.Center;
                b.Child = tb;

                b.MouseLeftButtonDown += delegate(object s, MouseButtonEventArgs e)
                {
                    if (onPick != null) onPick(val);
                    e.Handled = true;
                };
                Grid.SetColumn(b, i * 2);
                g.Children.Add(b);
            }
            return g;
        }

        private UIElement MakeSliderRow(string title, int initial, int min, int max, string unit, Action<int> onChanged)
        {
            var sp = new StackPanel();
            sp.Margin = new Thickness(0, 6, 0, 6);

            var top = new Grid();
            top.Children.Add(MakeLabel(title, 12.5, true, HaloTheme.TextPrimary));
            var valTb = MakeLabel(initial + unit, 12, true, HaloTheme.White70);
            valTb.HorizontalAlignment = HorizontalAlignment.Right;
            top.Children.Add(valTb);
            sp.Children.Add(top);

            var sl = new Slider();
            sl.Minimum = min;
            sl.Maximum = max;
            sl.Value = initial;
            sl.IsSnapToTickEnabled = true;
            sl.TickFrequency = 1;
            sl.Margin = new Thickness(0, 6, 0, 0);
            sl.ValueChanged += delegate(object s, RoutedPropertyChangedEventArgs<double> e)
            {
                int v = (int)Math.Round(e.NewValue);
                valTb.Text = v + unit;
                if (onChanged != null) onChanged(v);
            };
            sp.Children.Add(sl);
            return sp;
        }

        private static void OpenUrl(string url)
        {
            try { Process.Start(new ProcessStartInfo(url) { UseShellExecute = true }); } catch { }
        }
    }
}
