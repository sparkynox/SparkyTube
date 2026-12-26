# SparkyTube v2.9

versionCode: 22
versionName: 2.9
Release Date: 2026-12-26

A massive UI/UX, customization, feed control, performance, and stability release.

---

## Highlights

### 🎨 UI Studio & Compose UI/UX Rewrite
Open **`Settings → App → UI Studio (Customize UI/UX)`** (or `Settings → Appearance`) to customize the app **live with no restart**:
- **4 Theme Presets** (compatible with Dark, Light, **Pure AMOLED `#000000`**, and Material You):
  - **Obsidian M3** — deep charcoal with crisp red accents
  - **Glass Pro** — midnight blue with cyan/indigo glow borders
  - **Minimal YT** — ultra-clean neutral surfaces with subtle hairlines
  - **Pastel Anime** — velvety plum with sakura pink & lavender accents
- **3 Home Card Layouts**: **Rounded cards**, **Compact list** (fits ~2x more videos), and **Edge-to-edge** thumbnails
- **2 Navigation Bar Styles**: **Floating pill** (spring highlight + theme border) and **Classic docked bar**
- **Lite Motion Mode (low-end phones)**: turns off extra blur, shadows, crossfades, and spring animations for smoother scrolling on 2–3 GB RAM devices (tested in mind for Redmi 6A / ARMv7)
- **Unified Sheet & Screen Polish**: two-tone `SparkyTube` TopBar with signed-in avatar ring, proper back buttons across screens, distinct tinted Library icon tiles, gradient Shorts scrim, elevated Search channel cards, rounded themed bottom sheets with tinted drag handles, and matching borders across WatchScreen panels

### 🌸 8 Switchable Anime App Icons + Custom Icon Importer
- **App Icon Picker (`Settings → Appearance → App icon`)**: switch between **Default**, **Pink Peace**, **Cherry Blossom**, **Purple Pout**, **Red Girl**, **Sleepy Pink**, **Shy Purple**, and **Lavender Violet**. Share-to-SparkyTube continues to work regardless of active icon.
- **Custom App Icon Importer (`Developer Options`)**: pick any photo, drag to crop/pan, zoom (`1x–3x`), rotate `90°`, choose mask shape (**Rounded / Squircle / Circle**), add an optional **YT play badge**, **Save PNG** to `Pictures/SparkyTube`, or **Pin to Home** as a launchable shortcut.
  - *Note: Android does not allow replacing the static app drawer icon with an arbitrary photo at runtime without rebuilding the APK; pinning creates a real Home Screen shortcut with your custom icon.*

### 📺 Cleaner Feed & AI Slop Controls
- **Subscribed chip + `Subscribed channels only on Home`** toggle (`Settings → Interface Cleanup`) to show strictly your Subscriptions feed (`FEsubscriptions`) instead of generic recommendations
- **Category Cleanup Presets**: `Hide Music & Songs`, `Hide Movies & Trailers`, `Hide Shorts`, `Hide Members-only`, `Hide Live`, `Hide Mixes`, and `Hide Comments`
- **Community AI Blocklist (AiSList)**: syncs 93k+ community-reported AI slop channels with one tap, plus **Report AI slop**, **DeArrow** anti-clickbait titles/thumbnails, and custom muted words
- Improved `channelId` extraction (`channelId` / `externalChannelId` fallback) and `no-channelId` feed diagnostics in Logs

### ⚡ Morphe / ReVanced-Inspired UX & Player Upgrades
- Live **Settings search**, **JSON Settings Backup/Restore**, **Stats & Time Saved** shareable Impact card
- **Return YouTube Dislike** ratio bar (`% liked`), searchable **Transcript** sheet, **About video** info sheet
- Fullscreen overlay pills (**Loop**, **Mute**, **Copy `@time`**, **Save frame screenshot**, **Touch lock**) and micro-haptics
- Playback speeds including **`0.9x` / `1.1x`**, default & remember speed, **Always prefer original audio**
- **`2K` / `4K` quality labels**, Smart Auto capped at `480p` with toggle, seamless pre-warmed quality switching
- **Share-to-Play** from the official YouTube app and other apps, session/queue/resume position restore, and Mix/Playlist hold menu

### 🔒 Lightweight App Lock Screen Video Background
- Cached lightweight **`VideoPoster`** frame (`360px` preview / `720px` lock screen)
- **Zero `ExoPlayer`** instantiated when loop video is disabled
- Hardware **`SurfaceView`** path when Blur is `0` (with Compose opacity scrim) for smooth low-end rendering
- Capped `DefaultTrackSelector` (`30fps`, `TEXT`/`METADATA` off, muted/preview audio decoder off), decoder fallback, and tiny RAM buffers (`500/2000/100/150ms`)

### 🛠️ Bug Fixes & Under the Hood
- **Data Saver Quality Picker Fix**: `360p+` options are no longer stripped from the Quality menu when Data Saver is enabled (playback still starts at the lowest quality to save data), and slow-network background upgrade runs when only `144p` / `≤1` quality returned
- **Stats Double-Count Fix**: centralized `StatsStore.syncAdsBlocked()` delta tracking across `MainActivity.onPause()` and `StatsActivity`
- **Multi-Account `X-Goog-AuthUser` Support**: captures YouTube `SESSION_INDEX` per account on login and sends it on InnerTube requests instead of hardcoded `0`
- **Download Fixes**: `MediaStore.Downloads` + sanitized Unicode filenames (fixes `EPERM`), HTTP 403 range header fallback, MP4/AAC & MP3 muxing
- **Stability Fixes**: bottom-sheet bounce fix (`skipPartial = true`), `NetCache` `DataSource.close()` leak fix, `Source Error` retry-storm & 30s auto-skip fix, accurate `LazyLunoResolver.onRefused()` logging (actual client + `pot=0` status), and `AdBlockEngine.blockedSoFar()` instance call fixes

---

## Downloads & Requirements
- **Android 7.0 (API 24) or newer**
- Pick **`arm64-v8a`** for most modern phones, **`armeabi-v7a`** for older 32-bit devices (e.g., Redmi 6A), or the **universal** APK.
- See [`CHANGELOG.md`](CHANGELOG.md) for previous versions.

*Made by **SparkyNox** · enjoy :3*
