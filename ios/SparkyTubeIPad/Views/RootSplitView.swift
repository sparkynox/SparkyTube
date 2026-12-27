import SwiftUI

struct RootSplitView: View {
    @EnvironmentObject private var appState: AppState
    @EnvironmentObject private var player: PlayerController
    @EnvironmentObject private var lyricsPrefs: LyricsPrefs
    @EnvironmentObject private var downloads: DownloadManager

    var body: some View {
        NavigationSplitView {
            sidebar
        } detail: {
            ZStack(alignment: .bottom) {
                detailContent
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
                    .background(appState.theme.background(amoled: appState.amoledEnabled).ignoresSafeArea())

                if let cur = player.currentVideo, !appState.isWatchPresented {
                    miniPlayer(cur)
                        .padding(.horizontal, 16)
                        .padding(.bottom, 12)
                        .transition(.move(edge: .bottom).combined(with: .opacity))
                }
            }
        }
        .navigationSplitViewStyle(.balanced)
        .fullScreenCover(isPresented: $appState.isWatchPresented) {
            WatchView()
                .environmentObject(appState)
                .environmentObject(player)
                .environmentObject(lyricsPrefs)
                .environmentObject(downloads)
        }
        .sheet(isPresented: $appState.showLoginSheet) {
            LoginWebView()
                .environmentObject(appState)
        }
    }

    private var sidebar: some View {
        List(selection: Binding<SidebarTab?>(
            get: { appState.selectedTab },
            set: { if let tab = $0 { appState.selectedTab = tab } }
        )) {
            Section {
                HStack(spacing: 10) {
                    RoundedRectangle(cornerRadius: 10)
                        .fill(appState.theme.accent)
                        .frame(width: 34, height: 34)
                        .overlay(Image(systemName: "bolt.fill").foregroundColor(.white))
                    VStack(alignment: .leading, spacing: 1) {
                        HStack(spacing: 4) {
                            Text("SparkyTube").font(.headline.bold())
                            Text("BETA")
                                .font(.system(size: 9, weight: .black))
                                .padding(.horizontal, 5)
                                .padding(.vertical, 2)
                                .background(appState.theme.accent.opacity(0.25))
                                .foregroundColor(appState.theme.accent)
                                .clipShape(Capsule())
                        }
                        Text("iPadOS Edition").font(.caption2).foregroundColor(.secondary)
                    }
                }
                .padding(.vertical, 4)
            }

            Section("Browse") {
                navRow(.home)
                navRow(.shorts)
                navRow(.subscriptions)
                navRow(.search)
                navRow(.library)
            }

            Section("Studio & Tools") {
                navRow(.downloads)
                navRow(.lyricsStudio)
                navRow(.audioFx)
                navRow(.stats)
                navRow(.settings)
            }

            Section("Account") {
                if appState.isLoggedIn {
                    HStack(spacing: 10) {
                        AsyncImage(url: appState.account?.photoURL.flatMap(URL.init)) { img in
                            img.resizable().aspectRatio(contentMode: .fill)
                        } placeholder: {
                            Circle().fill(appState.theme.accent.opacity(0.35))
                        }
                        .frame(width: 28, height: 28)
                        .clipShape(Circle())
                        VStack(alignment: .leading) {
                            Text(appState.account?.name ?? "Signed in").font(.subheadline.weight(.medium)).lineLimit(1)
                            if let h = appState.account?.handle, !h.isEmpty {
                                Text(h).font(.caption2).foregroundColor(.secondary).lineLimit(1)
                            }
                        }
                    }
                } else {
                    Button {
                        appState.showLoginSheet = true
                    } label: {
                        Label("Sign in with Google", systemImage: "person.crop.circle.badge.plus")
                    }
                }
            }
        }
        .listStyle(.sidebar)
        .navigationTitle("SparkyTube")
    }

    private func navRow(_ tab: SidebarTab) -> some View {
        NavigationLink(value: tab) {
            Label(tab.label, systemImage: tab.systemImage)
        }
    }

    @ViewBuilder
    private var detailContent: some View {
        switch appState.selectedTab {
        case .home:
            HomeView()
        case .shorts:
            ShortsView()
        case .subscriptions:
            SubscriptionsView()
        case .search:
            SearchView()
        case .library:
            LibraryView()
        case .downloads:
            DownloadsView()
        case .audioFx:
            AudioFxView()
        case .lyricsStudio:
            LyricsStudioView()
        case .stats:
            StatsView()
        case .settings:
            SettingsView()
        }
    }

    private func miniPlayer(_ video: VideoItem) -> some View {
        HStack(spacing: 12) {
            AsyncImage(url: video.thumbnailURL.flatMap(URL.init)) { img in
                img.resizable().aspectRatio(contentMode: .fill)
            } placeholder: {
                Color.white.opacity(0.1)
            }
            .frame(width: 84, height: 48)
            .clipShape(RoundedRectangle(cornerRadius: 10))

            VStack(alignment: .leading, spacing: 2) {
                Text(video.title).font(.subheadline.weight(.semibold)).foregroundColor(.white).lineLimit(1)
                Text(video.channelName).font(.caption).foregroundColor(.white.opacity(0.68)).lineLimit(1)
            }
            Spacer()
            Button { player.togglePlayPause() } label: {
                Image(systemName: player.isPlaying ? "pause.fill" : "play.fill")
                    .font(.title3)
                    .foregroundColor(.white)
                    .frame(width: 38, height: 38)
            }
            Button { appState.playNext() } label: {
                Image(systemName: "forward.end.fill")
                    .foregroundColor(.white.opacity(0.85))
                    .frame(width: 36, height: 36)
            }
            Button { player.stop() } label: {
                Image(systemName: "xmark")
                    .foregroundColor(.white.opacity(0.75))
                    .frame(width: 36, height: 36)
            }
        }
        .padding(.horizontal, 12)
        .padding(.vertical, 8)
        .background(.ultraThinMaterial)
        .background(appState.theme.surface(amoled: appState.amoledEnabled).opacity(0.85))
        .overlay(RoundedRectangle(cornerRadius: 18).stroke(appState.theme.cardBorder, lineWidth: 1))
        .clipShape(RoundedRectangle(cornerRadius: 18))
        .shadow(color: .black.opacity(0.45), radius: 16, y: 8)
        .contentShape(Rectangle())
        .onTapGesture { appState.isWatchPresented = true }
    }
}
