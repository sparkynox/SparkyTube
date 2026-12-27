<div align="center">

# ⚡ SparkyTube

**YouTube on Android, minus the ads.**
Background play, downloads, a C++ audio engine and plugins you can write yourself.

[![Latest release](https://img.shields.io/github/v/release/sparkynox/SparkyTube?style=for-the-badge)](https://github.com/sparkynox/SparkyTube/releases/latest)
[![Downloads](https://img.shields.io/github/downloads/sparkynox/SparkyTube/total?style=for-the-badge)](https://github.com/sparkynox/SparkyTube/releases)

[![CI Build](https://github.com/sparkynox/SparkyTube/actions/workflows/android-build.yml/badge.svg)](https://github.com/sparkynox/SparkyTube/actions/workflows/android-build.yml)
![Android 7.0+](https://img.shields.io/badge/Android-7.0%2B-3DDC84)
![iPadOS 16+ Beta](https://img.shields.io/badge/iPadOS-16%2B%20Beta-0A84FF)
![Windows Planned](https://img.shields.io/badge/Windows-Later%20(Planned)-555555)
![License GPL-3.0](https://img.shields.io/badge/license-GPL--3.0-blue)

</div>

## Platforms

| Platform | Status | Branch / Notes |
| --- | --- | --- |
| **Android** | Stable (`v2.9`) | `main` — Kotlin, Jetpack Compose, Media3, NDK C++ |
| **iPadOS** | **Beta** | `IPAD` — Native SwiftUI (`iPadOS 16+`) + shared C++ core (`LazyLuno`, `LunoFX`, `HostIndex`, `NetFilter`, `ed25519`), `AVPlayer` + PiP + background audio, full **V3.0 Lyrics Mode Studio** (8 scenic BGs, 6 fonts, 6 animations, 7 canvas effects). Unsigned `.ipa` built via GitHub Actions `macos-14` for AltStore / Sideloadly / TrollStore. |
| **Windows** | **Later (Planned)** | Planned after iPadOS Beta stabilizes (Compose Desktop + `libmpv` + `ffmpeg.exe`). |

## New in v2.9 (Android) / iPadOS Beta

- 🎨 **UI Studio & Compose UI/UX Rewrite** (`Settings → App → UI Studio`): 4 live themes (**Obsidian M3**, **Glass Pro**, **Minimal YT**, **Pastel Anime**), 3 Home card layouts (**Rounded cards**, **Compact list**, **Edge-to-edge**), 2 nav bar styles (**Floating pill**, **Classic bar**), Pure AMOLED `#000000`, and **Lite motion** mode for low-end phones
- 🌸 **8 Switchable Anime App Icons** (`Settings → Appearance → App icon`) + **Custom App Icon Importer** in Developer Options (crop, zoom, pan, rotate 90°, mask shapes, optional YT badge, Save PNG, Pin to Home shortcut)
- 📺 **Cleaner Home Feed**: **Subscribed** chip + `Subscribed channels only on Home`, `Hide Music & Songs`, `Hide Movies & Trailers`, community **AiSList** AI-slop channel blocking, **DeArrow**, and muted words
- ⚡ **Player, Quality & UX Upgrades**: seamless quality switching (`2K`/`4K` labels), Data Saver keeps `360p+` selectable in picker, Transcript search sheet, RYD Like/Dislike ratio bar, fullscreen overlay pills & touch lock, Impact Stats card, JSON Settings Backup/Restore, share-to-play, and multi-account `X-Goog-AuthUser` support
- 🔒 **Lightweight App Lock Screen**: cached video poster frame, zero-ExoPlayer paused mode, hardware `SurfaceView` path, and low-RAM capped buffers

Details: [`RELEASE_NOTES.md`](RELEASE_NOTES.md) · [`CHANGELOG.md`](CHANGELOG.md)

---

## ✨ Features

### Watching
- 🚫 **No ads.** 60,000+ ad, tracker and anti-adblock domains (EasyList, EasyPrivacy, Anti-Adblock Warning Removal List), plus a C++ filter engine for path and wildcard rules, plus YouTube-specific rules
- 🎬 **Native ExoPlayer (Media3)** inside a customizable Jetpack Compose UI: Home, Shorts, Subscriptions, Search, Library
- 🎨 **UI Studio** with live theme presets, card layouts, nav bar styles, Pure AMOLED dark mode, and Lite motion mode
- 🎵 **Background audio, audio mode, sleep timer and Picture-in-Picture**
- 🚷 **SponsorBlock** & **DeArrow** (skips sponsor segments and replaces clickbait titles/thumbnails)
- 📊 **Return YouTube Dislike** ratio bar, searchable **Transcript** sheet, **Stats & Impact** card
- ⏭️ **Autoplay and queue**: restores your last session, queue, playlist, and resume position
- 🕘 **Watch history** synced via InnerTube (supports multi-account `X-Goog-AuthUser`)
- ⬇️ **Downloads** via MediaStore & FFmpeg/MediaMuxer (MP4/AAC & MP3), parallel segments, and offline library

### Speed
- ⚡ **Fast start & seamless switching**: small ranged chunks avoid throttling, pre-warmed quality switches keep video playing
- 🌐 **HTTP/3 (QUIC)** through Cronet when Google Play services has it, OkHttp (HTTP/2) otherwise
- 💾 **256 MB media cache** and **next-video prefetch** sized to your connection speed

### Luno FX (audio, C++)
A realtime audio engine running on the sound itself:
10-band equalizer · bass boost · stereo width · reverb · **8D audio** · volume normalizer · limiter.
Presets: Bass Boost, Lofi Chill, Slowed + Reverb, Nightcore, 8D Audio, Vocal Boost, Loud + Even.

### Anime upscaler (GPU, experimental)
Scales low-resolution anime up (1.5x or 2x, never above 1080p) and runs a GPU pass that keeps line art thin and crisp. Off / Light / Strong. For anime and cartoons only, it turns itself off if your phone can't run it.

### Plugins
- **JS plugins and userscripts** that run inside the YouTube page → [`PLUGINS.md`](PLUGINS.md)
- **Native plugins in Kotlin** (`.dex` / `.jar`) with access to the Activity, the WebView, the player and the audio engine → [`PLUGINS_NATIVE.md`](PLUGINS_NATIVE.md)
- Examples in [`plugins-examples/`](plugins-examples), built by a GitHub Action, no PC needed
- Plugins that talk to ad or tracker domains are refused at install

> ⚠️ Native plugins have the same access as the app. Only install ones you trust.

### Also
- 🖼️ Custom artwork popups (no internet, crash, plugin error, VPN warning…)
- 🧯 Crash reports for Kotlin **and** native (C++) crashes, shown on the next start
- 🛡️ Optional admin switches (disable a feature, ban an install) from a config signed with ed25519 → [`REMOTE_CONFIG.md`](REMOTE_CONFIG.md)

---

## 📥 Download

Grab the latest APK from the [Releases](https://github.com/sparkynox/SparkyTube/releases) page, or from the artifact of a CI run in the [Actions](https://github.com/sparkynox/SparkyTube/actions) tab. Android 7.0 (API 24) or newer.

Pick **arm64** for most phones, **armv7** for older ones.

---

## 🛠️ Building

**Requirements:** JDK 17, Android SDK 34, **NDK and CMake 3.22.1** (the app has C/C++ code, install both from the SDK Manager).

```bash
git clone https://github.com/sparkynox/SparkyTube.git
cd SparkyTube
./gradlew assembleDebug
```

The APK ends up in `app/build/outputs/apk/`.

**No PC?** Push to GitHub, the [`android-build`](.github/workflows/android-build.yml) workflow builds it for you. Plugins have their own workflow ([`build-plugin.yml`](.github/workflows/build-plugin.yml)).

---

## 🧱 Project layout

| Path | What's in it |
|---|---|
| `app/src/main/java/.../ui` | Compose screens (Home, Watch, Search, popups) |
| `.../player` | Playback service, ExoPlayer setup |
| `.../fx` | Luno FX audio engine glue, anime upscaler, their screens |
| `.../net` | Network stack (OkHttp / Cronet), media cache, downloader, remote config |
| `.../adblock` | Block lists, filter engine, ad rules |
| `.../plugins` | JS and native plugin systems |
| `.../history`, `.../download`, `.../logs` | Background history, downloads, crash and session logs |
| `app/src/main/cpp` | C++: audio engine, filter engine, crash catcher, file io, signature check |
| `app/src/main/assets` | Block lists, injected JS/CSS, plugin runtime |
| `.../telemetry` | Optional analytics and Feedback / Report |
| `tools/` | Block list updater, remote config signing |
| `plugins-examples/` | Example plugins (JS and Kotlin) |

Stack: Kotlin, Jetpack Compose, Media3, OkHttp, Cronet, C++ (NDK, CMake), InnerTubeX and NewPipe Extractor for stream resolving.

---

## 🔄 Updating the block lists

```bash
python3 tools/update_blocklist.py
```

Rebuilds `blocklist/` (hosts.bin, filters_network.txt, version.json) and the bundled copies in `assets/` from the upstream lists.

---

## 🤝 Contributing

Bug reports, ideas and pull requests are welcome.

1. Fork the repo
2. Create a branch (`git checkout -b feature/cool-thing`)
3. Commit (`git commit -m "Add cool thing"`)
4. Push and open a Pull Request

If you fork it and use the remote config, make your own signing key first, see [`REMOTE_CONFIG.md`](REMOTE_CONFIG.md#forks).

---

## 📄 License and credits

SparkyTube is released under the **GNU General Public License v3.0**, see [`LICENSE`](LICENSE).

Some parts keep their own terms (filter lists, the ed25519 code, the artwork): see [`THIRD_PARTY_NOTICES.md`](THIRD_PARTY_NOTICES.md).

SparkyTube is an independent project and is not affiliated with or endorsed by YouTube or Google. Use it for your own viewing and respect the content creators you watch.

Made by **SparkyNox** · enjoy :3
