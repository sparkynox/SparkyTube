import SwiftUI

struct HomeView: View {
    @EnvironmentObject private var appState: AppState
    @EnvironmentObject private var downloads: DownloadManager

    @State private var items: [VideoItem] = []
    @State private var chips: [FeedChip] = []
    @State private var selectedChipToken: String? = nil
    @State private var continuation: String? = nil
    @State private var isLoading = false
    @State private var loadingMore = false

    private var filteredItems: [VideoItem] {
        appState.filterFeed(items)
    }

    var body: some View {
        let minWidth: CGFloat = appState.cardLayout == .compact ? 380 : 280
        let gridCols = [GridItem(.adaptive(minimum: minWidth, maximum: 520), spacing: 14)]

        ScrollView {
            VStack(alignment: .leading, spacing: 14) {
                chipBar

                if isLoading && items.isEmpty {
                    ProgressView("Loading feed…")
                        .frame(maxWidth: .infinity, minHeight: 280)
                } else if filteredItems.isEmpty {
                    VStack(spacing: 10) {
                        Image(systemName: "play.rectangle.on.rectangle")
                            .font(.system(size: 40))
                            .foregroundColor(.secondary)
                        Text("No videos found").font(.headline)
                        Button("Retry") { Task { await reload() } }
                            .buttonStyle(.borderedProminent)
                    }
                    .frame(maxWidth: .infinity, minHeight: 260)
                } else {
                    LazyVGrid(columns: gridCols, spacing: 16) {
                        ForEach(filteredItems) { video in
                            VideoCardView(
                                video: video,
                                layout: appState.cardLayout,
                                theme: appState.theme,
                                amoled: appState.amoledEnabled,
                                onPlay: { appState.play(video, queue: filteredItems) },
                                onDownload: { downloads.enqueue(video: video) },
                                onSave: { appState.toggleSaved(video) },
                                onNotInterested: { appState.hideVideo(video) },
                                onHideChannel: { appState.hideChannel(video.channelName) }
                            )
                            .onAppear {
                                if video.videoId == filteredItems.last?.videoId, !loadingMore, continuation != nil {
                                    Task { await loadMore() }
                                }
                            }
                        }
                    }
                    .padding(.horizontal, appState.cardLayout == .edge ? 0 : 18)

                    if loadingMore {
                        ProgressView().frame(maxWidth: .infinity).padding()
                    }
                }
            }
            .padding(.top, 10)
            .padding(.bottom, 100)
        }
        .navigationTitle("Home")
        .toolbar {
            ToolbarItem(placement: .navigationBarTrailing) {
                Button { Task { await reload() } } label: {
                    Image(systemName: "arrow.clockwise")
                }
            }
        }
        .refreshable { await reload() }
        .task {
            if items.isEmpty { await reload() }
        }
    }

    private var chipBar: some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 8) {
                chipButton("All", token: nil)
                chipButton("Trending", token: InnerTubeClient.trendingToken)
                chipButton("Subscribed", token: InnerTubeClient.subscribedToken)
                ForEach(chips.prefix(14)) { ch in
                    if let t = ch.token { chipButton(ch.title, token: t) }
                }
            }
            .padding(.horizontal, 18)
        }
    }

    private func chipButton(_ title: String, token: String?) -> some View {
        let sel = selectedChipToken == token
        return Button {
            selectedChipToken = token
            Task { await reload() }
        } label: {
            Text(title)
                .font(.subheadline.weight(.semibold))
                .padding(.horizontal, 14)
                .padding(.vertical, 7)
                .background(sel ? appState.theme.accent : Color.white.opacity(0.08))
                .foregroundColor(.white)
                .clipShape(Capsule())
        }
    }

    private func reload() async {
        isLoading = true
        let token = selectedChipToken ?? (appState.onlySubscribedHome ? InnerTubeClient.subscribedToken : nil)
        let res = await InnerTubeClient.shared.fetchHomeFeed(continuation: token)
        await MainActor.run {
            items = res.items
            if selectedChipToken == nil && !res.chips.isEmpty { chips = res.chips }
            continuation = res.continuation
            isLoading = false
        }
    }

    private func loadMore() async {
        guard let tok = continuation else { return }
        loadingMore = true
        let res = await InnerTubeClient.shared.fetchHomeFeed(continuation: tok)
        await MainActor.run {
            let existing = Set(items.map(\.videoId))
            items.append(contentsOf: res.items.filter { !existing.contains($0.videoId) })
            continuation = res.continuation
            loadingMore = false
        }
    }
}
