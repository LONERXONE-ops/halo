<p align="center">
  <img src="docs/logo.png" width="160" alt="Halo logo: the island with an angel's halo">
</p>

<h1 align="center">Halo</h1>

<p align="center">
  A dynamic island for Android and Windows PC. A black shape around your camera (or the top of your desktop)
  that springs open into notifications, music, calls, codes, rides, timers, in-island downloads and more,
  then tucks itself cleanly back out of the way.<br>
  Works on Android 11 and newer (feels most at home on Samsung One UI) and Windows 10/11.
</p>

---

## Download

### Android
**[⬇ Get the latest Halo APK](https://github.com/LONERXONE-ops/halo/releases/latest)**

1. Download `Halo-x.y.z.apk` from **Assets** on the [Latest Release](https://github.com/LONERXONE-ops/halo/releases/latest) page and open it. Allow your browser to install unknown apps if asked.
2. Open **Halo** and go to **Permissions**. Every row should say **On**.
3. From then on Halo updates itself: it checks every few hours, sends a notification when a new version is out, and **Halo → Updates** downloads and installs it (with what's new, size, speed and time left).

> **A switch is greyed out?** Android blocks sideloaded apps from accessibility and notification access until you allow it: **Settings → Apps → Halo → ⋮ → Allow restricted settings**, then try again.
>
> **After some updates** (new abilities like the screenshot switch), turn Halo off and on once in **Settings → Accessibility** so Android grants them.

### Windows PC (Halo PC)
**[⬇ Download HaloPC.exe from Latest Release](https://github.com/LONERXONE-ops/halo/releases/latest)** &nbsp;|&nbsp; **[⬇ Direct Download (`pc/HaloPC.exe`)](https://github.com/LONERXONE-ops/halo/raw/main/pc/HaloPC.exe)**

1. Download **`HaloPC.exe`** from **Assets** on the [Latest Release](https://github.com/LONERXONE-ops/halo/releases/latest) page (or directly from [`pc/HaloPC.exe`](pc/HaloPC.exe)).
2. Double-click `HaloPC.exe` (or run `HaloPC.exe --install` to install directly as a Windows app). No extra runtime or admin prompt is required on Windows 10/11.
3. Inside **Home → Windows Desktop App**, click **Install Halo as Windows App** to install Halo to `%LOCALAPPDATA%\Programs\Halo\Halo.exe` with its own app icon, Start Menu & Desktop shortcuts, Windows Installed Apps entry, and automatic background startup.
4. Summon or expand Halo anytime from any app by pressing **`Alt + H`**, wiggling your cursor at the top edge, or dragging a file to the top bezel.
5. Want to compile it yourself from source? Run PowerShell script [`pc/build-pc.ps1`](pc/build-pc.ps1) inside [`pc/`](pc/).

---

## Companion & Additional Setup Apps

Halo works great on its own, and unlocks deeper native features automatically when paired with its companion apps by **LONERXONE**:

| Companion App | What it adds to Halo | Get it |
|---|---|---|
| **[SIPHON](https://github.com/LONERXONE-ops/siphon)** | **Native In-Island Link Downloader.** When both Halo and SIPHON are installed, a **Download** quick button unlocks inside Halo's notification center. Tap it and Halo itself morphs into a link paster (keeping your wallpaper and glass style), shrinks into a compact inspecting pill around your camera, then drops down with the video thumbnail, available qualities and file sizes, and one-tap **Download over WiFi** (starts immediately or parks in your SIPHON waitlist) or **Download over data anyway**. | [SIPHON Repo & Releases](https://github.com/LONERXONE-ops/siphon) |
| **[Halo Launcher](https://github.com/LONERXONE-ops/halo-launcher)** | **Home Screen Built for Halo.** Synchronizes its music widget, notification badges, and quick commands directly with Halo's island, and each app's Updates page tracks the other's version. | [Halo Launcher Repo & Releases](https://github.com/LONERXONE-ops/halo-launcher) |

> **Tip:** Both companion apps are completely optional. If SIPHON is not installed, Halo keeps its notification center clean and hides the Download quick button automatically.

---

## What Halo Does (Android)

### In-Island Downloads (with SIPHON)
- **Native island morphing**: Tapping Download inside Halo's notification center transforms Halo itself into the **Paste your link** card with your exact Halo wallpaper, dim, glass strength, and spring motion.
- **Compact inspecting & sending pills**: While SIPHON inspects your link or queues the job, Halo shrinks into a tiny animated pill around the camera lens.
- **Rich video preview dropdown**: Drops down with the video's full-bleed thumbnail, title, duration badge, and a sleek 2-column quality & file size selector.
- **Smart WiFi handoff**: Choose **Download over WiFi** (downloads immediately on WiFi or parks on SIPHON's waitlist when on mobile data) or **Download over data anyway**, then watch Halo confirm with its animated checkmark pill.

### Notifications
| | |
|---|---|
| **Alert pills** | A new notification arrives as a small pill with just the sender's photo (with the app's badge). Tap it (or pull it down) and it opens into the whole notification; swipe it up to dismiss, hold it to open the app. |
| **Full alerts** | Contact and group photos, who said what in groups, unread count, image previews, and Reply / Mark as read (or Open / Dismiss). Swipe sideways to go through your other notifications. |
| **Reply center** | The whole chat with a reply box, quick reply chips (the app's own suggestions, Android's smart replies, everyday ones) and Open, Mark as read, Dismiss. Works in more apps than usual (it also uses replies apps only give watches). |
| **Notification center** | Tap the camera: date and time, chips (battery, flashlight, Do Not Disturb, silent…), customizable quick buttons (WiFi, Data, Bluetooth, Torch, Record, Screenshot, DND, Rotate, Hotspot, Location, Airplane, and SIPHON Download), a mini player, then every notification. |
| **One-time codes** | A code in a message (OTP, verification code) shows on the island with a key. Open it for big digit tiles, **Copy** and **Copy and open**. Copies are marked sensitive. |
| **Privacy** | Follows Do Not Disturb, silent channels and lock screen privacy. Banking apps start switched off; choose which apps may pop up. |

### Live Activities
| | |
|---|---|
| **Music** | A tiny round cover and the beat in the pill. Open it: the album's colour, soft waves that move with the bass, mids and highs, a Samsung-style wave scrubber you can drag, where it's playing (your earbuds' name), and the app's own buttons (like, shuffle, add) that change the moment you tap. |
| **Calls** | Caller and a timer that starts when they pick up ("Calling…" before); answer and hang up. |
| **Rides and deliveries** | Bolt, Uber, inDrive, Chowdeck, Glovo and others: minutes away in the pill; open it for the status, a track with the stages and a little car or scooter, and the app's buttons. |
| **Alarms** | An alarm going off (or a timer ending) opens big with Snooze and Stop. |
| **Timers** | Countdown or stopwatch from the Clock app, ticking in step with it, with its own buttons. |
| **Downloads** | A progress ring; open it for the size and speed line and the app's own Pause, Resume and Cancel. When it finishes, the ring fills, turns green and becomes a tick that draws itself with a bounce, for every app's downloads, uploads and installs. |
| **Screen recording** | Halo's own recorder (with quality and sound: phone sound, microphone, both mixed, or none) or another app's: a red dot and timer, pause and stop. |
| **Navigation** | Next turn and distance from Google Maps. |
| **Split bubble** | Two at once: the second sits in a circle beside the pill. Tap it to swap. |

### System Moments
Short moments that flick out and tuck back in, each with its own switch and a preview button:
ring, vibrate and silent (the island shakes with vibrate and sways with ring), Do Not Disturb,
Bluetooth gear connecting and leaving, Bluetooth on and off, earbuds' battery, Wi-Fi connecting
and really dropping, hotspot, airplane mode, power saving, charging (tap it for the charging card)
and low battery at 20%, 10% and 5%.

### Lock Screen
A padlock that springs open when you unlock. A wrong PIN, pattern or fingerprint makes the island
**shake no**, like an iPhone.

### Look and Feel
- Pure black, white and grey, with colour only where it means something (green, red, orange) and in music.
- **Seamless liquid motion**: Speed (Relaxed, Normal, Quick) and Bounce (Subtle, Normal, Bouncy). Every pill, card, and inner section cascades on closed-form springs solved per frame at 60 or 120 Hz.
- **Fine sizing**: pill height, pill width and open card width, with − and + for exact steps; move it left, right, up and down. The island shows a live preview while you adjust.
- **Liquid Glass & Wallpapers**: Glass strength, Liquid Glass edge rim highlights, custom island wallpaper and notification center wallpaper, dim slider, and low-power mode.
- **Show in screenshots**: switch off and the island steps out of button screenshots.
- Every settings page has its own **Reset** at the top.

---

## Halo for Windows PC

Halo is ported natively to Windows (`pc/HaloPC.exe`) with mobile Halo's pure matte black aesthetic, exact closed-form spring physics, monochrome vector icons, and a full desktop Settings & Customization app:

- **Native Windows Desktop App & Global `Alt + H` Hotkey**: One-click install to `%LOCALAPPDATA%\Programs\Halo\Halo.exe` with Halo's multi-resolution app icon, Start Menu & Desktop shortcuts, Windows Installed Apps registration, automatic background startup, sleep/display/unlock auto-recovery, and a global **`Alt + H`** shortcut to summon or expand Halo from any window.
- **120 Hz Snappy Wiggle & Smart Triggers**: Stays completely hidden and out of your way by default. Give your cursor a quick flick near the top bezel to drop Halo down immediately (with **Snappy**, **Balanced**, and **Gentle** sensitivity), or switch to **Top hover**, **Smart auto** (appears while music plays), or **Always on**. Automatically hides in fullscreen games and movies.
- **Detect Where the Camera Is & Privacy Dots**: Automatically detects your Windows webcam, provides a live top-bezel camera alignment reticle (**Top Left**, **Top Center**, **Top Right**, or **Custom** horizontal alignment), and displays glowing green (webcam) or orange (microphone) privacy indicators whenever any app activates your camera or mic.
- **Unified Sleek Compact Pill, Liquid Glass & Full-Bleed Notch/Floating Customization**: One cohesive ultra-compact pill size (`124 × 28 px` default) across both music and idle states in **Floating pill** or **Docked top notch** style (your custom **Island Wallpaper** fills 100% edge-to-edge in both modes with zero black corners), toggle **Liquid Glass** on or off, adjust **Wallpaper Dim** and **Glass Strength**, tune **Motion speed** and **Motion bounce**, and restore clean defaults anytime with **Return to default settings**.
- **Always On Top Over Apps**: Stays reliably layered above Chrome, Edge, VS Code, Explorer, Discord, and maximized apps while automatically tucking away during genuine exclusive fullscreen games and videos.
- **Mobile-Halo Music Player, Wavy Scrubber & Ambient Waves**: Connects natively to Windows System Media Transport Controls (Spotify, YouTube in Chrome/Edge, Apple Music, VLC) with circular album art, smooth blurred album cover fade-in, rolling ambient waves, Samsung-style wavy scrubber, playback controls, and animated beat bars driven by Windows CoreAudio peaks.
- **Drag & Drop File Shelf & Rich Clipboard Vault**: Drag any file to the top of your monitor (even while Halo is hidden) to open the File Shelf, stash files cleanly, click to open, or drag them straight back out into any app. Clipboard Vault automatically captures images/screenshots (with thumbnails), copied files, links, and text — seeded directly from Windows Clipboard History.
- **Volume HUD, Charging Moments & One UI Quick Hub**: Compact volume/mute bar pill, charging/battery pops, clean non-scrollable One UI Hub (big clock, live CPU/RAM/Power/Camera status, round Snip / Timer / Mute / Lock / Settings circles), compact expandable section selector, and one-click self-updates straight from GitHub Releases.

Download it directly from the [Latest Release](https://github.com/LONERXONE-ops/halo/releases/latest) (`HaloPC.exe`) or [`pc/HaloPC.exe`](https://github.com/LONERXONE-ops/halo/raw/main/pc/HaloPC.exe).

---

## How It Works

- **Accessibility service**, used to draw the island above everything. Halo never reads your apps; only while the phone is locked does it read the lock screen's message line (for the shake).
- **Notification access**, for music sessions, messages, codes, rides, calls, timers, downloads and navigation.
- **Two overlay windows**: a fixed one that draws (so frames are never stretched) and a small invisible one that follows the shape and catches touches.
- **Exact closed-form springs**: every part of the shape (width, height, corners, position) moves on its own spring solved each frame, so motion is identical at 60 or 120 Hz and can be interrupted smoothly at any moment.
- The rules every feature follows (sizes, colours, springs, timings) are in **[DESIGN.md](DESIGN.md)**, and in code in `HaloTheme.kt`.
- Nothing leaves your phone except the update check against this repository's releases (and fetching video thumbnails when you inspect a link via SIPHON).

## Samsung Tips

- **Battery**: Setup → *Battery: unrestricted*. Also add Halo to *Settings → Battery → Background usage limits → Never sleeping apps*.
- **Animation speed** also follows *Developer options → Animator duration scale*.
- If the island sits slightly off your camera, fine-tune it in *Camera fit*.

## Building

Every push to `main` builds a signed Android APK with GitHub Actions and publishes a release containing both `Halo-x.y.z.apk` and `HaloPC.exe`, with the commit message as its notes. Android app is pure Kotlin and plain Android views (`minSdk 30`, `targetSdk 35`); Halo PC is pure C# WPF (`pc/`).

## Made by

**LONERXONE** ([LONERXONE-ops](https://github.com/LONERXONE-ops)). Issues and ideas welcome.

## Thanks

Ideas and lessons from other islands and design systems, each worth a look:
[Smart Island](https://github.com/agupta07505/SmartIsland),
[expressive-cutout](https://github.com/EvanKoe/expressive-cutout) (Material Expressive motion),
DroidBubble,
[LiveBridge](https://github.com/appsfolder/livebridge) and
[HyperBridge](https://github.com/D4vidDf/HyperBridge) (notification parsing ideas),
[Island](https://github.com/Arnav-Dugad/dynamic-island-android),
[Islandify](https://github.com/bughunter11/Islandify),
Apple's Human Interface Guidelines and Samsung One UI.
Halo's code is written from scratch.
