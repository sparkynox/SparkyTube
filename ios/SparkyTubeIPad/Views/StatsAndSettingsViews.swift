import SwiftUI
import WebKit

struct StatsView: View {
    @EnvironmentObject private var appState: AppState

    var body: some View {
        let cols = [GridItem(.adaptive(minimum: 220), spacing: 14)]
        ScrollView {
            LazyVGrid(columns: cols, spacing: 14) {
                statCard("Sponsor Time Saved", formatDuration(appState.sponsorSecondsSaved), icon: "forward.fill", color: .green)
                statCard("Ads Blocked", "\(appState.adsBlockedCount)", icon: "shield.checkmark.fill", color: .blue)
                statCard("Videos Watched", "\(appState.videosWatchedCount)", icon: "play.tv.fill", color: appState.theme.accent)
                statCard("Shorts Watched", "\(appState.shortsWatchedCount)", icon: "flame.fill", color: .orange)
                statCard("Blocked Hosts", "\(CoreEngine.shared.hostsLoaded)", icon: "network.slash", color: .purple)
                statCard("Filter Rules", "\(CoreEngine.shared.filterRulesLoaded)", icon: "line.3.horizontal.decrease.circle.fill", color: .cyan)
            }
            .padding(18)
        }
        .navigationTitle("Stats & Impact")
    }

    private func statCard(_ title: String, _ value: String, icon: String, color: Color) -> some View {
        VStack(alignment: .leading, spacing: 10) {
            Image(systemName: icon).font(.title2).foregroundColor(color)
            Text(value).font(.title.bold().monospacedDigit())
            Text(title).font(.caption).foregroundColor(.secondary)
        }
        .padding(18)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(appState.theme.surface(amoled: appState.amoledEnabled))
        .clipShape(RoundedRectangle(cornerRadius: 18))
        .overlay(RoundedRectangle(cornerRadius: 18).stroke(appState.theme.cardBorder, lineWidth: 1))
    }

    private func formatDuration(_ sec: Int) -> String {
        if sec < 60 { return "\(sec)s" }
        let m = sec / 60
        if m < 60 { return "\(m)m \(sec % 60)s" }
        return "\(m / 60)h \(m % 60)m"
    }
}

struct SettingsView: View {
    @EnvironmentObject private var appState: AppState
    @EnvironmentObject private var lyricsPrefs: LyricsPrefs
    @StateObject private var logs = LogStore.shared
    @State private var showLyricsStudio = false

    var body: some View {
        Form {
            Section("UI Studio") {
                Picker("Theme Preset", selection: $appState.themeStyleRaw) {
                    ForEach(SparkyThemeStyle.allCases) { t in Text(t.label).tag(t.rawValue) }
                }
                Picker("Home Card Layout", selection: $appState.cardLayoutRaw) {
                    ForEach(SparkyCardLayout.allCases) { c in Text(c.label).tag(c.rawValue) }
                }
                Toggle("Pure AMOLED Black (#000000)", isOn: $appState.amoledEnabled)
                Toggle("Lite motion (save battery / heat)", isOn: $appState.liteMotion)
            }

            Section("Music Mode & Lyrics V3.0") {
                Toggle("Lyrics in Music Mode", isOn: $appState.lyricsEnabled)
                Button {
                    showLyricsStudio = true
                } label: {
                    HStack {
                        Text("Lyrics Studio (V3.0)")
                        Spacer()
                        Text(lyricsPrefs.currentBg.label).foregroundColor(.secondary)
                    }
                }
            }

            Section("Home Feed & Cleanup Filters") {
                Toggle("Subscribed channels only on Home", isOn: $appState.onlySubscribedHome)
                Toggle("Hide Shorts", isOn: $appState.hideShorts)
                Toggle("Hide Members-Only videos", isOn: $appState.hideMembersOnly)
                Toggle("Hide Live streams", isOn: $appState.hideLive)
                Toggle("Hide Music & Songs", isOn: $appState.hideMusic)
                Toggle("Hide Movies & Trailers", isOn: $appState.hideMovies)
                Toggle("Hide AI-slop / brainrot keywords", isOn: $appState.hideAiSlop)
                TextField("Muted words (comma-separated)", text: $appState.mutedWordsRaw)
            }

            Section("Playback & Extras") {
                Toggle("Autoplay next video", isOn: $appState.autoplayNext)
                Toggle("SponsorBlock auto-skip", isOn: $appState.sponsorBlockEnabled)
                Toggle("Return YouTube Dislike bar", isOn: $appState.rydEnabled)
                Toggle("DeArrow clean titles", isOn: $appState.deArrowEnabled)
                Toggle("AdBlock engine (C++ core)", isOn: $appState.adBlockEnabled)
            }

            Section("Account") {
                if appState.isLoggedIn {
                    LabeledContent("Signed in as", value: appState.account?.name ?? "YouTube Account")
                    Button("Sign out", role: .destructive) { appState.signOut() }
                } else {
                    Button("Sign in with Google") { appState.showLoginSheet = true }
                }
            }

            Section("Session Logs (\(logs.entries.count))") {
                NavigationLink("View Logs") {
                    ScrollView {
                        Text(logs.exportText())
                            .font(.system(size: 11, design: .monospaced))
                            .frame(maxWidth: .infinity, alignment: .leading)
                            .padding()
                    }
                    .navigationTitle("Session Logs")
                    .toolbar {
                        Button("Clear") { logs.clear() }
                    }
                }
            }

            Section("About") {
                LabeledContent("Version", value: "iPadOS Beta 1.0 (from v2.9)")
                LabeledContent("Windows Port", value: "Planned (Later)")
                LabeledContent("Core Engines", value: "LazyLuno, LunoFX, HostIndex, NetFilter")
                LabeledContent("AdBlock Hosts", value: "\(CoreEngine.shared.hostsLoaded)")
                LabeledContent("AdBlock Rules", value: "\(CoreEngine.shared.filterRulesLoaded)")
            }
        }
        .navigationTitle("Settings")
        .sheet(isPresented: $showLyricsStudio) {
            LyricsStudioView()
                .environmentObject(lyricsPrefs)
                .environmentObject(appState)
                .environmentObject(PlayerController.shared)
        }
    }
}

struct LoginWebView: View {
    @EnvironmentObject private var appState: AppState
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            YouTubeAuthWebRepresentable { cookie in
                InnerTubeClient.shared.saveSession(cookie: cookie)
                Task {
                    await appState.refreshAccount()
                    await MainActor.run { dismiss() }
                }
            }
            .navigationTitle("Sign in to YouTube")
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Close") { dismiss() }
                }
            }
        }
    }
}

private struct YouTubeAuthWebRepresentable: UIViewRepresentable {
    let onCookieReady: (String) -> Void

    func makeCoordinator() -> Coordinator { Coordinator(onCookieReady: onCookieReady) }

    func makeUIView(context: Context) -> WKWebView {
        let cfg = WKWebViewConfiguration()
        cfg.websiteDataStore = .default()
        let web = WKWebView(frame: .zero, configuration: cfg)
        web.navigationDelegate = context.coordinator
        if let url = URL(string: "https://accounts.google.com/ServiceLogin?service=youtube&continue=https%3A%2F%2Fwww.youtube.com%2F") {
            web.load(URLRequest(url: url))
        }
        return web
    }

    func updateUIView(_ uiView: WKWebView, context: Context) {}

    final class Coordinator: NSObject, WKNavigationDelegate {
        let onCookieReady: (String) -> Void
        private var finished = false

        init(onCookieReady: @escaping (String) -> Void) {
            self.onCookieReady = onCookieReady
        }

        func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
            guard !finished, let host = webView.url?.host, host.contains("youtube.com") else { return }
            webView.configuration.websiteDataStore.httpCookieStore.getAllCookies { [weak self] cookies in
                guard let self, !self.finished else { return }
                let yt = cookies.filter { $0.domain.contains("youtube.com") || $0.domain.contains("google.com") }
                let hasAuth = yt.contains { $0.name == "SAPISID" || $0.name == "__Secure-3PAPISID" }
                if hasAuth {
                    self.finished = true
                    let header = yt.map { "\($0.name)=\($0.value)" }.joined(separator: "; ")
                    self.onCookieReady(header)
                }
            }
        }
    }
}
