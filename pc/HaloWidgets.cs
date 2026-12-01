using System;
using System.Windows;
using System.Windows.Input;
using System.Windows.Media;

namespace HaloPC
{
    /// <summary>
    /// Exact WPF port of mobile Halo's Samsung-style wavy hills progress scrubber (ProgressLine in Widgets.kt).
    /// Soft rolling hills rise above the played portion, ripple gently with the beat, and end at a glowing white thumb.
    /// </summary>
    public sealed class WavyScrubber : FrameworkElement
    {
        public double Fraction = 0.0;
        public bool Playing = false;
        public double BeatEnergy = 0.35;
        public Color AccentColor = Colors.White;
        public int Seed = 1;
        public Action<double> OnSeek;

        private bool _dragging = false;
        private double _dragFrac = 0.0;
        private double _ripple = 0.0;
        private double _breathe = 0.35;
        private double[] _peaks;
        private int _peaksSeed = -1;

        public WavyScrubber()
        {
            Cursor = Cursors.Hand;
            Height = 28;
            MouseLeftButtonDown += OnDown;
            MouseMove += OnMove;
            MouseLeftButtonUp += OnUp;
        }

        public void Tick(double dt)
        {
            double target = Playing ? (0.35 + BeatEnergy * 0.65) : 0.25;
            double rate = target > _breathe ? 14.0 : 5.0;
            _breathe += (target - _breathe) * (1.0 - Math.Exp(-rate * dt));
            if (Playing) _ripple += dt * 1.9;
            InvalidateVisual();
        }

        private void OnDown(object sender, MouseButtonEventArgs e)
        {
            _dragging = true;
            CaptureMouse();
            _dragFrac = FracFromPoint(e.GetPosition(this));
            InvalidateVisual();
            e.Handled = true;
        }

        private void OnMove(object sender, MouseEventArgs e)
        {
            if (!_dragging) return;
            _dragFrac = FracFromPoint(e.GetPosition(this));
            InvalidateVisual();
        }

        private void OnUp(object sender, MouseButtonEventArgs e)
        {
            if (!_dragging) return;
            _dragging = false;
            ReleaseMouseCapture();
            _dragFrac = FracFromPoint(e.GetPosition(this));
            Fraction = _dragFrac;
            if (OnSeek != null) OnSeek(_dragFrac);
            InvalidateVisual();
            e.Handled = true;
        }

        private double FracFromPoint(Point p)
        {
            double w = ActualWidth;
            if (w <= 1.0) return 0.0;
            double f = p.X / w;
            if (f < 0.0) f = 0.0;
            if (f > 1.0) f = 1.0;
            return f;
        }

        private double[] EnsurePeaks(int n)
        {
            if (_peaks != null && _peaks.Length == n && _peaksSeed == Seed) return _peaks;
            _peaksSeed = Seed;
            var rnd = new Random(Seed);
            double[] raw = new double[n];
            for (int i = 0; i < n; i++) raw[i] = 0.28 + rnd.NextDouble() * 0.72;
            double[] smooth = new double[n];
            for (int i = 0; i < n; i++)
            {
                double sum = 0.0;
                int c = 0;
                for (int j = -2; j <= 2; j++)
                {
                    int k = i + j;
                    if (k >= 0 && k < n) { sum += raw[k]; c++; }
                }
                smooth[i] = sum / c;
            }
            _peaks = smooth;
            return smooth;
        }

        private StreamGeometry BuildHillGeometry(double x0, double x1, double cy, double maxH, double scale, double thumbX, double live, double[] pk)
        {
            var geo = new StreamGeometry();
            if (x1 - x0 < 2.0) return geo;
            using (var ctx = geo.Open())
            {
                ctx.BeginFigure(new Point(x0, cy), true, true);
                int n = pk.Length;
                double w = Math.Max(1.0, ActualWidth);
                double step = 4.0;
                double px = x0;
                double lastY = cy;
                while (px <= x1)
                {
                    double pos = (px / w) * (n - 1);
                    int i0 = Math.Max(0, Math.Min(n - 1, (int)pos));
                    int i1 = Math.Min(n - 1, i0 + 1);
                    double f = pos - i0;
                    double sf = f * f * (3.0 - 2.0 * f);
                    double hgt = pk[i0] + (pk[i1] - pk[i0]) * sf;
                    hgt *= 0.85 + 0.15 * Math.Sin(px / 20.0 - _ripple);
                    double near = Math.Max(0.0, 1.0 - Math.Abs(thumbX - px) / 76.0);
                    hgt *= 0.72 + 0.28 * (1.0 - near) + live * near * 0.55;
                    double edge = Math.Min(1.0, Math.Max(0.0, (px - x0) / 10.0 + 0.12)) *
                                  Math.Min(1.0, Math.Abs(thumbX - px) / 8.0 + 0.35);
                    double y = cy - maxH * hgt * edge * scale;
                    ctx.LineTo(new Point(px, y), true, true);
                    lastY = y;
                    px += step;
                }
                ctx.LineTo(new Point(x1, lastY), true, true);
                ctx.LineTo(new Point(x1, cy), true, true);
            }
            geo.Freeze();
            return geo;
        }

        protected override void OnRender(DrawingContext dc)
        {
            double w = ActualWidth;
            double h = ActualHeight;
            if (w < 8.0 || h < 8.0) return;

            double shown = _dragging ? _dragFrac : Fraction;
            if (shown < 0.0) shown = 0.0;
            if (shown > 1.0) shown = 1.0;

            double cy = h * 0.70;
            double x = w * shown;
            double maxH = Math.Min(cy - 2.0, 12.5);
            double[] pk = EnsurePeaks(44);
            Color c = AccentColor;
            Color light = Color.FromRgb(
                (byte)(c.R + (255 - c.R) * 0.5),
                (byte)(c.G + (255 - c.G) * 0.5),
                (byte)(c.B + (255 - c.B) * 0.5));

            // Faint waiting hills ahead
            if (x < w - 3.0)
            {
                var ahead = BuildHillGeometry(x, w, cy, maxH, 0.36 + 0.06 * _breathe, x, 0.0, pk);
                dc.DrawGeometry(HaloTheme.Brush(Color.FromArgb(32, 255, 255, 255)), null, ahead);
            }

            // Base unplayed line
            var trackPen = new Pen(HaloTheme.Brush(Color.FromArgb(52, 255, 255, 255)), 3.2);
            trackPen.StartLineCap = PenLineCap.Round;
            trackPen.EndLineCap = PenLineCap.Round;
            dc.DrawLine(trackPen, new Point(1.5, cy), new Point(w - 1.5, cy));

            // Played rolling hills (back soft layer + bright front gradient)
            if (x > 3.0)
            {
                var back = BuildHillGeometry(0, x, cy, maxH, 0.92 * (0.78 + 0.22 * _breathe), x, _breathe, pk);
                dc.DrawGeometry(HaloTheme.Brush(Color.FromArgb(65, c.R, c.G, c.B)), null, back);

                var front = BuildHillGeometry(0, x, cy, maxH, 0.72 * (0.82 + 0.18 * _breathe), x, _breathe, pk);
                var grad = new LinearGradientBrush(
                    Color.FromArgb(205, light.R, light.G, light.B),
                    Color.FromArgb(55, c.R, c.G, c.B),
                    new Point(0.5, 0.0),
                    new Point(0.5, 1.0));
                dc.DrawGeometry(grad, null, front);

                // Crisp played line
                var playedPen = new Pen(HaloTheme.Brush(light), 3.4);
                playedPen.StartLineCap = PenLineCap.Round;
                playedPen.EndLineCap = PenLineCap.Round;
                dc.DrawLine(playedPen, new Point(1.5, cy), new Point(x, cy));
            }

            // Glowing white playhead knob
            double kx = Math.Max(5.5, Math.Min(w - 5.5, x));
            double kr = _dragging ? 6.2 : 4.8;
            dc.DrawEllipse(HaloTheme.Brush(Color.FromArgb(72, light.R, light.G, light.B)), null, new Point(kx, cy), kr + 3.2, kr + 3.2);
            dc.DrawEllipse(HaloTheme.Brush(Colors.White), null, new Point(kx, cy), kr, kr);
        }
    }

    /// <summary>
    /// Exact WPF port of mobile Halo's AmbientWave (Widgets.kt): 3 soft layered waves rolling along the bottom of the music card.
    /// </summary>
    public sealed class AmbientWaveCanvas : FrameworkElement
    {
        public Color WaveColor = Colors.White;
        public bool Playing = false;
        public double Energy = 0.3;

        private readonly double[] _phase = new double[] { 0.0, 2.1, 4.3 };

        public AmbientWaveCanvas()
        {
            IsHitTestVisible = false;
        }

        public void Tick(double dt)
        {
            if (Playing)
            {
                _phase[0] += dt * 1.15;
                _phase[1] += dt * 1.55;
                _phase[2] += dt * 2.05;
            }
            InvalidateVisual();
        }

        protected override void OnRender(DrawingContext dc)
        {
            double w = ActualWidth;
            double h = ActualHeight;
            if (w < 10.0 || h < 10.0) return;

            double[] amps = new double[] { 9.0, 7.0, 5.5 };
            double[] wls = new double[] { w * 0.75, w * 0.52, w * 0.36 };
            byte[] alphas = new byte[] { 54, 42, 34 };
            double scale = Playing ? (0.55 + Energy * 0.85) : 0.28;

            for (int layer = 0; layer < 3; layer++)
            {
                var geo = new StreamGeometry();
                using (var ctx = geo.Open())
                {
                    double baseY = h * (0.52 + layer * 0.14);
                    double a = amps[layer] * scale;
                    ctx.BeginFigure(new Point(0, h), true, true);
                    double x = 0;
                    while (x <= w + 6)
                    {
                        double xx = Math.Min(w, x);
                        double y = baseY - a * Math.Sin((xx / wls[layer]) * 6.2832 + _phase[layer]);
                        ctx.LineTo(new Point(xx, y), false, true);
                        x += 8.0;
                    }
                    ctx.LineTo(new Point(w, h), false, true);
                }
                geo.Freeze();

                var brush = new LinearGradientBrush(
                    Color.FromArgb(alphas[layer], WaveColor.R, WaveColor.G, WaveColor.B),
                    Color.FromArgb(0, WaveColor.R, WaveColor.G, WaveColor.B),
                    new Point(0.5, 0.0),
                    new Point(0.5, 1.0));
                dc.DrawGeometry(brush, null, geo);
            }
        }
    }
}
