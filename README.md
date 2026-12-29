<div align="center">

# ⚡ SparkyTube

**YouTube on Android, minus the ads.**
Lightweight Compose UI · ExoPlayer (Media3) · C++ audio & filter engines · Plugins.

[![Latest release](https://img.shields.io/github/v/release/sparkynox/SparkyTube?style=for-the-badge)](https://github.com/sparkynox/SparkyTube/releases/latest)
[![Downloads](https://img.shields.io/github/downloads/sparkynox/SparkyTube/total?style=for-the-badge)](https://github.com/sparkynox/SparkyTube/releases)

[![CI Build](https://github.com/sparkynox/SparkyTube/actions/workflows/android-build.yml/badge.svg)](https://github.com/sparkynox/SparkyTube/actions/workflows/android-build.yml)
![Android 7.0+](https://img.shields.io/badge/Android-7.0%2B-3DDC84)
![License GPL-3.0](https://img.shields.io/badge/license-GPL--3.0-blue)

</div>

---

## 📊 Performance

| Client | Max CPU | RAM |
|---|---|---|
| **SparkyTube** | `2-10%` | `211-250 MB` |
| **ReVanced** | `??` | `??` |
| **Vanced** | `??` | `??` |
| **Other YouTube Clients** | `??` | `??` |

---

## 📸 Screenshots

<p align="center">
  <img src="docs/screenshots/watch.png" width="200" alt="Watch Screen" />
  <img src="docs/screenshots/player_controls.png" width="200" alt="Player Controls & Music Mode" />
  <img src="docs/screenshots/player_settings.png" width="200" alt="Compact Player Settings" />
  <img src="docs/screenshots/quality_picker.png" width="200" alt="Quality Picker" />
</p>
<p align="center">
  <img src="docs/screenshots/stats_monitor.png" width="200" alt="Live RAM, CPU & Storage Monitor" />
  <img src="docs/screenshots/settings.png" width="200" alt="Settings" />
  <img src="docs/screenshots/library.png" width="200" alt="Library & Mini Player" />
  <img src="docs/screenshots/offline_library.png" width="200" alt="Offline Library" />
</p>

<details>
<summary>More screenshots</summary>
<p align="center">
  <img src="docs/screenshots/download_sheet.png" width="200" alt="Download Options" />
  <img src="docs/screenshots/comments.png" width="200" alt="Comments" />
  <img src="docs/screenshots/search.png" width="200" alt="Search" />
</p>
</details>

---

## ✨ Features (v2.9)

- **Ad-free & cleaner feeds:** 60k+ ad/tracker domains + C++ filter engine, **SponsorBlock**, **DeArrow**, **AiSList** AI-slop filter, muted words, and hide Shorts / Music / Movies / Mixes / Live / Members-only / Comments
- **Fast native playback:** Media3 ExoPlayer with HTTP/3 (Cronet), ranged chunking, **384 MB media cache** (`160 MB` in Lite mode), seamless quality switching (`2K`/`4K` labels), **Smart Auto** capped at `360p` (manual `480p`–`4K`), PiP, background play, sleep timer, and **true audio-only Music Mode**
- **UI Studio & personalization:** 4 themes (**Obsidian M3**, **Glass Pro**, **Minimal YT**, **Pastel Anime**), card/nav layouts, Pure AMOLED `#000000`, **Lite motion** mode, 8 anime app icons + Custom App Icon Importer, and **Lyrics Studio**
- **Watch tools & Monitor:** Return YouTube Dislike, Transcript search, InnerTube watch history, multi-account support, compact YT-style player settings, **Live RAM/CPU/Storage Monitor** + Impact Stats, and JSON backup/restore
- **Downloads & Offline:** MediaStore + FFmpeg/MediaMuxer (MP4/AAC & MP3), parallel segments, and offline library
- **Luno FX (C++ audio):** 10-band EQ, bass boost, stereo width, reverb, 8D audio, normalizer, limiter, and presets
- **Anime upscaler (GPU, experimental):** 1.5x / 2x line-art sharpening (caps at 1080p)
- **Plugins & crash reports:** JS userscripts ([`PLUGINS.md`](PLUGINS.md)) and native Kotlin plugins ([`PLUGINS_NATIVE.md`](PLUGINS_NATIVE.md)), plus Kotlin/C++ crash logs

> ⚠️ Native plugins have the same access as the app. Only install ones you trust.

Details: [`RELEASE_NOTES.md`](RELEASE_NOTES.md) · [`CHANGELOG.md`](CHANGELOG.md) · [`REMOTE_CONFIG.md`](REMOTE_CONFIG.md)

---

## 📥 Download

Grab the latest APK from [Releases](https://github.com/sparkynox/SparkyTube/releases) or [Actions](https://github.com/sparkynox/SparkyTube/actions) artifacts (Android 7.0+).
Pick **arm64** for most phones, **armv7** for older ones.

---

## 🛠️ Building

Requires JDK 17, Android SDK 34, **NDK** and **CMake 3.22.1**.

```bash
git clone https://github.com/sparkynox/SparkyTube.git
cd SparkyTube
./gradlew assembleDebug
```

Or push to GitHub and let [`android-build`](.github/workflows/android-build.yml) build the APK.

---

## 📄 License & Credits

Released under **GPL-3.0** — see [`LICENSE`](LICENSE) and [`THIRD_PARTY_NOTICES.md`](THIRD_PARTY_NOTICES.md).
SparkyTube is an independent project and is not affiliated with or endorsed by YouTube or Google.

Made by **SparkyNox** · enjoy :3
