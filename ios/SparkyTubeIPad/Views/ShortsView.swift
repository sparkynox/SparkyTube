import SwiftUI
import AVKit

/// Fullscreen iPadOS Shorts viewer keeping the screen awake (isIdleTimerDisabled = true) while watching.
struct ShortsView: View {
    @EnvironmentObject private var appState: AppState
    @EnvironmentObject private var downloads: DownloadManager

    @State private var shorts: [VideoItem] = []
    @State private var currentIndex = 0
    @State private var resolvedURL: URL?
    @State private var headers: [String: String] = [:]
    @State private var localPlayer = AVPlayer()
    @State private var muted = false
    @State private var loading = false

    var body: some View {
        ZStack {
            Color.black.ignoresSafeArea()

            if shorts.isEmpty {
                ProgressView("Loading Shorts…")
            } else {
                let item = shorts[min(currentIndex, shorts.count - 1)]
                HStack(spacing: 20) {
                    Spacer(minLength: 0)
                    ZStack(alignment: .bottomLeading) {
                        if let _ = resolvedURL {
                            AVPlayerHost(player: localPlayer, showsControls: false, videoGravity: .resizeAspectFill)
                                .aspectRatio(9 / 16, contentMode: .fit)
                                .clipShape(RoundedRectangle(cornerRadius: 24))
                        } else {
                            AsyncImage(url: item.thumbnailURL.flatMap(URL.init)) { img in
                                img.resizable().aspectRatio(9 / 16, contentMode: .fill)
                            } placeholder: {
                                Color.white.opacity(0.08)
                            }
                            .aspectRatio(9 / 16, contentMode: .fit)
                            .clipShape(RoundedRectangle(cornerRadius: 24))
                        }

                        if loading {
                            ProgressView().frame(maxWidth: .infinity, maxHeight: .infinity)
                        }

                        LinearGradient(colors: [.clear, .black.opacity(0.8)], startPoint: .center, endPoint: .bottom)
                            .clipShape(RoundedRectangle(cornerRadius: 24))

                        VStack(alignment: .leading, spacing: 6) {
                            Text(item.channelName).font(.subheadline.weight(.bold)).foregroundColor(.white)
                            Text(item.title).font(.subheadline).foregroundColor(.white).lineLimit(2)
                        }
                        .padding(18)
                    }
                    .onTapGesture {
                        if localPlayer.timeControlStatus == .playing { localPlayer.pause() } else { localPlayer.play() }
                    }

                    // Side actions rail
                    VStack(spacing: 18) {
                        Button {
                            guard currentIndex > 0 else { return }
                            currentIndex -= 1
                            Task { await loadCurrent() }
                        } label: {
                            Image(systemName: "chevron.up.circle.fill").font(.system(size: 36))
                        }
                        Button {
                            muted.toggle()
                            localPlayer.isMuted = muted
                        } label: {
                            Image(systemName: muted ? "speaker.slash.fill" : "speaker.wave.2.fill").font(.title2)
                        }
                        Button {
                            if appState.isLoggedIn {
                                Task { _ = await InnerTubeClient.shared.setLike(videoId: item.videoId, liked: true) }
                            } else {
                                appState.showLoginSheet = true
                            }
                        } label: {
                            Image(systemName: "heart.fill").font(.title2)
                        }
                        Button { downloads.enqueue(video: item) } label: {
                            Image(systemName: "arrow.down.circle.fill").font(.title2)
                        }
                        Button {
                            guard currentIndex + 1 < shorts.count else { return }
                            currentIndex += 1
                            Task { await loadCurrent() }
                        } label: {
                            Image(systemName: "chevron.down.circle.fill").font(.system(size: 36))
                        }
                    }
                    .foregroundColor(.white)
                    Spacer(minLength: 0)
                }
                .padding()
            }
        }
        .navigationTitle("Shorts")
        .onAppear {
            UIApplication.shared.isIdleTimerDisabled = true
            Task {
                if shorts.isEmpty {
                    let list = await InnerTubeClient.shared.fetchShorts()
                    await MainActor.run { shorts = list }
                }
                await loadCurrent()
            }
        }
        .onDisappear {
            localPlayer.pause()
            UIApplication.shared.isIdleTimerDisabled = false
        }
    }

    private func loadCurrent() async {
        guard !shorts.isEmpty else { return }
        let item = shorts[min(currentIndex, shorts.count - 1)]
        await MainActor.run {
            loading = true
            resolvedURL = nil
            appState.shortsWatchedCount += 1
        }
        let res = await StreamService.resolve(videoId: item.videoId)
        await MainActor.run {
            loading = false
            guard let opt = res?.defaultOption, let url = URL(string: opt.url) else { return }
            resolvedURL = url
            headers = StreamService.headers(for: url)
            let asset = AVURLAsset(url: url, options: headers.isEmpty ? nil : ["AVURLAssetHTTPHeaderFieldsKey": headers])
            localPlayer.replaceCurrentItem(with: AVPlayerItem(asset: asset))
            localPlayer.isMuted = muted
            localPlayer.play()
        }
    }
}
