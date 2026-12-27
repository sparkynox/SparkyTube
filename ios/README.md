# SparkyTube — iPadOS Edition (Beta)

Native **SwiftUI (`iPadOS 16+`)** app powered by SparkyTube's real shared **C++ core** (`LazyLuno` extractor, `LunoFX` DSP audio engine, `HostIndex` mmap adblock, `NetFilter` ABP rules, `ed25519` verification) with zero JNI dependencies.

> **Status:** Beta (`IPAD` branch). Windows desktop port is planned for later after iPadOS stabilizes.

## Features in iPadOS Beta
- **iPad-first layout:** `NavigationSplitView` sidebar, adaptive multi-column grids, side-by-side Watch + Up Next rail, floating Mini-Player, Split View & Stage Manager support, and hardware keyboard shortcuts (`Space`, `J`, `L`, `M`, `V`).
- **Native Playback:** `AVPlayer` + `AVPlayerViewController` with Picture-in-Picture, AirPlay, background audio (`AVAudioSession`), Lock Screen / Control Center controls, quality switching (`2K`/`4K`), playback speed, loop, sleep timer, and resume position memory.
- **Shorts:** Dedicated vertical iPad Shorts player with `isIdleTimerDisabled = true` (keeps screen awake while watching Shorts).
- **V3.0 Lyrics Mode Studio:** All 8 scenic Anime & Voxel Shader backgrounds (shared directly from Android `res/drawable-nodpi/`), **Cover Aura**, **AMOLED Pure**, and **Custom Photo (`PhotosPicker`)**; all 6 real bundled `.ttf` fonts; all 6 animations (*Cinema Blur Reveal*, *Lyric Wave*, *Liquid Karaoke Fill*, *Glass Focus Card*, *Typewriter Beam*, *3D Float Deck*); all 7 live `Canvas` effects (*Sakura Petals*, *Fireflies*, *Soft Rain*, *Shooting Stars*, *Sunbeams*, *Bokeh Orbs*, *Clean*); Quick Vibes presets; Ken Burns zoom, beat glow pulse, blur, dim, timestamps, and Lite motion throttling.
- **Extras:** `WKWebView` YouTube login -> iOS Keychain, **SponsorBlock** auto-skip, **Return YouTube Dislike** bar, **DeArrow**, **Home Feed Cleanup** filters, **Downloads** saved into *Files → On My iPad → SparkyTube*, **LunoFX** 10-band EQ UI + C++ DSP bridge, **Stats & Impact**, and **Session Logs**.

## Building an `.ipa` (No Mac Needed)
1. Push to the `IPAD` branch (or trigger **Actions → SparkyTube iPadOS Beta Build → Run workflow**).
2. Download the **`SparkyTube-iPad-Beta-IPA`** artifact (`SparkyTube-iPad-Beta.ipa`).
3. Sideload to your iPad using **AltStore**, **SideStore**, **Sideloadly**, or **TrollStore**.

## Building Locally on macOS
```bash
brew install xcodegen
cd ios
xcodegen generate
open SparkyTubeIPad.xcodeproj
```

## Notes / Known Beta Limits
- **Adaptive WebM/Opus streams:** `AVPlayer` natively plays HLS and H.264/AAC MP4 streams; future Beta updates can integrate `libmpv` for high-bitrate VP9/Opus/AV1 streams.
- **LunoFX live tap:** The C++ `LunoFX` engine is compiled and wired (`CoreEngine.applyAudioFx`); real-time `MTAudioProcessingTap` PCM hookup into `AVPlayer` is planned for the next iPad Beta pass.
- **iPhone support:** Currently targeted to iPad (`TARGETED_DEVICE_FAMILY: "2"`). Flip to `"1,2"` in `ios/project.yml` to build for both iPhone & iPad.
