import SwiftUI
import Combine

enum SidebarTab: String, CaseIterable, Identifiable {
    case home, shorts, subscriptions, search, library, downloads, audioFx, lyricsStudio, stats, settings

    var id: String { rawValue }
    var label: String {
        switch self {
        case .home: return "Home"
        case .shorts: return "Shorts"
        case .subscriptions: return "Subscriptions"
        case .search: return "Search"
        case .library: return "Library"
        case .downloads: return "Downloads"
        case .audioFx: return "Audio FX"
        case .lyricsStudio: return "Lyrics Studio"
        case .stats: return "Stats"
        case .settings: return "Settings"
        }
    }
    var systemImage: String {
        switch self {
        case .home: return "house.fill"
        case .shorts: return "flame.fill"
        case .subscriptions: return "rectangle.stack.person.crop.fill"
        case .search: return "magnifyingglass"
        case .library: return "books.vertical.fill"
        case .downloads: return "arrow.down.circle.fill"
        case .audioFx: return "slider.horizontal.3"
        case .lyricsStudio: return "music.mic"
        case .stats: return "chart.bar.fill"
        case .settings: return "gearshape.fill"
        }
    }
}

/// Global observable state for SparkyTube iPadOS Beta.
final class AppState: ObservableObject {
    static let shared = AppState()

    @Published var selectedTab: SidebarTab = .home
    @Published var isWatchPresented = false
    @Published var isMusicMode = false
    @Published var showLoginSheet = false

    // Account
    @Published var account: AccountInfo?
    @Published var isLoggedIn = InnerTubeClient.shared.isLoggedIn

    // Queue & history
    @Published var queue: [VideoItem] = []
    @Published var queueIndex: Int = -1
    @Published var localHistory: [VideoItem] = []
    @Published var savedVideos: [VideoItem] = []
    @Published var hiddenChannels: Set<String> = []
    @Published var hiddenVideoIds: Set<String> = []

    // UI Studio
    @AppStorage("ui_theme") var themeStyleRaw: String = SparkyThemeStyle.obsidian.rawValue
    @AppStorage("ui_amoled") var amoledEnabled: Bool = false
    @AppStorage("ui_card_layout") var cardLayoutRaw: String = SparkyCardLayout.rounded.rawValue
    @AppStorage("ui_lite_motion") var liteMotion: Bool = false

    // Feed & Privacy toggles
    @AppStorage("filter_hide_shorts") var hideShorts: Bool = false
    @AppStorage("filter_hide_members") var hideMembersOnly: Bool = false
    @AppStorage("filter_hide_live") var hideLive: Bool = false
    @AppStorage("filter_hide_music") var hideMusic: Bool = false
    @AppStorage("filter_hide_movies") var hideMovies: Bool = false
    @AppStorage("filter_brainrot") var hideAiSlop: Bool = true
    @AppStorage("filter_only_subs") var onlySubscribedHome: Bool = false
    @AppStorage("filter_muted_words") var mutedWordsRaw: String = ""

    // Companion APIs & Player
    @AppStorage("sponsorblock_on") var sponsorBlockEnabled: Bool = true
    @AppStorage("dearrow_on") var deArrowEnabled: Bool = false
    @AppStorage("ryd_on") var rydEnabled: Bool = true
    @AppStorage("adblock_on") var adBlockEnabled: Bool = true
    @AppStorage("lyrics_on") var lyricsEnabled: Bool = true
    @AppStorage("autoplay_next") var autoplayNext: Bool = true

    // Audio FX
    @Published var audioFx: AudioFxState = AudioFxState()

    // Stats
    @AppStorage("stats_sponsor_sec") var sponsorSecondsSaved: Int = 0
    @AppStorage("stats_ads_blocked") var adsBlockedCount: Int = 0
    @AppStorage("stats_videos_watched") var videosWatchedCount: Int = 0
    @AppStorage("stats_shorts_watched") var shortsWatchedCount: Int = 0

    var theme: SparkyThemeStyle { SparkyThemeStyle(rawValue: themeStyleRaw) ?? .obsidian }
    var cardLayout: SparkyCardLayout { SparkyCardLayout(rawValue: cardLayoutRaw) ?? .rounded }

    private init() {
        loadSavedState()
        PlayerController.shared.onVideoEnded = { [weak self] in
            guard let self, self.autoplayNext else { return }
            self.playNext()
        }
        PlayerController.shared.onNext = { [weak self] in self?.playNext() }
        PlayerController.shared.onPrevious = { [weak self] in self?.playPrevious() }
        CoreEngine.shared.applyAudioFx(audioFx)
        Task { await refreshAccount() }
    }

    func play(_ video: VideoItem, queue newQueue: [VideoItem]? = nil, openWatch: Bool = true) {
        if let newQueue, !newQueue.isEmpty {
            queue = newQueue
            queueIndex = newQueue.firstIndex(where: { $0.videoId == video.videoId }) ?? 0
        } else if let idx = queue.firstIndex(where: { $0.videoId == video.videoId }) {
            queueIndex = idx
        } else {
            queue.insert(video, at: 0)
            queueIndex = 0
        }
        localHistory.removeAll { $0.videoId == video.videoId }
        localHistory.insert(video, at: 0)
        if localHistory.count > 80 { localHistory = Array(localHistory.prefix(80)) }
        videosWatchedCount += 1
        saveHistory()
        PlayerController.shared.load(video: video, sponsorEnabled: sponsorBlockEnabled)
        if openWatch { isWatchPresented = true }
    }

    func playNext() {
        guard !queue.isEmpty else { return }
        let next = queueIndex + 1
        guard next < queue.count else { return }
        queueIndex = next
        play(queue[next], openWatch: isWatchPresented)
    }

    func playPrevious() {
        guard !queue.isEmpty else { return }
        let prev = queueIndex - 1
        guard prev >= 0 else { PlayerController.shared.seek(to: 0); return }
        queueIndex = prev
        play(queue[prev], openWatch: isWatchPresented)
    }

    func toggleSaved(_ video: VideoItem) {
        if let idx = savedVideos.firstIndex(where: { $0.videoId == video.videoId }) {
            savedVideos.remove(at: idx)
        } else {
            savedVideos.insert(video, at: 0)
        }
        saveSaved()
    }

    func isSaved(_ videoId: String) -> Bool {
        savedVideos.contains { $0.videoId == videoId }
    }

    func hideVideo(_ video: VideoItem) {
        hiddenVideoIds.insert(video.videoId)
        if let tok = video.feedbackToken {
            Task { _ = await InnerTubeClient.shared.sendNotInterested(token: tok) }
        }
        UserDefaults.standard.set(Array(hiddenVideoIds), forKey: "hidden_vids")
    }

    func hideChannel(_ name: String) {
        guard !name.isEmpty else { return }
        hiddenChannels.insert(name.lowercased())
        UserDefaults.standard.set(Array(hiddenChannels), forKey: "hidden_channels")
    }

    func filterFeed(_ items: [VideoItem]) -> [VideoItem] {
        let muted = mutedWordsRaw
            .split(separator: ",")
            .map { $0.trimmingCharacters(in: .whitespaces).lowercased() }
            .filter { !$0.isEmpty }
        return items.filter { v in
            if hiddenVideoIds.contains(v.videoId) { return false }
            if hiddenChannels.contains(v.channelName.lowercased()) { return false }
            if hideShorts && v.isShort { return false }
            if hideMembersOnly && v.isMembersOnly { return false }
            if hideLive && v.isLive { return false }
            let low = "\(v.title) \(v.channelName)".lowercased()
            if hideMusic && CompanionAPIs.musicKeywords.contains(where: { low.contains($0) }) { return false }
            if hideMovies && CompanionAPIs.movieKeywords.contains(where: { low.contains($0) }) { return false }
            if hideAiSlop && CompanionAPIs.aiSlopKeywords.contains(where: { low.contains($0) }) { return false }
            if muted.contains(where: { low.contains($0) }) { return false }
            return true
        }
    }

    func applyAudioFx(_ fx: AudioFxState) {
        audioFx = fx
        CoreEngine.shared.applyAudioFx(fx)
        if let d = try? JSONEncoder().encode(fx) {
            UserDefaults.standard.set(d, forKey: "luno_fx_state")
        }
    }

    func recordSponsorSkip(seconds: Int) {
        DispatchQueue.main.async { self.sponsorSecondsSaved += seconds }
    }

    func recordAdBlocked() {
        DispatchQueue.main.async { self.adsBlockedCount += 1 }
    }

    func refreshAccount() async {
        let logged = InnerTubeClient.shared.isLoggedIn
        let info = logged ? await InnerTubeClient.shared.fetchAccountInfo() : nil
        await MainActor.run {
            self.isLoggedIn = logged
            self.account = info
        }
    }

    func signOut() {
        InnerTubeClient.shared.clearSession()
        isLoggedIn = false
        account = nil
    }

    private func saveHistory() {
        let ids = localHistory.map { ["id": $0.videoId, "t": $0.title, "c": $0.channelName, "d": $0.durationText ?? ""] }
        UserDefaults.standard.set(ids, forKey: "local_history")
    }

    private func saveSaved() {
        let ids = savedVideos.map { ["id": $0.videoId, "t": $0.title, "c": $0.channelName, "d": $0.durationText ?? ""] }
        UserDefaults.standard.set(ids, forKey: "saved_videos")
    }

    private func loadSavedState() {
        hiddenVideoIds = Set(UserDefaults.standard.stringArray(forKey: "hidden_vids") ?? [])
        hiddenChannels = Set(UserDefaults.standard.stringArray(forKey: "hidden_channels") ?? [])
        if let d = UserDefaults.standard.data(forKey: "luno_fx_state"),
           let fx = try? JSONDecoder().decode(AudioFxState.self, from: d) {
            audioFx = fx
        }
        if let arr = UserDefaults.standard.array(forKey: "local_history") as? [[String: String]] {
            localHistory = arr.compactMap { m in
                guard let id = m["id"], let t = m["t"] else { return nil }
                return VideoItem(videoId: id, title: t, channelName: m["c"] ?? "", durationText: m["d"])
            }
        }
        if let arr = UserDefaults.standard.array(forKey: "saved_videos") as? [[String: String]] {
            savedVideos = arr.compactMap { m in
                guard let id = m["id"], let t = m["t"] else { return nil }
                return VideoItem(videoId: id, title: t, channelName: m["c"] ?? "", durationText: m["d"])
            }
        }
    }
}
