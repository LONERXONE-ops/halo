using System;
using System.Collections.Generic;
using System.Collections.Specialized;
using System.Diagnostics;
using System.IO;
using System.Runtime.InteropServices;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using System.Windows.Interop;
using System.Windows.Media;
using System.Windows.Media.Animation;
using System.Windows.Media.Imaging;
using System.Windows.Shapes;
using System.Windows.Threading;
using Forms = System.Windows.Forms;

namespace HaloPC
{
    public sealed class IslandWindow : Window
    {
        public enum IslandMode { Hidden, Compact, HudPop, Expanded }
        public enum ActiveTab { Media, Shelf, Hub, Clip }

        private HaloConfig _cfg;
        private readonly MediaMonitor _media;
        private readonly AudioController _audio;
        private readonly SystemTelemetry _telemetry;
        private readonly Action _openSettings;

        // Window chrome & exact mobile Halo backdrop layers
        private readonly Grid _canvasHost;
        private readonly Border _shell;
        private readonly Border _shellFill;
        private readonly ScaleTransform _liquidScale;
        private readonly TranslateTransform _shellTranslate;
        private readonly Grid _shellGrid;
        private readonly Image _wallpaperImg;
        private readonly Border _wallpaperDim;
        private readonly Image _coverBlurImg;
        private readonly Border _coverWash;
        private readonly AmbientWaveCanvas _ambientWaves;
        private readonly Border _glassSheen;
        private readonly Border _glassRim;
        private readonly Grid _contentHost;
        private readonly Border _cameraGuideOverlay;

        // Compact pill views
        private readonly Grid _compactView;
        private readonly Image _compactArt;
        private readonly Border _compactArtWrap;
        private readonly Ellipse _compactDot;
        private readonly TextBlock _compactClock;
        private readonly Ellipse _privacyDot;
        private readonly StackPanel _compactWave;
        private readonly Rectangle[] _compactBars = new Rectangle[4];
        private readonly TextBlock _compactRightText;
        private readonly ContentControl _compactRightIcon;

        // HUD Pop view
        private readonly Grid _hudView;
        private readonly ContentControl _hudIcon;
        private readonly Border _hudBarTrack;
        private readonly Border _hudBarFill;
        private readonly TextBlock _hudLabel;

        // Expanded card + compact expandable section selector
        private readonly Grid _expandedView;
        private readonly Border _selectorShell;
        private readonly StackPanel _selectorCollapsed;
        private readonly ContentControl _selectorCurIcon;
        private readonly TextBlock _selectorCurLabel;
        private TextBlock _selectorChev;
        private readonly StackPanel _selectorExpanded;
        private readonly Border[] _selectorItems = new Border[4];
        private readonly TextBlock _headerRightBadge;
        private readonly Border _pinBtn;
        private readonly Grid _tabBodyHost;
        private bool _selectorOpen = false;
        private readonly List<Border> _glassSurfaces = new List<Border>();

        // Section 0: Exact Mobile Halo Music Player
        private readonly Grid _mediaTab;
        private Border _mediaArtBox;
        private Border _playBtn;
        private readonly Image _mediaArt;
        private readonly Border _mediaArtPlaceholder;
        private readonly TextBlock _mediaTitle;
        private readonly TextBlock _mediaArtist;
        private readonly StackPanel _mediaWave;
        private readonly Rectangle[] _mediaBars = new Rectangle[4];
        private readonly ContentControl _playIconHost;
        private readonly WavyScrubber _wavyScrubber;
        private readonly TextBlock _mediaElapsedText;
        private readonly TextBlock _mediaRemainText;

        // Section 1: Redesigned File Shelf
        private readonly Grid _shelfTab;
        private readonly Border _shelfDeck;
        private readonly WrapPanel _shelfWrap;
        private readonly StackPanel _shelfEmptyHint;
        private readonly TextBlock _shelfCountText;
        private readonly List<string> _shelfFiles = new List<string>();

        // Section 2: Redesigned Mobile Halo One UI Hub (Big Clock + Date/Status + Round 44px Control Circles!)
        private readonly Grid _hubTab;
        private readonly TextBlock _hubBigClock;
        private readonly TextBlock _hubDateText;
        private readonly TextBlock _hubSubStats;
        private readonly Border _hubTimerCircle;
        private readonly TextBlock _hubTimerLabel;
        private readonly ContentControl _hubTimerIcon;
        private readonly Border _hubMuteCircle;
        private readonly TextBlock _hubMuteLabel;
        private readonly ContentControl _hubMuteIcon;

        // Section 3: Rich Clipboard Vault (Images, Screenshots, Files, Links, Text + Windows History)
        private readonly Grid _clipTab;
        private readonly StackPanel _clipList;
        private readonly ClipboardVault _clipVault = new ClipboardVault();

        // Exact closed-form springs (width, height, cornerRadius, slideY, scale, alpha, coverFadeMix)
        private readonly Spring _spW = new Spring(124.0, 0.25);
        private readonly Spring _spH = new Spring(28.0, 0.25);
        private readonly Spring _spR = new Spring(14.0, 0.2);
        private readonly Spring _spY = new Spring(-10.0, 0.15);
        private readonly Spring _spScale = new Spring(0.78, 0.002);
        private readonly Spring _spAlpha = new Spring(0.0, 0.004);
        private readonly Spring _spCoverMix = new Spring(0.0, 0.005); // exact mobile Halo springs[11] cover fade-in!

        private double _startW = 124.0;
        private double _startH = 28.0;
        private UIElement _pendingRevealView = null;
        private UIElement _activeVisibleView = null;

        private IslandMode _mode = IslandMode.Hidden;
        private ActiveTab _tab = ActiveTab.Media;
        private bool _pinned = false;
        private bool _cameraGuideActive = false;
        private bool _isPointerInside = false;
        private bool _draggingFileOver = false;
        private bool _clickThrough = false;
        private IntPtr _hwnd = IntPtr.Zero;

        private long _lastRenderTicks = 0;
        private long _revealUntilMs = 0;
        private long _hudUntilMs = 0;
        private long _hoverStartMs = 0;
        private Point _hoverStartCursor = new Point(0, 0);
        private long _pointerEnterMs = 0;
        private long _edgeDwellStartMs = 0;
        private long _leaveStartMs = 0;
        private long _timerEndMs = 0;
        private long _lastTopmostMs = 0;
        private long _modeEnteredMs = 0;
        private long _ignoreClicksUntilMs = 0;

        // Hardware trackers
        private int _lastVolume = -1;
        private bool _lastMuted = false;
        private bool _lastCharging = false;
        private bool _batteryInit = false;
        private int _lastBatteryPct = 100;
        private CameraStatus _camStatus = new CameraStatus();
        private bool _prevCamInUse = false;
        private bool _prevMusicPlaying = false;
        private string _prevMusicTrackKey = "";
        private double _wavePhase = 0.0;
        private string _loadedWallpaperPath = "";
        private BitmapSource _boundBlurCover = null;
        private Point _shelfDragStart;
        private string _shelfDragFile;

        private readonly DispatcherTimer _wiggleTimer; // 120Hz (8ms)
        private readonly DispatcherTimer _fastTimer;   // 30Hz
        private readonly DispatcherTimer _slowTimer;   // 1Hz

        public IslandWindow(HaloConfig cfg, MediaMonitor media, AudioController audio, SystemTelemetry telemetry, Action openSettings)
        {
            _cfg = cfg;
            _media = media;
            _audio = audio;
            _telemetry = telemetry;
            _openSettings = openSettings;

            WindowStyle = WindowStyle.None;
            AllowsTransparency = true;
            Background = Brushes.Transparent;
            Topmost = true;
            ShowInTaskbar = false;
            ShowActivated = false;
            ResizeMode = ResizeMode.NoResize;
            AllowDrop = true;

            Width = 540;
            Height = 330;

            _canvasHost = new Grid();
            _canvasHost.Background = Brushes.Transparent;

            _liquidScale = new ScaleTransform(1.0, 1.0);
            _shellTranslate = new TranslateTransform(0.0, 0.0);
            var shellTg = new TransformGroup();
            shellTg.Children.Add(_liquidScale);
            shellTg.Children.Add(_shellTranslate);
            _shell = new Border();
            _shell.HorizontalAlignment = HorizontalAlignment.Center;
            _shell.VerticalAlignment = VerticalAlignment.Top;
            _shell.RenderTransformOrigin = new Point(0.5, 0.0);
            _shell.RenderTransform = shellTg;
            // Outer shell is ALWAYS Transparent; actual fill lives INSIDE _shellGrid.Clip.
            // NEVER attach WPF DropShadowEffect / ShaderEffect under SoftwareOnly on high-DPI (125%/150%):
            // .NET 4.8 WARP renders DropShadowEffect as an oversized 1.5x solid black box and crops the child to 66%!
            _shell.Background = Brushes.Transparent;
            _shell.CornerRadius = new CornerRadius(15);
            _shell.SnapsToDevicePixels = true;

            _shellGrid = new Grid();
            _shellGrid.ClipToBounds = true;

            // Layer 0: Base Island Fill (clipped cleanly inside _shellGrid.Clip!)
            _shellFill = new Border();
            _shellFill.Background = HaloTheme.Brush(HaloTheme.Black);
            _shellFill.IsHitTestVisible = false;
            _shellGrid.Children.Add(_shellFill);

            // Layer 1: Custom Island Wallpaper (100% edge-to-edge in BOTH Floating & Notch!)
            _wallpaperImg = new Image();
            _wallpaperImg.Stretch = Stretch.UniformToFill;
            _wallpaperImg.Visibility = Visibility.Collapsed;
            _wallpaperImg.IsHitTestVisible = false;
            _shellGrid.Children.Add(_wallpaperImg);

            // Layer 2: Wallpaper Dim Scrim
            _wallpaperDim = new Border();
            _wallpaperDim.Background = HaloTheme.Brush(Color.FromArgb(115, 0, 0, 0));
            _wallpaperDim.Visibility = Visibility.Collapsed;
            _wallpaperDim.IsHitTestVisible = false;
            _shellGrid.Children.Add(_wallpaperDim);

            // Layer 3: Exact Mobile Halo Blurred Album Cover Wash (cross-fades calmly in on _spCoverMix!)
            _coverBlurImg = new Image();
            _coverBlurImg.Stretch = Stretch.UniformToFill;
            _coverBlurImg.Opacity = 0.0;
            _coverBlurImg.IsHitTestVisible = false;
            _shellGrid.Children.Add(_coverBlurImg);

            _coverWash = new Border();
            _coverWash.Opacity = 0.0;
            _coverWash.IsHitTestVisible = false;
            _shellGrid.Children.Add(_coverWash);

            // Layer 4: Exact Mobile Halo Bottom Ambient Waves (moves with live Windows audio peaks!)
            _ambientWaves = new AmbientWaveCanvas();
            _ambientWaves.Height = 84;
            _ambientWaves.VerticalAlignment = VerticalAlignment.Bottom;
            _ambientWaves.Opacity = 0.0;
            _shellGrid.Children.Add(_ambientWaves);

            // Layer 5: Liquid Glass Top Sheen (controlled by LiquidGlass toggle)
            _glassSheen = new Border();
            _glassSheen.IsHitTestVisible = false;
            _glassSheen.Background = new LinearGradientBrush(
                new GradientStopCollection
                {
                    new GradientStop(Color.FromArgb(52, 255, 255, 255), 0.0),
                    new GradientStop(Color.FromArgb(10, 255, 255, 255), 0.34),
                    new GradientStop(Color.FromArgb(0, 255, 255, 255), 0.65)
                },
                new Point(0.5, 0.0),
                new Point(0.5, 1.0));
            _shellGrid.Children.Add(_glassSheen);

            // Layer 6: Foreground Content
            _contentHost = new Grid();
            _shellGrid.Children.Add(_contentHost);

            // Layer 7: Camera Alignment Guide
            _cameraGuideOverlay = BuildCameraGuideOverlay();
            _shellGrid.Children.Add(_cameraGuideOverlay);

            // Layer 8: Liquid Glass Specular Rim / Hairline
            _glassRim = new Border();
            _glassRim.IsHitTestVisible = false;
            _glassRim.BorderThickness = new Thickness(1.0);
            _shellGrid.Children.Add(_glassRim);

            _shell.Child = _shellGrid;
            _canvasHost.Children.Add(_shell);
            Content = _canvasHost;

            // Build all views
            _compactView = BuildCompactView(out _compactArt, out _compactArtWrap, out _compactDot, out _compactClock, out _privacyDot, out _compactWave, out _compactRightText, out _compactRightIcon);
            _hudView = BuildHudView(out _hudIcon, out _hudBarTrack, out _hudBarFill, out _hudLabel);
            _expandedView = BuildExpandedView(
                out _selectorShell, out _selectorCollapsed, out _selectorCurIcon, out _selectorCurLabel, out _selectorExpanded,
                out _headerRightBadge, out _pinBtn, out _tabBodyHost,
                out _mediaTab, out _mediaArt, out _mediaArtPlaceholder, out _mediaTitle, out _mediaArtist, out _mediaWave, out _playIconHost, out _wavyScrubber, out _mediaElapsedText, out _mediaRemainText,
                out _shelfTab, out _shelfDeck, out _shelfWrap, out _shelfEmptyHint, out _shelfCountText,
                out _hubTab, out _hubBigClock, out _hubDateText, out _hubSubStats, out _hubTimerCircle, out _hubTimerLabel, out _hubTimerIcon, out _hubMuteCircle, out _hubMuteLabel, out _hubMuteIcon,
                out _clipTab, out _clipList);

            _contentHost.Children.Add(_compactView);
            _contentHost.Children.Add(_hudView);
            _contentHost.Children.Add(_expandedView);

            _shell.MouseEnter += delegate
            {
                _isPointerInside = true;
                long now = Environment.TickCount;
                _pointerEnterMs = now;
                _hoverStartMs = now;
                _hoverStartCursor = SystemTelemetry.GetCursorScreenPixels();
                _leaveStartMs = 0;
            };
            _shell.MouseLeave += delegate
            {
                _isPointerInside = false;
                _hoverStartMs = 0;
                _leaveStartMs = Environment.TickCount;
                SetSelectorExpanded(false);
            };
            _shell.MouseLeftButtonDown += delegate(object s, MouseButtonEventArgs e)
            {
                if (_mode == IslandMode.Compact || _mode == IslandMode.HudPop)
                {
                    // Guard against accidental tap-through onto expanded controls right after opening!
                    _ignoreClicksUntilMs = Environment.TickCount + 240;
                    SetMode(IslandMode.Expanded);
                    e.Handled = true;
                }
            };
            _shell.MouseWheel += OnIslandMouseWheel;

            DragEnter += OnIslandDragEnter;
            DragOver += OnIslandDragOver;
            DragLeave += OnIslandDragLeave;
            Drop += OnIslandDrop;

            SourceInitialized += delegate
            {
                _hwnd = new WindowInteropHelper(this).Handle;
                int ex = GetWindowLong(_hwnd, -20);
                // Preserve WS_EX_LAYERED (0x00080000) + TOOLWINDOW | NOACTIVATE | TOPMOST
                SetWindowLong(_hwnd, -20, ex | 0x00080000 | 0x00000080 | 0x08000000 | 0x00000008);
                SystemTelemetry.EnsureTopmost(_hwnd);

                // Force SoftwareOnly layered rendering on this window so D3D9 GPU resets can NEVER turn transparent pixels black!
                try
                {
                    var src = HwndSource.FromHwnd(_hwnd);
                    if (src != null)
                    {
                        if (src.CompositionTarget != null) src.CompositionTarget.RenderMode = RenderMode.SoftwareOnly;
                        src.AddHook(WndProcHook);
                    }
                    RegisterHotKey(_hwnd, HOTKEY_ID, MOD_ALT, VK_H);
                }
                catch { }

                PositionWindowOnMonitor();
                ApplyVisualConfig();
                if (_cfg.TriggerMode == "Always")
                {
                    SetMode(IslandMode.Compact);
                }
                else
                {
                    SnapHidden();
                }
            };

            Closed += delegate
            {
                try { if (_hwnd != IntPtr.Zero) UnregisterHotKey(_hwnd, HOTKEY_ID); } catch { }
            };

            CompositionTarget.Rendering += OnRenderFrame;

            _wiggleTimer = new DispatcherTimer(DispatcherPriority.Input);
            _wiggleTimer.Interval = TimeSpan.FromMilliseconds(8);
            _wiggleTimer.Tick += OnWiggleTick;
            _wiggleTimer.Start();

            _fastTimer = new DispatcherTimer();
            _fastTimer.Interval = TimeSpan.FromMilliseconds(16);
            _fastTimer.Tick += OnFastTick;
            _fastTimer.Start();

            _slowTimer = new DispatcherTimer();
            _slowTimer.Interval = TimeSpan.FromMilliseconds(500);
            _slowTimer.Tick += OnSlowTick;
            _slowTimer.Start();

            Loaded += async delegate
            {
                PollSlowNow();
                if (_cfg.ShowClipboard && await _clipVault.SeedFromWindowsHistoryAsync())
                {
                    Dispatcher.BeginInvoke(new Action(delegate { RefreshClipUI(); }));
                }
            };
        }

        private bool IsClickGuarded()
        {
            return Environment.TickCount < _ignoreClicksUntilMs;
        }

        public void ApplyConfig(HaloConfig cfg, bool replayMotion)
        {
            _cfg = cfg;
            EnsureSoftwareTransparencyGuardrail();
            SyncWindowBoundsForMode(_mode, true);
            ApplyVisualConfig();
            ApplyShellFrame();

            if (replayMotion)
            {
                if (_mode == IslandMode.Hidden)
                {
                    RevealFor(3200);
                    SetMode(IslandMode.Compact);
                }
                else
                {
                    _spW.Kick(130);
                    _spH.Kick(-55);
                    UpdateSpringTargets(true);
                }
            }
            else if (_cfg.TriggerMode == "Always" && _mode == IslandMode.Hidden)
            {
                SetMode(IslandMode.Compact);
            }
            else if (_cfg.TriggerMode == "Wiggle" && _mode == IslandMode.Compact && !_pinned && !_cameraGuideActive && Environment.TickCount > _revealUntilMs)
            {
                SetMode(IslandMode.Hidden);
            }
            else
            {
                UpdateSpringTargets(true);
            }
        }

        public void SetCameraCalibrationMode(bool active)
        {
            _cameraGuideActive = active;
            _cameraGuideOverlay.Visibility = active ? Visibility.Visible : Visibility.Collapsed;
            if (active)
            {
                RevealFor(12000);
                SetMode(IslandMode.Compact);
                PositionWindowOnMonitor();
            }
        }

        public void RecoverAfterSystemChange()
        {
            try
            {
                EnsureSoftwareTransparencyGuardrail();
                SyncWindowBoundsForMode(_mode, true);
                ApplyVisualConfig();
                ApplyShellFrame();
                if (_mode != IslandMode.Hidden)
                {
                    if (Visibility != Visibility.Visible) Visibility = Visibility.Visible;
                    SystemTelemetry.EnsureTopmost(_hwnd);
                }
                else
                {
                    if (Visibility != Visibility.Hidden) Visibility = Visibility.Hidden;
                }
                if (!_wiggleTimer.IsEnabled) _wiggleTimer.Start();
                if (!_fastTimer.IsEnabled) _fastTimer.Start();
                if (!_slowTimer.IsEnabled) _slowTimer.Start();
            }
            catch (Exception ex)
            {
                Program.LogGuardrail("RecoverAfterSystemChange", ex);
            }
        }

        private void EnsureSoftwareTransparencyGuardrail()
        {
            try
            {
                if (Background != Brushes.Transparent) Background = Brushes.Transparent;
                if (_canvasHost != null && _canvasHost.Background != Brushes.Transparent) _canvasHost.Background = Brushes.Transparent;
                if (_hwnd != IntPtr.Zero)
                {
                    var src = HwndSource.FromHwnd(_hwnd);
                    if (src != null && src.CompositionTarget != null && src.CompositionTarget.RenderMode != RenderMode.SoftwareOnly)
                    {
                        src.CompositionTarget.RenderMode = RenderMode.SoftwareOnly;
                    }
                }
            }
            catch { }
        }

        private void SyncWindowBoundsForMode(IslandMode targetMode, bool allowShrink)
        {
            try
            {
                // Keep ONE stable, fixed window size (transparent SoftwareOnly pixels cost nothing and never turn black)
                // so changing modes NEVER triggers a Win32 resize/reposition flash!
                double topOff = _cfg.IslandStyle == "Notch" ? 0.0 : _cfg.OffsetY;
                double nextW = Math.Max(460.0, _cfg.ExpandedWidth + 76.0);
                double nextH = Math.Ceiling(280.0 + topOff + 56.0);
                bool changed = false;
                if (Math.Abs(Width - nextW) > 1.0)
                {
                    Width = nextW;
                    changed = true;
                }
                if (Math.Abs(Height - nextH) > 1.0)
                {
                    Height = nextH;
                    changed = true;
                }
                if (changed || allowShrink) PositionWindowOnMonitor();
            }
            catch { }
        }

        public void ShowPreviewCompact()
        {
            RevealFor(4500);
            SetMode(IslandMode.Compact);
        }

        public void ShowPreviewExpanded()
        {
            RevealFor(8000);
            SetMode(IslandMode.Expanded);
        }

        public void ShowSavedPop(string label)
        {
            ShowHudMoment(HaloTheme.IcCheck, HaloTheme.Green, label, -1, 2000);
        }

        public void ToggleVisibleManual()
        {
            if (_mode == IslandMode.Hidden)
            {
                RevealFor(Math.Max(5000, _cfg.AutoHideSeconds * 1000));
                SetMode(IslandMode.Compact);
            }
            else
            {
                _pinned = false;
                _cameraGuideActive = false;
                _cameraGuideOverlay.Visibility = Visibility.Collapsed;
                UpdatePinVisual();
                SetMode(IslandMode.Hidden);
            }
        }

        private void RevealFor(int ms)
        {
            long until = Environment.TickCount + ms;
            if (until > _revealUntilMs) _revealUntilMs = until;
        }

        private int EffectiveOffsetX()
        {
            if (!_cfg.CameraDetectAlign) return _cfg.OffsetX;
            var mon = SystemTelemetry.GetMonitor(_cfg.MonitorIndex);
            double monDipW = mon.Bounds.Width / GetDpiX();
            if (_cfg.CameraPosition == "Left") return -(int)(monDipW * 0.28);
            if (_cfg.CameraPosition == "Right") return (int)(monDipW * 0.28);
            if (_cfg.CameraPosition == "Center") return 0;
            return _cfg.OffsetX;
        }

        private double GetDpiX()
        {
            try
            {
                double sw = SystemParameters.PrimaryScreenWidth;
                double bw = Forms.Screen.PrimaryScreen.Bounds.Width;
                if (sw > 100.0 && bw > 100.0) return bw / sw;
            }
            catch { }
            return 1.0;
        }

        private double GetDpiY()
        {
            try
            {
                double sh = SystemParameters.PrimaryScreenHeight;
                double bh = Forms.Screen.PrimaryScreen.Bounds.Height;
                if (sh > 100.0 && bh > 100.0) return bh / sh;
            }
            catch { }
            return 1.0;
        }

        private void PositionWindowOnMonitor()
        {
            var mon = SystemTelemetry.GetMonitor(_cfg.MonitorIndex);
            var b = mon.Bounds;
            double dpiX = GetDpiX();
            double dpiY = GetDpiY();
            double monLeft = b.Left / dpiX;
            double monTop = b.Top / dpiY;
            double monW = b.Width / dpiX;

            Left = monLeft + (monW - Width) / 2.0 + EffectiveOffsetX();
            Top = monTop;
        }

        private Brush SurfaceFillBrush()
        {
            if (_cfg.LiquidGlass)
                return HaloTheme.Brush(Color.FromArgb(34, 255, 255, 255));
            return HaloTheme.Brush(HaloTheme.TileIdle);
        }

        private Brush SurfaceHoverBrush()
        {
            if (_cfg.LiquidGlass)
                return HaloTheme.Brush(Color.FromArgb(58, 255, 255, 255));
            return HaloTheme.Brush(HaloTheme.TileHover);
        }

        private Brush SurfaceBorderBrush()
        {
            if (_cfg.LiquidGlass)
                return HaloTheme.Brush(Color.FromArgb(46, 255, 255, 255));
            return HaloTheme.Brush(HaloTheme.SubtleBorder);
        }

        private void ApplyVisualConfig()
        {
            bool hasWallpaper = false;
            if (!string.IsNullOrWhiteSpace(_cfg.IslandPicPath) && File.Exists(_cfg.IslandPicPath))
            {
                if (_loadedWallpaperPath != _cfg.IslandPicPath)
                {
                    try
                    {
                        var bi = new BitmapImage();
                        bi.BeginInit();
                        bi.CacheOption = BitmapCacheOption.OnLoad;
                        bi.DecodePixelWidth = 640;
                        bi.UriSource = new Uri(_cfg.IslandPicPath, UriKind.Absolute);
                        bi.EndInit();
                        bi.Freeze();
                        _wallpaperImg.Source = bi;
                        _loadedWallpaperPath = _cfg.IslandPicPath;
                    }
                    catch
                    {
                        _wallpaperImg.Source = null;
                        _loadedWallpaperPath = "";
                    }
                }
                hasWallpaper = _wallpaperImg.Source != null;
                _wallpaperImg.Visibility = hasWallpaper ? Visibility.Visible : Visibility.Collapsed;
                _wallpaperDim.Visibility = hasWallpaper ? Visibility.Visible : Visibility.Collapsed;
            }
            else
            {
                _loadedWallpaperPath = "";
                _wallpaperImg.Source = null;
                _wallpaperImg.Visibility = Visibility.Collapsed;
                _wallpaperDim.Visibility = Visibility.Collapsed;
            }

            if (_cfg.LiquidGlass)
            {
                double g = Math.Max(0.0, Math.Min(1.0, _cfg.GlassStrength / 100.0));
                byte fillA = hasWallpaper ? (byte)255 : (byte)(255 - (int)(66 * g));
                byte tint = (byte)(10 * g);
                _shellFill.Background = HaloTheme.Brush(Color.FromArgb(fillA, tint, tint, (byte)(tint + 4 * g)));
                _glassSheen.Visibility = Visibility.Visible;
                _glassSheen.Opacity = 0.25 + g * 0.75;
                _glassRim.BorderBrush = new LinearGradientBrush(
                    new GradientStopCollection
                    {
                        new GradientStop(Color.FromArgb((byte)(90 + 95 * g), 255, 255, 255), 0.0),
                        new GradientStop(Color.FromArgb((byte)(22 + 26 * g), 255, 255, 255), 0.45),
                        new GradientStop(Color.FromArgb((byte)(48 + 44 * g), 255, 255, 255), 1.0)
                    },
                    new Point(0.0, 0.0),
                    new Point(1.0, 1.0));
            }
            else
            {
                _shellFill.Background = HaloTheme.Brush(HaloTheme.Black);
                _glassSheen.Visibility = Visibility.Collapsed;
                _glassRim.BorderBrush = HaloTheme.Brush(HaloTheme.IslandEdge);
            }

            Brush fill = SurfaceFillBrush();
            Brush border = SurfaceBorderBrush();
            for (int i = 0; i < _glassSurfaces.Count; i++)
            {
                var surf = _glassSurfaces[i];
                if (surf == null) continue;
                if (surf == _hubTimerCircle && _timerEndMs > 0) continue;
                if (surf == _hubMuteCircle && _lastMuted) continue;
                surf.Background = fill;
                surf.BorderBrush = border;
                surf.BorderThickness = new Thickness(_cfg.LiquidGlass ? 0.85 : 0.0);
            }

            RefreshShelfUI();
            RefreshClipUI();
            AdaptCompactLayout();
            AdaptExpandedLayout();
            ApplyFeatureTabs();
            UpdateCoverFadeTarget();
        }

        private void AdaptCompactLayout()
        {
            if (_compactView == null) return;
            double w = _cfg.CompactWidth;
            double h = _cfg.CompactHeight;

            // Smoothly scale horizontal padding, circular art, and typography to match user's compact pill size
            double padL = Math.Max(5.0, Math.Min(12.0, (w - 92.0) * 0.11 + 5.0));
            double padR = padL + 1.0;
            _compactView.Margin = new Thickness(padL, 0, padR, 0);

            double artD = Math.Max(14.0, Math.Min(24.0, h - 9.0));
            _compactArtWrap.Width = artD;
            _compactArtWrap.Height = artD;
            _compactArtWrap.CornerRadius = new CornerRadius(artD / 2.0);
            _compactArtWrap.Clip = new EllipseGeometry(new Point(artD / 2.0, artD / 2.0), artD / 2.0, artD / 2.0);

            double clockSz = Math.Max(10.2, Math.Min(13.2, 10.2 + (h - 24.0) * 0.20 + (w - 104.0) * 0.008));
            double rightSz = Math.Max(9.8, Math.Min(12.2, clockSz - 0.6));
            _compactClock.FontSize = clockSz;
            _compactRightText.FontSize = rightSz;

            double dotD = h <= 26 ? 4.2 : 5.0;
            _compactDot.Width = dotD;
            _compactDot.Height = dotD;
            _compactDot.Margin = new Thickness(0, 0, w <= 116 ? 3.5 : 5.0, 0);
            // Hide decorative idle green dot only when pill is ultra-narrow so clock & battery never collide
            bool playing = _cfg.ShowMedia && _media.Current != null && _media.Current.IsPlaying;
            if (!playing)
            {
                _compactDot.Visibility = w < 112 ? Visibility.Collapsed : Visibility.Visible;
            }
            _compactWave.Height = Math.Max(10.0, Math.Min(16.0, h - 14.0));
        }

        private void AdaptExpandedLayout()
        {
            if (_expandedView == null) return;
            double w = _cfg.ExpandedWidth;
            double t = Math.Max(0.0, Math.Min(1.0, (w - 340.0) / 110.0));

            double padX = Math.Round(13.0 + t * 7.0);
            _expandedView.Margin = new Thickness(padX, 11, padX, 15);

            if (_mediaArtBox != null)
            {
                double artD = Math.Round(48.0 + t * 14.0);
                _mediaArtBox.Width = artD;
                _mediaArtBox.Height = artD;
                _mediaArtBox.CornerRadius = new CornerRadius(artD / 2.0);
                _mediaArtBox.Clip = new EllipseGeometry(new Point(artD / 2.0, artD / 2.0), artD / 2.0, artD / 2.0);
            }
            if (_playBtn != null)
            {
                double playD = Math.Round(44.0 + t * 8.0);
                _playBtn.Width = playD;
                _playBtn.Height = playD;
                _playBtn.CornerRadius = new CornerRadius(playD / 2.0);
            }
            if (_mediaTitle != null) _mediaTitle.FontSize = 15.0 + t * 2.0;
            if (_mediaArtist != null) _mediaArtist.FontSize = 12.0 + t * 1.0;

            if (_hubBigClock != null)
            {
                double clk = Math.Round(30.0 + t * 6.0);
                _hubBigClock.FontSize = clk;
                _hubBigClock.LineHeight = clk + 2.0;
            }
            if (_hubSubStats != null)
            {
                _hubSubStats.Visibility = _cfg.ShowSystemStats ? Visibility.Visible : Visibility.Collapsed;
            }
        }

        private bool IsTabEnabled(ActiveTab tab)
        {
            if (tab == ActiveTab.Media) return _cfg.ShowMedia;
            if (tab == ActiveTab.Shelf) return _cfg.ShowFileShelf;
            if (tab == ActiveTab.Clip) return _cfg.ShowClipboard;
            return true; // Hub is always available
        }

        private void ApplyFeatureTabs()
        {
            int enabledCount = 0;
            for (int i = 0; i < 4; i++)
            {
                bool on = IsTabEnabled((ActiveTab)i);
                if (on) enabledCount++;
                if (_selectorItems[i] != null)
                {
                    _selectorItems[i].Visibility = on ? Visibility.Visible : Visibility.Collapsed;
                }
            }
            if (_selectorChev != null)
            {
                _selectorChev.Visibility = enabledCount > 1 ? Visibility.Visible : Visibility.Collapsed;
            }
            if (!IsTabEnabled(_tab))
            {
                // Auto-switch cleanly to the first enabled tab when user turns off the active feature
                for (int i = 0; i < 4; i++)
                {
                    if (IsTabEnabled((ActiveTab)i))
                    {
                        SelectTab((ActiveTab)i, false);
                        break;
                    }
                }
            }
        }

        /// <summary>
        /// Exact mobile Halo coverTarget() + springs[11] slow cover wash fade-in!
        /// Cross-fades the blurred album cover & album colour wash calmly over your wallpaper when the Music player opens.
        /// </summary>
        private void UpdateCoverFadeTarget()
        {
            var m = _media.Current;
            bool showCover = _cfg.AlbumArtBackdrop && _mode == IslandMode.Expanded && _tab == ActiveTab.Media && m != null && m.HasSession && m.BlurredAlbumArt != null;
            if (showCover)
            {
                if (_boundBlurCover != m.BlurredAlbumArt)
                {
                    _boundBlurCover = m.BlurredAlbumArt;
                    _coverBlurImg.Source = m.BlurredAlbumArt;
                    Color c = m.AccentColor;
                    _coverWash.Background = new LinearGradientBrush(
                        new GradientStopCollection
                        {
                            new GradientStop(Color.FromArgb(140, (byte)(c.R / 3), (byte)(c.G / 3), (byte)(c.B / 3)), 0.0),
                            new GradientStop(Color.FromArgb(145, 0, 0, 0), 0.55),
                            new GradientStop(Color.FromArgb(170, (byte)(c.R / 5), (byte)(c.G / 5), (byte)(c.B / 5)), 1.0)
                        },
                        new Point(0.5, 0.0),
                        new Point(0.5, 1.0));
                    _ambientWaves.WaveColor = Lighten(c, 0.35);
                }
                double targetMix = _wallpaperImg.Source != null ? 0.78 : 1.0;
                _spCoverMix.To(targetMix, 520.0, 1.0);
            }
            else
            {
                _spCoverMix.To(0.0, 600.0, 1.0);
            }
        }

        private void SnapHidden()
        {
            _mode = IslandMode.Hidden;
            bool notch = _cfg.IslandStyle == "Notch";
            _spW.Snap(_cfg.CompactWidth);
            _spH.Snap(_cfg.CompactHeight);
            _spR.Snap(notch ? 14.0 : _cfg.CompactHeight / 2.0);
            _spY.Snap(notch ? -6.0 : -10.0);
            _spScale.Snap(0.78);
            _spAlpha.Snap(0.0);
            _spCoverMix.Snap(0.0);
            ApplyShellFrame();
            SetClickThrough(true);
            Visibility = Visibility.Hidden;
        }

        private void SetClickThrough(bool transparent)
        {
            if (_hwnd == IntPtr.Zero || _clickThrough == transparent) return;
            _clickThrough = transparent;
            int ex = GetWindowLong(_hwnd, -20);
            if (transparent) SetWindowLong(_hwnd, -20, ex | 0x00000020);
            else SetWindowLong(_hwnd, -20, ex & ~0x00000020);
        }

        /// <summary>
        /// Lively liquid swap: outgoing content scales & glides upward into the bezel while incoming content blooms with spring overshoot.
        /// </summary>
        private void SwapActiveView(UIElement nextView)
        {
            UIElement prev = _activeVisibleView;
            if (prev == nextView)
            {
                if (nextView != null && nextView.Visibility != Visibility.Visible)
                    RevealIncomingView(nextView);
                return;
            }

            if (prev != null)
            {
                var captured = prev;
                bool hiding = nextView == null;
                var durOut = TimeSpan.FromMilliseconds(hiding ? 85 : 48);
                var easeOut = new CubicEase { EasingMode = EasingMode.EaseIn };

                var tgOut = new TransformGroup();
                var scOut = new ScaleTransform(1.0, 1.0);
                var trOut = new TranslateTransform(0.0, 0.0);
                tgOut.Children.Add(scOut);
                tgOut.Children.Add(trOut);
                captured.RenderTransformOrigin = new Point(0.5, 0.0);
                captured.RenderTransform = tgOut;

                var fadeOut = new DoubleAnimation(0.0, durOut) { EasingFunction = easeOut };
                fadeOut.Completed += delegate
                {
                    if (_activeVisibleView != captured) captured.Visibility = Visibility.Collapsed;
                };
                captured.BeginAnimation(OpacityProperty, fadeOut);
                trOut.BeginAnimation(TranslateTransform.YProperty, new DoubleAnimation(0.0, hiding ? -9.0 : -4.0, durOut) { EasingFunction = easeOut });
                scOut.BeginAnimation(ScaleTransform.ScaleXProperty, new DoubleAnimation(1.0, hiding ? 0.84 : 0.94, durOut) { EasingFunction = easeOut });
                scOut.BeginAnimation(ScaleTransform.ScaleYProperty, new DoubleAnimation(1.0, hiding ? 0.84 : 0.94, durOut) { EasingFunction = easeOut });
            }

            _activeVisibleView = nextView;
            if (nextView == null)
            {
                _pendingRevealView = null;
                return;
            }

            // Prepare incoming view hidden until the shell bloom crosses 20% progress
            nextView.BeginAnimation(OpacityProperty, null);
            nextView.Opacity = 0.0;
            nextView.Visibility = Visibility.Visible;
            _pendingRevealView = nextView;
        }

        private void RevealIncomingView(UIElement el)
        {
            if (el == null) return;
            el.Visibility = Visibility.Visible;
            bool isExp = _mode == IslandMode.Expanded;
            var tg = new TransformGroup();
            var sc = new ScaleTransform(isExp ? 0.96 : 0.92, isExp ? 0.96 : 0.92);
            var tr = new TranslateTransform(0, isExp ? -5.0 : -3.0);
            tg.Children.Add(sc);
            tg.Children.Add(tr);
            el.RenderTransformOrigin = new Point(0.5, 0.0);
            el.RenderTransform = tg;

            var ease = new CubicEase { EasingMode = EasingMode.EaseOut };
            var dur = TimeSpan.FromMilliseconds(isExp ? 155 : 130);

            el.BeginAnimation(OpacityProperty, new DoubleAnimation(0.0, 1.0, dur) { EasingFunction = ease });
            tr.BeginAnimation(TranslateTransform.YProperty, new DoubleAnimation(tr.Y, 0.0, dur) { EasingFunction = ease });
            sc.BeginAnimation(ScaleTransform.ScaleXProperty, new DoubleAnimation(sc.ScaleX, 1.0, dur) { EasingFunction = ease });
            sc.BeginAnimation(ScaleTransform.ScaleYProperty, new DoubleAnimation(sc.ScaleY, 1.0, dur) { EasingFunction = ease });

            if (isExp && el == _expandedView)
            {
                CascadeExpandedSection();
            }
        }

        /// <summary>
        /// Mobile-Halo-style staggered spring cascade for the active expanded section's rows & controls!
        /// </summary>
        private void CascadeExpandedSection()
        {
            try
            {
                Panel target = _tab == ActiveTab.Media ? (Panel)_mediaTab
                    : (_tab == ActiveTab.Shelf ? (Panel)_shelfTab
                    : (_tab == ActiveTab.Hub ? (Panel)_hubTab : (Panel)_clipTab));
                if (target == null) return;

                int idx = 0;
                for (int i = 0; i < target.Children.Count; i++)
                {
                    var child = target.Children[i] as FrameworkElement;
                    if (child == null || child.Visibility != Visibility.Visible) continue;

                    // For the Hub's 5 round control circles row, ripple each circle individually!
                    var circleRow = child as UniformGridLikeRow;
                    if (circleRow != null)
                    {
                        for (int c = 0; c < circleRow.Children.Count; c++)
                        {
                            var tile = circleRow.Children[c] as FrameworkElement;
                            if (tile == null) continue;
                            AnimateCascadeItem(tile, 35 + c * 24, 12.0, 0.88);
                        }
                        continue;
                    }

                    AnimateCascadeItem(child, 15 + idx * 32, 10.0, 0.95);
                    idx++;
                }
            }
            catch { }
        }

        private static void AnimateCascadeItem(FrameworkElement el, int delayMs, double offsetY, double startScale)
        {
            var tg = new TransformGroup();
            var sc = new ScaleTransform(startScale, startScale);
            var tr = new TranslateTransform(0.0, offsetY);
            tg.Children.Add(sc);
            tg.Children.Add(tr);
            el.RenderTransformOrigin = new Point(0.5, 0.5);
            el.RenderTransform = tg;
            el.Opacity = 0.0;

            var delay = TimeSpan.FromMilliseconds(delayMs);
            var ease = new CubicEase { EasingMode = EasingMode.EaseOut };

            el.BeginAnimation(OpacityProperty, new DoubleAnimation(0.0, 1.0, TimeSpan.FromMilliseconds(130)) { BeginTime = delay, EasingFunction = ease });
            tr.BeginAnimation(TranslateTransform.YProperty, new DoubleAnimation(offsetY, 0.0, TimeSpan.FromMilliseconds(175)) { BeginTime = delay, EasingFunction = ease });
            sc.BeginAnimation(ScaleTransform.ScaleXProperty, new DoubleAnimation(startScale, 1.0, TimeSpan.FromMilliseconds(175)) { BeginTime = delay, EasingFunction = ease });
            sc.BeginAnimation(ScaleTransform.ScaleYProperty, new DoubleAnimation(startScale, 1.0, TimeSpan.FromMilliseconds(175)) { BeginTime = delay, EasingFunction = ease });
        }

        private static void AttachPressSquish(FrameworkElement el)
        {
            var sc = new ScaleTransform(1.0, 1.0);
            el.RenderTransformOrigin = new Point(0.5, 0.5);
            el.RenderTransform = sc;
            el.PreviewMouseLeftButtonDown += delegate
            {
                var down = new DoubleAnimation(0.92, TimeSpan.FromMilliseconds(35))
                {
                    EasingFunction = new CubicEase { EasingMode = EasingMode.EaseOut }
                };
                sc.BeginAnimation(ScaleTransform.ScaleXProperty, down);
                sc.BeginAnimation(ScaleTransform.ScaleYProperty, down);
            };
            el.PreviewMouseLeftButtonUp += delegate
            {
                var up = new DoubleAnimation(1.0, TimeSpan.FromMilliseconds(110))
                {
                    EasingFunction = new BackEase { EasingMode = EasingMode.EaseOut, Amplitude = 0.38 }
                };
                sc.BeginAnimation(ScaleTransform.ScaleXProperty, up);
                sc.BeginAnimation(ScaleTransform.ScaleYProperty, up);
            };
            el.MouseLeave += delegate
            {
                var back = new DoubleAnimation(1.0, TimeSpan.FromMilliseconds(80));
                sc.BeginAnimation(ScaleTransform.ScaleXProperty, back);
                sc.BeginAnimation(ScaleTransform.ScaleYProperty, back);
            };
        }

        private void ShowViewImmediate(UIElement nextView)
        {
            if (_compactView != null && _compactView != nextView)
            {
                _compactView.BeginAnimation(OpacityProperty, null);
                _compactView.Visibility = Visibility.Collapsed;
            }
            if (_hudView != null && _hudView != nextView)
            {
                _hudView.BeginAnimation(OpacityProperty, null);
                _hudView.Visibility = Visibility.Collapsed;
            }
            if (_expandedView != null && _expandedView != nextView)
            {
                _expandedView.BeginAnimation(OpacityProperty, null);
                _expandedView.Visibility = Visibility.Collapsed;
            }
            _pendingRevealView = null;
            _activeVisibleView = nextView;
            if (nextView != null)
            {
                nextView.BeginAnimation(OpacityProperty, null);
                nextView.RenderTransform = Transform.Identity;
                nextView.Opacity = 1.0;
                nextView.Visibility = Visibility.Visible;
            }
        }

        private void SetMode(IslandMode next)
        {
            if (_mode == next)
            {
                UpdateSpringTargets(false);
                if (next != IslandMode.Hidden)
                {
                    if (Visibility != Visibility.Visible) Visibility = Visibility.Visible;
                    SystemTelemetry.EnsureTopmost(_hwnd);
                }
                return;
            }
            IslandMode prev = _mode;
            _mode = next;
            _modeEnteredMs = Environment.TickCount;
            if (next != IslandMode.Expanded) SetSelectorExpanded(false);

            bool notch = _cfg.IslandStyle == "Notch";
            UIElement nextView = next == IslandMode.Compact ? (UIElement)_compactView
                : (next == IslandMode.HudPop ? (UIElement)_hudView
                : (next == IslandMode.Expanded ? (UIElement)_expandedView : null));

            if (prev == IslandMode.Hidden && next != IslandMode.Hidden)
            {
                // UNIFIED ZERO-GLITCH APPEAR: snap to exact target pill/card dimensions FIRST, show view cleanly at 1.0,
                // synchronously UpdateLayout() BEFORE making window visible so zero stale layout frame can ever paint!
                EnsureSoftwareTransparencyGuardrail();
                double tw = next == IslandMode.Expanded ? _cfg.ExpandedWidth
                    : (next == IslandMode.HudPop ? Math.Max(176.0, _cfg.CompactWidth + 46.0) : _cfg.CompactWidth);
                double th = next == IslandMode.Expanded ? TargetExpandedHeight()
                    : (next == IslandMode.HudPop ? Math.Max(28.0, _cfg.CompactHeight + 2.0) : _cfg.CompactHeight);
                double tr = next == IslandMode.Expanded ? 26.0
                    : (notch ? (next == IslandMode.HudPop ? 15.0 : 14.0) : th / 2.0);

                _spW.Snap(tw);
                _spH.Snap(th);
                _spR.Snap(tr);
                _spScale.Snap(0.72);
                _spY.Snap(notch ? -6.0 : -12.0);
                _spAlpha.Snap(0.0);

                ShowViewImmediate(nextView);
                if (next == IslandMode.Expanded) CascadeExpandedSection();
                UpdateCoverFadeTarget();
                SetClickThrough(false);
                ApplyShellFrame();
                // Force synchronous Measure + Arrange to exact (tw, th) BEFORE Frame 1 paints!
                _shell.UpdateLayout();

                // Let the newly appeared compact pill settle cleanly before hover-expand triggers (click still expands instantly!)
                _hoverStartMs = Environment.TickCount + 260;
                _lastRenderTicks = Stopwatch.GetTimestamp();
                if (Visibility != Visibility.Visible) Visibility = Visibility.Visible;
                SystemTelemetry.EnsureTopmost(_hwnd);
                _lastTopmostMs = Environment.TickCount;

                UpdateSpringTargets(true);
                return;
            }

            if (next == IslandMode.Hidden && prev != IslandMode.Hidden)
            {
                // UNIFIED ZERO-GLITCH DISAPPEAR: keep shape & content intact while smoothly shrinking, lifting & dissolving as ONE piece!
                SetClickThrough(true);
                UpdateCoverFadeTarget();
                _lastRenderTicks = Stopwatch.GetTimestamp();
                UpdateSpringTargets(false);
                return;
            }

            // Visible-to-visible morph (Compact <-> Expanded <-> HudPop)
            _startW = _spW.Value;
            _startH = _spH.Value;
            SwapActiveView(nextView);
            SetClickThrough(false);
            UpdateCoverFadeTarget();
            SystemTelemetry.EnsureTopmost(_hwnd);
            _lastTopmostMs = Environment.TickCount;

            bool growing = (int)next > (int)prev;
            UpdateSpringTargets(growing);
            if (next == IslandMode.Expanded && prev == IslandMode.Compact)
            {
                _spW.Kick(75.0);
            }
        }

        private double TargetExpandedHeight()
        {
            double floor = _tab == ActiveTab.Media ? 188.0
                : (_tab == ActiveTab.Shelf ? (_shelfFiles.Count > 2 ? 192.0 : 162.0)
                : (_tab == ActiveTab.Hub ? 194.0 : 182.0));
            try
            {
                _expandedView.Measure(new Size(_cfg.ExpandedWidth, 500.0));
                double measured = Math.Ceiling(_expandedView.DesiredSize.Height) + 6.0;
                return Math.Max(floor, Math.Min(260.0, measured));
            }
            catch
            {
                return floor;
            }
        }

        private void UpdateSpringTargets(bool growing)
        {
            double speed = HaloTheme.SpeedMultiplier(_cfg.MotionSpeed);
            double bounce = HaloTheme.BounceDelta(_cfg.MotionBounce);
            // High-speed fluid spring curve for instant, snappy island morphing
            double k = (_mode == IslandMode.HudPop ? HaloTheme.StiffMoment : HaloTheme.Stiff) * speed;
            double z = ((growing ? HaloTheme.DampGrow : HaloTheme.DampShrink) + bounce);
            if (z < 0.44) z = 0.44;
            if (z > 0.96) z = 0.96;

            bool notch = _cfg.IslandStyle == "Notch";

            if (_mode == IslandMode.Hidden)
            {
                // Unified silky shrink + gentle upward lift + clean dissolve (keeps width/height intact so content never glitches!)
                _spScale.To(0.76, k * 0.90, Math.Max(z, 0.86));
                _spY.To(notch ? -6.0 : -12.0, k * 0.90, Math.Max(z, 0.88));
                _spAlpha.To(0.0, k * 1.45, 0.96);
            }
            else if (_mode == IslandMode.Compact)
            {
                // ONE predominant sleek compact island size across music playing & idle!
                double w = _cfg.CompactWidth;
                double h = _cfg.CompactHeight;
                _spW.To(w, growing ? k * 1.10 : k * 0.96, z);
                _spH.To(h, growing ? k : k * 1.12, growing ? z : Math.Max(z, 0.84));
                _spR.To(notch ? 14.0 : h / 2.0, k, Math.Max(z, 0.82));
                _spScale.To(1.0, k * 0.92, Math.Max(0.62, z - 0.04));
                _spY.To(0.0, k * 0.92, Math.Max(0.72, z));
                _spAlpha.To(1.0, k * 1.9, 0.96);
            }
            else if (_mode == IslandMode.HudPop)
            {
                double h = Math.Max(28.0, _cfg.CompactHeight + 2.0);
                _spW.To(Math.Max(176.0, _cfg.CompactWidth + 46.0), k * 1.12, z);
                _spH.To(h, k, z);
                _spR.To(notch ? 15.0 : h / 2.0, k, Math.Max(z, 0.82));
                _spScale.To(1.0, k * 0.95, Math.Max(0.68, z - 0.04));
                _spY.To(0.0, k * 0.90, Math.Max(z, 0.80));
                _spAlpha.To(1.0, k * 1.9, 0.96);
            }
            else
            {
                double w = _cfg.ExpandedWidth;
                double h = TargetExpandedHeight();
                _spW.To(w, k * 1.12, z);
                _spH.To(h, k * 0.95, z);
                _spR.To(26.0, k, Math.Max(z, 0.82));
                _spScale.To(1.0, k * 0.95, Math.Max(z, 0.78));
                _spY.To(0.0, k * 0.92, Math.Max(z, 0.82));
                _spAlpha.To(1.0, k * 1.9, 0.96);
            }
        }

        private double ShapeProgress()
        {
            double dw = _spW.Target - _startW;
            double dh = _spH.Target - _startH;
            double pw = Math.Abs(dw) < 2.0 ? 1.0 : (_spW.Value - _startW) / dw;
            double ph = Math.Abs(dh) < 2.0 ? 1.0 : (_spH.Value - _startH) / dh;
            return Math.Min(pw, ph);
        }

        private void OnRenderFrame(object sender, EventArgs e)
        {
            try
            {
                long now = Stopwatch.GetTimestamp();
                double dt = _lastRenderTicks == 0 ? (1.0 / 60.0) : (double)(now - _lastRenderTicks) / Stopwatch.Frequency;
                _lastRenderTicks = now;
                if (double.IsNaN(dt) || double.IsInfinity(dt) || dt < 0.0) dt = 1.0 / 60.0;
                if (dt > 0.05) dt = 0.05;

                bool moving = false;
                if (_spW.Step(dt)) moving = true;
                if (_spH.Step(dt)) moving = true;
                if (_spR.Step(dt)) moving = true;
                if (_spY.Step(dt)) moving = true;
                if (_spScale.Step(dt)) moving = true;
                if (_spAlpha.Step(dt)) moving = true;
                bool coverMoving = _spCoverMix.Step(dt);

                if (_pendingRevealView != null && (ShapeProgress() >= 0.20 || !moving))
                {
                    UIElement v = _pendingRevealView;
                    _pendingRevealView = null;
                    RevealIncomingView(v);
                }

                if (moving)
                {
                    ApplyShellFrame();
                }
                else
                {
                    // Hide window cleanly once fully dissolved AND pre-reset shell to compact size so it never holds a stale Expanded layout!
                    if (_mode == IslandMode.Hidden && _spAlpha.Value <= 0.015)
                    {
                        if (Visibility == Visibility.Visible)
                        {
                            Visibility = Visibility.Hidden;
                            _spW.Snap(_cfg.CompactWidth);
                            _spH.Snap(_cfg.CompactHeight);
                            _spR.Snap(_cfg.IslandStyle == "Notch" ? 14.0 : _cfg.CompactHeight / 2.0);
                            ApplyShellFrame();
                            _shell.UpdateLayout();
                        }
                    }
                }

                if (coverMoving || moving)
                {
                    double mix = Math.Max(0.0, Math.Min(1.0, _spCoverMix.Value));
                    _coverBlurImg.Opacity = mix;
                    _coverWash.Opacity = mix;
                    _ambientWaves.Opacity = mix;
                    // Mobile Halo: dim wallpaper less as the blurred album cover washes over it!
                    if (_wallpaperDim.Visibility == Visibility.Visible)
                    {
                        byte dimA = (byte)(255 * Math.Max(0, Math.Min(90, _cfg.PicDim)) / 100.0 * (1.0 - mix * 0.8));
                        _wallpaperDim.Background = HaloTheme.Brush(Color.FromArgb(dimA, 0, 0, 0));
                    }
                }

                // Live beat bars + Samsung wavy hills scrubber + rolling ambient waves
                if (_mode != IslandMode.Hidden && _cfg.ShowMedia && _media.Current != null)
                {
                    bool playing = _media.Current.IsPlaying;
                    float peak = playing ? _audio.GetAudioPeak() : 0f;
                    double energy = playing ? (0.24 + Math.Min(1.0, peak * 1.9) * 0.76) : 0.15;

                    if (playing)
                    {
                        _wavePhase += dt * 7.8;
                        AnimateBars(_compactBars, 12.0, energy);
                        AnimateBars(_mediaBars, 15.0, energy);
                    }

                    if (_mode == IslandMode.Expanded && _tab == ActiveTab.Media)
                    {
                        _wavyScrubber.Playing = playing;
                        _wavyScrubber.BeatEnergy = energy;
                        _wavyScrubber.Tick(dt);

                        _ambientWaves.Playing = playing;
                        _ambientWaves.Energy = energy;
                        _ambientWaves.Tick(dt);
                    }
                }
            }
            catch (Exception ex)
            {
                Program.LogGuardrail("OnRenderFrame", ex);
            }
        }

        private void AnimateBars(Rectangle[] bars, double maxH, double energy)
        {
            for (int i = 0; i < bars.Length; i++)
            {
                if (bars[i] == null) continue;
                double wave = 0.45 + 0.55 * Math.Sin(_wavePhase * (1.0 + i * 0.24) + i * 1.35);
                double h = 3.0 + (maxH - 3.0) * wave * energy;
                bars[i].Height = h;
            }
        }

        private static Geometry BuildShellGeometry(double w, double h, double r, bool notch)
        {
            if (!notch) return new RectangleGeometry(new Rect(0, 0, w, h), r, r);
            double br = Math.Min(r, Math.Min(h, w / 2.0));
            var fig = new PathFigure();
            fig.StartPoint = new Point(0, 0);
            fig.IsClosed = true;
            fig.Segments.Add(new LineSegment(new Point(w, 0), true));
            fig.Segments.Add(new LineSegment(new Point(w, Math.Max(0, h - br)), true));
            fig.Segments.Add(new ArcSegment(new Point(w - br, h), new Size(br, br), 0, false, SweepDirection.Clockwise, true));
            fig.Segments.Add(new LineSegment(new Point(br, h), true));
            fig.Segments.Add(new ArcSegment(new Point(0, Math.Max(0, h - br)), new Size(br, br), 0, false, SweepDirection.Clockwise, true));
            var geo = new PathGeometry();
            geo.Figures.Add(fig);
            return geo;
        }

        private static double SafeVal(double v, double fallback)
        {
            return (double.IsNaN(v) || double.IsInfinity(v)) ? fallback : v;
        }

        private void ApplyShellFrame()
        {
            double w = Math.Max(40.0, SafeVal(_spW.Value, _cfg.CompactWidth));
            double h = Math.Max(4.0, SafeVal(_spH.Value, _cfg.CompactHeight));
            double r = Math.Max(2.0, Math.Min(SafeVal(_spR.Value, h / 2.0), h / 2.0));
            double sc = Math.Max(0.5, Math.Min(1.12, SafeVal(_spScale.Value, 1.0)));
            double slideY = SafeVal(_spY.Value, 0.0);
            double a = Math.Max(0.0, Math.Min(1.0, SafeVal(_spAlpha.Value, 1.0)));
            bool notch = _cfg.IslandStyle == "Notch";
            double baseTop = notch ? 0.0 : _cfg.OffsetY;

            // Pure composition transform (zero frame-by-frame Margin layout re-passes or clipping!)
            _liquidScale.ScaleX = sc;
            _liquidScale.ScaleY = sc;
            _shellTranslate.Y = slideY;

            var cr = notch ? new CornerRadius(0, 0, r, r) : new CornerRadius(r);

            if (Math.Abs(_shell.Width - w) > 0.05) _shell.Width = w;
            if (Math.Abs(_shell.Height - h) > 0.05) _shell.Height = h;
            _shell.CornerRadius = cr;
            if (Math.Abs(_shell.Margin.Top - baseTop) > 0.05) _shell.Margin = new Thickness(0, baseTop, 0, 0);
            _shell.Opacity = a;

            _shellFill.CornerRadius = cr;
            _glassSheen.CornerRadius = cr;
            _glassRim.CornerRadius = cr;
            _glassRim.BorderThickness = notch ? new Thickness(1.0, 0.0, 1.0, 1.0) : new Thickness(1.0);
            _wallpaperDim.CornerRadius = cr;
            _coverWash.CornerRadius = cr;

            _shellGrid.Clip = BuildShellGeometry(w, h, r, notch);
        }

        private void OnWiggleTick(object sender, EventArgs e)
        {
            try
            {
                var mon = SystemTelemetry.GetMonitor(_cfg.MonitorIndex);
                bool fs = _cfg.HideInFullscreen && SystemTelemetry.IsFullscreenActive(mon, _hwnd);
                if (fs && !_pinned && !_cameraGuideActive && !_draggingFileOver) return;

                double dpiX = GetDpiX();
                double dpiY = GetDpiY();
                var b = mon.Bounds;
                int islandCenterXPx = b.Left + b.Width / 2 + (int)Math.Round(EffectiveOffsetX() * dpiX);
                int islandHalfWPx = (int)Math.Round((_cfg.CompactWidth / 2.0 + 4.0) * dpiX);
                int topOffsetDip = _cfg.IslandStyle == "Notch" ? 0 : _cfg.OffsetY;
                int islandBandPx = (int)Math.Round((topOffsetDip + _cfg.CompactHeight + 8.0) * dpiY);

                if (_cfg.ShowFileShelf && _mode == IslandMode.Hidden && SystemTelemetry.IsLeftMouseDown())
                {
                    int shelfHalfW = (int)Math.Round((_cfg.CompactWidth / 2.0 + 16.0) * dpiX);
                    if (SystemTelemetry.IsTopCenterHover(mon, islandCenterXPx, shelfHalfW, islandBandPx))
                    {
                        SelectTab(ActiveTab.Shelf, true);
                        RevealFor(4500);
                        SetMode(IslandMode.Expanded);
                        return;
                    }
                }

                if (_telemetry.CheckTopWiggle(mon, islandCenterXPx, islandHalfWPx, islandBandPx, _cfg.WiggleSensitivity))
                {
                    RevealFor(Math.Max(3800, _cfg.AutoHideSeconds * 1000));
                    if (_mode == IslandMode.Hidden)
                    {
                        SetMode(IslandMode.Compact);
                    }
                    else if (_mode == IslandMode.Compact && (Environment.TickCount - _modeEnteredMs) > 450)
                    {
                        SetMode(IslandMode.Expanded);
                    }
                    return;
                }

                if ((_cfg.TriggerMode == "Hover" || _cfg.TriggerMode == "Smart") && _mode == IslandMode.Hidden && !SystemTelemetry.IsLeftMouseDown())
                {
                    int hoverBandPx = (int)Math.Round((_cfg.TriggerMode == "Hover" ? (topOffsetDip + _cfg.CompactHeight * 0.6) : Math.Max(8.0, topOffsetDip + 6.0)) * dpiY);
                    int exactHalfW = (int)Math.Round((_cfg.CompactWidth / 2.0) * dpiX);
                    if (SystemTelemetry.IsTopCenterHover(mon, islandCenterXPx, exactHalfW, hoverBandPx))
                    {
                        long now = Environment.TickCount;
                        if (_edgeDwellStartMs == 0) _edgeDwellStartMs = now;
                        else if ((now - _edgeDwellStartMs) >= 35)
                        {
                            _edgeDwellStartMs = 0;
                            RevealFor(Math.Max(4200, _cfg.AutoHideSeconds * 1000));
                            SetMode(IslandMode.Compact);
                        }
                    }
                    else
                    {
                        _edgeDwellStartMs = 0;
                    }
                }
                else
                {
                    _edgeDwellStartMs = 0;
                }
            }
            catch (Exception ex)
            {
                Program.LogGuardrail("OnWiggleTick", ex);
            }
        }

        private void OnFastTick(object sender, EventArgs e)
        {
            long now = Environment.TickCount;
            var mon = SystemTelemetry.GetMonitor(_cfg.MonitorIndex);

            if (_mode != IslandMode.Hidden && (now - _lastTopmostMs) > 1200)
            {
                _lastTopmostMs = now;
                SystemTelemetry.EnsureTopmost(_hwnd);
            }

            bool fs = _cfg.HideInFullscreen && SystemTelemetry.IsFullscreenActive(mon, _hwnd);
            if (fs && !_pinned && !_cameraGuideActive && _mode != IslandMode.Hidden && !_draggingFileOver)
            {
                SetMode(IslandMode.Hidden);
                return;
            }

            if (_cfg.ShowVolumeHud)
            {
                int vol = _audio.GetVolumePercent();
                bool muted = _audio.IsMuted();
                if (_lastVolume >= 0 && (vol != _lastVolume || muted != _lastMuted))
                {
                    _lastVolume = vol;
                    _lastMuted = muted;
                    UpdateMuteVisual(muted);
                    if (!fs && _mode != IslandMode.Expanded)
                    {
                        ShowHudMoment(
                            muted ? HaloTheme.IcMute : HaloTheme.IcSpeaker,
                            muted ? HaloTheme.Red : HaloTheme.Ink,
                            muted ? "Muted" : (vol + "%"),
                            muted ? 0 : vol,
                            1800);
                    }
                }
                else if (_lastVolume < 0)
                {
                    _lastVolume = vol;
                    _lastMuted = muted;
                    UpdateMuteVisual(muted);
                }
            }

            // Ultra-snappy hover-to-expand (105ms dwell; resets only on fast >36px sweep!)
            if (_mode == IslandMode.Compact && _isPointerInside && !_cameraGuideActive && _hoverStartMs > 0)
            {
                Point curPt = SystemTelemetry.GetCursorScreenPixels();
                if (Math.Abs(curPt.X - _hoverStartCursor.X) > 36 || Math.Abs(curPt.Y - _hoverStartCursor.Y) > 36)
                {
                    _hoverStartMs = now;
                    _hoverStartCursor = curPt;
                }
                else if ((now - _hoverStartMs) >= 105)
                {
                    _hoverStartMs = 0;
                    _ignoreClicksUntilMs = now + 90;
                    SetMode(IslandMode.Expanded);
                }
            }

            // Crisp leave grace (14px around Expanded + 260ms swift tuck-away)
            if (_mode == IslandMode.Expanded && !_pinned && !_draggingFileOver)
            {
                if (_isPointerInside || IsCursorNearExpanded())
                {
                    _leaveStartMs = 0;
                }
                else
                {
                    if (_leaveStartMs == 0) _leaveStartMs = now;
                    else if ((now - _leaveStartMs) > 260)
                    {
                        _leaveStartMs = 0;
                        if (ShouldStayCompact()) SetMode(IslandMode.Compact);
                        else SetMode(IslandMode.Hidden);
                    }
                }
            }

            if (_mode == IslandMode.HudPop && now > _hudUntilMs)
            {
                if (ShouldStayCompact()) SetMode(IslandMode.Compact);
                else SetMode(IslandMode.Hidden);
            }

            if (_mode == IslandMode.Compact && !_isPointerInside && !_pinned && !_cameraGuideActive && !ShouldStayCompact())
            {
                SetMode(IslandMode.Hidden);
            }

            if (_timerEndMs > 0)
            {
                long rem = _timerEndMs - now;
                if (rem <= 0)
                {
                    _timerEndMs = 0;
                    _hubTimerLabel.Text = "Timer";
                    _hubTimerCircle.Background = SurfaceFillBrush();
                    _hubTimerIcon.Content = HaloTheme.Icon(HaloTheme.IcTimer, 18, HaloTheme.Ink);
                    ShowHudMoment(HaloTheme.IcTimer, HaloTheme.Orange, "Time's up", -1, 3200);
                }
                else
                {
                    TimeSpan ts = TimeSpan.FromMilliseconds(rem);
                    string txt = string.Format("{0:D2}:{1:D2}", (int)ts.TotalMinutes, ts.Seconds);
                    _hubTimerLabel.Text = txt;
                    if (_mode == IslandMode.Compact && !(_cfg.ShowMedia && _media.Current != null && _media.Current.IsPlaying))
                    {
                        _compactRightText.Text = txt;
                        _compactRightText.Foreground = HaloTheme.Brush(HaloTheme.Orange);
                    }
                }
            }

            if (_mode == IslandMode.Expanded && _tab == ActiveTab.Media && _cfg.ShowMedia)
            {
                UpdateScrubberUI();
            }
        }

        private bool IsCursorNearExpanded()
        {
            try
            {
                Point pt = SystemTelemetry.GetCursorScreenPixels();
                double dpiX = GetDpiX();
                double dpiY = GetDpiY();
                double baseTop = _cfg.IslandStyle == "Notch" ? 0.0 : _cfg.OffsetY;
                double cx = (Left + Width / 2.0) * dpiX;
                double halfW = (_spW.Value / 2.0 + 14.0) * dpiX;
                double top = (Top + baseTop - 10.0) * dpiY;
                double bottom = (Top + baseTop + _spH.Value + 14.0) * dpiY;
                return pt.X >= (cx - halfW) && pt.X <= (cx + halfW) && pt.Y >= top && pt.Y <= bottom;
            }
            catch
            {
                return false;
            }
        }

        private bool ShouldStayCompact()
        {
            long now = Environment.TickCount;
            if (_cameraGuideActive) return true;
            if (_cfg.TriggerMode == "Always") return true;
            if (now < _revealUntilMs) return true;
            if (_timerEndMs > 0) return true;
            if (_cfg.ShowPrivacyIndicator && (_camStatus.CameraInUse || _camStatus.MicInUse)) return true;
            if (_cfg.KeepMusicOnScreen && _cfg.ShowMedia && _media.Current != null && _media.Current.IsPlaying) return true;
            return false;
        }

        private void OnSlowTick(object sender, EventArgs e)
        {
            try
            {
                EnsureSoftwareTransparencyGuardrail();
                PollSlowNow();
            }
            catch (Exception ex)
            {
                Program.LogGuardrail("OnSlowTick", ex);
            }
        }

        private async void PollSlowNow()
        {
            string nowTime = DateTime.Now.ToString("HH:mm");
            _compactClock.Text = nowTime;
            _hubBigClock.Text = nowTime;
            _hubDateText.Text = DateTime.Now.ToString("dddd, d MMMM");

            int batPct;
            bool charging;
            bool hasBat;
            SystemTelemetry.GetBattery(out batPct, out charging, out hasBat);

            if (_batteryInit && _cfg.ShowBatteryPops)
            {
                if (charging != _lastCharging)
                {
                    ShowHudMoment(
                        HaloTheme.IcBolt,
                        charging ? HaloTheme.Green : HaloTheme.White70,
                        charging ? (batPct + "%") : "Unplugged",
                        charging ? batPct : -1,
                        2200);
                }
                else if (hasBat && !charging && batPct <= 15 && _lastBatteryPct > 15)
                {
                    ShowHudMoment(HaloTheme.IcBolt, HaloTheme.Red, "Low " + batPct + "%", batPct, 3000);
                }
            }
            _batteryInit = true;
            _lastCharging = charging;
            _lastBatteryPct = batPct;

            _camStatus = SystemTelemetry.DetectCameraAndPrivacy();
            if (_cfg.ShowPrivacyIndicator)
            {
                if (_camStatus.CameraInUse && !_prevCamInUse)
                    ShowHudMoment(HaloTheme.IcCamera, HaloTheme.Green, "Camera on", -1, 2000);
                _prevCamInUse = _camStatus.CameraInUse;
                if (_camStatus.CameraInUse)
                {
                    _privacyDot.Fill = HaloTheme.Brush(HaloTheme.Green);
                    _privacyDot.Visibility = Visibility.Visible;
                }
                else if (_camStatus.MicInUse)
                {
                    _privacyDot.Fill = HaloTheme.Brush(HaloTheme.Orange);
                    _privacyDot.Visibility = Visibility.Visible;
                }
                else
                {
                    _privacyDot.Visibility = Visibility.Collapsed;
                }
            }
            else
            {
                _privacyDot.Visibility = Visibility.Collapsed;
            }

            _telemetry.SampleCpu();
            string batPart = hasBat ? (batPct + "%" + (charging ? " ⚡" : "")) : (SystemTelemetry.IsOnline() ? "Online" : "Offline");
            string camPart = _camStatus.CameraInUse ? "  ·  Camera active" : (_camStatus.MicInUse ? "  ·  Mic active" : "");
            _hubSubStats.Text = "CPU " + _telemetry.CpuPercent + "%  ·  RAM " + _telemetry.RamPercent() + "%  ·  " + batPart + camPart;

            if (_cfg.ShowClipboard)
            {
                if (_clipVault.PollLiveClipboard())
                {
                    RefreshClipUI();
                }
            }

            if (_cfg.ShowMedia)
            {
                await _media.PollAsync();
                Dispatcher.BeginInvoke(new Action(delegate
                {
                    RefreshMediaUI(batPct, charging, hasBat);
                }));
            }
            else
            {
                RefreshCompactIdleUI(batPct, charging, hasBat);
            }
        }

        private void RefreshMediaUI(int batPct, bool charging, bool hasBat)
        {
            var m = _media.Current;
            bool playing = m != null && m.IsPlaying;
            bool hasSession = m != null && m.HasSession;
            string trackKey = hasSession ? ((m.Title ?? "") + "|" + (m.Artist ?? "") + "|" + (m.SourceApp ?? "")) : "";

            bool musicJustStarted = playing && !_prevMusicPlaying;
            bool trackJustChanged = playing && !string.IsNullOrEmpty(trackKey) && !string.Equals(trackKey, _prevMusicTrackKey, StringComparison.Ordinal);
            _prevMusicPlaying = playing;
            _prevMusicTrackKey = trackKey;

            if (playing && (musicJustStarted || trackJustChanged || (_cfg.KeepMusicOnScreen && _mode == IslandMode.Hidden)))
            {
                var mon = SystemTelemetry.GetMonitor(_cfg.MonitorIndex);
                if (!(_cfg.HideInFullscreen && SystemTelemetry.IsFullscreenActive(mon, _hwnd)))
                {
                    // Peek for the configured auto-hide duration (default 5s) when music starts or track changes;
                    // stays on screen permanently only when user enables "Keep pill visible while music plays"!
                    if (musicJustStarted || trackJustChanged)
                    {
                        RevealFor(Math.Max(2000, _cfg.AutoHideSeconds * 1000));
                    }
                    if (_mode == IslandMode.Hidden)
                    {
                        SetMode(IslandMode.Compact);
                    }
                }
            }

            if (playing)
            {
                _compactDot.Visibility = Visibility.Collapsed;
                _compactClock.Visibility = Visibility.Collapsed;
                _compactArtWrap.Visibility = Visibility.Visible;
                _compactArt.Source = m.AlbumArt;
                _compactWave.Visibility = Visibility.Visible;
                _compactRightText.Visibility = Visibility.Collapsed;
                _compactRightIcon.Visibility = Visibility.Collapsed;

                Color barCol = _cfg.AlbumArtBackdrop && m.AlbumArt != null ? Lighten(m.AccentColor, 0.45) : HaloTheme.Ink;
                var br = HaloTheme.Brush(barCol);
                for (int i = 0; i < _compactBars.Length; i++) _compactBars[i].Fill = br;
                for (int i = 0; i < _mediaBars.Length; i++) _mediaBars[i].Fill = br;
            }
            else
            {
                RefreshCompactIdleUI(batPct, charging, hasBat);
            }

            if (hasSession)
            {
                _mediaTitle.Text = m.Title;
                _mediaArtist.Text = string.IsNullOrWhiteSpace(m.Artist) ? m.SourceApp : m.Artist;
                _mediaArt.Source = m.AlbumArt;
                _mediaArt.Visibility = m.AlbumArt != null ? Visibility.Visible : Visibility.Collapsed;
                _mediaArtPlaceholder.Visibility = m.AlbumArt == null ? Visibility.Visible : Visibility.Collapsed;
                _playIconHost.Content = HaloTheme.Icon(playing ? HaloTheme.IcPause : HaloTheme.IcPlay, 18, HaloTheme.Black);
                _mediaWave.Opacity = playing ? 1.0 : 0.25;
                _wavyScrubber.AccentColor = m.AlbumArt != null ? Lighten(m.AccentColor, 0.35) : HaloTheme.Ink;
                _wavyScrubber.Seed = (m.Title + m.Artist).GetHashCode();
                if (_tab == ActiveTab.Media)
                    _headerRightBadge.Text = string.IsNullOrWhiteSpace(m.SourceApp) ? "" : m.SourceApp;
            }
            else
            {
                _mediaTitle.Text = "Nothing playing";
                _mediaArtist.Text = "Spotify, Chrome, YouTube, or VLC";
                _mediaArt.Source = null;
                _mediaArt.Visibility = Visibility.Collapsed;
                _mediaArtPlaceholder.Visibility = Visibility.Visible;
                _playIconHost.Content = HaloTheme.Icon(HaloTheme.IcPlay, 18, HaloTheme.Black);
                _mediaWave.Opacity = 0.2;
                _wavyScrubber.AccentColor = HaloTheme.Ink;
                if (_tab == ActiveTab.Media) _headerRightBadge.Text = "";
            }

            UpdateScrubberUI();
            UpdateCoverFadeTarget();
        }

        private void UpdateScrubberUI()
        {
            var m = _media.Current;
            if (m == null || !m.HasSession || m.Duration.TotalSeconds <= 1.0)
            {
                _mediaElapsedText.Text = "0:00";
                _mediaRemainText.Text = "0:00";
                _wavyScrubber.Fraction = 0.0;
                return;
            }
            TimeSpan pos = m.Position;
            if (m.IsPlaying)
            {
                double elapsedSec = (DateTime.UtcNow - m.LastUpdatedUtc).TotalSeconds * m.PlaybackRate;
                if (elapsedSec > 0.0) pos = pos + TimeSpan.FromSeconds(elapsedSec);
            }
            if (pos < TimeSpan.Zero) pos = TimeSpan.Zero;
            if (pos > m.Duration) pos = m.Duration;
            TimeSpan rem = m.Duration - pos;
            if (rem < TimeSpan.Zero) rem = TimeSpan.Zero;
            _mediaElapsedText.Text = FormatTime(pos);
            _mediaRemainText.Text = "-" + FormatTime(rem);
            _wavyScrubber.Fraction = Math.Max(0.0, Math.Min(1.0, pos.TotalSeconds / m.Duration.TotalSeconds));
        }

        private static string FormatTime(TimeSpan ts)
        {
            if (ts.TotalSeconds < 0) ts = TimeSpan.Zero;
            if (ts.TotalHours >= 1.0)
                return string.Format("{0}:{1:D2}:{2:D2}", (int)ts.TotalHours, ts.Minutes, ts.Seconds);
            return string.Format("{0}:{1:D2}", (int)ts.TotalMinutes, ts.Seconds);
        }

        private static Color Lighten(Color c, double amount)
        {
            byte r = (byte)(c.R + (255 - c.R) * amount);
            byte g = (byte)(c.G + (255 - c.G) * amount);
            byte b = (byte)(c.B + (255 - c.B) * amount);
            return Color.FromRgb(r, g, b);
        }

        private void RefreshCompactIdleUI(int batPct, bool charging, bool hasBat)
        {
            _compactArtWrap.Visibility = Visibility.Collapsed;
            _compactWave.Visibility = Visibility.Collapsed;
            _compactDot.Visibility = _cfg.CompactWidth < 112 ? Visibility.Collapsed : Visibility.Visible;
            _compactClock.Visibility = Visibility.Visible;
            _compactRightText.Visibility = Visibility.Visible;

            if (_timerEndMs > 0)
            {
                _compactRightIcon.Visibility = Visibility.Visible;
                _compactRightIcon.Content = HaloTheme.Icon(HaloTheme.IcTimer, 11, HaloTheme.Orange);
            }
            else if (hasBat)
            {
                _compactRightText.Text = batPct + "%";
                _compactRightText.Foreground = HaloTheme.Brush(charging ? HaloTheme.Green : HaloTheme.White70);
                _compactRightIcon.Visibility = charging ? Visibility.Visible : Visibility.Collapsed;
                if (charging) _compactRightIcon.Content = HaloTheme.Icon(HaloTheme.IcBolt, 11, HaloTheme.Green);
            }
            else
            {
                _compactRightText.Text = DateTime.Now.ToString("ddd");
                _compactRightText.Foreground = HaloTheme.Brush(HaloTheme.White70);
                _compactRightIcon.Visibility = Visibility.Collapsed;
            }
        }

        private void ShowHudMoment(string iconPath, Color color, string text, int barPercent, int durationMs)
        {
            _hudIcon.Content = HaloTheme.Icon(iconPath, 14, color);
            _hudLabel.Text = text;
            _hudLabel.Foreground = HaloTheme.Brush(barPercent >= 0 ? HaloTheme.Ink : color);
            if (barPercent >= 0)
            {
                _hudBarTrack.Visibility = Visibility.Visible;
                double pct = Math.Max(0, Math.Min(100, barPercent)) / 100.0;
                _hudBarFill.Width = Math.Max(4.0, 66.0 * pct);
                _hudBarFill.Background = HaloTheme.Brush(color);
            }
            else
            {
                _hudBarTrack.Visibility = Visibility.Collapsed;
            }
            _hudUntilMs = Environment.TickCount + durationMs;
            SetMode(IslandMode.HudPop);
        }

        private void UpdateMuteVisual(bool muted)
        {
            _hubMuteCircle.Background = muted ? HaloTheme.Brush(HaloTheme.Ink) : SurfaceFillBrush();
            _hubMuteIcon.Content = HaloTheme.Icon(muted ? HaloTheme.IcMute : HaloTheme.IcSpeaker, 18, muted ? HaloTheme.Black : HaloTheme.Ink);
            _hubMuteLabel.Text = muted ? "Muted" : "Mute";
        }

        // =====================================================================
        // View Builders (Exact Mobile Halo Music Player + One UI Hub + Expandable Selector!)
        // =====================================================================

        private Border BuildCameraGuideOverlay()
        {
            var b = new Border();
            b.Background = HaloTheme.Brush(Color.FromArgb(215, 0, 0, 0));
            b.Visibility = Visibility.Collapsed;
            b.IsHitTestVisible = false;

            var sp = new StackPanel();
            sp.Orientation = Orientation.Horizontal;
            sp.HorizontalAlignment = HorizontalAlignment.Center;
            sp.VerticalAlignment = VerticalAlignment.Center;

            var dot = new Ellipse();
            dot.Width = 7;
            dot.Height = 7;
            dot.Fill = HaloTheme.Brush(HaloTheme.Green);
            dot.Margin = new Thickness(0, 0, 7, 0);
            sp.Children.Add(dot);

            var tb = new TextBlock();
            tb.Text = "▲ Align with camera";
            tb.Foreground = HaloTheme.Brush(HaloTheme.Ink);
            tb.FontFamily = new FontFamily("Segoe UI Semibold");
            tb.FontSize = 11.5;
            sp.Children.Add(tb);

            b.Child = sp;
            return b;
        }

        private Grid BuildCompactView(
            out Image art, out Border artWrap, out Ellipse dot, out TextBlock clock,
            out Ellipse privacyDot, out StackPanel wave, out TextBlock rightTxt, out ContentControl rightIcon)
        {
            var g = new Grid();
            g.Margin = new Thickness(7, 0, 8, 0);

            var left = new StackPanel();
            left.Orientation = Orientation.Horizontal;
            left.VerticalAlignment = VerticalAlignment.Center;
            left.HorizontalAlignment = HorizontalAlignment.Left;

            artWrap = new Border();
            artWrap.Width = 18;
            artWrap.Height = 18;
            artWrap.CornerRadius = new CornerRadius(9);
            artWrap.Clip = new EllipseGeometry(new Point(9, 9), 9, 9);
            artWrap.Background = HaloTheme.Brush(Color.FromArgb(40, 255, 255, 255));
            artWrap.Visibility = Visibility.Collapsed;
            art = new Image();
            art.Stretch = Stretch.UniformToFill;
            artWrap.Child = art;
            left.Children.Add(artWrap);

            dot = new Ellipse();
            dot.Width = 5;
            dot.Height = 5;
            dot.Fill = HaloTheme.Brush(HaloTheme.Green);
            dot.Margin = new Thickness(0, 0, 5, 0);
            dot.VerticalAlignment = VerticalAlignment.Center;
            left.Children.Add(dot);

            clock = new TextBlock();
            clock.Text = DateTime.Now.ToString("HH:mm");
            clock.Foreground = HaloTheme.Brush(HaloTheme.Ink);
            clock.FontFamily = new FontFamily("Segoe UI Semibold");
            clock.FontSize = 11.5;
            clock.VerticalAlignment = VerticalAlignment.Center;
            left.Children.Add(clock);

            privacyDot = new Ellipse();
            privacyDot.Width = 5.5;
            privacyDot.Height = 5.5;
            privacyDot.Fill = HaloTheme.Brush(HaloTheme.Green);
            privacyDot.Margin = new Thickness(5, 0, 0, 0);
            privacyDot.VerticalAlignment = VerticalAlignment.Center;
            privacyDot.Visibility = Visibility.Collapsed;
            left.Children.Add(privacyDot);

            var right = new StackPanel();
            right.Orientation = Orientation.Horizontal;
            right.VerticalAlignment = VerticalAlignment.Center;
            right.HorizontalAlignment = HorizontalAlignment.Right;

            wave = new StackPanel();
            wave.Orientation = Orientation.Horizontal;
            wave.VerticalAlignment = VerticalAlignment.Center;
            wave.Height = 12;
            wave.Visibility = Visibility.Collapsed;
            for (int i = 0; i < _compactBars.Length; i++)
            {
                var r = new Rectangle();
                r.Width = 2.4;
                r.Height = 5;
                r.RadiusX = 1.2;
                r.RadiusY = 1.2;
                r.Fill = HaloTheme.Brush(HaloTheme.Ink);
                r.VerticalAlignment = VerticalAlignment.Center;
                r.Margin = new Thickness(i == 0 ? 0 : 2.0, 0, 0, 0);
                _compactBars[i] = r;
                wave.Children.Add(r);
            }
            right.Children.Add(wave);

            rightIcon = new ContentControl();
            rightIcon.VerticalAlignment = VerticalAlignment.Center;
            rightIcon.Margin = new Thickness(0, 0, 2.5, 0);
            rightIcon.Visibility = Visibility.Collapsed;
            right.Children.Add(rightIcon);

            rightTxt = new TextBlock();
            rightTxt.Text = "100%";
            rightTxt.Foreground = HaloTheme.Brush(HaloTheme.White70);
            rightTxt.FontFamily = new FontFamily("Segoe UI Semibold");
            rightTxt.FontSize = 11;
            rightTxt.VerticalAlignment = VerticalAlignment.Center;
            right.Children.Add(rightTxt);

            g.Children.Add(left);
            g.Children.Add(right);
            return g;
        }

        private Grid BuildHudView(out ContentControl iconHost, out Border barTrack, out Border barFill, out TextBlock label)
        {
            var g = new Grid();
            g.Margin = new Thickness(12, 0, 12, 0);
            g.Visibility = Visibility.Collapsed;

            iconHost = new ContentControl();
            iconHost.HorizontalAlignment = HorizontalAlignment.Left;
            iconHost.VerticalAlignment = VerticalAlignment.Center;
            g.Children.Add(iconHost);

            var right = new StackPanel();
            right.Orientation = Orientation.Horizontal;
            right.HorizontalAlignment = HorizontalAlignment.Right;
            right.VerticalAlignment = VerticalAlignment.Center;

            barTrack = new Border();
            barTrack.Width = 66;
            barTrack.Height = 5;
            barTrack.CornerRadius = new CornerRadius(2.5);
            barTrack.Background = HaloTheme.Brush(Color.FromArgb(46, 255, 255, 255));
            barTrack.Margin = new Thickness(0, 0, 8, 0);
            barTrack.VerticalAlignment = VerticalAlignment.Center;

            barFill = new Border();
            barFill.Width = 34;
            barFill.Height = 5;
            barFill.CornerRadius = new CornerRadius(2.5);
            barFill.Background = HaloTheme.Brush(HaloTheme.Ink);
            barFill.HorizontalAlignment = HorizontalAlignment.Left;
            barTrack.Child = barFill;
            right.Children.Add(barTrack);

            label = new TextBlock();
            label.FontFamily = new FontFamily("Segoe UI Semibold");
            label.FontSize = 11.5;
            label.Foreground = HaloTheme.Brush(HaloTheme.Ink);
            label.VerticalAlignment = VerticalAlignment.Center;
            right.Children.Add(label);

            g.Children.Add(right);
            return g;
        }

        private Grid BuildExpandedView(
            out Border selectorShell, out StackPanel selectorCollapsed, out ContentControl selectorCurIcon, out TextBlock selectorCurLabel, out StackPanel selectorExpanded,
            out TextBlock headerRightBadge, out Border pinBtn, out Grid tabBodyHost,
            out Grid mediaTab, out Image mediaArt, out Border mediaArtPh, out TextBlock mediaTitle, out TextBlock mediaArtist, out StackPanel mediaWave, out ContentControl playIconHost, out WavyScrubber wavyScrubber, out TextBlock elapsedTxt, out TextBlock remainTxt,
            out Grid shelfTab, out Border shelfDeck, out WrapPanel shelfWrap, out StackPanel shelfEmpty, out TextBlock shelfCount,
            out Grid hubTab, out TextBlock hubBigClock, out TextBlock hubDateText, out TextBlock hubSubStats, out Border hubTimerCircle, out TextBlock hubTimerLabel, out ContentControl hubTimerIcon, out Border hubMuteCircle, out TextBlock hubMuteLabel, out ContentControl hubMuteIcon,
            out Grid clipTab, out StackPanel clipList)
        {
            var root = new Grid();
            root.Margin = new Thickness(16, 12, 16, 16);
            root.Visibility = Visibility.Collapsed;
            root.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
            root.RowDefinitions.Add(new RowDefinition { Height = new GridLength(1, GridUnitType.Star) });

            // --- TOP BAR: Redesigned Sleek Expandable Section Selector + Minimal Ghost Actions ---
            var topBar = new Grid();
            topBar.Margin = new Thickness(0, 0, 0, 12);

            selectorShell = new Border();
            selectorShell.CornerRadius = new CornerRadius(14);
            selectorShell.Padding = new Thickness(3);
            selectorShell.HorizontalAlignment = HorizontalAlignment.Left;
            selectorShell.VerticalAlignment = VerticalAlignment.Center;
            selectorShell.Cursor = Cursors.Hand;
            _glassSurfaces.Add(selectorShell);

            var selContainer = new StackPanel();
            selContainer.Orientation = Orientation.Horizontal;

            // Collapsed bespoke capsule: [ (● Icon) Name › ]
            selectorCollapsed = new StackPanel();
            selectorCollapsed.Orientation = Orientation.Horizontal;
            selectorCollapsed.VerticalAlignment = VerticalAlignment.Center;
            selectorCollapsed.Margin = new Thickness(2, 1, 8, 1);

            var badgeCircle = new Border();
            badgeCircle.Width = 20;
            badgeCircle.Height = 20;
            badgeCircle.CornerRadius = new CornerRadius(10);
            badgeCircle.Background = HaloTheme.Brush(HaloTheme.Ink);
            badgeCircle.Margin = new Thickness(0, 0, 6, 0);
            selectorCurIcon = new ContentControl();
            badgeCircle.Child = selectorCurIcon;

            selectorCurLabel = new TextBlock();
            selectorCurLabel.Foreground = HaloTheme.Brush(HaloTheme.Ink);
            selectorCurLabel.FontFamily = new FontFamily("Segoe UI Semibold");
            selectorCurLabel.FontSize = 11.5;
            selectorCurLabel.VerticalAlignment = VerticalAlignment.Center;

            var chev = new TextBlock();
            chev.Text = "›";
            chev.Foreground = HaloTheme.Brush(HaloTheme.White55);
            chev.FontFamily = new FontFamily("Segoe UI Semibold");
            chev.FontSize = 13;
            chev.Margin = new Thickness(6, -1, 0, 0);
            chev.VerticalAlignment = VerticalAlignment.Center;
            _selectorChev = chev;

            selectorCollapsed.Children.Add(badgeCircle);
            selectorCollapsed.Children.Add(selectorCurLabel);
            selectorCollapsed.Children.Add(chev);
            selContainer.Children.Add(selectorCollapsed);

            // Expanded 4-section selector drawer (glides open smoothly on click!)
            selectorExpanded = new StackPanel();
            selectorExpanded.Orientation = Orientation.Horizontal;
            selectorExpanded.Visibility = Visibility.Collapsed;
            _selectorItems[0] = MakeSelectorOption(ActiveTab.Media, HaloTheme.IcNote, "Music");
            _selectorItems[1] = MakeSelectorOption(ActiveTab.Shelf, HaloTheme.IcFolder, "Shelf");
            _selectorItems[2] = MakeSelectorOption(ActiveTab.Hub, HaloTheme.IcGrid, "Hub");
            _selectorItems[3] = MakeSelectorOption(ActiveTab.Clip, HaloTheme.IcClip, "Clip");
            for (int i = 0; i < 4; i++) selectorExpanded.Children.Add(_selectorItems[i]);
            selContainer.Children.Add(selectorExpanded);

            selectorShell.Child = selContainer;
            selectorShell.MouseLeftButtonDown += delegate(object s, MouseButtonEventArgs e)
            {
                if (IsClickGuarded()) { e.Handled = true; return; }
                if (_selectorChev != null && _selectorChev.Visibility != Visibility.Visible) { e.Handled = true; return; }
                if (!_selectorOpen)
                {
                    SetSelectorExpanded(true);
                    e.Handled = true;
                }
            };
            selectorShell.MouseLeave += delegate
            {
                if (_selectorOpen) SetSelectorExpanded(false);
            };
            topBar.Children.Add(selectorShell);

            var rightBtns = new StackPanel();
            rightBtns.Orientation = Orientation.Horizontal;
            rightBtns.HorizontalAlignment = HorizontalAlignment.Right;
            rightBtns.VerticalAlignment = VerticalAlignment.Center;

            headerRightBadge = new TextBlock();
            headerRightBadge.Foreground = HaloTheme.Brush(HaloTheme.White55);
            headerRightBadge.FontFamily = new FontFamily("Segoe UI Semibold");
            headerRightBadge.FontSize = 11;
            headerRightBadge.VerticalAlignment = VerticalAlignment.Center;
            headerRightBadge.Margin = new Thickness(0, 0, 8, 0);
            rightBtns.Children.Add(headerRightBadge);

            pinBtn = MakeGhostIconBtn(HaloTheme.IcPin, 11.5, "Pin island open", delegate
            {
                if (IsClickGuarded()) return;
                _pinned = !_pinned;
                UpdatePinVisual();
            });
            pinBtn.Margin = new Thickness(0, 0, 2, 0);
            rightBtns.Children.Add(pinBtn);

            var settingsBtn = MakeGhostIconBtn(HaloTheme.IcSettings, 12, "Halo Settings", delegate
            {
                if (IsClickGuarded()) return;
                if (_openSettings != null) _openSettings();
            });
            settingsBtn.Margin = new Thickness(0, 0, 2, 0);
            rightBtns.Children.Add(settingsBtn);

            var closeBtn = MakeGhostIconBtn(HaloTheme.IcClose, 11, "Hide island", delegate
            {
                if (IsClickGuarded()) return;
                _pinned = false;
                UpdatePinVisual();
                SetMode(_cfg.TriggerMode == "Always" ? IslandMode.Compact : IslandMode.Hidden);
            });
            rightBtns.Children.Add(closeBtn);
            topBar.Children.Add(rightBtns);

            Grid.SetRow(topBar, 0);
            root.Children.Add(topBar);

            tabBodyHost = new Grid();
            Grid.SetRow(tabBodyHost, 1);
            root.Children.Add(tabBodyHost);

            // =================================================================
            // SECTION 0: EXACT MOBILE HALO MUSIC PLAYER (buildExpandedMusic!)
            // =================================================================
            mediaTab = new Grid();
            mediaTab.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
            mediaTab.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });

            // Row 1: 54x54 Cover + Bold Title/Artist + Live Waveform + BIG 48x48 White Circular Play/Pause!
            var mediaRow1 = new Grid();
            mediaRow1.Margin = new Thickness(0, 2, 0, 0);
            mediaRow1.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
            mediaRow1.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
            mediaRow1.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
            mediaRow1.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });

            var artBox = new Border();
            artBox.Width = 54;
            artBox.Height = 54;
            artBox.CornerRadius = new CornerRadius(27);
            artBox.Clip = new EllipseGeometry(new Point(27, 27), 27, 27);
            _mediaArtBox = artBox;
            _glassSurfaces.Add(artBox);
            var artGrid = new Grid();
            mediaArt = new Image();
            mediaArt.Stretch = Stretch.UniformToFill;
            mediaArt.Visibility = Visibility.Collapsed;
            mediaArtPh = new Border();
            mediaArtPh.Child = HaloTheme.Icon(HaloTheme.IcNote, 22, HaloTheme.White70);
            var artRing = new Ellipse();
            artRing.Stroke = HaloTheme.Brush(Color.FromArgb(60, 255, 255, 255));
            artRing.StrokeThickness = 1.0;
            artRing.IsHitTestVisible = false;
            artGrid.Children.Add(mediaArtPh);
            artGrid.Children.Add(mediaArt);
            artGrid.Children.Add(artRing);
            artBox.Child = artGrid;
            Grid.SetColumn(artBox, 0);
            mediaRow1.Children.Add(artBox);

            var metaStack = new StackPanel();
            metaStack.VerticalAlignment = VerticalAlignment.Center;
            metaStack.Margin = new Thickness(13, 0, 10, 0);

            mediaTitle = new TextBlock();
            mediaTitle.Text = "Nothing playing";
            mediaTitle.Foreground = HaloTheme.Brush(HaloTheme.Ink);
            mediaTitle.FontFamily = new FontFamily("Segoe UI Semibold");
            mediaTitle.FontSize = 16;
            mediaTitle.TextTrimming = TextTrimming.CharacterEllipsis;
            metaStack.Children.Add(mediaTitle);

            mediaArtist = new TextBlock();
            mediaArtist.Text = "Spotify, Chrome, YouTube, or VLC";
            mediaArtist.Foreground = HaloTheme.Brush(HaloTheme.White70);
            mediaArtist.FontFamily = new FontFamily("Segoe UI");
            mediaArtist.FontSize = 12.5;
            mediaArtist.Margin = new Thickness(0, 3, 0, 0);
            mediaArtist.TextTrimming = TextTrimming.CharacterEllipsis;
            metaStack.Children.Add(mediaArtist);
            Grid.SetColumn(metaStack, 1);
            mediaRow1.Children.Add(metaStack);

            mediaWave = new StackPanel();
            mediaWave.Orientation = Orientation.Horizontal;
            mediaWave.VerticalAlignment = VerticalAlignment.Center;
            mediaWave.Height = 16;
            mediaWave.Margin = new Thickness(0, 0, 12, 0);
            for (int i = 0; i < _mediaBars.Length; i++)
            {
                var r = new Rectangle();
                r.Width = 2.6;
                r.Height = 5;
                r.RadiusX = 1.3;
                r.RadiusY = 1.3;
                r.Fill = HaloTheme.Brush(HaloTheme.Ink);
                r.VerticalAlignment = VerticalAlignment.Center;
                r.Margin = new Thickness(i == 0 ? 0 : 2.2, 0, 0, 0);
                _mediaBars[i] = r;
                mediaWave.Children.Add(r);
            }
            Grid.SetColumn(mediaWave, 2);
            mediaRow1.Children.Add(mediaWave);

            // Big 48x48 Solid White Circular Play/Pause Button (exact mobile Halo!)
            playIconHost = new ContentControl();
            playIconHost.Content = HaloTheme.Icon(HaloTheme.IcPlay, 18, HaloTheme.Black);
            var playBtn = new Border();
            playBtn.Width = 48;
            playBtn.Height = 48;
            playBtn.CornerRadius = new CornerRadius(24);
            playBtn.Background = HaloTheme.Brush(HaloTheme.Ink);
            playBtn.Cursor = Cursors.Hand;
            playBtn.Child = playIconHost;
            _playBtn = playBtn;
            AttachPressSquish(playBtn);
            playBtn.MouseLeftButtonDown += delegate(object s, MouseButtonEventArgs e)
            {
                if (IsClickGuarded()) { e.Handled = true; return; }
                _media.TogglePlayPause();
                e.Handled = true;
            };
            Grid.SetColumn(playBtn, 3);
            mediaRow1.Children.Add(playBtn);

            Grid.SetRow(mediaRow1, 0);
            mediaTab.Children.Add(mediaRow1);

            // Row 2: Prev + Mobile Halo Samsung-Style Wavy Hills Scrubber + Next!
            var seekRow = new Grid();
            seekRow.Margin = new Thickness(0, 12, 0, 0);
            seekRow.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
            seekRow.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
            seekRow.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });

            var prevBtn = MakeGhostIconBtn(HaloTheme.IcPrev, 18, "Previous", delegate
            {
                if (!IsClickGuarded()) _media.PreviousTrack();
            });
            prevBtn.Width = 34;
            prevBtn.Height = 34;
            prevBtn.CornerRadius = new CornerRadius(17);
            prevBtn.VerticalAlignment = VerticalAlignment.Center;
            Grid.SetColumn(prevBtn, 0);
            seekRow.Children.Add(prevBtn);

            var midSeek = new StackPanel();
            midSeek.Margin = new Thickness(8, 0, 8, 0);
            wavyScrubber = new WavyScrubber();
            wavyScrubber.OnSeek = delegate(double f)
            {
                _media.SeekToFraction(f);
            };
            midSeek.Children.Add(wavyScrubber);

            var timesGrid = new Grid();
            timesGrid.Margin = new Thickness(2, 1, 2, 0);
            elapsedTxt = new TextBlock();
            elapsedTxt.Text = "0:00";
            elapsedTxt.Foreground = HaloTheme.Brush(HaloTheme.White55);
            elapsedTxt.FontFamily = new FontFamily("Segoe UI Semibold");
            elapsedTxt.FontSize = 10.5;
            elapsedTxt.HorizontalAlignment = HorizontalAlignment.Left;
            timesGrid.Children.Add(elapsedTxt);

            remainTxt = new TextBlock();
            remainTxt.Text = "0:00";
            remainTxt.Foreground = HaloTheme.Brush(HaloTheme.White55);
            remainTxt.FontFamily = new FontFamily("Segoe UI Semibold");
            remainTxt.FontSize = 10.5;
            remainTxt.HorizontalAlignment = HorizontalAlignment.Right;
            timesGrid.Children.Add(remainTxt);
            midSeek.Children.Add(timesGrid);

            Grid.SetColumn(midSeek, 1);
            seekRow.Children.Add(midSeek);

            var nextBtn = MakeGhostIconBtn(HaloTheme.IcNext, 18, "Next", delegate
            {
                if (!IsClickGuarded()) _media.NextTrack();
            });
            nextBtn.Width = 34;
            nextBtn.Height = 34;
            nextBtn.CornerRadius = new CornerRadius(17);
            nextBtn.VerticalAlignment = VerticalAlignment.Center;
            Grid.SetColumn(nextBtn, 2);
            seekRow.Children.Add(nextBtn);

            Grid.SetRow(seekRow, 1);
            mediaTab.Children.Add(seekRow);

            // =================================================================
            // SECTION 1: FILE SHELF
            // =================================================================
            shelfTab = new Grid();
            shelfTab.Visibility = Visibility.Collapsed;
            shelfTab.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
            shelfTab.RowDefinitions.Add(new RowDefinition { Height = new GridLength(1, GridUnitType.Star) });

            var shelfHeader = new Grid();
            shelfHeader.Margin = new Thickness(2, 0, 2, 7);
            shelfCount = new TextBlock();
            shelfCount.Text = "Drop files here to stash";
            shelfCount.Foreground = HaloTheme.Brush(HaloTheme.White70);
            shelfCount.FontFamily = new FontFamily("Segoe UI Semibold");
            shelfCount.FontSize = 11.5;
            shelfHeader.Children.Add(shelfCount);

            var clearShelf = new TextBlock();
            clearShelf.Text = "Clear all";
            clearShelf.Foreground = HaloTheme.Brush(HaloTheme.White55);
            clearShelf.FontFamily = new FontFamily("Segoe UI Semibold");
            clearShelf.FontSize = 11;
            clearShelf.HorizontalAlignment = HorizontalAlignment.Right;
            clearShelf.Cursor = Cursors.Hand;
            clearShelf.MouseLeftButtonDown += delegate(object s, MouseButtonEventArgs e)
            {
                if (!IsClickGuarded()) { _shelfFiles.Clear(); RefreshShelfUI(); }
                e.Handled = true;
            };
            shelfHeader.Children.Add(clearShelf);
            Grid.SetRow(shelfHeader, 0);
            shelfTab.Children.Add(shelfHeader);

            shelfDeck = new Border();
            shelfDeck.CornerRadius = new CornerRadius(16);
            shelfDeck.Padding = new Thickness(9);
            _glassSurfaces.Add(shelfDeck);

            var shelfInner = new Grid();
            shelfEmpty = new StackPanel();
            shelfEmpty.HorizontalAlignment = HorizontalAlignment.Center;
            shelfEmpty.VerticalAlignment = VerticalAlignment.Center;
            shelfEmpty.Children.Add(HaloTheme.Icon(HaloTheme.IcFolder, 20, HaloTheme.White70));
            var emptyTitle = new TextBlock();
            emptyTitle.Text = "Drag any file up here";
            emptyTitle.Foreground = HaloTheme.Brush(HaloTheme.Ink);
            emptyTitle.FontFamily = new FontFamily("Segoe UI Semibold");
            emptyTitle.FontSize = 12;
            emptyTitle.HorizontalAlignment = HorizontalAlignment.Center;
            emptyTitle.Margin = new Thickness(0, 4, 0, 0);
            shelfEmpty.Children.Add(emptyTitle);
            var emptySub = new TextBlock();
            emptySub.Text = "Click to open or drag into any app";
            emptySub.Foreground = HaloTheme.Brush(HaloTheme.White55);
            emptySub.FontFamily = new FontFamily("Segoe UI");
            emptySub.FontSize = 10.5;
            emptySub.HorizontalAlignment = HorizontalAlignment.Center;
            shelfEmpty.Children.Add(emptySub);
            shelfInner.Children.Add(shelfEmpty);

            shelfWrap = new WrapPanel();
            shelfWrap.Orientation = Orientation.Horizontal;
            shelfInner.Children.Add(shelfWrap);

            shelfDeck.Child = shelfInner;
            Grid.SetRow(shelfDeck, 1);
            shelfTab.Children.Add(shelfDeck);

            // =================================================================
            // SECTION 2: REDESIGNED MOBILE HALO ONE UI HUB (Non-Scrollable!)
            // Big Crisp Clock + Date & Live Stats Hero + 5 Round 44x44 Control Circles!
            // =================================================================
            hubTab = new Grid();
            hubTab.Visibility = Visibility.Collapsed;
            hubTab.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
            hubTab.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });

            // Top Hero: Big mobile-Halo-style Clock + Date & live inline telemetry beside it
            var hubHero = new Grid();
            hubHero.Margin = new Thickness(4, 0, 4, 12);
            hubHero.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
            hubHero.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });

            hubBigClock = new TextBlock();
            hubBigClock.Text = DateTime.Now.ToString("HH:mm");
            hubBigClock.Foreground = HaloTheme.Brush(HaloTheme.Ink);
            hubBigClock.FontFamily = new FontFamily("Segoe UI Semibold");
            hubBigClock.FontSize = 33;
            hubBigClock.LineHeight = 35;
            hubBigClock.VerticalAlignment = VerticalAlignment.Bottom;
            Grid.SetColumn(hubBigClock, 0);
            hubHero.Children.Add(hubBigClock);

            var dateCol = new StackPanel();
            dateCol.VerticalAlignment = VerticalAlignment.Bottom;
            dateCol.Margin = new Thickness(14, 0, 0, 4);

            hubDateText = new TextBlock();
            hubDateText.Text = DateTime.Now.ToString("dddd, d MMMM");
            hubDateText.Foreground = HaloTheme.Brush(HaloTheme.Ink);
            hubDateText.FontFamily = new FontFamily("Segoe UI Semibold");
            hubDateText.FontSize = 12.5;
            dateCol.Children.Add(hubDateText);

            hubSubStats = new TextBlock();
            hubSubStats.Text = "CPU 0%  ·  RAM 0%  ·  100%";
            hubSubStats.Foreground = HaloTheme.Brush(HaloTheme.White70);
            hubSubStats.FontFamily = new FontFamily("Segoe UI");
            hubSubStats.FontSize = 11;
            hubSubStats.Margin = new Thickness(0, 1, 0, 0);
            hubSubStats.TextTrimming = TextTrimming.CharacterEllipsis;
            dateCol.Children.Add(hubSubStats);

            Grid.SetColumn(dateCol, 1);
            hubHero.Children.Add(dateCol);
            Grid.SetRow(hubHero, 0);
            hubTab.Children.Add(hubHero);

            // Round Halo 44x44 Control Circles (exact mobile Halo buildPanel quick controls!)
            var circleRow = new UniformGridLikeRow();
            circleRow.AddTile(MakeRoundControl(HaloTheme.IcScreenshot, "Snip", delegate
            {
                if (IsClickGuarded()) return;
                SetMode(IslandMode.Hidden);
                SystemTelemetry.LaunchSnip();
            }));

            Border tCirc;
            TextBlock tLbl;
            ContentControl tIc;
            circleRow.AddTile(MakeRoundControlRefs(HaloTheme.IcTimer, "Timer", out tCirc, out tLbl, out tIc, delegate
            {
                if (IsClickGuarded()) return;
                if (_timerEndMs > 0)
                {
                    _timerEndMs = 0;
                    _hubTimerLabel.Text = "Timer";
                    _hubTimerCircle.Background = SurfaceFillBrush();
                    _hubTimerIcon.Content = HaloTheme.Icon(HaloTheme.IcTimer, 18, HaloTheme.Ink);
                }
                else
                {
                    _timerEndMs = Environment.TickCount + 5 * 60 * 1000;
                    _hubTimerCircle.Background = HaloTheme.Brush(HaloTheme.Orange);
                    _hubTimerIcon.Content = HaloTheme.Icon(HaloTheme.IcTimer, 18, HaloTheme.Black);
                }
            }));
            hubTimerCircle = tCirc;
            hubTimerLabel = tLbl;
            hubTimerIcon = tIc;

            Border mCirc;
            TextBlock mLbl;
            ContentControl mIc;
            circleRow.AddTile(MakeRoundControlRefs(HaloTheme.IcSpeaker, "Mute", out mCirc, out mLbl, out mIc, delegate
            {
                if (IsClickGuarded()) return;
                _audio.ToggleMute();
                bool muted = _audio.IsMuted();
                _lastMuted = muted;
                UpdateMuteVisual(muted);
            }));
            hubMuteCircle = mCirc;
            hubMuteLabel = mLbl;
            hubMuteIcon = mIc;

            circleRow.AddTile(MakeRoundControl(HaloTheme.IcLock, "Lock", delegate
            {
                if (!IsClickGuarded()) SystemTelemetry.LockWorkstation();
            }));

            circleRow.AddTile(MakeRoundControl(HaloTheme.IcSettings, "Settings", delegate
            {
                if (!IsClickGuarded() && _openSettings != null) _openSettings();
            }));

            Grid.SetRow(circleRow, 1);
            hubTab.Children.Add(circleRow);

            // =================================================================
            // SECTION 3: CLIPBOARD
            // =================================================================
            clipTab = new Grid();
            clipTab.Visibility = Visibility.Collapsed;
            clipTab.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
            clipTab.RowDefinitions.Add(new RowDefinition { Height = new GridLength(1, GridUnitType.Star) });

            var clipHead = new Grid();
            clipHead.Margin = new Thickness(2, 0, 2, 7);
            var clipTitle = new TextBlock();
            clipTitle.Text = "Clipboard (Images, Files & Text)";
            clipTitle.Foreground = HaloTheme.Brush(HaloTheme.White70);
            clipTitle.FontFamily = new FontFamily("Segoe UI Semibold");
            clipTitle.FontSize = 11.5;
            clipHead.Children.Add(clipTitle);

            var clipClear = new TextBlock();
            clipClear.Text = "Clear";
            clipClear.Foreground = HaloTheme.Brush(HaloTheme.White55);
            clipClear.FontFamily = new FontFamily("Segoe UI Semibold");
            clipClear.FontSize = 11;
            clipClear.HorizontalAlignment = HorizontalAlignment.Right;
            clipClear.Cursor = Cursors.Hand;
            clipClear.MouseLeftButtonDown += delegate(object s, MouseButtonEventArgs e)
            {
                if (!IsClickGuarded()) { _clipVault.Clear(); RefreshClipUI(); }
                e.Handled = true;
            };
            clipHead.Children.Add(clipClear);
            Grid.SetRow(clipHead, 0);
            clipTab.Children.Add(clipHead);

            clipList = new StackPanel();
            clipList.Orientation = Orientation.Vertical;
            var clipScroll = new ScrollViewer();
            clipScroll.MaxHeight = 118;
            clipScroll.VerticalScrollBarVisibility = ScrollBarVisibility.Hidden;
            clipScroll.HorizontalScrollBarVisibility = ScrollBarVisibility.Disabled;
            clipScroll.Content = clipList;
            Grid.SetRow(clipScroll, 1);
            clipTab.Children.Add(clipScroll);

            tabBodyHost.Children.Add(mediaTab);
            tabBodyHost.Children.Add(shelfTab);
            tabBodyHost.Children.Add(hubTab);
            tabBodyHost.Children.Add(clipTab);

            SelectTab(ActiveTab.Media, false);
            RefreshClipUI();
            return root;
        }

        private StackPanel MakeRoundControl(string iconPath, string label, Action onClick)
        {
            Border b; TextBlock l; ContentControl ic;
            return MakeRoundControlRefs(iconPath, label, out b, out l, out ic, onClick);
        }

        private StackPanel MakeRoundControlRefs(string iconPath, string label, out Border circleOut, out TextBlock lblOut, out ContentControl iconOut, Action onClick)
        {
            var sp = new StackPanel();
            sp.HorizontalAlignment = HorizontalAlignment.Center;
            sp.Cursor = Cursors.Hand;
            AttachPressSquish(sp);

            var circle = new Border();
            circle.Width = 44;
            circle.Height = 44;
            circle.CornerRadius = new CornerRadius(22);
            circle.HorizontalAlignment = HorizontalAlignment.Center;
            _glassSurfaces.Add(circle);

            var ic = new ContentControl();
            ic.Content = HaloTheme.Icon(iconPath, 18, HaloTheme.Ink);
            circle.Child = ic;
            sp.Children.Add(circle);

            var tb = new TextBlock();
            tb.Text = label;
            tb.Foreground = HaloTheme.Brush(HaloTheme.White70);
            tb.FontFamily = new FontFamily("Segoe UI Semibold");
            tb.FontSize = 10.5;
            tb.HorizontalAlignment = HorizontalAlignment.Center;
            tb.Margin = new Thickness(0, 6, 0, 0);
            sp.Children.Add(tb);

            sp.MouseEnter += delegate
            {
                if (circle == _hubTimerCircle && _timerEndMs > 0) return;
                if (circle == _hubMuteCircle && _lastMuted) return;
                circle.Background = SurfaceHoverBrush();
            };
            sp.MouseLeave += delegate
            {
                if (circle == _hubTimerCircle && _timerEndMs > 0) return;
                if (circle == _hubMuteCircle && _lastMuted) return;
                circle.Background = SurfaceFillBrush();
            };
            sp.MouseLeftButtonDown += delegate(object s, MouseButtonEventArgs e)
            {
                if (onClick != null) onClick();
                e.Handled = true;
            };

            circleOut = circle;
            lblOut = tb;
            iconOut = ic;
            return sp;
        }

        private Border MakeSelectorOption(ActiveTab tab, string iconPath, string title)
        {
            var b = new Border();
            b.CornerRadius = new CornerRadius(11);
            b.Padding = new Thickness(9, 4, 10, 4);
            b.Margin = new Thickness(1, 0, 1, 0);
            b.Cursor = Cursors.Hand;
            AttachPressSquish(b);

            var sp = new StackPanel();
            sp.Orientation = Orientation.Horizontal;
            sp.VerticalAlignment = VerticalAlignment.Center;
            var ic = new ContentControl();
            ic.Tag = iconPath;
            ic.Margin = new Thickness(0, 0, 4, 0);
            var tb = new TextBlock();
            tb.Text = title;
            tb.FontFamily = new FontFamily("Segoe UI Semibold");
            tb.FontSize = 11;
            tb.VerticalAlignment = VerticalAlignment.Center;
            sp.Children.Add(ic);
            sp.Children.Add(tb);
            b.Child = sp;

            b.MouseEnter += delegate { if (_tab != tab) b.Background = SurfaceHoverBrush(); };
            b.MouseLeave += delegate { if (_tab != tab) b.Background = Brushes.Transparent; };
            b.MouseLeftButtonDown += delegate(object s, MouseButtonEventArgs e)
            {
                if (IsClickGuarded()) { e.Handled = true; return; }
                SelectTab(tab, true);
                SetSelectorExpanded(false);
                e.Handled = true;
            };
            return b;
        }

        private void SetSelectorExpanded(bool open)
        {
            if (_selectorOpen == open) return;
            _selectorOpen = open;
            if (open)
            {
                _selectorCollapsed.Visibility = Visibility.Collapsed;
                _selectorExpanded.Visibility = Visibility.Visible;
                _headerRightBadge.Visibility = Visibility.Collapsed;
                var sc = new ScaleTransform(0.84, 1.0);
                _selectorExpanded.RenderTransformOrigin = new Point(0.0, 0.5);
                _selectorExpanded.RenderTransform = sc;
                var ease = new CubicEase { EasingMode = EasingMode.EaseOut };
                var dur = TimeSpan.FromMilliseconds(75);
                _selectorExpanded.BeginAnimation(OpacityProperty, new DoubleAnimation(0.0, 1.0, dur) { EasingFunction = ease });
                sc.BeginAnimation(ScaleTransform.ScaleXProperty, new DoubleAnimation(0.84, 1.0, dur) { EasingFunction = ease });
            }
            else
            {
                _selectorExpanded.Visibility = Visibility.Collapsed;
                _selectorCollapsed.Visibility = Visibility.Visible;
                _headerRightBadge.Visibility = Visibility.Visible;
                var anim = new DoubleAnimation(0.0, 1.0, TimeSpan.FromMilliseconds(60));
                _selectorCollapsed.BeginAnimation(OpacityProperty, anim);
            }
        }

        private void SelectTab(ActiveTab tab) { SelectTab(tab, true); }

        private void SelectTab(ActiveTab tab, bool animate)
        {
            bool changed = _tab != tab;
            _tab = tab;

            string curIcon = tab == ActiveTab.Media ? HaloTheme.IcNote
                : (tab == ActiveTab.Shelf ? HaloTheme.IcFolder
                : (tab == ActiveTab.Hub ? HaloTheme.IcGrid : HaloTheme.IcClip));
            string curName = tab == ActiveTab.Media ? "Music"
                : (tab == ActiveTab.Shelf ? "Shelf"
                : (tab == ActiveTab.Hub ? "Hub" : "Clip"));

            _selectorCurIcon.Content = HaloTheme.Icon(curIcon, 10.5, HaloTheme.Black);
            _selectorCurLabel.Text = curName;
            _headerRightBadge.Text = (tab == ActiveTab.Media && _media.Current != null && _media.Current.HasSession)
                ? _media.Current.SourceApp : "";

            _mediaTab.Visibility = Visibility.Collapsed;
            _shelfTab.Visibility = Visibility.Collapsed;
            _hubTab.Visibility = Visibility.Collapsed;
            _clipTab.Visibility = Visibility.Collapsed;

            UIElement target = tab == ActiveTab.Media ? (UIElement)_mediaTab
                : (tab == ActiveTab.Shelf ? (UIElement)_shelfTab
                : (tab == ActiveTab.Hub ? (UIElement)_hubTab : (UIElement)_clipTab));

            if (animate && changed && _mode == IslandMode.Expanded)
            {
                RevealIncomingView(target);
                CascadeExpandedSection();
            }
            else
            {
                target.Visibility = Visibility.Visible;
                target.Opacity = 1.0;
            }

            for (int i = 0; i < 4; i++)
            {
                bool active = (int)tab == i;
                var b = _selectorItems[i];
                if (b == null) continue;
                b.Background = active ? HaloTheme.Brush(HaloTheme.Ink) : Brushes.Transparent;
                var sp = b.Child as StackPanel;
                if (sp != null && sp.Children.Count == 2)
                {
                    var ic = sp.Children[0] as ContentControl;
                    var tb = sp.Children[1] as TextBlock;
                    if (ic != null) ic.Content = HaloTheme.Icon((string)ic.Tag, 11, active ? HaloTheme.Black : HaloTheme.White70);
                    if (tb != null) tb.Foreground = HaloTheme.Brush(active ? HaloTheme.Black : HaloTheme.White70);
                }
            }
            UpdateCoverFadeTarget();
            if (tab == ActiveTab.Clip && _cfg.ShowClipboard)
            {
                if (_clipVault.PollLiveClipboard()) RefreshClipUI();
                RefreshWindowsClipboardAsync();
            }
            if (_mode == IslandMode.Expanded) UpdateSpringTargets(true);
        }

        private async void RefreshWindowsClipboardAsync()
        {
            if (await _clipVault.SeedFromWindowsHistoryAsync())
            {
                Dispatcher.BeginInvoke(new Action(delegate { RefreshClipUI(); }));
            }
        }

        private Border MakeGhostIconBtn(string iconPath, double iconSize, string tip, Action onClick)
        {
            var b = new Border();
            b.Width = 26;
            b.Height = 26;
            b.CornerRadius = new CornerRadius(13);
            b.Background = Brushes.Transparent;
            b.Cursor = Cursors.Hand;
            b.ToolTip = tip;
            b.Child = HaloTheme.Icon(iconPath, iconSize, HaloTheme.White70);
            AttachPressSquish(b);
            b.MouseEnter += delegate
            {
                if (b != _pinBtn || !_pinned) b.Background = SurfaceHoverBrush();
            };
            b.MouseLeave += delegate
            {
                if (b != _pinBtn || !_pinned) b.Background = Brushes.Transparent;
            };
            b.MouseLeftButtonDown += delegate(object s, MouseButtonEventArgs e)
            {
                if (onClick != null) onClick();
                e.Handled = true;
            };
            return b;
        }

        private void UpdatePinVisual()
        {
            if (_pinBtn == null) return;
            _pinBtn.Background = _pinned ? HaloTheme.Brush(HaloTheme.Ink) : Brushes.Transparent;
            _pinBtn.Child = HaloTheme.Icon(HaloTheme.IcPin, 11.5, _pinned ? HaloTheme.Black : HaloTheme.White70);
        }

        private void OnIslandMouseWheel(object sender, MouseWheelEventArgs e)
        {
            // Instant guard: ignore accidental scroll flick until pointer rests >= 40ms
            if ((Environment.TickCount - _pointerEnterMs) < 40) return;

            if (_mode == IslandMode.Compact || _mode == IslandMode.HudPop)
            {
                _audio.StepVolume(e.Delta > 0 ? 4 : -4);
                int v = _audio.GetVolumePercent();
                bool m = _audio.IsMuted();
                _lastVolume = v;
                _lastMuted = m;
                UpdateMuteVisual(m);
                ShowHudMoment(m ? HaloTheme.IcMute : HaloTheme.IcSpeaker, m ? HaloTheme.Red : HaloTheme.Ink, v + "%", v, 1550);
                e.Handled = true;
                return;
            }
            if (_mode == IslandMode.Expanded && _cfg.ScrollToSwitchTabs)
            {
                // Don't hijack scrolling when hovering inside a populated Clipboard history list
                if (_tab == ActiveTab.Clip && _clipVault.Items.Count > 3) return;
                int step = e.Delta < 0 ? 1 : 3;
                int cur = (int)_tab;
                for (int tries = 0; tries < 4; tries++)
                {
                    cur = (cur + step) % 4;
                    if (IsTabEnabled((ActiveTab)cur))
                    {
                        if (cur != (int)_tab) SelectTab((ActiveTab)cur, true);
                        break;
                    }
                }
                e.Handled = true;
            }
        }

        private void OnIslandDragEnter(object sender, DragEventArgs e)
        {
            if (!_cfg.ShowFileShelf) return;
            if (e.Data.GetDataPresent(DataFormats.FileDrop))
            {
                _draggingFileOver = true;
                e.Effects = DragDropEffects.Copy;
                SelectTab(ActiveTab.Shelf, true);
                RevealFor(4500);
                SetMode(IslandMode.Expanded);
            }
        }

        private void OnIslandDragOver(object sender, DragEventArgs e)
        {
            e.Effects = e.Data.GetDataPresent(DataFormats.FileDrop) ? DragDropEffects.Copy : DragDropEffects.None;
            e.Handled = true;
        }

        private void OnIslandDragLeave(object sender, DragEventArgs e) { _draggingFileOver = false; }

        private void OnIslandDrop(object sender, DragEventArgs e)
        {
            _draggingFileOver = false;
            if (!_cfg.ShowFileShelf) return;
            try
            {
                string[] files = e.Data.GetData(DataFormats.FileDrop) as string[];
                if (files == null || files.Length == 0) return;
                int added = 0;
                for (int i = 0; i < files.Length; i++)
                {
                    string f = files[i];
                    if (!string.IsNullOrWhiteSpace(f) && !_shelfFiles.Contains(f))
                    {
                        _shelfFiles.Insert(0, f);
                        added++;
                        if (_shelfFiles.Count > 8) _shelfFiles.RemoveAt(_shelfFiles.Count - 1);
                    }
                }
                RefreshShelfUI();
                if (added > 0) _spW.Kick(100);
            }
            catch { }
        }

        private void RefreshShelfUI()
        {
            if (_shelfWrap == null) return;
            _shelfWrap.Children.Clear();
            _shelfEmptyHint.Visibility = _shelfFiles.Count == 0 ? Visibility.Visible : Visibility.Collapsed;
            _shelfCountText.Text = _shelfFiles.Count == 0
                ? "Drop files here to stash"
                : (_shelfFiles.Count + (_shelfFiles.Count == 1 ? " file stashed" : " files stashed"));

            for (int i = 0; i < _shelfFiles.Count && i < 6; i++)
            {
                string filePath = _shelfFiles[i];
                string name = System.IO.Path.GetFileName(filePath);
                if (string.IsNullOrWhiteSpace(name)) name = filePath;
                string ext = (System.IO.Path.GetExtension(filePath) ?? "").TrimStart('.').ToUpperInvariant();
                if (ext.Length > 4) ext = ext.Substring(0, 4);
                if (string.IsNullOrEmpty(ext)) ext = "DIR";

                var chip = new Border();
                chip.CornerRadius = new CornerRadius(11);
                chip.Background = SurfaceFillBrush();
                chip.BorderBrush = SurfaceBorderBrush();
                chip.BorderThickness = new Thickness(_cfg.LiquidGlass ? 0.8 : 0.0);
                chip.Padding = new Thickness(7, 5, 8, 5);
                chip.Margin = new Thickness(0, 0, 6, 6);
                chip.MaxWidth = 166;
                chip.Cursor = Cursors.Hand;
                chip.ToolTip = filePath;

                var sp = new StackPanel();
                sp.Orientation = Orientation.Horizontal;
                sp.VerticalAlignment = VerticalAlignment.Center;

                var badge = new Border();
                badge.CornerRadius = new CornerRadius(6);
                badge.Background = HaloTheme.Brush(Color.FromArgb(46, 255, 255, 255));
                badge.Padding = new Thickness(5, 1.5, 5, 1.5);
                var extTb = new TextBlock();
                extTb.Text = ext;
                extTb.Foreground = HaloTheme.Brush(HaloTheme.Ink);
                extTb.FontFamily = new FontFamily("Segoe UI Semibold");
                extTb.FontSize = 9;
                badge.Child = extTb;
                sp.Children.Add(badge);

                var tb = new TextBlock();
                tb.Text = name;
                tb.Foreground = HaloTheme.Brush(HaloTheme.Ink);
                tb.FontFamily = new FontFamily("Segoe UI Semibold");
                tb.FontSize = 11;
                tb.Margin = new Thickness(6, 0, 6, 0);
                tb.MaxWidth = 96;
                tb.TextTrimming = TextTrimming.CharacterEllipsis;
                sp.Children.Add(tb);

                var rm = new TextBlock();
                rm.Text = "×";
                rm.Foreground = HaloTheme.Brush(HaloTheme.White55);
                rm.FontSize = 12;
                rm.FontWeight = FontWeights.Bold;
                rm.Cursor = Cursors.Hand;
                rm.MouseLeftButtonDown += delegate(object s, MouseButtonEventArgs e)
                {
                    _shelfFiles.Remove(filePath);
                    RefreshShelfUI();
                    e.Handled = true;
                };
                sp.Children.Add(rm);
                chip.Child = sp;

                chip.MouseLeftButtonDown += delegate(object s, MouseButtonEventArgs e)
                {
                    _shelfDragStart = e.GetPosition(chip);
                    _shelfDragFile = filePath;
                    e.Handled = true;
                };
                chip.MouseMove += delegate(object s, MouseEventArgs e)
                {
                    if (e.LeftButton == MouseButtonState.Pressed && _shelfDragFile == filePath)
                    {
                        Point cur = e.GetPosition(chip);
                        if (Math.Abs(cur.X - _shelfDragStart.X) > 6 || Math.Abs(cur.Y - _shelfDragStart.Y) > 6)
                        {
                            _shelfDragFile = null;
                            try
                            {
                                var data = new DataObject();
                                var col = new StringCollection();
                                col.Add(filePath);
                                data.SetFileDropList(col);
                                DragDrop.DoDragDrop(chip, data, DragDropEffects.Copy | DragDropEffects.Move);
                            }
                            catch { }
                        }
                    }
                };
                chip.MouseLeftButtonUp += delegate(object s, MouseButtonEventArgs e)
                {
                    if (_shelfDragFile == filePath)
                    {
                        _shelfDragFile = null;
                        try { Process.Start(new ProcessStartInfo(filePath) { UseShellExecute = true }); } catch { }
                    }
                    e.Handled = true;
                };

                _shelfWrap.Children.Add(chip);
            }

            if (_mode == IslandMode.Expanded && _tab == ActiveTab.Shelf) UpdateSpringTargets(true);
        }

        private void RefreshClipUI()
        {
            if (_clipList == null) return;
            _clipList.Children.Clear();
            var items = _clipVault.Items;
            if (items.Count == 0)
            {
                var empty = new TextBlock();
                empty.Text = "Copied images, files, links, and text appear here";
                empty.Foreground = HaloTheme.Brush(HaloTheme.White55);
                empty.FontFamily = new FontFamily("Segoe UI");
                empty.FontSize = 11.5;
                empty.HorizontalAlignment = HorizontalAlignment.Center;
                empty.Margin = new Thickness(0, 26, 0, 0);
                _clipList.Children.Add(empty);
                return;
            }
            for (int i = 0; i < items.Count && i < 10; i++)
            {
                ClipEntry entry = items[i];
                var row = new Border();
                row.CornerRadius = new CornerRadius(11);
                row.Background = SurfaceFillBrush();
                row.BorderBrush = SurfaceBorderBrush();
                row.BorderThickness = new Thickness(_cfg.LiquidGlass ? 0.8 : 0.0);
                row.Padding = new Thickness(8, 6, 10, 6);
                row.Margin = new Thickness(0, 0, 0, 5);
                row.Cursor = Cursors.Hand;
                AttachPressSquish(row);

                var rg = new Grid();
                rg.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
                rg.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
                rg.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });

                // Left visual: real rounded thumbnail for images/screenshots, or crisp type badge for Files / Links / Text
                if (entry.Kind == ClipKind.Image && entry.Thumb != null)
                {
                    var thumbBox = new Border();
                    thumbBox.Width = 42;
                    thumbBox.Height = 28;
                    thumbBox.CornerRadius = new CornerRadius(6);
                    thumbBox.Clip = new RectangleGeometry(new Rect(0, 0, 42, 28), 6, 6);
                    thumbBox.Margin = new Thickness(0, 0, 9, 0);
                    thumbBox.Background = HaloTheme.Brush(Color.FromArgb(40, 255, 255, 255));
                    var img = new Image();
                    img.Source = entry.Thumb;
                    img.Stretch = Stretch.UniformToFill;
                    thumbBox.Child = img;
                    Grid.SetColumn(thumbBox, 0);
                    rg.Children.Add(thumbBox);
                }
                else
                {
                    var badge = new Border();
                    badge.CornerRadius = new CornerRadius(6);
                    badge.Background = HaloTheme.Brush(entry.Kind == ClipKind.Link
                        ? Color.FromArgb(60, 52, 199, 89)
                        : Color.FromArgb(44, 255, 255, 255));
                    badge.Padding = new Thickness(6, 2, 6, 2);
                    badge.Margin = new Thickness(0, 0, 8, 0);
                    badge.VerticalAlignment = VerticalAlignment.Center;
                    var btb = new TextBlock();
                    btb.Text = entry.Kind == ClipKind.Files ? "FILE" : (entry.Kind == ClipKind.Link ? "LINK" : "TXT");
                    btb.Foreground = HaloTheme.Brush(HaloTheme.Ink);
                    btb.FontFamily = new FontFamily("Segoe UI Semibold");
                    btb.FontSize = 9;
                    badge.Child = btb;
                    Grid.SetColumn(badge, 0);
                    rg.Children.Add(badge);
                }

                var textCol = new StackPanel();
                textCol.VerticalAlignment = VerticalAlignment.Center;
                var tb = new TextBlock();
                tb.Text = entry.Title;
                tb.Foreground = HaloTheme.Brush(HaloTheme.Ink);
                tb.FontFamily = new FontFamily("Segoe UI Semibold");
                tb.FontSize = 11.5;
                tb.TextTrimming = TextTrimming.CharacterEllipsis;
                textCol.Children.Add(tb);

                if (entry.Kind == ClipKind.Image || entry.Kind == ClipKind.Files)
                {
                    var sub = new TextBlock();
                    sub.Text = entry.Subtitle;
                    sub.Foreground = HaloTheme.Brush(HaloTheme.White55);
                    sub.FontFamily = new FontFamily("Segoe UI");
                    sub.FontSize = 10;
                    textCol.Children.Add(sub);
                }
                Grid.SetColumn(textCol, 1);
                rg.Children.Add(textCol);

                var copyTag = new TextBlock();
                copyTag.Text = "Copy";
                copyTag.Foreground = HaloTheme.Brush(HaloTheme.White55);
                copyTag.FontFamily = new FontFamily("Segoe UI Semibold");
                copyTag.FontSize = 10;
                copyTag.Margin = new Thickness(8, 0, 0, 0);
                copyTag.VerticalAlignment = VerticalAlignment.Center;
                Grid.SetColumn(copyTag, 2);
                rg.Children.Add(copyTag);

                row.Child = rg;
                row.MouseEnter += delegate { row.Background = SurfaceHoverBrush(); };
                row.MouseLeave += delegate { row.Background = SurfaceFillBrush(); };
                row.MouseLeftButtonDown += delegate(object s, MouseButtonEventArgs e)
                {
                    if (IsClickGuarded()) { e.Handled = true; return; }
                    if (_clipVault.CopyBack(entry))
                    {
                        string msg = entry.Kind == ClipKind.Image ? "Image copied"
                            : (entry.Kind == ClipKind.Files ? "Files copied" : "Copied");
                        ShowHudMoment(HaloTheme.IcCheck, HaloTheme.Green, msg, -1, 1600);
                    }
                    e.Handled = true;
                };
                _clipList.Children.Add(row);
            }
            if (_mode == IslandMode.Expanded && _tab == ActiveTab.Clip) UpdateSpringTargets(true);
        }

        private sealed class UniformGridLikeRow : Grid
        {
            public void AddTile(UIElement tile)
            {
                int idx = ColumnDefinitions.Count;
                if (idx > 0)
                {
                    ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(6) });
                    idx++;
                }
                ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
                Grid.SetColumn(tile, idx);
                Children.Add(tile);
            }
        }

        private const int HOTKEY_ID = 9001;
        private const uint MOD_ALT = 0x0001;
        private const uint VK_H = 0x48;
        private const int WM_HOTKEY = 0x0312;

        private IntPtr WndProcHook(IntPtr hwnd, int msg, IntPtr wParam, IntPtr lParam, ref bool handled)
        {
            if (msg == WM_HOTKEY && wParam.ToInt32() == HOTKEY_ID)
            {
                handled = true;
                RevealFor(Math.Max(5000, _cfg.AutoHideSeconds * 1000));
                if (_mode == IslandMode.Hidden)
                {
                    SetMode(IslandMode.Compact);
                }
                else if (_mode == IslandMode.Compact || _mode == IslandMode.HudPop)
                {
                    SetMode(IslandMode.Expanded);
                }
                else
                {
                    _pinned = false;
                    UpdatePinVisual();
                    if (ShouldStayCompact() && _cfg.TriggerMode == "Always")
                        SetMode(IslandMode.Compact);
                    else
                        SetMode(IslandMode.Hidden);
                }
            }
            return IntPtr.Zero;
        }

        [DllImport("user32.dll")] private static extern int GetWindowLong(IntPtr hWnd, int nIndex);
        [DllImport("user32.dll")] private static extern int SetWindowLong(IntPtr hWnd, int nIndex, int dwNewLong);
        [DllImport("user32.dll")] private static extern bool RegisterHotKey(IntPtr hWnd, int id, uint fsModifiers, uint vk);
        [DllImport("user32.dll")] private static extern bool UnregisterHotKey(IntPtr hWnd, int id);
    }
}
