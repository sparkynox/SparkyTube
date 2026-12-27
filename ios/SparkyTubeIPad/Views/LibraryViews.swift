import SwiftUI
import UIKit

struct SubscriptionsView: View {
    @EnvironmentObject private var appState: AppState
    @EnvironmentObject private var downloads: DownloadManager

    @State private var items: [VideoItem] = []
    @State private var loading = false

    var body: some View {
        let cols = [GridItem(.adaptive(minimum: 280, maximum: 500), spacing: 14)]
        ScrollView {
            if !appState.isLoggedIn {
                VStack(spacing: 12) {
                    Image(systemName: "person.crop.circle.badge.exclamationmark")
                        .font(.system(size: 46))
                        .foregroundColor(.secondary)
                    Text("Sign in to see your Subscriptions").font(.headline)
                    Button("Sign in with Google") { appState.showLoginSheet = true }
                        .buttonStyle(.borderedProminent)
                }
                .frame(maxWidth: .infinity, minHeight: 360)
            } else if loading && items.isEmpty {
                ProgressView("Loading Subscriptions…").frame(maxWidth: .infinity, minHeight: 280)
            } else {
                LazyVGrid(columns: cols, spacing: 16) {
                    ForEach(appState.filterFeed(items)) { v in
                        VideoCardView(
                            video: v, layout: appState.cardLayout, theme: appState.theme, amoled: appState.amoledEnabled,
                            onPlay: { appState.play(v, queue: items) },
                            onDownload: { downloads.enqueue(video: v) },
                            onSave: { appState.toggleSaved(v) },
                            onNotInterested: { appState.hideVideo(v) },
                            onHideChannel: { appState.hideChannel(v.channelName) }
                        )
                    }
                }
                .padding(18)
                .padding(.bottom, 90)
            }
        }
        .navigationTitle("Subscriptions")
        .task {
            if appState.isLoggedIn && items.isEmpty {
                loading = true
                let list = await InnerTubeClient.shared.fetchSubscriptions()
                await MainActor.run { items = list; loading = false }
            }
        }
    }
}

struct LibraryView: View {
    @EnvironmentObject private var appState: AppState
    @EnvironmentObject private var downloads: DownloadManager
    @State private var segment = 0

    var body: some View {
        let cols = [GridItem(.adaptive(minimum: 280, maximum: 500), spacing: 14)]
        ScrollView {
            VStack(spacing: 16) {
                Picker("Section", selection: $segment) {
                    Text("Saved (\(appState.savedVideos.count))").tag(0)
                    Text("History (\(appState.localHistory.count))").tag(1)
                    Text("Queue (\(appState.queue.count))").tag(2)
                }
                .pickerStyle(.segmented)
                .padding(.horizontal, 18)

                let list = segment == 0 ? appState.savedVideos : (segment == 1 ? appState.localHistory : appState.queue)
                if list.isEmpty {
                    Text("Nothing here yet.").foregroundColor(.secondary).padding(.top, 80)
                } else {
                    LazyVGrid(columns: cols, spacing: 16) {
                        ForEach(list) { v in
                            VideoCardView(
                                video: v, layout: appState.cardLayout, theme: appState.theme, amoled: appState.amoledEnabled,
                                onPlay: { appState.play(v, queue: list) },
                                onDownload: { downloads.enqueue(video: v) },
                                onSave: { appState.toggleSaved(v) },
                                onNotInterested: { appState.hideVideo(v) },
                                onHideChannel: { appState.hideChannel(v.channelName) }
                            )
                        }
                    }
                    .padding(.horizontal, 18)
                }
            }
            .padding(.top, 10)
            .padding(.bottom, 100)
        }
        .navigationTitle("Library")
    }
}

struct DownloadsView: View {
    @EnvironmentObject private var downloads: DownloadManager
    @EnvironmentObject private var player: PlayerController
    @EnvironmentObject private var appState: AppState
    @State private var shareURL: URL?

    var body: some View {
        List {
            if downloads.items.isEmpty {
                Text("No downloads yet. Tap Download on any video to save it offline.")
                    .foregroundColor(.secondary)
                    .padding(.vertical, 24)
            } else {
                ForEach(downloads.items) { item in
                    HStack(spacing: 12) {
                        AsyncImage(url: item.thumbnailURL.flatMap(URL.init)) { img in
                            img.resizable().aspectRatio(16 / 9, contentMode: .fill)
                        } placeholder: {
                            Color.white.opacity(0.08)
                        }
                        .frame(width: 96, height: 54)
                        .clipShape(RoundedRectangle(cornerRadius: 8))

                        VStack(alignment: .leading, spacing: 4) {
                            Text(item.title).font(.subheadline.weight(.semibold)).lineLimit(2)
                            Text("\(item.channelName) • \(item.qualityLabel)").font(.caption).foregroundColor(.secondary)
                            if item.status == "downloading" {
                                ProgressView(value: item.progress)
                            } else if item.status == "failed" {
                                Text("Download failed").font(.caption2).foregroundColor(.red)
                            } else {
                                Text("Offline ready").font(.caption2).foregroundColor(.green)
                            }
                        }
                        Spacer()
                        if item.status == "done", let url = downloads.fileURL(for: item) {
                            Button {
                                player.playOffline(url: url, title: item.title, channel: item.channelName, videoId: item.videoId)
                                appState.isWatchPresented = true
                            } label: {
                                Image(systemName: "play.circle.fill").font(.title2)
                            }
                            .buttonStyle(.borderless)
                            Button { shareURL = url } label: {
                                Image(systemName: "square.and.arrow.up")
                            }
                            .buttonStyle(.borderless)
                        }
                        Button(role: .destructive) { downloads.remove(item) } label: {
                            Image(systemName: "trash")
                        }
                        .buttonStyle(.borderless)
                    }
                    .padding(.vertical, 4)
                }
            }
        }
        .navigationTitle("Downloads")
        .sheet(item: Binding(
            get: { shareURL.map(ShareWrapper.init) },
            set: { shareURL = $0?.url }
        )) { wrap in
            ShareSheet(items: [wrap.url])
        }
    }
}

private struct ShareWrapper: Identifiable {
    var id: String { url.path }
    let url: URL
}

private struct ShareSheet: UIViewControllerRepresentable {
    let items: [Any]
    func makeUIViewController(context: Context) -> UIActivityViewController {
        UIActivityViewController(activityItems: items, applicationActivities: nil)
    }
    func updateUIViewController(_ uiViewController: UIActivityViewController, context: Context) {}
}
