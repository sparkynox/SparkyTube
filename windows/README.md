# SparkyTube for Windows 11

Lightweight desktop version of **SparkyTube** built with **Tauri v2 (Rust + Windows 11 WebView2)**.

## Features
- **Fast, low-RAM Rust backend:** Public YouTube InnerTube feeds, category chips, search, watch page metadata, related Up Next queue, and top comments.
- **Return YouTube Dislike (RYD):** Parses `likes`, `rawLikes`, `dislikes`, and `rawDislikes` with a live ratio bar (never overwrites real YouTube likes with `0` when creators hide counts).
- **SponsorBlock Integration:** Fetches skip segments (`sponsor`, `selfpromo`, `intro`, `outro`, `interaction`, `preview`) and shows segment pills on the watch screen.
- **Channel Blacklist:** Block channels from feed cards, Search, or Watch page and manage/unhide them in **Settings**.
- **Incognito Mode:** Toggle from the sidebar or header — pauses watch history, saves, and local subscriptions, and automatically resets on app restart.
- **Local Library:** Watch History, Saved / Watch Later, and Local Subscriptions saved privately in `%APPDATA%\SparkyTube\data.json`.
- **4 Fluent Themes:** **Mica Win11**, **Obsidian M3**, **Glass Pro**, and **Pastel Anime**.
- **Keyboard Shortcuts:** `/` Search, `T` Theater Mode, `F` Fullscreen, `Esc` Close overlays/modals.

## Build on Windows 11
Prerequisites:
- Node.js 20+
- Rust (`rustup`, MSVC toolchain)
- Microsoft Edge WebView2 (pre-installed on Windows 11)

```powershell
cd windows
npm install
npm run build
```

Built binaries appear in:
- Standalone executable: `windows\src-tauri\target\release\sparkytube-win11.exe`
- Windows 11 installer: `windows\src-tauri\target\release\bundle\nsis\SparkyTube_3.0.1_x64-setup.exe`
