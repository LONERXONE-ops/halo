using System;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Media;
using System.Windows.Shapes;

namespace HaloPC
{
    /// <summary>
    /// Exact closed-form damped harmonic oscillator ported 1:1 from mobile Halo's Spring.kt.
    /// Identical motion at 60 Hz, 120 Hz, or 144 Hz, and smoothly interruptible mid-flight.
    /// </summary>
    public sealed class Spring
    {
        public double Value;
        private readonly double _rest;
        private double _target;
        private double _velocity;
        private double _stiffness = 780.0;
        private double _damping = 0.55;

        public Spring(double initial, double rest)
        {
            Value = initial;
            _target = initial;
            _rest = rest;
        }

        public double Target { get { return _target; } }
        public double Velocity { get { return _velocity; } }

        public bool AtRest
        {
            get { return Math.Abs(Value - _target) <= _rest && Math.Abs(_velocity) <= _rest * 6.0; }
        }

        public void To(double newTarget, double k, double zeta)
        {
            _target = newTarget;
            _stiffness = k;
            _damping = zeta;
        }

        public void Kick(double dv)
        {
            _velocity += dv;
        }

        public void Snap(double v)
        {
            Value = v;
            _target = v;
            _velocity = 0.0;
        }

        public bool Step(double dt)
        {
            if (AtRest)
            {
                Value = _target;
                _velocity = 0.0;
                return false;
            }
            double t = dt;
            if (t < 0.0) t = 0.0;
            if (t > 0.05) t = 0.05;

            double x0 = Value - _target;
            double v0 = _velocity;
            double w = Math.Sqrt(_stiffness);
            double z = _damping;
            double x;
            double v;

            if (z < 1.0)
            {
                double a = z * w;
                double wd = w * Math.Sqrt(1.0 - z * z);
                double c2 = (v0 + a * x0) / wd;
                double e = Math.Exp(-a * t);
                double cs = Math.Cos(wd * t);
                double sn = Math.Sin(wd * t);
                x = e * (x0 * cs + c2 * sn);
                v = e * ((-a * x0 + wd * c2) * cs + (-a * c2 - wd * x0) * sn);
            }
            else
            {
                double b = v0 + w * x0;
                double e = Math.Exp(-w * t);
                x = (x0 + b * t) * e;
                v = (v0 - w * b * t) * e;
            }

            Value = _target + x;
            _velocity = v;
            if (AtRest)
            {
                Value = _target;
                _velocity = 0.0;
                return false;
            }
            return true;
        }
    }

    /// <summary>
    /// Mobile Halo's exact palette, spring tokens, and vector icons ported to WPF.
    /// </summary>
    public static class HaloTheme
    {
        public const string AppVersion = "1.0.0";
        public const string RepoApiLatest = "https://api.github.com/repos/LONERXONE-ops/halo/releases/latest";
        public const string RepoUrl = "https://github.com/LONERXONE-ops/halo";
        public const string SiphonUrl = "https://github.com/LONERXONE-ops/siphon";
        public const string LauncherUrl = "https://github.com/LONERXONE-ops/halo-launcher";

        // Exact Halo palette (from IslandStore.kt & MainActivity.kt)
        public static readonly Color Black = Color.FromRgb(0, 0, 0);
        public static readonly Color CardBg = Color.FromRgb(17, 17, 19);
        public static readonly Color CardElevated = Color.FromRgb(26, 26, 30);
        public static readonly Color Ink = Color.FromRgb(255, 255, 255);
        public static readonly Color TextPrimary = Color.FromRgb(245, 245, 247);
        public static readonly Color TextSecondary = Color.FromRgb(142, 142, 150);
        public static readonly Color White70 = Color.FromArgb(178, 255, 255, 255);
        public static readonly Color White55 = Color.FromArgb(140, 255, 255, 255);
        public static readonly Color ClearBg = Color.FromArgb(34, 255, 255, 255);
        public static readonly Color ClearHover = Color.FromArgb(58, 255, 255, 255);
        public static readonly Color StrokeHairline = Color.FromArgb(26, 255, 255, 255);
        public static readonly Color Green = Color.FromRgb(52, 199, 89);
        public static readonly Color Red = Color.FromRgb(255, 69, 58);
        public static readonly Color Orange = Color.FromRgb(255, 159, 10);

        public static SolidColorBrush Brush(Color c)
        {
            var b = new SolidColorBrush(c);
            b.Freeze();
            return b;
        }

        // Exact Halo spring tokens (HaloTheme.kt)
        public const double Stiff = 680.0;
        public const double StiffMoment = 820.0;
        public const double DampGrow = 0.56;
        public const double DampShrink = 0.72;

        public static double SpeedMultiplier(int choice)
        {
            if (choice == 0) return 0.62;
            if (choice == 2) return 1.42;
            return 1.0;
        }

        public static double BounceDelta(int choice)
        {
            if (choice == 0) return 0.16;
            if (choice == 2) return -0.14;
            return 0.0;
        }

        // Exact Android vector icon paths imported directly from app/src/main/res/drawable/*.xml (24x24 viewport)
        public const string IcPlay = "M8,5v14l11,-7z";
        public const string IcPause = "M6,19h4V5H6v14zM14,5v14h4V5h-4z";
        public const string IcPrev = "M6,6h2v12H6zM9.5,12l8.5,6V6z";
        public const string IcNext = "M6,18l8.5,-6L6,6v12zM16,6v12h2V6h-2z";
        public const string IcSpeaker = "M3,9v6h4l5,5V4L7,9H3zM16.5,12c0,-1.77 -1.02,-3.29 -2.5,-4.03v8.05c1.48,-0.73 2.5,-2.25 2.5,-4.02zM14,3.23v2.06c2.89,0.86 5,3.54 5,6.71s-2.11,5.85 -5,6.71v2.06c4.01,-0.91 7,-4.49 7,-8.77s-2.99,-7.86 -7,-8.77z";
        public const string IcMute = "M16.5,12c0,-1.77 -1.02,-3.29 -2.5,-4.03v2.21l2.45,2.45c0.03,-0.2 0.05,-0.41 0.05,-0.63zM19,12c0,0.94 -0.2,1.82 -0.54,2.64l1.51,1.51C20.63,14.91 21,13.5 21,12c0,-4.28 -2.99,-7.86 -7,-8.77v2.06c2.89,0.86 5,3.54 5,6.71zM4.27,3L3,4.27 7.73,9H3v6h4l5,5v-6.73l4.25,4.25c-0.67,0.52 -1.42,0.93 -2.25,1.18v2.06c1.38,-0.31 2.63,-0.95 3.69,-1.81L19.73,21 21,19.73l-9,-9L4.27,3zM12,4L9.91,6.09 12,8.18V4z";
        public const string IcTimer = "M15,1H9v2h6V1zM11,14h2V8h-2v6zM19.03,7.39l1.42,-1.42c-0.43,-0.51 -0.9,-0.99 -1.41,-1.41l-1.42,1.42C16.07,4.74 14.12,4 12,4c-4.97,0 -9,4.03 -9,9s4.02,9 9,9 9,-4.03 9,-9c0,-2.12 -0.74,-4.07 -1.97,-5.61zM12,20c-3.87,0 -7,-3.13 -7,-7s3.13,-7 7,-7 7,3.13 7,7 -3.13,7 -7,7z";
        public const string IcScreenshot = "M7,1h10c1.1,0 2,0.9 2,2v18c0,1.1 -0.9,2 -2,2H7c-1.1,0 -2,-0.9 -2,-2V3c0,-1.1 0.9,-2 2,-2zM7,5v14h10V5H7zM8,7h3v1.5H9.5V10H8V7zM16,7v3h-1.5V8.5H13V7H16zM8,17v-3h1.5v1.5H11V17H8zM16,17h-3v-1.5h1.5V14H16V17z";
        public const string IcPalette = "M12,3c-4.97,0 -9,4.03 -9,9s4.03,9 9,9c0.83,0 1.5,-0.67 1.5,-1.5 0,-0.39 -0.15,-0.74 -0.39,-1.01 -0.23,-0.26 -0.38,-0.61 -0.38,-0.99 0,-0.83 0.67,-1.5 1.5,-1.5L16,16c2.76,0 5,-2.24 5,-5 0,-4.42 -4.03,-8 -9,-8zM6.5,12c-0.83,0 -1.5,-0.67 -1.5,-1.5S5.67,9 6.5,9 8,9.67 8,10.5 7.33,12 6.5,12zM9.5,8C8.67,8 8,7.33 8,6.5S8.67,5 9.5,5s1.5,0.67 1.5,1.5S10.33,8 9.5,8zM14.5,8c-0.83,0 -1.5,-0.67 -1.5,-1.5S13.67,5 14.5,5s1.5,0.67 1.5,1.5S15.33,8 14.5,8zM17.5,12c-0.83,0 -1.5,-0.67 -1.5,-1.5S16.67,9 17.5,9s1.5,0.67 1.5,1.5 -0.67,1.5 -1.5,1.5z";
        public const string IcUpdate = "M21,10.12h-6.78l2.74,-2.82c-2.73,-2.7 -7.15,-2.8 -9.88,-0.1 -2.73,2.71 -2.73,7.08 0,9.79s7.15,2.71 9.88,0C18.32,15.65 19,14.08 19,12.1h2c0,1.98 -0.88,4.55 -2.64,6.29 -3.51,3.48 -9.21,3.48 -12.72,0 -3.5,-3.47 -3.53,-9.11 -0.02,-12.58s9.14,-3.47 12.65,0L21,3v7.12z";
        public const string IcBolt = "M7,2v11h3v9l7,-12h-4l4,-8z";
        public const string IcNote = "M12,3v10.55c-0.59,-0.34 -1.27,-0.55 -2,-0.55 -2.21,0 -4,1.79 -4,4s1.79,4 4,4 4,-1.79 4,-4V7h4V3h-6z";
        public const string IcWifi = "M1,9l2,2c4.97,-4.97 13.03,-4.97 18,0l2,-2C16.93,2.93 7.08,2.93 1,9zM9,17l3,3 3,-3c-1.65,-1.66 -4.34,-1.66 -6,0zM5,13l2,2c2.76,-2.76 7.24,-2.76 10,0l2,-2C15.14,9.14 8.87,9.14 5,13z";
        public const string IcDownload = "M19,9h-4V3H9v6H5l7,7 7,-7zM5,18v2h14v-2H5z";
        public const string IcClose = "M19,6.41L17.59,5 12,10.59 6.41,5 5,6.41 10.59,12 5,17.59 6.41,19 12,13.41 17.59,19 19,17.59 13.41,12z";
        public const string IcCheck = "M9,16.17L4.83,12l-1.42,1.41L9,19 21,7l-1.41,-1.41z";
        public const string IcDelete = "M6,19c0,1.1 0.9,2 2,2h8c1.1,0 2,-0.9 2,-2V7H6v12zM8,9h8v10H8V9zM15.5,4l-1,-1h-5l-1,1H5v2h14V4z";
        public const string IcOpen = "M19,19H5V5h7V3H5c-1.11,0 -2,0.9 -2,2v14c0,1.1 0.89,2 2,2h14c1.1,0 2,-0.9 2,-2v-7h-2v7zM14,3v2h3.59l-9.83,9.83 1.41,1.41L19,6.41V10h2V3h-7z";
        public const string IcImage = "M21,19V5c0,-1.1 -0.9,-2 -2,-2H5c-1.1,0 -2,0.9 -2,2v14c0,1.1 0.9,2 2,2h14c1.1,0 2,-0.9 2,-2zM8.5,13.5l2.5,3.01L14.5,12l4.5,6H5l3.5,-4.5z";
        public const string IcShield = "M12,1L3,5v6c0,5.55 3.84,10.74 9,12 5.16,-1.26 9,-6.45 9,-12V5l-9,-4zM10,17l-4,-4 1.41,-1.41L10,14.17l6.59,-6.59L18,9l-8,8z";
        public const string IcBell = "M12,22c1.1,0 2,-0.9 2,-2h-4c0,1.1 0.89,2 2,2zM18,16v-5c0,-3.07 -1.64,-5.64 -4.5,-6.32V4c0,-0.83 -0.67,-1.5 -1.5,-1.5s-1.5,0.67 -1.5,1.5v0.68C7.63,5.36 6,7.92 6,11v5l-2,2v1h16v-1l-2,-2z";
        public const string IcInfo = "M12,2C6.48,2 2,6.48 2,12s4.48,10 10,10 10,-4.48 10,-10S17.52,2 12,2zM13,17h-2v-6h2v6zM13,9h-2V7h2v2z";
        public const string IcFolder = "M10,4H4c-1.1,0 -1.99,0.9 -1.99,2L2,18c0,1.1 0.9,2 2,2h16c1.1,0 2,-0.9 2,-2V8c0,-1.1 -0.9,-2 -2,-2h-8l-2,-2z";
        public const string IcClip = "M16,1H4c-1.1,0 -2,0.9 -2,2v14h2V3h12V1zM19,5H8c-1.1,0 -2,0.9 -2,2v14c0,1.1 0.9,2 2,2h11c1.1,0 2,-0.9 2,-2V7c0,-1.1 -0.9,-2 -2,-2zM19,21H8V7h11v14z";
        public const string IcLock = "M18,8h-1V6c0,-2.76 -2.24,-5 -5,-5S7,3.24 7,6v2H6c-1.1,0 -2,0.9 -2,2v10c0,1.1 0.9,2 2,2h12c1.1,0 2,-0.9 2,-2V10c0,-1.1 -0.9,-2 -2,-2zM12,17c-1.1,0 -2,-0.9 -2,-2s0.9,-2 2,-2 2,0.9 2,2 -0.9,2 -2,2zM15.1,8H8.9V6c0,-1.71 1.39,-3.1 3.1,-3.1 1.71,0 3.1,1.39 3.1,3.1v2z";
        public const string IcSettings = "M19.14,12.94c0.04,-0.31 0.06,-0.63 0.06,-0.94 0,-0.32 -0.02,-0.64 -0.07,-0.94l2.03,-1.58c0.18,-0.14 0.23,-0.41 0.12,-0.61l-1.92,-3.32c-0.12,-0.22 -0.37,-0.29 -0.59,-0.22l-2.39,0.96c-0.5,-0.38 -1.03,-0.7 -1.62,-0.94L14.4,2.81c-0.04,-0.24 -0.24,-0.41 -0.48,-0.41h-3.84c-0.24,0 -0.43,0.17 -0.47,0.41L9.25,5.35C8.66,5.59 8.12,5.92 7.63,6.29L5.24,5.33c-0.22,-0.08 -0.47,0 -0.59,0.22L2.74,8.87C2.62,9.08 2.66,9.34 2.86,9.48l2.03,1.58C4.84,11.36 4.8,11.69 4.8,12s0.02,0.64 0.07,0.94l-2.03,1.58c-0.18,0.14 -0.23,0.41 -0.12,0.61l1.92,3.32c0.12,0.22 0.37,0.29 0.59,0.22l2.39,-0.96c0.5,0.38 1.03,0.7 1.62,0.94l0.36,2.54c0.05,0.24 0.24,0.41 0.48,0.41h3.84c0.24,0 0.44,-0.17 0.47,-0.41l0.36,-2.54c0.59,-0.24 1.13,-0.56 1.62,-0.94l2.39,0.96c0.22,0.08 0.47,0 0.59,-0.22l1.92,-3.32c0.12,-0.22 0.07,-0.47 -0.12,-0.61l-2.01,-1.58zM12,15.6c-1.98,0 -3.6,-1.62 -3.6,-3.6s1.62,-3.6 3.6,-3.6 3.6,1.62 3.6,3.6 -1.62,3.6 -3.6,3.6z";
        public const string IcGrid = "M4,8h4V4H4v4zM10,20h4v-4h-4v4zM4,20h4v-4H4v4zM4,14h4v-4H4v4zM10,14h4v-4h-4v4zM16,4v4h4V4h-4zM10,8h4V4h-4v4zM16,14h4v-4h-4v4zM16,20h4v-4h-4v4z";
        public const string IcPin = "M16,12V4h1V2H7v2h1v8l-2,2v2h5.2v6h1.6v-6H18v-2l-2,-2z";

        public static UIElement Icon(string pathData, double size, Color color)
        {
            var p = new Path();
            p.Data = Geometry.Parse(pathData);
            p.Fill = Brush(color);
            p.Stretch = Stretch.Uniform;
            p.Width = size;
            p.Height = size;
            p.VerticalAlignment = VerticalAlignment.Center;
            p.HorizontalAlignment = HorizontalAlignment.Center;
            p.IsHitTestVisible = false;
            return p;
        }

        /// <summary>
        /// Mobile Halo's iconic logo: the glowing angel halo ring floating above the black dynamic pill.
        /// </summary>
        public static UIElement HaloLogo(double size)
        {
            var c = new Canvas();
            c.Width = size;
            c.Height = size;
            double s = size / 512.0;

            var ring = new Ellipse();
            ring.Width = 240 * s;
            ring.Height = 72 * s;
            ring.Stroke = Brush(Ink);
            ring.StrokeThickness = Math.Max(1.6, 26 * s);
            Canvas.SetLeft(ring, 136 * s);
            Canvas.SetTop(ring, 110 * s);
            c.Children.Add(ring);

            var pill = new Rectangle();
            pill.Width = 264 * s;
            pill.Height = 160 * s;
            pill.RadiusX = 80 * s;
            pill.RadiusY = 80 * s;
            pill.Fill = Brush(Color.FromRgb(22, 22, 26));
            pill.Stroke = Brush(Ink);
            pill.StrokeThickness = Math.Max(1.4, 20 * s);
            Canvas.SetLeft(pill, 124 * s);
            Canvas.SetTop(pill, 226 * s);
            c.Children.Add(pill);

            var dot = new Ellipse();
            dot.Width = 44 * s;
            dot.Height = 44 * s;
            dot.Fill = Brush(Ink);
            Canvas.SetLeft(dot, 304 * s);
            Canvas.SetTop(dot, 284 * s);
            c.Children.Add(dot);

            return c;
        }
    }
}
