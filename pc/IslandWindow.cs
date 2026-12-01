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
using System.Windows.Media.Effects;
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

        // Window chrome & pure matte black layered visuals (no Liquid Glass haze)
        private readonly Grid _canvasHost;
        private readonly Border _shell;
        private readonly ScaleTransform _liquidScale;
        private readonly Grid _shellGrid;
        private readonly Image _wallpaperImg;
        private readonly Border _wallpaperDim;
        private readonly Border _albumWash;
        private readonly Border _edgeHairline;
        private readonly Grid _contentHost;

        // Camera alignment reticle (shown during "Detect where the camera is")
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

        // HUD Pop view (Volume / Battery / Privacy / Saved checkmark)
        private readonly Grid _hudView;
        private readonly ContentControl _hudIcon;
        private readonly Border _hudBarTrack;
        private readonly Border _hudBarFill;
        private readonly TextBlock _hudLabel;

        // Expanded card view
        private readonly Grid _expandedView;
        private readonly Border[] _tabButtons = new Border[4];
        private readonly Border _pinBtn;
        private readonly Grid _tabBodyHost;

        // Tab 0: Media (with interactive seekable timeline scrubber!)
        private readonly Grid _mediaTab;
        private readonly Image _mediaArt;
        private readonly Border _mediaArtPlaceholder;
        private readonly TextBlock _mediaTitle;
        private readonly TextBlock _mediaArtist;
        private readonly StackPanel _mediaWave;
        private readonly Rectangle[] _mediaBars = new Rectangle[5];
        private readonly TextBlock _mediaElapsedText;
        private readonly TextBlock _mediaDurationText;
        private readonly Border _scrubTrack;
        private readonly Border _scrubFill;
        private readonly ContentControl _playIconHost;
        private readonly Border _volTrack;
        private readonly Border _volFill;
        private readonly TextBlock _volPctText;
        private readonly ContentControl _volIconHost;

        // Tab 1: File Shelf
        private readonly Grid _shelfTab;
        private readonly WrapPanel _shelfWrap;
        private readonly TextBlock _shelfEmptyHint;
        private readonly TextBlock _shelfCountText;
        private readonly List<string> _shelfFiles = new List<string>();

        // Tab 2: Quick Hub
        private readonly Grid _hubTab;
        private readonly TextBlock _hubCpuVal;
        private readonly TextBlock _hubRamVal;
        private readonly TextBlock _hubBatVal;
        private readonly TextBlock _hubCamVal;
        private readonly Border _hubTimerTile;
        private readonly TextBlock _hubTimerLabel;
        private readonly Border _hubMuteTile;
        private readonly TextBlock _hubMuteLabel;

        // Tab 3: Clipboard
        private readonly Grid _clipTab;
        private readonly StackPanel _clipList;
        private readonly List<string> _clipHistory = new List<string>();
        private string _lastClipText = "";

        // Exact closed-form springs
        private readonly Spring _spW = new Spring(176.0, 0.3);
        private readonly Spring _spH = new Spring(0.0, 0.3);
        private readonly Spring _spR = new Spring(15.0, 0.2);
        private readonly Spring _spY = new Spring(-40.0, 0.3);
        private readonly Spring _spAlpha = new Spring(0.0, 0.008);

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
        private long _leaveStartMs = 0;
        private long _timerEndMs = 0;

        // Hardware state trackers
        private int _lastVolume = -1;
        private bool _lastMuted = false;
        private bool _lastCharging = false;
        private bool _batteryInit = false;
        private int _lastBatteryPct = 100;
        private CameraStatus _camStatus = new CameraStatus();
        private bool _prevCamInUse = false;
        private double _wavePhase = 0.0;
        private string _loadedWallpaperPath = "";
        private Point _shelfDragStart;
        private string _shelfDragFile;

        private readonly DispatcherTimer _wiggleTimer; // 120Hz (8ms) ultra-responsive wiggle sampler
        private readonly DispatcherTimer _fastTimer;   // 30Hz state / HUD / hover manager
        private readonly DispatcherTimer _slowTimer;   // 1Hz SMTC / telemetry / camera / clipboard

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
            Height = 310;

            _canvasHost = new Grid();
            _canvasHost.Background = Brushes.Transparent;

            _liquidScale = new ScaleTransform(1.0, 1.0);
            _shell = new Border();
            _shell.HorizontalAlignment = HorizontalAlignment.Center;
            _shell.VerticalAlignment = VerticalAlignment.Top;
            _shell.RenderTransformOrigin = new Point(0.5, 0.0);
            _shell.RenderTransform = _liquidScale;
            _shell.Background = HaloTheme.Brush(HaloTheme.Black);
            _shell.CornerRadius = new CornerRadius(15);
            _shell.SnapsToDevicePixels = true;
            _shell.Effect = new DropShadowEffect
            {
                Color = Colors.Black,
                BlurRadius = 24,
                ShadowDepth = 6,
                Opacity = 0.56,
                Direction = 270
            };

            _shellGrid = new Grid();
            _shellGrid.ClipToBounds = true;

            // Layer 1: Custom Island Wallpaper (optional)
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

            // Layer 3: Subtle Album Art Ambient Glow (pure dark surface, zero glass haze)
            _albumWash = new Border();
            _albumWash.Opacity = 0.0;
            _albumWash.IsHitTestVisible = false;
            _shellGrid.Children.Add(_albumWash);

            // Layer 4: Content Area
            _contentHost = new Grid();
            _shellGrid.Children.Add(_contentHost);

            // Layer 5: Camera Alignment Reticle Overlay (only visible during camera calibration)
            _cameraGuideOverlay = BuildCameraGuideOverlay();
            _shellGrid.Children.Add(_cameraGuideOverlay);

            // Layer 6: Ultra-subtle precision dark edge hairline (no glass sheen!)
            _edgeHairline = new Border();
            _edgeHairline.IsHitTestVisible = false;
            _edgeHairline.BorderThickness = new Thickness(1.0);
            _edgeHairline.BorderBrush = HaloTheme.Brush(HaloTheme.IslandEdge);
            _shellGrid.Children.Add(_edgeHairline);

            _shell.Child = _shellGrid;
            _canvasHost.Children.Add(_shell);
            Content = _canvasHost;

            // Build views
            _compactView = BuildCompactView(out _compactArt, out _compactArtWrap, out _compactDot, out _compactClock, out _privacyDot, out _compactWave, out _compactRightText, out _compactRightIcon);
            _hudView = BuildHudView(out _hudIcon, out _hudBarTrack, out _hudBarFill, out _hudLabel);
            _expandedView = BuildExpandedView(
                out _pinBtn, out _tabBodyHost,
                out _mediaTab, out _mediaArt, out _mediaArtPlaceholder, out _mediaTitle, out _mediaArtist, out _mediaWave,
                out _mediaElapsedText, out _mediaDurationText, out _scrubTrack, out _scrubFill,
                out _playIconHost, out _volTrack, out _volFill, out _volPctText, out _volIconHost,
                out _shelfTab, out _shelfWrap, out _shelfEmptyHint, out _shelfCountText,
                out _hubTab, out _hubCpuVal, out _hubRamVal, out _hubBatVal, out _hubCamVal, out _hubTimerTile, out _hubTimerLabel, out _hubMuteTile, out _hubMuteLabel,
                out _clipTab, out _clipList);

            _contentHost.Children.Add(_compactView);
            _contentHost.Children.Add(_hudView);
            _contentHost.Children.Add(_expandedView);

            // Shell interactions
            _shell.MouseEnter += delegate
            {
                _isPointerInside = true;
                _hoverStartMs = Environment.TickCount;
                _leaveStartMs = 0;
            };
            _shell.MouseLeave += delegate
            {
                _isPointerInside = false;
                _hoverStartMs = 0;
                _leaveStartMs = Environment.TickCount;
            };
            _shell.MouseLeftButtonDown += delegate(object s, MouseButtonEventArgs e)
            {
                if (_mode == IslandMode.Compact || _mode == IslandMode.HudPop)
                {
                    SetMode(IslandMode.Expanded);
                    e.Handled = true;
                }
            };
            _shell.MouseWheel += OnIslandMouseWheel;

            // Drag & Drop File Shelf
            DragEnter += OnIslandDragEnter;
            DragOver += OnIslandDragOver;
            DragLeave += OnIslandDragLeave;
            Drop += OnIslandDrop;

            SourceInitialized += delegate
            {
                _hwnd = new WindowInteropHelper(this).Handle;
                int ex = GetWindowLong(_hwnd, -20);
                SetWindowLong(_hwnd, -20, ex | 0x00000080 | 0x08000000);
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

            CompositionTarget.Rendering += OnRenderFrame;

            // Ultra-responsive 120Hz (8ms) wiggle & drag-to-top detector
            _wiggleTimer = new DispatcherTimer(DispatcherPriority.Input);
            _wiggleTimer.Interval = TimeSpan.FromMilliseconds(8);
            _wiggleTimer.Tick += OnWiggleTick;
            _wiggleTimer.Start();

            // 30Hz state / HUD / dwell manager
            _fastTimer = new DispatcherTimer();
            _fastTimer.Interval = TimeSpan.FromMilliseconds(32);
            _fastTimer.Tick += OnFastTick;
            _fastTimer.Start();

            // 1Hz SMTC / timeline / CPU / RAM / battery / camera privacy / clipboard
            _slowTimer = new DispatcherTimer();
            _slowTimer.Interval = TimeSpan.FromMilliseconds(1000);
            _slowTimer.Tick += OnSlowTick;
            _slowTimer.Start();

            Loaded += delegate { PollSlowNow(); };
        }

        public CameraStatus LatestCameraStatus { get { return _camStatus; } }

        public void ApplyConfig(HaloConfig cfg, bool replayMotion)
        {
            _cfg = cfg;
            PositionWindowOnMonitor();
            ApplyVisualConfig();

            if (replayMotion)
            {
                if (_mode == IslandMode.Hidden)
                {
                    RevealFor(3200);
                    SetMode(IslandMode.Compact);
                }
                else
                {
                    _spW.Kick(160);
                    _spH.Kick(-70);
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
                _spW.Kick(110);
            }
        }

        public void ShowPreviewCompact()
        {
            RevealFor(4500);
            SetMode(IslandMode.Compact);
            _spW.Kick(130);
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
            var src = PresentationSource.FromVisual(this);
            if (src != null && src.CompositionTarget != null)
                return src.CompositionTarget.TransformToDevice.M11;
            return 1.0;
        }

        private double GetDpiY()
        {
            var src = PresentationSource.FromVisual(this);
            if (src != null && src.CompositionTarget != null)
                return src.CompositionTarget.TransformToDevice.M22;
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

        private void ApplyVisualConfig()
        {
            // Pure matte black base (Liquid Glass completely removed)
            _shell.Background = HaloTheme.Brush(HaloTheme.Black);

            // Optional custom Island Wallpaper
            if (!string.IsNullOrWhiteSpace(_cfg.IslandPicPath) && File.Exists(_cfg.IslandPicPath))
            {
                if (_loadedWallpaperPath != _cfg.IslandPicPath)
                {
                    try
                    {
                        var bi = new BitmapImage();
                        bi.BeginInit();
                        bi.CacheOption = BitmapCacheOption.OnLoad;
                        bi.DecodePixelWidth = 600;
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
                _wallpaperImg.Visibility = _wallpaperImg.Source != null ? Visibility.Visible : Visibility.Collapsed;
                _wallpaperDim.Visibility = _wallpaperImg.Visibility;
                byte dimA = (byte)(255 * Math.Max(0, Math.Min(90, _cfg.PicDim)) / 100.0);
                _wallpaperDim.Background = HaloTheme.Brush(Color.FromArgb(dimA, 0, 0, 0));
            }
            else
            {
                _loadedWallpaperPath = "";
                _wallpaperImg.Source = null;
                _wallpaperImg.Visibility = Visibility.Collapsed;
                _wallpaperDim.Visibility = Visibility.Collapsed;
            }

            UpdateAlbumWash();
        }

        private void UpdateAlbumWash()
        {
            var m = _media.Current;
            if (_cfg.AlbumArtBackdrop && m != null && m.HasSession && m.AlbumArt != null)
            {
                Color c = m.AccentColor;
                _albumWash.Background = new RadialGradientBrush(
                    Color.FromArgb(62, c.R, c.G, c.B),
                    Color.FromArgb(0, c.R, c.G, c.B))
                {
                    GradientOrigin = new Point(0.16, 0.25),
                    Center = new Point(0.16, 0.25),
                    RadiusX = 0.78,
                    RadiusY = 0.90
                };
                double targetOp = _mode == IslandMode.Expanded && _tab == ActiveTab.Media ? 0.92 : 0.35;
                var anim = new DoubleAnimation(targetOp, TimeSpan.FromMilliseconds(320));
                anim.EasingFunction = new CubicEase { EasingMode = EasingMode.EaseOut };
                _albumWash.BeginAnimation(OpacityProperty, anim);
            }
            else
            {
                var anim = new DoubleAnimation(0.0, TimeSpan.FromMilliseconds(260));
                _albumWash.BeginAnimation(OpacityProperty, anim);
            }
        }

        private void SnapHidden()
        {
            _mode = IslandMode.Hidden;
            _spW.Snap(Math.Max(104, _cfg.CompactWidth * 0.7));
            _spH.Snap(4.0);
            _spR.Snap(2.0);
            _spY.Snap(-34.0);
            _spAlpha.Snap(0.0);
            ApplyShellFrame();
            SetClickThrough(true);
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
        /// Smoothly fades & glides a content layer in (zero hard pop transitions!).
        /// </summary>
        private static void AnimateContentReveal(UIElement el, double fromY, double fromScale, int ms)
        {
            el.Visibility = Visibility.Visible;
            var tg = new TransformGroup();
            var sc = new ScaleTransform(fromScale, fromScale);
            var tr = new TranslateTransform(0, fromY);
            tg.Children.Add(sc);
            tg.Children.Add(tr);
            el.RenderTransformOrigin = new Point(0.5, 0.2);
            el.RenderTransform = tg;

            var ease = new CubicEase { EasingMode = EasingMode.EaseOut };
            var dur = TimeSpan.FromMilliseconds(ms);

            el.BeginAnimation(OpacityProperty, new DoubleAnimation(0.0, 1.0, dur) { EasingFunction = ease });
            tr.BeginAnimation(TranslateTransform.YProperty, new DoubleAnimation(fromY, 0.0, dur) { EasingFunction = ease });
            sc.BeginAnimation(ScaleTransform.ScaleXProperty, new DoubleAnimation(fromScale, 1.0, dur) { EasingFunction = ease });
            sc.BeginAnimation(ScaleTransform.ScaleYProperty, new DoubleAnimation(fromScale, 1.0, dur) { EasingFunction = ease });
        }

        private static void AttachPressSquish(FrameworkElement el)
        {
            var sc = new ScaleTransform(1.0, 1.0);
            el.RenderTransformOrigin = new Point(0.5, 0.5);
            el.RenderTransform = sc;
            el.PreviewMouseLeftButtonDown += delegate
            {
                var down = new DoubleAnimation(0.92, TimeSpan.FromMilliseconds(65))
                {
                    EasingFunction = new CubicEase { EasingMode = EasingMode.EaseOut }
                };
                sc.BeginAnimation(ScaleTransform.ScaleXProperty, down);
                sc.BeginAnimation(ScaleTransform.ScaleYProperty, down);
            };
            MouseButtonEventHandler upHandler = delegate
            {
                var up = new DoubleAnimation(1.0, TimeSpan.FromMilliseconds(220))
                {
                    EasingFunction = new BackEase { EasingMode = EasingMode.EaseOut, Amplitude = 0.42 }
                };
                sc.BeginAnimation(ScaleTransform.ScaleXProperty, up);
                sc.BeginAnimation(ScaleTransform.ScaleYProperty, up);
            };
            el.PreviewMouseLeftButtonUp += upHandler;
            el.MouseLeave += delegate
            {
                var back = new DoubleAnimation(1.0, TimeSpan.FromMilliseconds(160));
                sc.BeginAnimation(ScaleTransform.ScaleXProperty, back);
                sc.BeginAnimation(ScaleTransform.ScaleYProperty, back);
            };
        }

        private void SetMode(IslandMode next)
        {
            if (_mode == next)
            {
                UpdateSpringTargets(false);
                return;
            }
            IslandMode prev = _mode;
            _mode = next;

            _compactView.Visibility = Visibility.Collapsed;
            _hudView.Visibility = Visibility.Collapsed;
            _expandedView.Visibility = Visibility.Collapsed;

            if (next == IslandMode.Compact) AnimateContentReveal(_compactView, -4.0, 0.94, 180);
            else if (next == IslandMode.HudPop) AnimateContentReveal(_hudView, -4.0, 0.94, 160);
            else if (next == IslandMode.Expanded) AnimateContentReveal(_expandedView, -8.0, 0.96, 220);

            SetClickThrough(next == IslandMode.Hidden);
            UpdateAlbumWash();

            bool growing = (int)next > (int)prev;
            UpdateSpringTargets(growing);

            if (prev == IslandMode.Hidden && next != IslandMode.Hidden)
            {
                _spY.Kick(125);
                _spH.Kick(95);
            }
            else if (next == IslandMode.Expanded && prev == IslandMode.Compact)
            {
                _spW.Kick(145);
            }
            else if (next == IslandMode.Compact && prev == IslandMode.Expanded)
            {
                _spH.Kick(-85);
            }
        }

        private double TargetExpandedHeight()
        {
            if (_tab == ActiveTab.Media) return 190.0;
            if (_tab == ActiveTab.Shelf) return _shelfFiles.Count > 2 ? 186.0 : 154.0;
            if (_tab == ActiveTab.Hub) return 162.0;
            return 174.0;
        }

        private void UpdateSpringTargets(bool growing)
        {
            double speed = HaloTheme.SpeedMultiplier(_cfg.MotionSpeed);
            double bounce = HaloTheme.BounceDelta(_cfg.MotionBounce);
            double k = (_mode == IslandMode.HudPop ? HaloTheme.StiffMoment : HaloTheme.Stiff) * speed;
            double z = ((growing ? HaloTheme.DampGrow : HaloTheme.DampShrink) + bounce);
            if (z < 0.36) z = 0.36;
            if (z > 0.95) z = 0.95;

            bool notch = _cfg.IslandStyle == "Notch";
            double topY = notch ? 0.0 : _cfg.OffsetY;

            if (_mode == IslandMode.Hidden)
            {
                _spW.To(Math.Max(98.0, _cfg.CompactWidth * 0.70), k, Math.Max(z, 0.80));
                _spH.To(5.0, k * 1.18, Math.Max(z, 0.82));
                _spR.To(2.5, k, 0.86);
                _spY.To(-36.0, k * 1.15, Math.Max(z, 0.82));
                _spAlpha.To(0.0, k * 1.8, 0.96);
            }
            else if (_mode == IslandMode.Compact)
            {
                double w = _cfg.CompactWidth;
                if (_cfg.ShowMedia && _media.Current != null && _media.Current.IsPlaying)
                {
                    w = Math.Max(152.0, Math.Min(206.0, _cfg.CompactWidth));
                }
                double h = _cfg.CompactHeight;
                _spW.To(w, growing ? k * 1.14 : k, z);
                _spH.To(h, growing ? k : k * 1.16, growing ? z : Math.Max(z, 0.74));
                _spR.To(notch ? 14.0 : h / 2.0, k, z);
                _spY.To(topY, k, growing ? z : Math.Max(z, 0.74));
                _spAlpha.To(1.0, k * 1.9, 0.94);
            }
            else if (_mode == IslandMode.HudPop)
            {
                double h = Math.Max(30.0, _cfg.CompactHeight + 2.0);
                _spW.To(Math.Max(188.0, _cfg.CompactWidth + 14.0), k * 1.15, z);
                _spH.To(h, k, z);
                _spR.To(notch ? 15.0 : h / 2.0, k, z);
                _spY.To(topY, k, z);
                _spAlpha.To(1.0, k * 2.0, 0.94);
            }
            else
            {
                double w = _cfg.ExpandedWidth;
                double h = TargetExpandedHeight();
                // Asymmetric spring: width leads height on expansion for fluid Alcove / iOS morph
                _spW.To(w, k * 1.16, z);
                _spH.To(h, k * 0.98, z);
                _spR.To(26.0, k, z);
                _spY.To(topY, k, z);
                _spAlpha.To(1.0, k * 1.9, 0.94);
            }
        }

        private void OnRenderFrame(object sender, EventArgs e)
        {
            long now = Stopwatch.GetTimestamp();
            double dt = _lastRenderTicks == 0 ? (1.0 / 60.0) : (double)(now - _lastRenderTicks) / Stopwatch.Frequency;
            _lastRenderTicks = now;

            bool moving = false;
            if (_spW.Step(dt)) moving = true;
            if (_spH.Step(dt)) moving = true;
            if (_spR.Step(dt)) moving = true;
            if (_spY.Step(dt)) moving = true;
            if (_spAlpha.Step(dt)) moving = true;

            if (moving)
            {
                ApplyShellFrame();
            }
            else if (Math.Abs(_liquidScale.ScaleX - 1.0) > 0.001 || Math.Abs(_liquidScale.ScaleY - 1.0) > 0.001)
            {
                _liquidScale.ScaleX = 1.0;
                _liquidScale.ScaleY = 1.0;
            }

            // Live beat bars
            if (_mode != IslandMode.Hidden && _cfg.ShowMedia && _media.Current != null && _media.Current.IsPlaying)
            {
                _wavePhase += dt * 7.8;
                float peak = _audio.GetAudioPeak();
                double energy = 0.24 + Math.Min(1.0, peak * 1.9) * 0.76;
                AnimateBars(_compactBars, 12.0, energy);
                AnimateBars(_mediaBars, 20.0, energy);
            }
        }

        private void AnimateBars(Rectangle[] bars, double maxH, double energy)
        {
            for (int i = 0; i < bars.Length; i++)
            {
                if (bars[i] == null) continue;
                double wave = 0.45 + 0.55 * Math.Sin(_wavePhase * (1.0 + i * 0.23) + i * 1.35);
                double h = 3.0 + (maxH - 3.0) * wave * energy;
                bars[i].Height = h;
            }
        }

        private void ApplyShellFrame()
        {
            double w = Math.Max(40.0, _spW.Value);
            double h = Math.Max(4.0, _spH.Value);
            double r = Math.Max(2.0, Math.Min(_spR.Value, h / 2.0));
            double a = Math.Max(0.0, Math.Min(1.0, _spAlpha.Value));

            // Subtle velocity-driven liquid squash & stretch (ported from mobile Halo computeLiquid)
            double cap = _mode == IslandMode.Expanded ? 0.015 : 0.035;
            double sx = 1.0 + Math.Max(-cap, Math.Min(cap, (_spW.Velocity / 4800.0) - (_spH.Velocity / 7200.0)));
            double sy = 1.0 + Math.Max(-cap, Math.Min(cap, (_spH.Velocity / 4800.0) - (_spW.Velocity / 7200.0)));
            _liquidScale.ScaleX = sx;
            _liquidScale.ScaleY = sy;

            bool notch = _cfg.IslandStyle == "Notch";
            var cr = notch ? new CornerRadius(0, 0, r, r) : new CornerRadius(r);

            _shell.Width = w;
            _shell.Height = h;
            _shell.CornerRadius = cr;
            _shell.Margin = new Thickness(0, _spY.Value, 0, 0);
            _shell.Opacity = a;

            _edgeHairline.CornerRadius = cr;
            _wallpaperDim.CornerRadius = cr;
            _albumWash.CornerRadius = cr;

            _shellGrid.Clip = new RectangleGeometry(new Rect(0, 0, w, h), r, r);
        }

        /// <summary>
        /// High-frequency 120Hz (8ms) trigger loop: makes cursor wiggle and file-drag reveal feel instantaneous!
        /// </summary>
        private void OnWiggleTick(object sender, EventArgs e)
        {
            var mon = SystemTelemetry.GetMonitor(_cfg.MonitorIndex);
            bool fs = _cfg.HideInFullscreen && SystemTelemetry.IsFullscreenActive(mon, _hwnd);
            if (fs && !_pinned && !_cameraGuideActive && !_draggingFileOver) return;

            // Global file-drag reveal
            if (_cfg.ShowFileShelf && _mode == IslandMode.Hidden && SystemTelemetry.IsLeftMouseDown())
            {
                if (SystemTelemetry.IsTopCenterHover(mon, EffectiveOffsetX(), 180, 34))
                {
                    SelectTab(ActiveTab.Shelf);
                    RevealFor(4500);
                    SetMode(IslandMode.Expanded);
                    return;
                }
            }

            // Ultra-responsive wiggle at top edge
            if (_telemetry.CheckTopWiggle(mon, _cfg.WiggleSensitivity))
            {
                RevealFor(Math.Max(3800, _cfg.AutoHideSeconds * 1000));
                if (_mode == IslandMode.Hidden)
                {
                    SetMode(IslandMode.Compact);
                }
                else if (_mode == IslandMode.Compact)
                {
                    SetMode(IslandMode.Expanded);
                }
                else if (_mode == IslandMode.Expanded && !_pinned)
                {
                    SetMode(_cfg.TriggerMode == "Always" ? IslandMode.Compact : IslandMode.Hidden);
                }
                return;
            }

            // Hover trigger mode
            if (_cfg.TriggerMode == "Hover" && _mode == IslandMode.Hidden)
            {
                if (SystemTelemetry.IsTopCenterHover(mon, EffectiveOffsetX(), 120, 12))
                {
                    RevealFor(Math.Max(3800, _cfg.AutoHideSeconds * 1000));
                    SetMode(IslandMode.Compact);
                }
            }
        }

        private void OnFastTick(object sender, EventArgs e)
        {
            long now = Environment.TickCount;
            var mon = SystemTelemetry.GetMonitor(_cfg.MonitorIndex);

            bool fs = _cfg.HideInFullscreen && SystemTelemetry.IsFullscreenActive(mon, _hwnd);
            if (fs && !_pinned && !_cameraGuideActive && _mode != IslandMode.Hidden && !_draggingFileOver)
            {
                SetMode(IslandMode.Hidden);
                return;
            }

            // Volume / Mute HUD
            if (_cfg.ShowVolumeHud)
            {
                int vol = _audio.GetVolumePercent();
                bool muted = _audio.IsMuted();
                if (_lastVolume >= 0 && (vol != _lastVolume || muted != _lastMuted))
                {
                    _lastVolume = vol;
                    _lastMuted = muted;
                    UpdateVolumeControls(vol, muted);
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
                    UpdateVolumeControls(vol, muted);
                }
            }

            // Smooth hover dwell to expand (170ms)
            if (_mode == IslandMode.Compact && _isPointerInside && !_cameraGuideActive && _hoverStartMs > 0 && (now - _hoverStartMs) > 170)
            {
                _hoverStartMs = 0;
                SetMode(IslandMode.Expanded);
            }

            // Smooth auto-collapse when cursor leaves Expanded
            if (_mode == IslandMode.Expanded && !_isPointerInside && !_pinned && !_draggingFileOver && _leaveStartMs > 0 && (now - _leaveStartMs) > 460)
            {
                _leaveStartMs = 0;
                if (ShouldStayCompact()) SetMode(IslandMode.Compact);
                else SetMode(IslandMode.Hidden);
            }

            // HUD Pop expiry
            if (_mode == IslandMode.HudPop && now > _hudUntilMs)
            {
                if (ShouldStayCompact()) SetMode(IslandMode.Compact);
                else SetMode(IslandMode.Hidden);
            }

            // Compact auto-hide
            if (_mode == IslandMode.Compact && !_isPointerInside && !_pinned && !_cameraGuideActive && !ShouldStayCompact())
            {
                SetMode(IslandMode.Hidden);
            }

            // Countdown timer
            if (_timerEndMs > 0)
            {
                long rem = _timerEndMs - now;
                if (rem <= 0)
                {
                    _timerEndMs = 0;
                    _hubTimerLabel.Text = "5m Timer";
                    _hubTimerTile.Background = HaloTheme.Brush(HaloTheme.TileIdle);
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

            // Smooth live scrubber advance while expanded on Media tab
            if (_mode == IslandMode.Expanded && _tab == ActiveTab.Media && _cfg.ShowMedia)
            {
                UpdateScrubberUI();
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
            if (_cfg.TriggerMode == "Smart" && _cfg.ShowMedia && _media.Current != null && _media.Current.IsPlaying) return true;
            return false;
        }

        private void OnSlowTick(object sender, EventArgs e)
        {
            PollSlowNow();
        }

        private async void PollSlowNow()
        {
            _compactClock.Text = DateTime.Now.ToString("HH:mm");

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

            // Camera & Microphone privacy check
            _camStatus = SystemTelemetry.DetectCameraAndPrivacy();
            if (_cfg.ShowPrivacyIndicator)
            {
                if (_camStatus.CameraInUse && !_prevCamInUse)
                {
                    ShowHudMoment(HaloTheme.IcCamera, HaloTheme.Green, "Camera on", -1, 2000);
                }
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

            // Telemetry cards in Quick Hub
            _telemetry.SampleCpu();
            _hubCpuVal.Text = _telemetry.CpuPercent + "%";
            _hubRamVal.Text = _telemetry.RamPercent() + "%";
            _hubBatVal.Text = hasBat ? (batPct + (charging ? "% ⚡" : "%")) : (SystemTelemetry.IsOnline() ? "Online" : "Offline");
            if (_camStatus.CameraInUse)
            {
                _hubCamVal.Text = "Cam On";
                _hubCamVal.Foreground = HaloTheme.Brush(HaloTheme.Green);
            }
            else if (_camStatus.MicInUse)
            {
                _hubCamVal.Text = "Mic On";
                _hubCamVal.Foreground = HaloTheme.Brush(HaloTheme.Orange);
            }
            else
            {
                _hubCamVal.Text = _camStatus.HardwareFound ? "Ready" : "None";
                _hubCamVal.Foreground = HaloTheme.Brush(HaloTheme.White70);
            }

            // Clipboard history
            if (_cfg.ShowClipboard)
            {
                try
                {
                    if (Clipboard.ContainsText())
                    {
                        string t = (Clipboard.GetText() ?? "").Trim();
                        if (!string.IsNullOrEmpty(t) && t != _lastClipText)
                        {
                            _lastClipText = t;
                            AddClipEntry(t);
                        }
                    }
                }
                catch { }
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

            if (_cfg.TriggerMode == "Smart" && playing && _mode == IslandMode.Hidden)
            {
                var mon = SystemTelemetry.GetMonitor(_cfg.MonitorIndex);
                if (!(_cfg.HideInFullscreen && SystemTelemetry.IsFullscreenActive(mon, _hwnd)))
                    SetMode(IslandMode.Compact);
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

                // Tint beat bars subtly with the album's colour (or clean white)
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
                string sub = m.Artist;
                if (!string.IsNullOrWhiteSpace(m.SourceApp))
                    sub = string.IsNullOrWhiteSpace(sub) ? m.SourceApp : (sub + "  ·  " + m.SourceApp);
                _mediaArtist.Text = string.IsNullOrWhiteSpace(sub) ? "Active Media" : sub;
                _mediaArt.Source = m.AlbumArt;
                _mediaArt.Visibility = m.AlbumArt != null ? Visibility.Visible : Visibility.Collapsed;
                _mediaArtPlaceholder.Visibility = m.AlbumArt == null ? Visibility.Visible : Visibility.Collapsed;
                _playIconHost.Content = HaloTheme.Icon(playing ? HaloTheme.IcPause : HaloTheme.IcPlay, 15, HaloTheme.Black);
                _mediaWave.Opacity = playing ? 1.0 : 0.22;
            }
            else
            {
                _mediaTitle.Text = "Nothing playing";
                _mediaArtist.Text = "Play Spotify, YouTube, or any media app";
                _mediaArt.Source = null;
                _mediaArt.Visibility = Visibility.Collapsed;
                _mediaArtPlaceholder.Visibility = Visibility.Visible;
                _playIconHost.Content = HaloTheme.Icon(HaloTheme.IcPlay, 15, HaloTheme.Black);
                _mediaWave.Opacity = 0.18;
            }

            UpdateScrubberUI();
            UpdateAlbumWash();
        }

        private void UpdateScrubberUI()
        {
            var m = _media.Current;
            if (m == null || !m.HasSession || m.Duration.TotalSeconds <= 1.0)
            {
                _mediaElapsedText.Text = "0:00";
                _mediaDurationText.Text = "0:00";
                _scrubFill.Width = 0;
                return;
            }
            TimeSpan pos = m.Position;
            if (m.IsPlaying)
            {
                pos = pos + (DateTime.UtcNow - m.LastUpdatedUtc);
                if (pos > m.Duration) pos = m.Duration;
            }
            _mediaElapsedText.Text = FormatTime(pos);
            _mediaDurationText.Text = FormatTime(m.Duration);
            double trackW = _scrubTrack.ActualWidth > 10 ? _scrubTrack.ActualWidth : 280.0;
            double frac = Math.Max(0.0, Math.Min(1.0, pos.TotalSeconds / m.Duration.TotalSeconds));
            _scrubFill.Width = trackW * frac;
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
            _compactDot.Visibility = Visibility.Visible;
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
            _spW.Kick(85);
        }

        private void UpdateVolumeControls(int vol, bool muted)
        {
            _volPctText.Text = muted ? "Mute" : (vol + "%");
            _volIconHost.Content = HaloTheme.Icon(muted ? HaloTheme.IcMute : HaloTheme.IcSpeaker, 13, muted ? HaloTheme.Red : HaloTheme.White70);
            double trackW = _volTrack.ActualWidth > 10 ? _volTrack.ActualWidth : 120.0;
            _volFill.Width = muted ? 0.0 : (trackW * Math.Max(0, Math.Min(100, vol)) / 100.0);
            _hubMuteTile.Background = HaloTheme.Brush(muted ? HaloTheme.Ink : HaloTheme.TileIdle);
            _hubMuteLabel.Foreground = HaloTheme.Brush(muted ? HaloTheme.Black : HaloTheme.White70);
        }

        // =====================================================================
        // View Builders (Redesigned Pure Matte Black Look & Feel)
        // =====================================================================

        private Border BuildCameraGuideOverlay()
        {
            var b = new Border();
            b.Background = HaloTheme.Brush(Color.FromArgb(220, 0, 0, 0));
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
            g.Margin = new Thickness(11, 0, 11, 0);

            var left = new StackPanel();
            left.Orientation = Orientation.Horizontal;
            left.VerticalAlignment = VerticalAlignment.Center;
            left.HorizontalAlignment = HorizontalAlignment.Left;

            artWrap = new Border();
            artWrap.Width = 19;
            artWrap.Height = 19;
            artWrap.CornerRadius = new CornerRadius(9.5);
            artWrap.ClipToBounds = true;
            artWrap.Background = HaloTheme.Brush(HaloTheme.CardElevated);
            artWrap.Visibility = Visibility.Collapsed;
            art = new Image();
            art.Stretch = Stretch.UniformToFill;
            artWrap.Child = art;
            left.Children.Add(artWrap);

            dot = new Ellipse();
            dot.Width = 5.5;
            dot.Height = 5.5;
            dot.Fill = HaloTheme.Brush(HaloTheme.Green);
            dot.Margin = new Thickness(0, 0, 6, 0);
            dot.VerticalAlignment = VerticalAlignment.Center;
            left.Children.Add(dot);

            clock = new TextBlock();
            clock.Text = DateTime.Now.ToString("HH:mm");
            clock.Foreground = HaloTheme.Brush(HaloTheme.Ink);
            clock.FontFamily = new FontFamily("Segoe UI Semibold");
            clock.FontSize = 12;
            clock.VerticalAlignment = VerticalAlignment.Center;
            left.Children.Add(clock);

            privacyDot = new Ellipse();
            privacyDot.Width = 6;
            privacyDot.Height = 6;
            privacyDot.Fill = HaloTheme.Brush(HaloTheme.Green);
            privacyDot.Margin = new Thickness(6, 0, 0, 0);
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
            wave.Height = 13;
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
                r.Margin = new Thickness(i == 0 ? 0 : 2.2, 0, 0, 0);
                _compactBars[i] = r;
                wave.Children.Add(r);
            }
            right.Children.Add(wave);

            rightIcon = new ContentControl();
            rightIcon.VerticalAlignment = VerticalAlignment.Center;
            rightIcon.Margin = new Thickness(0, 0, 4, 0);
            rightIcon.Visibility = Visibility.Collapsed;
            right.Children.Add(rightIcon);

            rightTxt = new TextBlock();
            rightTxt.Text = "100%";
            rightTxt.Foreground = HaloTheme.Brush(HaloTheme.White70);
            rightTxt.FontFamily = new FontFamily("Segoe UI Semibold");
            rightTxt.FontSize = 11.5;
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
            barTrack.Background = HaloTheme.Brush(HaloTheme.TileHover);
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
            out Border pinBtn, out Grid tabBodyHost,
            out Grid mediaTab, out Image mediaArt, out Border mediaArtPh, out TextBlock mediaTitle, out TextBlock mediaArtist, out StackPanel mediaWave,
            out TextBlock elapsedTxt, out TextBlock durTxt, out Border scrubTrack, out Border scrubFill,
            out ContentControl playIconHost, out Border volTrack, out Border volFill, out TextBlock volPct, out ContentControl volIconHost,
            out Grid shelfTab, out WrapPanel shelfWrap, out TextBlock shelfEmpty, out TextBlock shelfCount,
            out Grid hubTab, out TextBlock hubCpu, out TextBlock hubRam, out TextBlock hubBat, out TextBlock hubCam,
            out Border hubTimerTile, out TextBlock hubTimerLabel, out Border hubMuteTile, out TextBlock hubMuteLabel,
            out Grid clipTab, out StackPanel clipList)
        {
            var root = new Grid();
            root.Margin = new Thickness(15, 11, 15, 13);
            root.Visibility = Visibility.Collapsed;
            root.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
            root.RowDefinitions.Add(new RowDefinition { Height = new GridLength(1, GridUnitType.Star) });

            // Top segmented bar
            var topBar = new Grid();
            topBar.Margin = new Thickness(0, 0, 0, 11);

            var tabs = new StackPanel();
            tabs.Orientation = Orientation.Horizontal;
            tabs.HorizontalAlignment = HorizontalAlignment.Left;
            tabs.VerticalAlignment = VerticalAlignment.Center;

            _tabButtons[0] = MakeTabPill(ActiveTab.Media, HaloTheme.IcNote, "Media");
            _tabButtons[1] = MakeTabPill(ActiveTab.Shelf, HaloTheme.IcFolder, "Shelf");
            _tabButtons[2] = MakeTabPill(ActiveTab.Hub, HaloTheme.IcGrid, "Hub");
            _tabButtons[3] = MakeTabPill(ActiveTab.Clip, HaloTheme.IcClip, "Clip");
            for (int i = 0; i < 4; i++) tabs.Children.Add(_tabButtons[i]);
            topBar.Children.Add(tabs);

            var rightBtns = new StackPanel();
            rightBtns.Orientation = Orientation.Horizontal;
            rightBtns.HorizontalAlignment = HorizontalAlignment.Right;
            rightBtns.VerticalAlignment = VerticalAlignment.Center;

            pinBtn = MakeCircleIconBtn(HaloTheme.IcPin, 11.5, "Pin island open", delegate
            {
                _pinned = !_pinned;
                UpdatePinVisual();
            });
            pinBtn.Margin = new Thickness(0, 0, 5, 0);
            rightBtns.Children.Add(pinBtn);

            var settingsBtn = MakeCircleIconBtn(HaloTheme.IcSettings, 11.5, "Halo Settings", delegate
            {
                if (_openSettings != null) _openSettings();
            });
            settingsBtn.Margin = new Thickness(0, 0, 5, 0);
            rightBtns.Children.Add(settingsBtn);

            var closeBtn = MakeCircleIconBtn(HaloTheme.IcClose, 10.5, "Hide island", delegate
            {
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

            // --- TAB 0: MEDIA (with interactive scrubber!) ---
            mediaTab = new Grid();
            mediaTab.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
            mediaTab.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
            mediaTab.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });

            var mediaTop = new Grid();
            mediaTop.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
            mediaTop.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
            mediaTop.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });

            var artBox = new Border();
            artBox.Width = 56;
            artBox.Height = 56;
            artBox.CornerRadius = new CornerRadius(15);
            artBox.ClipToBounds = true;
            artBox.Background = HaloTheme.Brush(HaloTheme.TileIdle);
            var artGrid = new Grid();
            mediaArt = new Image();
            mediaArt.Stretch = Stretch.UniformToFill;
            mediaArt.Visibility = Visibility.Collapsed;
            mediaArtPh = new Border();
            mediaArtPh.Child = HaloTheme.Icon(HaloTheme.IcNote, 22, HaloTheme.White55);
            artGrid.Children.Add(mediaArtPh);
            artGrid.Children.Add(mediaArt);
            artBox.Child = artGrid;
            Grid.SetColumn(artBox, 0);
            mediaTop.Children.Add(artBox);

            var metaStack = new StackPanel();
            metaStack.VerticalAlignment = VerticalAlignment.Center;
            metaStack.Margin = new Thickness(12, 0, 10, 0);
            mediaTitle = new TextBlock();
            mediaTitle.Text = "Nothing playing";
            mediaTitle.Foreground = HaloTheme.Brush(HaloTheme.Ink);
            mediaTitle.FontFamily = new FontFamily("Segoe UI Semibold");
            mediaTitle.FontSize = 14;
            mediaTitle.TextTrimming = TextTrimming.CharacterEllipsis;
            metaStack.Children.Add(mediaTitle);

            mediaArtist = new TextBlock();
            mediaArtist.Text = "Play Spotify, YouTube, or any media app";
            mediaArtist.Foreground = HaloTheme.Brush(HaloTheme.TextSecondary);
            mediaArtist.FontFamily = new FontFamily("Segoe UI");
            mediaArtist.FontSize = 11.5;
            mediaArtist.Margin = new Thickness(0, 2, 0, 0);
            mediaArtist.TextTrimming = TextTrimming.CharacterEllipsis;
            metaStack.Children.Add(mediaArtist);
            Grid.SetColumn(metaStack, 1);
            mediaTop.Children.Add(metaStack);

            mediaWave = new StackPanel();
            mediaWave.Orientation = Orientation.Horizontal;
            mediaWave.VerticalAlignment = VerticalAlignment.Center;
            mediaWave.Height = 20;
            for (int i = 0; i < _mediaBars.Length; i++)
            {
                var r = new Rectangle();
                r.Width = 3;
                r.Height = 6;
                r.RadiusX = 1.5;
                r.RadiusY = 1.5;
                r.Fill = HaloTheme.Brush(HaloTheme.Ink);
                r.VerticalAlignment = VerticalAlignment.Center;
                r.Margin = new Thickness(i == 0 ? 0 : 2.5, 0, 0, 0);
                _mediaBars[i] = r;
                mediaWave.Children.Add(r);
            }
            Grid.SetColumn(mediaWave, 2);
            mediaTop.Children.Add(mediaWave);
            Grid.SetRow(mediaTop, 0);
            mediaTab.Children.Add(mediaTop);

            // Interactive Media Scrubber row
            var scrubRow = new Grid();
            scrubRow.Margin = new Thickness(0, 11, 0, 0);
            scrubRow.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
            scrubRow.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
            scrubRow.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });

            elapsedTxt = new TextBlock();
            elapsedTxt.Text = "0:00";
            elapsedTxt.Foreground = HaloTheme.Brush(HaloTheme.TextSecondary);
            elapsedTxt.FontFamily = new FontFamily("Segoe UI Semibold");
            elapsedTxt.FontSize = 10.5;
            elapsedTxt.VerticalAlignment = VerticalAlignment.Center;
            Grid.SetColumn(elapsedTxt, 0);
            scrubRow.Children.Add(elapsedTxt);

            var localScrubTrack = new Border();
            localScrubTrack.Height = 5;
            localScrubTrack.CornerRadius = new CornerRadius(2.5);
            localScrubTrack.Background = HaloTheme.Brush(HaloTheme.TileHover);
            localScrubTrack.Margin = new Thickness(8, 0, 8, 0);
            localScrubTrack.VerticalAlignment = VerticalAlignment.Center;
            localScrubTrack.Cursor = Cursors.Hand;
            var localScrubFill = new Border();
            localScrubFill.Height = 5;
            localScrubFill.CornerRadius = new CornerRadius(2.5);
            localScrubFill.Background = HaloTheme.Brush(HaloTheme.Ink);
            localScrubFill.HorizontalAlignment = HorizontalAlignment.Left;
            localScrubFill.Width = 0;
            localScrubTrack.Child = localScrubFill;
            localScrubTrack.MouseLeftButtonDown += delegate(object s, MouseButtonEventArgs e)
            {
                Point p = e.GetPosition(localScrubTrack);
                double w = Math.Max(1.0, localScrubTrack.ActualWidth);
                double frac = Math.Max(0.0, Math.Min(1.0, p.X / w));
                _media.SeekToFraction(frac);
                localScrubFill.Width = w * frac;
                e.Handled = true;
            };
            scrubTrack = localScrubTrack;
            scrubFill = localScrubFill;
            Grid.SetColumn(localScrubTrack, 1);
            scrubRow.Children.Add(localScrubTrack);

            durTxt = new TextBlock();
            durTxt.Text = "0:00";
            durTxt.Foreground = HaloTheme.Brush(HaloTheme.TextSecondary);
            durTxt.FontFamily = new FontFamily("Segoe UI Semibold");
            durTxt.FontSize = 10.5;
            durTxt.VerticalAlignment = VerticalAlignment.Center;
            Grid.SetColumn(durTxt, 2);
            scrubRow.Children.Add(durTxt);

            Grid.SetRow(scrubRow, 1);
            mediaTab.Children.Add(scrubRow);

            // Transport + Volume bottom row
            var mediaBottom = new Grid();
            mediaBottom.Margin = new Thickness(0, 11, 0, 0);
            mediaBottom.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
            mediaBottom.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });

            var transport = new StackPanel();
            transport.Orientation = Orientation.Horizontal;
            transport.VerticalAlignment = VerticalAlignment.Center;

            var prevBtn = MakeCircleIconBtn(HaloTheme.IcPrev, 14, "Previous", delegate { _media.PreviousTrack(); });
            prevBtn.Width = 32;
            prevBtn.Height = 32;
            prevBtn.CornerRadius = new CornerRadius(16);
            transport.Children.Add(prevBtn);

            playIconHost = new ContentControl();
            playIconHost.Content = HaloTheme.Icon(HaloTheme.IcPlay, 15, HaloTheme.Black);
            var playBtn = new Border();
            playBtn.Width = 36;
            playBtn.Height = 36;
            playBtn.CornerRadius = new CornerRadius(18);
            playBtn.Margin = new Thickness(7, 0, 7, 0);
            playBtn.Background = HaloTheme.Brush(HaloTheme.Ink);
            playBtn.Cursor = Cursors.Hand;
            playBtn.Child = playIconHost;
            AttachPressSquish(playBtn);
            playBtn.MouseLeftButtonDown += delegate(object s, MouseButtonEventArgs e)
            {
                _media.TogglePlayPause();
                e.Handled = true;
            };
            transport.Children.Add(playBtn);

            var nextBtn = MakeCircleIconBtn(HaloTheme.IcNext, 14, "Next", delegate { _media.NextTrack(); });
            nextBtn.Width = 32;
            nextBtn.Height = 32;
            nextBtn.CornerRadius = new CornerRadius(16);
            transport.Children.Add(nextBtn);
            Grid.SetColumn(transport, 0);
            mediaBottom.Children.Add(transport);

            var volBox = new Grid();
            volBox.Margin = new Thickness(16, 0, 0, 0);
            volBox.VerticalAlignment = VerticalAlignment.Center;
            volBox.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
            volBox.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
            volBox.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });

            volIconHost = new ContentControl();
            volIconHost.Content = HaloTheme.Icon(HaloTheme.IcSpeaker, 13, HaloTheme.White70);
            volIconHost.Cursor = Cursors.Hand;
            volIconHost.VerticalAlignment = VerticalAlignment.Center;
            volIconHost.Margin = new Thickness(0, 0, 8, 0);
            volIconHost.MouseLeftButtonDown += delegate(object s, MouseButtonEventArgs e)
            {
                _audio.ToggleMute();
                UpdateVolumeControls(_audio.GetVolumePercent(), _audio.IsMuted());
                e.Handled = true;
            };
            Grid.SetColumn(volIconHost, 0);
            volBox.Children.Add(volIconHost);

            var localTrack = new Border();
            localTrack.Height = 5;
            localTrack.CornerRadius = new CornerRadius(2.5);
            localTrack.Background = HaloTheme.Brush(HaloTheme.TileHover);
            localTrack.Cursor = Cursors.Hand;
            localTrack.VerticalAlignment = VerticalAlignment.Center;
            var localFill = new Border();
            localFill.Height = 5;
            localFill.CornerRadius = new CornerRadius(2.5);
            localFill.Background = HaloTheme.Brush(HaloTheme.Ink);
            localFill.HorizontalAlignment = HorizontalAlignment.Left;
            localFill.Width = 60;
            localTrack.Child = localFill;
            localTrack.MouseLeftButtonDown += delegate(object s, MouseButtonEventArgs e)
            {
                Point p = e.GetPosition(localTrack);
                double w = Math.Max(1.0, localTrack.ActualWidth);
                int pct = (int)Math.Round(Math.Max(0.0, Math.Min(1.0, p.X / w)) * 100.0);
                _audio.SetVolumePercent(pct);
                _lastVolume = pct;
                _lastMuted = false;
                UpdateVolumeControls(pct, false);
                e.Handled = true;
            };
            volTrack = localTrack;
            volFill = localFill;
            Grid.SetColumn(localTrack, 1);
            volBox.Children.Add(localTrack);

            volPct = new TextBlock();
            volPct.Text = "50%";
            volPct.Foreground = HaloTheme.Brush(HaloTheme.TextSecondary);
            volPct.FontFamily = new FontFamily("Segoe UI Semibold");
            volPct.FontSize = 11;
            volPct.Margin = new Thickness(8, 0, 0, 0);
            volPct.VerticalAlignment = VerticalAlignment.Center;
            Grid.SetColumn(volPct, 2);
            volBox.Children.Add(volPct);

            Grid.SetColumn(volBox, 1);
            mediaBottom.Children.Add(volBox);
            Grid.SetRow(mediaBottom, 2);
            mediaTab.Children.Add(mediaBottom);

            // --- TAB 1: FILE SHELF ---
            shelfTab = new Grid();
            shelfTab.Visibility = Visibility.Collapsed;
            shelfTab.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
            shelfTab.RowDefinitions.Add(new RowDefinition { Height = new GridLength(1, GridUnitType.Star) });

            var shelfHeader = new Grid();
            shelfHeader.Margin = new Thickness(0, 0, 0, 8);
            shelfCount = new TextBlock();
            shelfCount.Text = "Drop files here to stash and drag anywhere";
            shelfCount.Foreground = HaloTheme.Brush(HaloTheme.TextSecondary);
            shelfCount.FontFamily = new FontFamily("Segoe UI");
            shelfCount.FontSize = 11.5;
            shelfCount.VerticalAlignment = VerticalAlignment.Center;
            shelfHeader.Children.Add(shelfCount);

            var clearShelf = new TextBlock();
            clearShelf.Text = "Clear";
            clearShelf.Foreground = HaloTheme.Brush(HaloTheme.White70);
            clearShelf.FontFamily = new FontFamily("Segoe UI Semibold");
            clearShelf.FontSize = 11.5;
            clearShelf.HorizontalAlignment = HorizontalAlignment.Right;
            clearShelf.Cursor = Cursors.Hand;
            clearShelf.MouseLeftButtonDown += delegate(object s, MouseButtonEventArgs e)
            {
                _shelfFiles.Clear();
                RefreshShelfUI();
                e.Handled = true;
            };
            shelfHeader.Children.Add(clearShelf);
            Grid.SetRow(shelfHeader, 0);
            shelfTab.Children.Add(shelfHeader);

            var shelfZone = new Border();
            shelfZone.CornerRadius = new CornerRadius(14);
            shelfZone.Background = HaloTheme.Brush(HaloTheme.CardBg);
            shelfZone.BorderBrush = HaloTheme.Brush(HaloTheme.SubtleBorder);
            shelfZone.BorderThickness = new Thickness(1);
            shelfZone.Padding = new Thickness(8);

            var shelfInner = new Grid();
            shelfEmpty = new TextBlock();
            shelfEmpty.Text = "Drag any file to the top of your screen";
            shelfEmpty.Foreground = HaloTheme.Brush(HaloTheme.TextSecondary);
            shelfEmpty.FontFamily = new FontFamily("Segoe UI");
            shelfEmpty.FontSize = 12;
            shelfEmpty.HorizontalAlignment = HorizontalAlignment.Center;
            shelfEmpty.VerticalAlignment = VerticalAlignment.Center;
            shelfInner.Children.Add(shelfEmpty);

            shelfWrap = new WrapPanel();
            shelfWrap.Orientation = Orientation.Horizontal;
            shelfInner.Children.Add(shelfWrap);

            shelfZone.Child = shelfInner;
            Grid.SetRow(shelfZone, 1);
            shelfTab.Children.Add(shelfZone);

            // --- TAB 2: QUICK HUB (4 crisp metric chips + 5 matte tiles) ---
            hubTab = new Grid();
            hubTab.Visibility = Visibility.Collapsed;
            hubTab.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
            hubTab.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });

            var metricsRow = new UniformGridLikeRow();
            metricsRow.Margin = new Thickness(0, 0, 0, 10);
            metricsRow.AddTile(MakeMetricChip("CPU", "0%", out hubCpu));
            metricsRow.AddTile(MakeMetricChip("RAM", "0%", out hubRam));
            metricsRow.AddTile(MakeMetricChip("Power", "100%", out hubBat));
            metricsRow.AddTile(MakeMetricChip("Camera", "Ready", out hubCam));
            Grid.SetRow(metricsRow, 0);
            hubTab.Children.Add(metricsRow);

            var tiles = new UniformGridLikeRow();
            tiles.AddTile(MakeHubTile(HaloTheme.IcScreenshot, "Snip", delegate
            {
                SetMode(IslandMode.Hidden);
                SystemTelemetry.LaunchSnip();
            }));

            TextBlock tLbl;
            hubTimerTile = MakeHubTileWithLabel(HaloTheme.IcTimer, "5m Timer", out tLbl, delegate
            {
                if (_timerEndMs > 0)
                {
                    _timerEndMs = 0;
                    _hubTimerLabel.Text = "5m Timer";
                    _hubTimerTile.Background = HaloTheme.Brush(HaloTheme.TileIdle);
                }
                else
                {
                    _timerEndMs = Environment.TickCount + 5 * 60 * 1000;
                    _hubTimerTile.Background = HaloTheme.Brush(HaloTheme.Orange);
                }
            });
            hubTimerLabel = tLbl;
            tiles.AddTile(hubTimerTile);

            TextBlock mLbl;
            hubMuteTile = MakeHubTileWithLabel(HaloTheme.IcSpeaker, "Mute", out mLbl, delegate
            {
                _audio.ToggleMute();
                UpdateVolumeControls(_audio.GetVolumePercent(), _audio.IsMuted());
            });
            hubMuteLabel = mLbl;
            tiles.AddTile(hubMuteTile);

            tiles.AddTile(MakeHubTile(HaloTheme.IcLock, "Lock", delegate { SystemTelemetry.LockWorkstation(); }));
            tiles.AddTile(MakeHubTile(HaloTheme.IcSettings, "Settings", delegate { if (_openSettings != null) _openSettings(); }));

            Grid.SetRow(tiles, 1);
            hubTab.Children.Add(tiles);

            // --- TAB 3: CLIPBOARD ---
            clipTab = new Grid();
            clipTab.Visibility = Visibility.Collapsed;
            clipList = new StackPanel();
            clipList.Orientation = Orientation.Vertical;
            clipTab.Children.Add(clipList);

            tabBodyHost.Children.Add(mediaTab);
            tabBodyHost.Children.Add(shelfTab);
            tabBodyHost.Children.Add(hubTab);
            tabBodyHost.Children.Add(clipTab);

            SelectTab(ActiveTab.Media, false);
            RefreshClipUI();
            return root;
        }

        private Border MakeMetricChip(string label, string initial, out TextBlock valOut)
        {
            var b = new Border();
            b.CornerRadius = new CornerRadius(11);
            b.Background = HaloTheme.Brush(HaloTheme.CardBg);
            b.Padding = new Thickness(8, 5, 8, 5);
            var sp = new StackPanel();
            sp.HorizontalAlignment = HorizontalAlignment.Center;
            var l = new TextBlock();
            l.Text = label;
            l.Foreground = HaloTheme.Brush(HaloTheme.TextSecondary);
            l.FontFamily = new FontFamily("Segoe UI");
            l.FontSize = 9.5;
            l.HorizontalAlignment = HorizontalAlignment.Center;
            sp.Children.Add(l);

            valOut = new TextBlock();
            valOut.Text = initial;
            valOut.Foreground = HaloTheme.Brush(HaloTheme.Ink);
            valOut.FontFamily = new FontFamily("Segoe UI Semibold");
            valOut.FontSize = 11.5;
            valOut.HorizontalAlignment = HorizontalAlignment.Center;
            sp.Children.Add(valOut);
            b.Child = sp;
            return b;
        }

        private Border MakeTabPill(ActiveTab tab, string iconPath, string title)
        {
            var b = new Border();
            b.CornerRadius = new CornerRadius(12);
            b.Padding = new Thickness(9, 4, 10, 4);
            b.Margin = new Thickness(0, 0, 5, 0);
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

            b.MouseLeftButtonDown += delegate(object s, MouseButtonEventArgs e)
            {
                SelectTab(tab, true);
                e.Handled = true;
            };
            return b;
        }

        private void SelectTab(ActiveTab tab) { SelectTab(tab, true); }

        private void SelectTab(ActiveTab tab, bool animate)
        {
            bool changed = _tab != tab;
            _tab = tab;
            _mediaTab.Visibility = Visibility.Collapsed;
            _shelfTab.Visibility = Visibility.Collapsed;
            _hubTab.Visibility = Visibility.Collapsed;
            _clipTab.Visibility = Visibility.Collapsed;

            UIElement target = tab == ActiveTab.Media ? (UIElement)_mediaTab
                : (tab == ActiveTab.Shelf ? (UIElement)_shelfTab
                : (tab == ActiveTab.Hub ? (UIElement)_hubTab : (UIElement)_clipTab));

            if (animate && changed && _mode == IslandMode.Expanded)
            {
                AnimateContentReveal(target, 6.0, 0.98, 175);
            }
            else
            {
                target.Visibility = Visibility.Visible;
                target.Opacity = 1.0;
            }

            for (int i = 0; i < 4; i++)
            {
                bool active = (int)tab == i;
                var b = _tabButtons[i];
                if (b == null) continue;
                b.Background = HaloTheme.Brush(active ? HaloTheme.Ink : HaloTheme.TileIdle);
                var sp = b.Child as StackPanel;
                if (sp != null && sp.Children.Count == 2)
                {
                    var ic = sp.Children[0] as ContentControl;
                    var tb = sp.Children[1] as TextBlock;
                    if (ic != null) ic.Content = HaloTheme.Icon((string)ic.Tag, 11, active ? HaloTheme.Black : HaloTheme.White70);
                    if (tb != null) tb.Foreground = HaloTheme.Brush(active ? HaloTheme.Black : HaloTheme.White70);
                }
            }
            UpdateAlbumWash();
            if (_mode == IslandMode.Expanded) UpdateSpringTargets(true);
        }

        private Border MakeCircleIconBtn(string iconPath, double iconSize, string tip, Action onClick)
        {
            var b = new Border();
            b.Width = 24;
            b.Height = 24;
            b.CornerRadius = new CornerRadius(12);
            b.Background = HaloTheme.Brush(HaloTheme.TileIdle);
            b.Cursor = Cursors.Hand;
            b.ToolTip = tip;
            b.Child = HaloTheme.Icon(iconPath, iconSize, HaloTheme.White70);
            AttachPressSquish(b);
            b.MouseEnter += delegate { b.Background = HaloTheme.Brush(HaloTheme.TileHover); };
            b.MouseLeave += delegate { b.Background = HaloTheme.Brush(HaloTheme.TileIdle); };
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
            _pinBtn.Background = HaloTheme.Brush(_pinned ? HaloTheme.Ink : HaloTheme.TileIdle);
            _pinBtn.Child = HaloTheme.Icon(HaloTheme.IcPin, 11.5, _pinned ? HaloTheme.Black : HaloTheme.White70);
        }

        private Border MakeHubTile(string iconPath, string label, Action onClick)
        {
            TextBlock dummy;
            return MakeHubTileWithLabel(iconPath, label, out dummy, onClick);
        }

        private Border MakeHubTileWithLabel(string iconPath, string label, out TextBlock lblOut, Action onClick)
        {
            var b = new Border();
            b.CornerRadius = new CornerRadius(14);
            b.Background = HaloTheme.Brush(HaloTheme.TileIdle);
            b.Padding = new Thickness(6, 10, 6, 9);
            b.Cursor = Cursors.Hand;
            AttachPressSquish(b);

            var sp = new StackPanel();
            sp.HorizontalAlignment = HorizontalAlignment.Center;
            sp.Children.Add(HaloTheme.Icon(iconPath, 15.5, HaloTheme.Ink));
            var tb = new TextBlock();
            tb.Text = label;
            tb.Foreground = HaloTheme.Brush(HaloTheme.White70);
            tb.FontFamily = new FontFamily("Segoe UI Semibold");
            tb.FontSize = 10.5;
            tb.HorizontalAlignment = HorizontalAlignment.Center;
            tb.Margin = new Thickness(0, 5, 0, 0);
            sp.Children.Add(tb);
            b.Child = sp;

            b.MouseEnter += delegate { if (b.Background == HaloTheme.Brush(HaloTheme.TileIdle)) b.Background = HaloTheme.Brush(HaloTheme.TileHover); };
            b.MouseLeave += delegate { if (b.Background == HaloTheme.Brush(HaloTheme.TileHover)) b.Background = HaloTheme.Brush(HaloTheme.TileIdle); };
            b.MouseLeftButtonDown += delegate(object s, MouseButtonEventArgs e)
            {
                if (onClick != null) onClick();
                e.Handled = true;
            };
            lblOut = tb;
            return b;
        }

        private void OnIslandMouseWheel(object sender, MouseWheelEventArgs e)
        {
            if (_mode == IslandMode.Compact || _mode == IslandMode.HudPop)
            {
                _audio.StepVolume(e.Delta > 0 ? 4 : -4);
                int v = _audio.GetVolumePercent();
                bool m = _audio.IsMuted();
                _lastVolume = v;
                _lastMuted = m;
                UpdateVolumeControls(v, m);
                ShowHudMoment(m ? HaloTheme.IcMute : HaloTheme.IcSpeaker, m ? HaloTheme.Red : HaloTheme.Ink, v + "%", v, 1550);
                e.Handled = true;
                return;
            }
            if (_mode == IslandMode.Expanded && _cfg.ScrollToSwitchTabs)
            {
                int next = ((int)_tab + (e.Delta < 0 ? 1 : 3)) % 4;
                SelectTab((ActiveTab)next, true);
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
            if (e.Data.GetDataPresent(DataFormats.FileDrop)) e.Effects = DragDropEffects.Copy;
            else e.Effects = DragDropEffects.None;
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
                if (added > 0) _spW.Kick(110);
            }
            catch { }
        }

        private void RefreshShelfUI()
        {
            _shelfWrap.Children.Clear();
            _shelfEmptyHint.Visibility = _shelfFiles.Count == 0 ? Visibility.Visible : Visibility.Collapsed;
            _shelfCountText.Text = _shelfFiles.Count == 0
                ? "Drop files here to stash and drag anywhere"
                : (_shelfFiles.Count + (_shelfFiles.Count == 1 ? " file stashed (click to open, drag out)" : " files stashed (click to open, drag out)"));

            for (int i = 0; i < _shelfFiles.Count && i < 6; i++)
            {
                string filePath = _shelfFiles[i];
                string name = System.IO.Path.GetFileName(filePath);
                if (string.IsNullOrWhiteSpace(name)) name = filePath;

                var chip = new Border();
                chip.CornerRadius = new CornerRadius(11);
                chip.Background = HaloTheme.Brush(HaloTheme.TileIdle);
                chip.Padding = new Thickness(9, 5, 7, 5);
                chip.Margin = new Thickness(0, 0, 6, 6);
                chip.MaxWidth = 162;
                chip.Cursor = Cursors.Hand;
                chip.ToolTip = filePath;

                var sp = new StackPanel();
                sp.Orientation = Orientation.Horizontal;
                sp.VerticalAlignment = VerticalAlignment.Center;
                sp.Children.Add(HaloTheme.Icon(HaloTheme.IcFolder, 12, HaloTheme.Ink));

                var tb = new TextBlock();
                tb.Text = name;
                tb.Foreground = HaloTheme.Brush(HaloTheme.Ink);
                tb.FontFamily = new FontFamily("Segoe UI Semibold");
                tb.FontSize = 11;
                tb.Margin = new Thickness(6, 0, 6, 0);
                tb.MaxWidth = 108;
                tb.TextTrimming = TextTrimming.CharacterEllipsis;
                sp.Children.Add(tb);

                var rm = new TextBlock();
                rm.Text = "×";
                rm.Foreground = HaloTheme.Brush(HaloTheme.TextSecondary);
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

        private void AddClipEntry(string text)
        {
            _clipHistory.Remove(text);
            _clipHistory.Insert(0, text);
            if (_clipHistory.Count > 5) _clipHistory.RemoveAt(_clipHistory.Count - 1);
            RefreshClipUI();
        }

        private void RefreshClipUI()
        {
            _clipList.Children.Clear();
            if (_clipHistory.Count == 0)
            {
                var empty = new TextBlock();
                empty.Text = "Copied text appears here for instant reuse";
                empty.Foreground = HaloTheme.Brush(HaloTheme.TextSecondary);
                empty.FontFamily = new FontFamily("Segoe UI");
                empty.FontSize = 12;
                empty.HorizontalAlignment = HorizontalAlignment.Center;
                empty.Margin = new Thickness(0, 36, 0, 0);
                _clipList.Children.Add(empty);
                return;
            }
            for (int i = 0; i < _clipHistory.Count && i < 4; i++)
            {
                string snippet = _clipHistory[i];
                string single = snippet.Replace("\r", " ").Replace("\n", " ");
                var row = new Border();
                row.CornerRadius = new CornerRadius(10);
                row.Background = HaloTheme.Brush(HaloTheme.TileIdle);
                row.Padding = new Thickness(10, 6.5, 10, 6.5);
                row.Margin = new Thickness(0, 0, 0, 5);
                row.Cursor = Cursors.Hand;
                AttachPressSquish(row);

                var tb = new TextBlock();
                tb.Text = single;
                tb.Foreground = HaloTheme.Brush(HaloTheme.TextPrimary);
                tb.FontFamily = new FontFamily("Segoe UI");
                tb.FontSize = 11.5;
                tb.TextTrimming = TextTrimming.CharacterEllipsis;
                row.Child = tb;

                row.MouseEnter += delegate { row.Background = HaloTheme.Brush(HaloTheme.TileHover); };
                row.MouseLeave += delegate { row.Background = HaloTheme.Brush(HaloTheme.TileIdle); };
                row.MouseLeftButtonDown += delegate(object s, MouseButtonEventArgs e)
                {
                    try
                    {
                        _lastClipText = snippet;
                        Clipboard.SetText(snippet);
                        ShowHudMoment(HaloTheme.IcCheck, HaloTheme.Green, "Copied", -1, 1600);
                    }
                    catch { }
                    e.Handled = true;
                };
                _clipList.Children.Add(row);
            }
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

        [DllImport("user32.dll")] private static extern int GetWindowLong(IntPtr hWnd, int nIndex);
        [DllImport("user32.dll")] private static extern int SetWindowLong(IntPtr hWnd, int nIndex, int dwNewLong);
    }
}
