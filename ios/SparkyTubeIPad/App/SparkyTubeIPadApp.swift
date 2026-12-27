import SwiftUI

@main
struct SparkyTubeIPadApp: App {
    @StateObject private var appState = AppState.shared
    @StateObject private var player = PlayerController.shared
    @StateObject private var lyricsPrefs = LyricsPrefs.shared
    @StateObject private var downloads = DownloadManager.shared

    init() {
        // Warm native C++ adblock/extractor bridge early
        _ = CoreEngine.shared
    }

    var body: some Scene {
        WindowGroup {
            RootSplitView()
                .environmentObject(appState)
                .environmentObject(player)
                .environmentObject(lyricsPrefs)
                .environmentObject(downloads)
                .preferredColorScheme(.dark)
                .tint(appState.theme.accent)
        }
    }
}
