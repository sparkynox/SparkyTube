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

<table align="center">
  <tr>
    <th align="center">Watch Screen<br><sub>RYD dislike bar &amp; description</sub></th>
    <th align="center">Player Controls<br><sub>Music Mode, speed &amp; download</sub></th>
    <th align="center">Player Settings<br><sub>Compact YouTube-style sheet</sub></th>
  </tr>
  <tr>
    <td align="center"><img src="docs/screenshots/watch.png" width="220" alt="Watch Screen" /></td>
    <td align="center"><img src="docs/screenshots/player_controls.png" width="220" alt="Player Controls" /></td>
    <td align="center"><img src="docs/screenshots/player_settings.png" width="220" alt="Player Settings" /></td>
  </tr>
  <tr>
    <th align="center">Video Quality Picker<br><sub>Adaptive 144p–1080p60</sub></th>
    <th align="center">Download Options<br><sub>Muxed MP4 &amp; HD thumbnail</sub></th>
    <th align="center">Comments Sheet<br><sub>Top / Newest &amp; replies</sub></th>
  </tr>
  <tr>
    <td align="center"><img src="docs/screenshots/quality_picker.png" width="220" alt="Video Quality Picker" /></td>
    <td align="center"><img src="docs/screenshots/download_sheet.png" width="220" alt="Download Options" /></td>
    <td align="center"><img src="docs/screenshots/comments.png" width="220" alt="Comments Sheet" /></td>
  </tr>
  <tr>
    <th align="center">Library &amp; Mini Player<br><sub>Playlists, history &amp; glass bar</sub></th>
    <th align="center">Offline Library<br><sub>Saved MP4 files manager</sub></th>
    <th align="center">Search &amp; Filters<br><sub>Voice search &amp; recent queries</sub></th>
  </tr>
  <tr>
    <td align="center"><img src="docs/screenshots/library.png" width="220" alt="Library &amp; Mini Player" /></td>
    <td align="center"><img src="docs/screenshots/offline_library.png" width="220" alt="Offline Library" /></td>
    <td align="center"><img src="docs/screenshots/search.png" width="220" alt="Search &amp; Filters" /></td>
  </tr>
</table>

<table align="center">
  <tr>
    <th align="center">Stats &amp; Live Monitor<br><sub>Real-time RAM, CPU, Storage &amp; Impact</sub></th>
    <th align="center">Settings<br><sub>Searchable Material 3 categories</sub></th>
  </tr>
  <tr>
    <td align="center"><img src="docs/screenshots/stats_monitor.png" width="220" alt="Stats &amp; Live Monitor" /></td>
    <td align="center"><img src="docs/screenshots/settings.png" width="220" alt="Settings" /></td>
  </tr>
</table>

---

## ✨ Features (v3.0)

- **Ad-free & cleaner feeds:** 60k+ ad/tracker domains + C++ filter engine, **SponsorBlock**, **DeArrow**, **AiSList** AI-slop filter, muted words, and hide Shorts / Music / Movies / Mixes / Live / Members-only / Comments
- **Fast native playback:** Media3 ExoPlayer with HTTP/3 (Cronet), ranged chunking, **384 MB media cache** (`160 MB` in Lite mode), seamless quality switching (`2K`/`4K` labels), **Smart Auto** capped at `360p` (manual `480p`–`4K`), PiP, background play, sleep timer, and **true audio-only Music Mode**
- **UI Studio & personalization:** 4 themes (**Obsidian M3**, **Glass Pro**, **Minimal YT**, **Pastel Anime**), card/nav layouts, Pure AMOLED `#000000`, **Lite motion** mode (auto-enabled on ≤2.5 GB RAM), 8 anime app icons + Custom App Icon Importer, and **Lyrics Studio**
- **Watch tools & Monitor:** Return YouTube Dislike, Transcript search, InnerTube watch history, multi-account support, compact YT-style player settings, **Live RAM/CPU/Storage Monitor** + Impact Stats, and JSON backup/restore
- **Downloads & Offline:** MediaStore + FFmpeg/MediaMuxer (MP4/AAC & MP3), parallel segments, and offline library
- **Luno FX (C++ audio):** 10-band EQ, bass boost, stereo width, reverb, 8D audio, normalizer, limiter, and presets
- **Anime upscaler (GPU, experimental):** 1.5x / 2x line-art sharpening (caps at 1080p)
- **Plugins & crash reports:** JS userscripts ([`PLUGINS.md`](PLUGINS.md)) and native Kotlin plugins ([`PLUGINS_NATIVE.md`](PLUGINS_NATIVE.md)), plus Kotlin/C++ crash logs

> ⚠️ Native plugins have the same access as the app. Only install ones you trust.

---

## ⚙️ Extractors & Architecture

**Main / Default Extractor:** **LazyLuno `v1.4.0`** — custom **C++17** YouTube stream extractor (`liblazyluno.so` + QuickJS) written by **SparkyNox**. Features adaptive per-network client health ranking (`ClientHealth`), 1-byte `Range: bytes=0-0` pre-flight probing (`StreamProbe` with muxed promotion), hedged parallel `NewPipe` fallback (`1.8s` / instant on `403`), `player.js` disk cache, ed25519-signed `RemoteConfig` client/EJS overrides, signed-in `TVHTML5` / `TV_EMBEDDED` + account-bound PO token paths for 18+ videos, and HLS for live streams & Shorts. All network calls route through OkHttp (`LazyLunoNet`).

| Status | Component | Role |
|---|---|---|
| **Primary (Default)** | **LazyLuno `v1.4.0`** (`C++17` / QuickJS) | Adaptive health-ranked native resolving + `Range: 0-0` probe |
| **Hedged / Fallback 1** | **NewPipe Extractor** | Hedged parallel fallback (`>1.8s` / `403`) & `1440p` (`2K`) / `4K` upgrade |
| **Fallback 2** | **LazyAria** (experimental) | Backup server fallback when local extractors fail |
| **Retired / Removed** | **LunoViewer** | Removed (BotGuard uses WebView directly; QuickJS is no longer duplicated) |
| **Retired / Removed** | **Piped fallback** | Retired (removed from Settings) |
| **Retired / Removed** | **InnerTubeX** (Settings option) | Retired from active extractor picker |
| **Retired / Removed** | **LunoPlayer** | Custom player experiment removed in favor of tuned Media3 ExoPlayer |
| **Retired / Removed** | **BackgroundHistory** | Hidden WebView history player replaced by InnerTube history sync |
| **Removed** | **Anime streaming / YT Settings** | Removed WebView wrappers |

### Native C++ Stack (`app/src/main/cpp/`)

Built with **NDK**, **CMake 3.22.1**, **C++17**, and **C11** (`16 KB` page-size aligned):
- **`libsparkynet.so`**: `lunofx.cpp` (10-band EQ / 8D / reverb audio engine), `netfilter.cpp` (filter engine), `hostindex.cpp` (`mmap` + binary search blocked hosts), `lunoblur.cpp` (glass blur), `lunoambient.cpp` (ambient glow sampling), `fastio.cpp` (downloader I/O), `nativecrash.cpp` (C++ crash catcher), `rcverify.cpp` + `ed25519/` (signed remote config), `sparkynet.cpp` (speed estimate & DNS warm)
- **`liblazyluno.so`**: LazyLuno C++17 extractor (`innertube.cpp`, `client_spoof.cpp`, `stream_parser.cpp`, `cipher.cpp`, `jsplayer.cpp`, `embedded.cpp`, `auth.cpp`, `QuickJS`)

**Full Tech Stack:** Kotlin · Jetpack Compose · Material 3 · Media3 ExoPlayer · OkHttp · Cronet (HTTP/3 QUIC) · C++17 / C11 (NDK, CMake) · QuickJS · ed25519 · FFmpeg / MediaMuxer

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

**Made by SparkyNox** (`dev.sparkynox.sparkytube`) · enjoy :3
