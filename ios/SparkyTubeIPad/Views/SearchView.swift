import SwiftUI

struct SearchView: View {
    @EnvironmentObject private var appState: AppState
    @EnvironmentObject private var downloads: DownloadManager

    @State private var query = ""
    @State private var suggestions: [String] = []
    @State private var results: [VideoItem] = []
    @State private var searching = false

    var body: some View {
        let cols = [GridItem(.adaptive(minimum: 280, maximum: 500), spacing: 14)]

        ScrollView {
            VStack(alignment: .leading, spacing: 14) {
                if !suggestions.isEmpty && results.isEmpty {
                    VStack(alignment: .leading, spacing: 0) {
                        ForEach(suggestions.prefix(8), id: \.self) { s in
                            Button {
                                query = s
                                Task { await runSearch() }
                            } label: {
                                HStack {
                                    Image(systemName: "magnifyingglass").foregroundColor(.secondary)
                                    Text(s).foregroundColor(.white)
                                    Spacer()
                                }
                                .padding(.vertical, 10)
                                .padding(.horizontal, 16)
                            }
                            Divider().opacity(0.25)
                        }
                    }
                    .background(appState.theme.surface(amoled: appState.amoledEnabled))
                    .clipShape(RoundedRectangle(cornerRadius: 14))
                    .padding(.horizontal, 18)
                }

                if searching {
                    ProgressView("Searching YouTube…").frame(maxWidth: .infinity, minHeight: 220)
                } else if results.isEmpty && !query.isEmpty {
                    Text("No results for \"\(query)\"")
                        .foregroundColor(.secondary)
                        .frame(maxWidth: .infinity, minHeight: 160)
                } else {
                    LazyVGrid(columns: cols, spacing: 16) {
                        ForEach(appState.filterFeed(results)) { video in
                            VideoCardView(
                                video: video,
                                layout: appState.cardLayout,
                                theme: appState.theme,
                                amoled: appState.amoledEnabled,
                                onPlay: { appState.play(video, queue: results) },
                                onDownload: { downloads.enqueue(video: video) },
                                onSave: { appState.toggleSaved(video) },
                                onNotInterested: { appState.hideVideo(video) },
                                onHideChannel: { appState.hideChannel(video.channelName) }
                            )
                        }
                    }
                    .padding(.horizontal, 18)
                }
            }
            .padding(.top, 10)
            .padding(.bottom, 100)
        }
        .navigationTitle("Search")
        .searchable(text: $query, prompt: "Search videos, music, channels…")
        .onSubmit(of: .search) { Task { await runSearch() } }
        .onChange(of: query) { q in
            if q.isEmpty {
                suggestions = []
                results = []
                return
            }
            Task {
                let s = await InnerTubeClient.shared.fetchSuggestions(query: q)
                await MainActor.run { if query == q { suggestions = s } }
            }
        }
    }

    private func runSearch() async {
        let q = query.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !q.isEmpty else { return }
        searching = true
        suggestions = []
        let res = await InnerTubeClient.shared.search(query: q)
        await MainActor.run {
            results = res.items
            searching = false
        }
    }
}
