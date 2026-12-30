# SparkyTube Changelog

# v3.0.1 HotFix (build 24)

## Playback Speed & Reliability Fixes

- **Cronet → OkHttp Fallback on `googlevideo` HTTP 403:** When Cronet returns HTTP 403/410/429 on a `googlevideo.com` stream that passed `StreamProbe`, `ChunkedDataSource` now retries once over OkHttp using the exact client `User-Agent` (without generic `setUserAgent` override).
- **Stopped Re-Resolve Error Storms:** `MainActivity` now stops the failing `MediaItem` before retrying and ignores duplicate `onPlayerError` events while the same video is already resolving, preventing wasted parallel calls and discarded `LazyAria` wins.
- **Smart Muxed Rescue:** Skips rescuing adaptive HTTP 403/410/429 failures with a muxed stream from the exact same refused InnerTube client.
- **In-Flight `resolveWithFallback()` Deduplication:** Concurrent callers for the same video now share one `LazyLuno → LazyAria → NewPipe` chain instead of hammering backup servers in parallel.
- **Faster LazyLuno & LazyAria Failover:** Passes cached non-blocking `visitorData` on signed-in direct calls (e.g. `ANDROID_VR` resolves in ~0.7s instead of falling back to `WEB_EMBEDDED_PLAYER`), deduplicates concurrent `StreamProbe` GETs, fixes `ClientHealth` actual-client attribution, logs rescue probe rejections, syncs `setClientUaOverrides()` for Panel client overrides, tightens `AGE` rescue timeout to `8s`, and caps `LazyAria` timeouts (`5s`/`10s`/`12s` + remaining budget).
- **Music Mode Background Autoplay Fix:** Keeps `PlaybackService` foreground pinned across `STATE_ENDED`, `STATE_IDLE`, buffering, resolving, and slow network transitions so background playback never drops after one song.

# v3.0 (build 23)

## Plugins & Channel BlackList

- **Channel BlackList DEX Plugin (Default ON + Store):** Built-in native DEX plugin bundled in `assets/default_plugins/` with custom icon and `Plugins → Store` entry (`Settings → Player → Block Channel`). Shows **Blocked vs Available (Subscribed & Normal)** counts, channel **Name**, **`@handle`**, and circular avatar images. Hides blocked channels and their videos across Home/Feeds and Search, with instant **Unhide** and manual `+ @Handle` blocking.
- **Expanded DEX Plugin Hooks (`PluginHooks`):**
  - Section-targeted `PluginSetting` rows (`"player"`, `"appearance"`, `"privacy"`, `"cleanup"`, `"downloads"`, `"overlays"`, `"youtube"`, `"app"`, `"update"`, `"experimental"`, `"plugin_settings"`).
  - Binary-safe `@JvmStatic` cross-ClassLoader SAM helpers (`addActionSetting`, `addToggleSetting`, `addInfoSetting`, `addChannelFilter`) avoiding `kotlin.Function*` clashes inside `PluginClassLoader`.
  - `SearchTransformer` (`SearchHit.Channel` now carries `handle`), `WatchInfoTransformer`, and universal `ChannelPredicate` filters across feeds, shorts, posts, Up Next, and Search.
  - Persistent `ChannelEntry` directory (`knownChannels`, `subscribedChannels`, `normalChannels`, `refreshSubscribedChannelsAsync`).
  - Reactive `dataRevision` / `notifyDataChanged()` for live Compose UI updates.
  - Wired `watch_below_player`, `settings_top`, and `library_top` UI slots, `comments`/`shorts` feature flags, and `UiText` keys (`search_placeholder`, `library_title`, `shorts_title`, `settings_title`).
  - Automatic bundled default plugin installer (`NativePlugins.installBundledDefaults`) that respects user removal.

## Extractors, Downloads & Playback

- **Background NewPipe Extraction for LazyAria Downloads:** When a video is resolved via a LazyAria server, on-device **NewPipe** runs quietly in the background to populate direct video + audio download links (`resolveNewPipeOnly`) with zero extra load on LazyAria servers.
- **LazyLuno Speed & Contention Fixes:** Fixed synchronous bypass of the `AGE` timeout in `LazyLunoResolver.inFlight` (`10s` cap enforced off-thread), raced late-arriving direct/`WEB_EMBEDDED_PLAYER` results against `rescueSignedIn` instead of discarding them and waiting sequentially, and deduplicated concurrent `FEchannels` requests (preventing 3× 1.75 MB downloads on app startup).
- **Strict Fallback Chain & Slow-Network Mode:** Enforces `LazyLuno → LazyAria Backups → NewPipe → Error` before showing errors, with single `144p`/`360p` start on slow links and deferred upgrade once stable.
- **RemoteConfig LazyAria Overrides:** Dynamic backup server list updates via ed25519-signed `remote_config.json`.

## Fullscreen, Privacy & Stability

- **Always Ignore Notch in Fullscreen:** Sets `LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS` (Android 11+) / `SHORT_EDGES` (Android 9–10) across native fullscreen, WebView fullscreen, PiP return, and focus changes so video fills the entire physical screen while `displayCutoutPadding()` keeps controls clear of the cutout.
- **Fullscreen Left-Side `↓` Button Fix:** Tapping `↓` in fullscreen now cleanly exits back to the normal portrait Watch screen instead of dropping to Home Feed in landscape.
- **Full Incognito Mode Isolation + Quick Actions Toggle:** Isolates cookies, auth, history, likes, dislikes, subscriptions, comments, stats, and session restore, with a quick toggle in Quick Actions.
- **PlaybackService Crash Fix:** Fixed `ForegroundServiceDidNotStartInTimeException` when idle, empty, or resolving.
- **Seamless Quality Switch Fix:** Fixed video frame freeze on quality switch (`forceRebind = true`) and stopped repeated fake ~20s Auto Quality Switch toasts.
- **InnerTube History Seeding Fix:** Restricted playback tracking seeds strictly to authenticated web/TV clients.

# v2.9 (build 22)

## UI/UX & Personalization

- **UI Studio & Compose UI/UX Rewrite** (`Settings → App → UI Studio` & `Appearance`): live-switch between **Obsidian M3**, **Glass Pro**, **Minimal YT**, and **Pastel Anime** themes with no restart required
- **3 Home Card Layouts**: Rounded cards, Compact list (fits ~2x more videos), and Edge-to-edge thumbnails
- **2 Navigation Bar Styles**: Floating pill (spring indicator + theme border) and Classic docked bottom bar
- **Lite Motion Mode (low-end phones)**: disables extra blur, shadows, crossfades, and spring animations for smoother scrolling on 2–3 GB RAM devices (like Redmi 6A)
- **8 Switchable Anime App Icons** (`Settings → Appearance → App icon`): Default, Pink Peace, Cherry Blossom, Purple Pout, Red Girl, Sleepy Pink, Shy Purple, and Lavender Violet
- **Custom App Icon Importer** (`Developer Options`): pick any photo, crop/pan/zoom, rotate 90°, mask shape, optional YT badge, Save PNG to `Pictures/SparkyTube`, or Pin to Home Screen as a launchable shortcut
- Pure AMOLED `#000000` dark mode, two-tone `SparkyTube` TopBar with avatar accent ring, upgraded Library icon tiles, gradient Shorts scrim, elevated Search channel cards, polished Stats & Impact screen, and unified themed bottom sheets & drag handles

## Player, UX & Feed Upgrades

- **Morphe/ReVanced-inspired UX pack**: live Settings search, RYD Like/Dislike ratio bar, searchable Transcript sheet, fullscreen overlay pills (Loop, Mute, Copy `@time`, Frame screenshot, Touch lock), micro-haptics, default/remember playback speed (incl. `0.9x` / `1.1x`), original audio preference, JSON Settings Backup/Restore, and share-to-play
- **Feed & AI Slop Controls**: Home **Subscribed** chip + `Subscribed channels only on Home`, `Hide Music & Songs`, `Hide Movies & Trailers`, community **AiSList** blocklist sync, **DeArrow** anti-clickbait titles/thumbnails, `Report AI slop`, muted words, and improved `channelId` extraction + `no-channelId` diagnostics
- **Smart Auto & Quality Labels**: `2K`/`4K` labels, Smart Auto capped at 480p with toggle, seamless pre-warmed quality switching, and Mix/Playlist hold menu

## Fixes & Performance

- **Lightweight App Lock Screen video background**: cached `VideoPoster` frame, zero `ExoPlayer` when loop is off, hardware `SurfaceView` path at blur `0`, capped `DefaultTrackSelector` (`30fps`, `TEXT`/`METADATA` off, muted/preview audio decoder off), decoder fallback, and low-RAM buffers
- **Data Saver quality picker fix**: `360p+` resolutions stay selectable in the Quality menu on LazyLuno & InnerTubeX while playback still starts at the lowest quality; slow-network background upgrade runs when only `144p` / `≤1` option returned
- **Download & Playback fixes**: `MediaStore.Downloads` + sanitized filenames (fixed `EPERM`/broken Unicode), HTTP 403 range header fallback, MP4/AAC & MP3 muxing, bottom-sheet bounce fix (`skipPartial = true`), `NetCache` `DataSource.close()` leak fix, `Source Error` retry-storm & 30s auto-skip fix, and accurate `onRefused()` client/`pot=0` logging
- **Stats double-count fix**: centralized `StatsStore.syncAdsBlocked()` delta tracking across `MainActivity.onPause()` and `StatsActivity`
- **Multi-account `X-Goog-AuthUser` support**: captures YouTube `SESSION_INDEX` per account in `Session` / `AccountStore` and sends it on InnerTube requests instead of hardcoded `0`

# v2.8

## New

- Feedback / Report at the bottom of Settings, with optional name and screenshots
- Optional usage and crash analytics. Accept or Decline, the app works the same either way
- Developer Options: tap Build number (About) 7 times and confirm your screen lock
- LazyAria (experimental): our own servers as a last fallback when every extractor on the phone fails
- A one-time thank-you note

## Fixes

- Swiping to the mini player no longer flashes the full watch page back
- Watch info and suggestions are restored when you come back to the player
- Autoplayed videos should no longer sit paused at 0:00
- Freeze and no-audio loop on some videos: direct stream links now use the matching User-Agent (403)
- Downloads from YouTube links use our own segmented downloader, with fewer 403s and less throttling
- "Not interested" now reaches YouTube for the newer video cards
- The top bar stays visible while scrolling
- Lock screen preview size, and video lock backgrounds now have sound
- Many stability fixes across playback, downloads, plugins and native code

## Under the hood

- Readable crash reports (no code obfuscation), with the real fault address for native crashes

## Known issues

- A rare native crash on some armv7 phones is still being investigated

# v2.7

## Less WebView

- LunoViewer (experimental): an engine for the BotGuard PO token built on QuickJS (a small JavaScript engine in C) with a tiny browser shim, so no hidden WebView would be needed. It can run BotGuard and take the snapshot, but BotGuard does not give it a minter yet, so the WebView engine is still the default. Settings, YouTube, "PO token engine" lets you switch (WebView / Auto / QuickJS only)
- Settings, YouTube: "PO token engine" (Auto / QuickJS only / WebView only) and "Test PO token", which makes one token and tells you which engine did it and how long it took. Everything the engine says, including every browser feature the shim was missing ("shim miss: ..."), goes into Logs under PoToken
- Removed Anime streaming (the anikoto wrapper) and "YT Settings" (YouTube's own settings page in the WebView), with their toggles and menu entries
- Removed the retired hidden-WebView history player (BackgroundHistory) and the "Debug WebView" menu entry. History sync is InnerTube only

## Fixes

- Age-restricted videos: the streaming PO token is now tied to the signed-in account (it was tied to the visitor, which googlevideo refuses on signed-in urls, that was the 403 loop). Streams that googlevideo refuses (403 / 410 / 429) now fail right away instead of retrying for about 5 seconds each, and an age-gated video that is still refused opens in YouTube's own player instead of being skipped to the next video
- Age-restricted videos that end up in YouTube's own player: the app used to hand the page straight back to the native player, so it jumped back to the app. That video is now left alone while its page is open
- A message from the dev is shown once every time the app launches
- Update screen: the progress card (bar, percent, size, speed, time left) did not move in release builds. The update state is now Compose state, so the screen updates by itself

# v2.6

## LazyLuno v1.2.0: EchoMusic's logic

- The quality ladder (144p up to 1080p+) now comes from VISIONOS and ANDROID_VR (with visitorData) in well under a second. NewPipe only runs when they did not reach 1080p. IOS is dropped from the upgrade
- Refused streams (403) are remembered per video, visitorData and the PO token are prepared right after start

## LazyLuno v1.1.0

- **ANDROID_VR client**: the whole 144p to 1080p+ ladder without a PO token or a login (IOS kept answering with 0 streams). It runs in the background quality upgrade next to IOS and is first in the cascade
- **Age-restricted videos**: signed in clients first, plus a PO token made for that video with the BotGuard script (the same one as `po_token.html`). Check Settings > Logs, tag `LazyLuno`, for `age-restricted ... PO token ready`
- **Live is faster**: LIVE cards ask the HLS clients first, the player starts chunkless, near the live edge and capped at your default quality
- LazyLuno now has a version number (Settings > About, `cpp/lazyluno/CHANGELOG.md`)

## Also in v2.6

- **Home screen widget**: add "SparkyTube" from the widget picker. Cover, title, like and play / pause for what is playing
- **Red progress line** along the bottom of thumbnails, how far you got in a video

## Fixes

- Video turning 2x after playing in the mini player and going back up: whenever the player changes place (mini bar, watch page, fullscreen, app to the background) it goes back to normal size and normal speed. A zoom (double tap / pinch) or a hold-to-2x that was still on no longer travels into the next place

- Slow or lost connection no longer skips to the next video. A network problem keeps you on the video: it retries (4 times, a little longer each time, keeping your place) and then asks with a "Try again" bar. With no internet at all it says "Connection lost", waits, and carries on by itself when the connection is back. Only a video that is really broken is skipped, as before
- The "couldn't play this video" dialog has a Try again button now
- Black video after turning Music mode off: the video view is put back on the player and seeks to the current spot so frames start again

- The minimize button in the player controls (and the one in the old controls) left the watch page open behind the mini bar and moved the video with no animation. Both now do the same animated move as the swipe and close the watch page
- Age-restricted videos that no native client can play are opened on YouTube's own page in the signed in WebView, instead of an error

- Mini player flicker after the swipe: moving the video into the bar destroys its surface and the new one needs a few frames. A still of the last frame now stays over the bar until the video renders again
- Age-restricted videos: when the native clients find nothing, the signed in MWEB answer is read in Kotlin (with the video's PO token). The log line `age fallback MWEB: status=..., plain url=N, ciphered=N, sabr=...` shows what is in the way if it still fails

- Long videos start much faster: from 15 minutes on, playback starts from the VISIONOS / ANDROID_VR adaptive streams (tiny index at the start) instead of the quick progressive 360p mp4, whose index lists every frame of the video (several MB for 2 h, minutes for 10 h). Settings > Logs now has a `Player: ready N ms after prepare (...)` line for every video, to see where the start-up time goes

- Swipe down to the mini player, redone: the video follows your finger 1:1 along its real path to the bar and shrinks on the way, the watch page fades out ahead of it, the bar fades in behind it and the video's corners round off. Let go early and it slides back, flick it and it finishes the move. At the end the video is exactly where the bar puts it, so there is no jump and no second fade-in any more
- Build fix: the Playlist / Mix fold icons in the watch screen

- Seeking or holding on a slow connection no longer restarts the video. A network error now kicks the same stream again first (it keeps its place) and only re-resolves the video if that does not work. When it does reload, it picks up at the exact second you were on instead of the last saved spot, and the "Resumed where you left off" toast only shows for a real resume
- Old video frame stuck on a new video: if the player is ready but no first frame was drawn, the video surface is handed back to the player and nudged (checked a few times)
- Autoplay not moving on: a video could sit on its last frame (end card, audio a bit longer than the video) without ever reporting "ended". If it stays within the last 700 ms for about 2 seconds, it now counts as finished and the next video starts
- No internet then "Try again": when the connection comes back (or you tap Try again) InnerTube is asked again for the watch page, related videos, feed pages and the home feed, and the visitorData / PO token warm-up runs again. Before, they stayed empty until reopened
- Black picture in music mode, the mini player and the notification on a slow or lost connection: thumbnails try high, then medium, then low quality and retry a few times if all of them fail. The notification / lock screen artwork has its own loader with the same fallback
- Picture-in-picture lag and freezes: the ambient glow sampler is off while in PiP, and on entering / leaving PiP the video surface is handed back to the player and playback resumes if you did not pause it
- Hold-to-2x now needs a 2 second hold on the video. Moving your finger, a second finger or a zoom cancels it, and letting go puts the speed back
- Tapping the picture in the mini player (the thumbnail or video box) started the 2x speed instead of opening the player. In the bar the picture is now just a button: a tap or a swipe up opens the player

- Playlist cards ("49 videos") from search and Home now play: a playlist without a first video gets it looked up, then the watch page shows the whole playlist. The playlist page used to open under the search screen, that is why tapping did nothing
- Picture-in-picture: Play next no longer turns the PiP window into the whole app (bars and feed), the next video keeps filling the window and the watch page is back when you expand it

## Also new

- Hold on the video to play at 2x, let go and it is back to normal
- Playback speed is a list now like the quality one (0.25x to 3x)
- Double tap +10 / -10 seconds shows the volume-style overlay instead of a toast
- Tap the Playlist / Mix title under the player to fold the list away or show it again
- The Extraction settings are gone (Piped fallback and InnerTubeX fallback are retired)

- Anime upscaler: black screen and every video after it failing (`width -1 must be positive`). The effects pipeline needs a surface with a known size and a MediaController hands its surface over without one, so once the upscaler is used the video view is now bound to the ExoPlayer itself

- Social sign in pages (Instagram, Facebook, X, TikTok) stuck on the first frame: a proper Chrome string, the progress bar and chrome client the pages need, and no X-Requested-With header. Signing in to YouTube no longer wipes those sign ins either
- Everyone is on LazyLuno: the Extractor Method setting is gone and stored NewPipe / Auto / InnerTubeX choices are ignored (NewPipe still works inside LazyLuno for the quality upgrade and as fallback)
- The app cache is emptied every time SparkyTube starts (thumbnails, WebView cache, media cache). Downloads, logs and settings are not touched

- Widget: tapping like or play/pause no longer crashes the app (the player was touched from a background thread)
- Instagram links: the preview-bot page (og:video), the embed page JSON, the web query and the mobile API are tried in turn, and each step logs its HTTP code under the tag Social. Visitor cookies no longer count as a sign in
- Mini player: autoplay and Play next no longer pop the video back up to the big player, the next video plays in the mini player
- Playlists in Home, search and related (the "49 videos" cards) now open the playlist page. Mixes still just play
- Playlists and mixes show the channel picture (fetched once per channel and kept)
- Top and bottom bar no longer stay hidden after scrolling the feed and opening a video: they come back when a video opens, when you leave the watch page (so the mini player has its place) and when the Shorts viewer closes
- The Shorts tab in the bottom bar now opens the native Shorts player too, not the YouTube page
- Shorts: double tap to like (a heart pops up, double tapping an already liked Short keeps it liked)
- Build fix: `vectorResource` in the video menu

## New Features

- **Native Shorts**: Shorts now open in a full screen vertical player (swipe up for the next one) instead of the YouTube page. Streams come from LazyLuno only, no NewPipe, at up to 720p with the muxed stream preferred so they start fast. The next Short is resolved and prepared while you watch. Tap to pause, like, comments, share, save, mute. The list carries on forever through the InnerTube reel endpoints
- **Shorts shelf on the Home feed**: the "Shorts" shelf YouTube puts between videos is shown as a 2 column grid like m.youtube.com, with a menu on the header and on every card. Tap a card to open the Shorts player on it. It also shows in search and related lists
- **Live streams**: live broadcasts now play natively (HLS) instead of the WebView player, with a LIVE / GO LIVE button, DVR seeking, and a LIVE tag on the watch page
- **InnerTube history sync**: watched videos and Shorts go into your YouTube history straight from the player, with the same stats pings the web player sends. It is always on (no switch) and the old hidden WebView history is gone. Check Settings > Logs (tag History) to see the pings
- **Comments**: a Comments card on the watch page and a Comments button in Shorts open a sheet with Top / Newest sorting, endless scrolling and replies
- **Download thumbnails**: "Save thumbnail" in the video menu and a "Thumbnail (image)" entry in both download dialogs save the biggest available jpg to Pictures/SparkyTube
- **18+ and Watched badges**: thumbnails get a yellow 18+ badge (top left) on age-restricted videos and a Watched badge (top right) on videos you already played. The 18+ badge shows once an age gate has been seen for that video
- **LazyLuno 18+ support**: age-restricted videos now play for a signed in adult account. LazyLuno reports the age gate, remembers the video, and from then on tries the signed in TV client first (TVHTML5, TV embedded, Android, Web, MWEB). Signed out, it says the video needs an adult account instead of a vague error
- **Community posts and polls** show up in the feed (author, text, pictures, poll choices). Tap one to open it on YouTube, where you can vote
- **Shelves**: titled rows like "Listen again" are shown as a sideways scrolling row with their title, like the YouTube site, instead of being flattened into single cards
- **Better About screen**: Settings > About with developer links, project links, what SparkyTube is built with and a device info block you can copy for bug reports

# v2.5

## New Features

- **Bars hide while scrolling**: the top bar and bottom bar slide away when you scroll down and come back when you scroll up, like the real app
- **No bottom bar while signing in**: the tabs are hidden on the Google sign-in page and come back when login is done or cancelled
- **Slimmer bars**: the top bar is 44dp (was 52dp) and the bottom bar is 56dp (was about 80dp)
- **Home header gone when signed in**: once you are logged in, the "Hi, name / Your feed" header is removed and your avatar sits in the top bar instead (tap it for the accounts sheet)
- **LazyLuno extractor, now the default**: our own C++ YouTube extractor (Settings > Extraction > Extractor Method). The first answer comes from the ANDROID client in 1 to 3 seconds, so the video starts right away, usually at 360p. A PO token (BotGuard, run in a hidden WebView) is made in the background, and NewPipe is asked at the same time for the full quality list. When better qualities arrive they appear in the picker and playback moves up to your default quality, unless you picked one yourself. NewPipe is also the fallback if LazyLuno fails. Anyone who picked an extractor before keeps their choice
- **InnerTubeX extractor** (experimental): Settings > Extraction > Extractor Method now has InnerTubeX, a pure Kotlin extractor (MetrolistGroup/innertubex). NewPipe stays the default. It needs a PO token for video, so it is mainly for testing; its fallback switch is off by default
- **Return YouTube Dislike**: like and dislike counts on the watch screen, with icons on the Like, Dislike, Share and More buttons. Settings > Features has a switch for it
- **SponsorBlock marks on the seek bar**: sponsor, self-promo, intro, outro and the other categories show as coloured marks on the track
- **Lighter ad block list**: the ~54k blocked hosts are no longer loaded into memory. They sit in a small binary index (~430 KB) that C++ memory-maps, so only the pages a lookup touches are in RAM. The 1 MB text list is gone from the APK
- **Block list updates without a new APK**: on app start a ~200 byte version.json is checked, and only a list that really changed is downloaded (sha256 checked, swapped in live). GitHub is the main source with jsDelivr as a mirror. Settings > Features > Better ad block list turns it off
- **Glassy mini-player**: the mini player is now a rounded glass bar docked above the bottom bar, with the video, title, play/pause and close. Tap it or swipe it up to open the full player
- **Sleep timer**: menu (⋮) > Sleep timer. Slide to pick 5 to 120 minutes and press Start, or choose end of the video. It shows the time left and can be turned off from the same sheet
- **Mix panel on normal videos**: when YouTube has a Mix for the video you are watching, the Mix list now shows under the player, just like on the YouTube site. Tap an item to carry on inside that Mix
- **Swipe to mini player**: on the normal watch screen, drag the video down and the whole page fades with it. Let go and the video shrinks and flies into the mini player; the bar fades in. Opening it again rises the player back up. Short drags spring back
- **New loading indicator**: every spinner and pull-to-refresh now uses the Material 3 Expressive loading indicator, the morphing shape from the Play Store
- **Stylish icons**: settings, the ⋮ menu and the accounts sheet use cookie-shaped icon tiles
- **More animation**: cards fade and rise in, the watch screen and search slide in, the bottom bar icons pop when selected, Like and Subscribe animate between their states
- **Real glass mini player**: the mini bar now has a blurred copy of the video's thumbnail behind it. The blur is done natively (C++, `lunoblur.cpp`)
- **Player settings menu**: the gear on the player now opens a YouTube-style menu with Quality, Playback speed, Loop video, Music mode, Sleep timer, Audio track and More (Download, Downloaded videos, Audio FX). Sleep timer and Audio FX moved here from the ⋮ menu
- **Luno Glass** (Settings > Appearance): frosted glass sheets with real window blur behind them, a blurred copy of the video behind the watch page, glass panels and bottom bar. Needs Android 12+ with window blur turned on. On phones that can't do it the switch refuses to turn on and says why
- **Ambient mode (live)**: the glow around the video now follows the real frames of the video that is playing, not a still colour. Player menu (gear) > Ambient mode, with Strength, Spread, Blur, Saturation, Update rate and Smooth frames. Black bars are detected and cut out. The frame work is done natively (C++). Idea and approach from the MIT licensed Ambient light for YouTube extension, credited in THIRD_PARTY_NOTICES.md
- **Multiple accounts**: tap your picture on Home to open the Accounts sheet. Add as many YouTube accounts as you want, tap one to switch (Home, Subscriptions, Library and history follow the account you pick), or remove one with the X. Add account opens Google's own account chooser, so an account already on the phone is one tap, and "Use another account" adds a new one. Backing out keeps your current account

## Updated

- NewPipe Extractor v0.27.0 to v0.27.1

## Removed

- **Python / yt-dlp (Chaquopy)**: the whole Python runtime is gone from the APK, saving a lot of install size and 60 MB+ of RAM. Anyone who had yt-dlp selected goes back to NewPipe

## Fixes

- **"No Internet Connection" screen appearing for no reason**: a page being replaced by the next one (the hidden history player, redirects) is reported by WebView as an error, and was treated as a lost connection. Aborted loads are ignored now, and the screen only shows when Android itself says there is no working connection
- **SponsorBlock never skipped anything**: segments were only fetched on the old WebView path, never for videos started from the feed, autoplay or the new screens. They are now fetched for every video
- **Faster start**: googlevideo files are now fetched in a growing series of small ranges (32 KB, 64 KB, 128 KB ... up to 2 MB) so the first bytes arrive right away, for every video length. Every seek starts the ramp again
- **Ambient light flicker**: the smooth mode used to draw the old and new frame on top of each other, which made the glow pulse every frame. Frames are now averaged over time instead, and the black-bar crop moves slowly, so scene cuts fade smoothly
- Videos you already liked now show as Liked, and channels you already subscribed to show as Subscribed on the watch page

# v2.4

## New Features

- **Channel pages**: tapping a channel now opens a native page instead of the website. Banner, subscribers, description, Subscribe, and tabs for Videos, Shorts, Live, Playlists and About. Pull to refresh, loads more as you scroll
- **Lyrics in Music Mode**: synced lyrics over the music picture, with a glow on the line being sung, blurred lines further away and a background in the cover's colours. Word by word when the source has per-word timing, line by line otherwise. In fullscreen / landscape the cover sits on the left and the lyrics on the right. Settings > App > Lyrics in Music Mode (the title and channel name are sent to lrclib.net and lyrics-api.boidu.dev to find the song)
- **Ambient glow**: a soft glow in the video's colours behind the watch page. Settings > App > Ambient glow
- **Stats**: ⋮ menu > Stats. Watch time, music mode time, videos watched, the last 7 days, top channels and most watched. Everything stays on the phone, with a Reset button
- **Queue**: Clear all, move items up and down, and the queue is kept after you close the app. Playlists and mixes can be queued too
- **Notification Next / Previous** now follow your queue, then the playlist, then related. Previous restarts the video, or goes back to the one before it
- The Video Quality shortcut in the top bar is an HD badge now, so it is no longer a second gear

## Fixes

- Pressing Enter in search could still show the old suggestions instead of the results
- A video could be skipped about a second after it started, because an empty player reported "ended"
- A playlist or mix now carries on after a queued video, instead of jumping to Up next
- A saved resume spot too close to the end no longer ends the video right away
- Player errors and queue decisions now show in Settings > Logs (tags Player and Queue)

# v2.3

## New Features

- **Native plugins**: install `.dex` / `.jar` Kotlin plugins from Settings > Plugins. They get full access: the Activity, WebView and player objects, JS eval, saved data, events. The app asks before installing one. See `PLUGINS.md`
- **Audio FX (LunoFX)**: a native C++ audio engine inside the player. 10-band equalizer, bass boost, stereo width, reverb, **8D audio** (sound circles around your head), a **volume normalizer** that evens out loud and quiet videos, and a limiter so nothing clips. Presets: Bass Boost, Lofi Chill, Slowed + Reverb, Nightcore, 8D Audio, Vocal Boost, Loud + Even. Settings > App > Audio FX, or the ⋮ menu
- **Anime upscaler**: scales low-resolution anime up (1.5x or 2x, up to 1080p) and runs every frame through a GPU pass that keeps line art thin and crisp. Off / Light / Strong in Settings > App > Anime upscaler
- **HTTP/3 (Cronet)**: video loads through Chromium's network stack with QUIC when Google Play services has it, OkHttp otherwise. Toggle in Settings
- **Native ad filter engine**: EasyList / EasyPrivacy / Anti-Adblock *path and wildcard* rules (not just domains) matched in C++, about 15 microseconds per request
- **Native crash reports**: C++ crashes (the kind the Kotlin handler never saw) now show up in "App crashed last time"
- **Remote config**: admin switches for features and bans, signed with ed25519 and verified in C++. See `REMOTE_CONFIG.md`
- **Artwork popups**: new artwork for No Internet, crash, plugin error, VPN and more. New VPN warning (once per run, can be turned off from the popup)
- **Plugin UI text**: `setUiText` lets a plugin replace app text, first key is the Home greeting. Example plugin: Welcome Admin
- **Bigger ad and tracker block lists**: ~52,000 domains from EasyList, EasyPrivacy and the Anti-Adblock Warning Removal list (one hash lookup per request). Plugins that talk to those domains are refused at install (JS and native)
- **Media cache**: 256 MB disk cache for video, so replays and rewinds don't hit the network again

## Bug Fixes

- Live ambient now fills the whole watch page instead of a strip under the player (Spread goes up to 800 dp, default 650), and the description and Mix panels turn see-through so the glow shows behind them
- Update screen: a download card with the file name, big percent, progress bar, size, speed and time left, plus a progress notification while the apk downloads and a Ready/Failed notification at the end
- The old round spinner no longer shows on top of the new loader while a video is loading
- Volume and brightness swipes now work only in fullscreen, so scrolling or swiping on the normal player no longer changes them
- Music mode in the mini player: the picture is now the small rounded thumbnail on the left instead of covering the whole bar
- Save to playlist and Save to Watch later now really save (the request was cancelled when the menu closed). It also waits for YouTube's answer before showing Added
- Videos with a Mix under them now carry on inside the Mix when they end, instead of jumping to Up next
- **Background history**: watch history sometimes wasn't saved while the app was in the background. Android could kill the hidden player's page process and nothing brought it back. The renderer is now kept at high priority, rebuilt if it dies anyway, and the hidden watch page is retried (up to 3 times) when it doesn't load or has no video
- **Autoplay / queue after a video ends**: the app used to jump back to search (or wherever you opened the video from) instead of playing the next one. It now plays your queue first, then the playlist, then the first related video. Works in the mini-player, PiP and audio mode too, and a background video change no longer pops the watch page open

## Improvements

- **Long videos start much faster**: googlevideo files are now requested in small range pieces instead of one open-ended request, which YouTube throttles
- Downloads: files are split into small segments that a few workers take one by one (no more waiting for the slowest piece), the space is reserved up front, and a retry resumes where it stopped
- Player uses OkHttp (HTTP/2, kept-alive connections), 20s back buffer
- Next video's first chunk is prefetched while the current one ends, sized to your measured speed
- Small C++ library (`libsparkynet`) measures network speed and warms DNS for the stream host

# v2.1

## New Features

- **Own update system**: updates come from the SparkyTube update server (and from the GitHub release if the server is down or still waking up). Settings > Update shows the latest version, the changelog and one Update button. It downloads the universal APK inside the app and opens the installer, no browser or release page needed
- **Update section in Settings**: System update, Version, Automatic update check, Update notifications and Messages in one place
- **Messages from the developer**: news and notes can be sent to every user from the admin panel. They show up as a notification and in Settings > Update > Messages
- **Private admin panel** (separate small server on Render, see `sparkytube-server`): publish a release (paste the APK links or import the latest GitHub release), send a message to every user, see and set the download counter. Data lives in a free Supabase database, so nothing is lost when the server restarts
- **Download counter on the website**: the site now shows how many people downloaded the app. The count is kept in the database so it never resets. A repeat download from the same address within an hour counts once
- **Website download buttons** go through the server so downloads are counted, with GitHub as the fallback if the server can't be reached
- ⋮ menu has an **Update** shortcut
- **Plugins (beta)**: install small JavaScript plugins from Settings > Plugins (paste code, a link or a file). They run inside the YouTube page with a small API (events, saved data, toast, current video, download) and only get the permissions they list. See `PLUGINS.md` and `plugins-examples/`
- ⋮ menu has a **Plugins** shortcut

## Improvements

- **New look for Settings, Update and Plugins**: flat grouped lists, one accent colour, no more glowing gradient cards
- **Faster resolve, real quality list**: with Data Saver off, NewPipe now runs next to yt-dlp and its list (up to 4K) is used whenever it has more than 360p, it gets up to 12 seconds before falling back to yt-dlp (yt-dlp's android clients only return the muxed 360p now). A 360p-only result is no longer cached, so the next play tries for the full list again. The same video is never resolved twice at once
- The "Before you message me" popup that appeared on every app open is gone
- The update popup on app open is replaced by a small bar at the bottom with an Update button, plus a notification

## Bug Fixes

- **Watch history records the whole video**: the hidden web player is no longer collapsed to 0px (YouTube paused it a few seconds in), it is kept playing muted and follows the native player's pause/play
- **PiP showed half the video**: the player now fills the whole PiP window and goes back to its normal size when you leave PiP
- **Data Saver off still gave 360p only**: yt-dlp had its own hidden Data Saver switch that was on by default. It now follows the main Data Saver Mode, and the extra switch is removed from Settings

## Notes

- Updates are checked in the background about every 6 hours (only with internet). Turn it off with Settings > Update > Automatic update check
- Android will ask once to allow SparkyTube to install apps, that's needed for in-app updates
- The update server is on a free plan and sleeps when nobody uses it, so the very first check after a while can take up to a minute
- The APK must be signed with the same key as the installed one, otherwise Android refuses the update

---

# v2.0 (v1.9 → v2.0)

## New Features

- **Settings home**: Settings now opens on a category list (Features, YouTube, Player and quality, Extraction, Downloads, Appearance, Experimental, App). Tap one to open its page, back goes to the list first. Search still looks through everything
- **HTML Settings only**: the Classic/Stylish switch is gone, the HTML settings screen is the only one now
- **Shortcuts grid**: the ⋮ menu is now a quick-access grid (Settings, Downloads, Offline, Appearance, Player, Extraction, YT Settings, Logs, Anime, About, Support) that jumps straight to the page. Toggles like Ad blocking are not in there on purpose
- **Download card under the player**: while a video plays, a small card shows which video is downloading right now with progress, size and speed, plus how many are active or queued. Tap it to open the download manager

## Improvements

- **Watch history**: the background HTML5 player no longer stops after 3 seconds, it keeps playing muted so YouTube counts a proper watch. When it finishes it just stops, it does not loop and it never autoplays to another video. Only ExoPlayer finishing moves on to the next video
- **Long videos start faster**: in yt-dlp Data Saver mode, videos of 15 minutes or more now use a small adaptive 360p stream instead of the muxed 360p file, whose big index made 30min to 2h videos take very long to show the first frame

## Bug Fixes

- Fixed a paused video resuming by itself after pressing Home or Recents
- Fixed pausing from the notification not sticking (the app was forcing playback back on)

## Known Issues

- The background HTML5 player is back to streaming for the whole video, so it uses extra data again (this is the price of proper watch history)
- Chapters only work for videos resolved through NewPipe, not the yt-dlp or server paths
- Audio-only download has no bitrate choice, you get a single audio option
- The Custom HTML feed puts every video in one "Recommended" shelf, section-wise grouping is still to come
- Long-press download currently works only in the Native (RecyclerView) feed
