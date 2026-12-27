import SwiftUI
import AVKit

struct WatchView: View {
    @EnvironmentObject private var appState: AppState
    @EnvironmentObject private var player: PlayerController
    @EnvironmentObject private var lyricsPrefs: LyricsPrefs
    @EnvironmentObject private var downloads: DownloadManager

    @State private var details: WatchDetails?
    @State private var dislikes: DislikeCounts?
    @State private var lyrics: LyricsData?
    @State private var comments: [CommentItem] = []
    @State private var commentsToken: String?
    @State private var showComments = false
    @State private var showQuality = false
    @State private var showSpeed = false
    @State private var showSleep = false
    @State private var showLyricsStudio = false
    @State private var showAbout = false
    @State private var isLiked = false
    @State private var isSubscribed = false
    @State private var gravity: AVLayerVideoGravity = .resizeAspect

    private let speeds: [Float] = [0.5, 0.75, 1.0, 1.25, 1.5, 1.75, 2.0]

    var body: some View {
        GeometryReader { geo in
            let isLandscape = geo.size.width > geo.size.height * 1.05
            ZStack(alignment: .top) {
                appState.theme.background(amoled: appState.amoledEnabled).ignoresSafeArea()

                VStack(spacing: 0) {
                    topBar
                    if let video = player.currentVideo {
                        if isLandscape {
                            HStack(alignment: .top, spacing: 18) {
                                ScrollView(showsIndicators: false) {
                                    VStack(alignment: .leading, spacing: 14) {
                                        playerStage(video: video, height: min(geo.size.height * 0.62, 520))
                                        videoInfoBlock(video: video)
                                    }
                                    .padding(.bottom, 30)
                                }
                                .frame(maxWidth: .infinity)

                                upNextRail
                                    .frame(width: min(360, geo.size.width * 0.34))
                            }
                            .padding(.horizontal, 18)
                        } else {
                            ScrollView(showsIndicators: false) {
                                VStack(alignment: .leading, spacing: 14) {
                                    playerStage(video: video, height: min(geo.size.width * 9 / 16, 460))
                                    videoInfoBlock(video: video)
                                    upNextRail
                                }
                                .padding(.horizontal, 16)
                                .padding(.bottom, 30)
                            }
                        }
                    } else {
                        Spacer()
                        Text("No video selected").foregroundColor(.secondary)
                        Spacer()
                    }
                }

                if let toast = player.statusToast {
                    Text(toast)
                        .font(.caption.weight(.semibold))
                        .padding(.horizontal, 14)
                        .padding(.vertical, 8)
                        .background(Color.black.opacity(0.78))
                        .foregroundColor(.white)
                        .clipShape(Capsule())
                        .padding(.top, 56)
                }
            }
            // Keyboard shortcuts for Magic Keyboard / iPad hardware keyboards
            .background(keyboardShortcuts)
        }
        .onAppear {
            UIApplication.shared.isIdleTimerDisabled = true
            if let vid = player.currentVideo { Task { await loadMeta(for: vid) } }
        }
        .onDisappear {
            UIApplication.shared.isIdleTimerDisabled = false
        }
        .onChange(of: player.currentVideo?.videoId) { _ in
            if let vid = player.currentVideo { Task { await loadMeta(for: vid) } }
        }
        .sheet(isPresented: $showComments) { commentsSheet }
        .sheet(isPresented: $showLyricsStudio) {
            LyricsStudioView()
                .environmentObject(lyricsPrefs)
                .environmentObject(appState)
                .environmentObject(player)
        }
        .sheet(isPresented: $showAbout) { aboutVideoSheet }
        .confirmationDialog("Select Quality", isPresented: $showQuality) {
            ForEach(player.resolved?.qualities ?? []) { opt in
                Button(opt.label + (opt.id == player.selectedQuality?.id ? " ✓" : "")) {
                    player.switchQuality(to: opt)
                }
            }
        }
        .confirmationDialog("Playback Speed", isPresented: $showSpeed) {
            ForEach(speeds, id: \.self) { s in
                Button(s == player.playbackRate ? "\(s)x ✓" : "\(s)x") { player.setRate(s) }
            }
        }
        .confirmationDialog("Sleep Timer", isPresented: $showSleep) {
            Button("Off") { player.setSleepTimer(minutes: nil) }
            Button("15 minutes") { player.setSleepTimer(minutes: 15) }
            Button("30 minutes") { player.setSleepTimer(minutes: 30) }
            Button("60 minutes") { player.setSleepTimer(minutes: 60) }
        }
    }

    private var topBar: some View {
        HStack {
            Button { appState.isWatchPresented = false } label: {
                Label("Minimize", systemImage: "chevron.down")
                    .font(.subheadline.weight(.semibold))
            }
            Spacer()
            if let q = player.selectedQuality?.label {
                Button(q) { showQuality = true }
                    .font(.caption.weight(.bold))
                    .padding(.horizontal, 10)
                    .padding(.vertical, 5)
                    .background(Color.white.opacity(0.1))
                    .clipShape(Capsule())
            }
            Button {
                appState.isMusicMode.toggle()
            } label: {
                Label(appState.isMusicMode ? "Video" : "Music", systemImage: appState.isMusicMode ? "play.tv" : "music.note")
                    .font(.caption.weight(.bold))
                    .padding(.horizontal, 10)
                    .padding(.vertical, 5)
                    .background(appState.isMusicMode ? appState.theme.accent : Color.white.opacity(0.1))
                    .foregroundColor(.white)
                    .clipShape(Capsule())
            }
        }
        .padding(.horizontal, 18)
        .padding(.vertical, 10)
    }

    private func playerStage(video: VideoItem, height: CGFloat) -> some View {
        ZStack {
            if appState.isMusicMode && appState.lyricsEnabled {
                LyricsView(video: video, lyrics: lyrics)
                    .frame(height: max(height, 420))
            } else {
                AVPlayerHost(player: player.player, showsControls: true, videoGravity: gravity)
                    .frame(height: height)
                    .background(Color.black)
                    .clipShape(RoundedRectangle(cornerRadius: 18))
            }

            if player.isLoading {
                ProgressView("Resolving stream…")
                    .padding(16)
                    .background(.ultraThinMaterial)
                    .clipShape(RoundedRectangle(cornerRadius: 14))
            } else if let err = player.errorMessage {
                VStack(spacing: 8) {
                    Text(err).font(.subheadline).foregroundColor(.white)
                    Button("Retry") { player.load(video: video, sponsorEnabled: appState.sponsorBlockEnabled, resume: true) }
                        .buttonStyle(.borderedProminent)
                }
                .padding(18)
                .background(Color.black.opacity(0.75))
                .clipShape(RoundedRectangle(cornerRadius: 16))
            }
        }
    }

    private func videoInfoBlock(video: VideoItem) -> some View {
        VStack(alignment: .leading, spacing: 12) {
            Text(details?.title.isEmpty == false ? details!.title : video.title)
                .font(.title3.weight(.bold))
                .foregroundColor(.white)

            HStack(spacing: 12) {
                AsyncImage(url: (details?.channelAvatarURL ?? video.channelAvatarURL).flatMap(URL.init)) { img in
                    img.resizable().aspectRatio(contentMode: .fill)
                } placeholder: {
                    Circle().fill(appState.theme.accent.opacity(0.3))
                }
                .frame(width: 40, height: 40)
                .clipShape(Circle())

                VStack(alignment: .leading, spacing: 2) {
                    Text(details?.channelName.isEmpty == false ? details!.channelName : video.channelName)
                        .font(.subheadline.weight(.semibold))
                    Text([details?.subscriberCount, details?.viewCountText ?? video.viewCountText, details?.dateText ?? video.publishedText].compactMap { $0 }.joined(separator: " • "))
                        .font(.caption)
                        .foregroundColor(.white.opacity(0.65))
                }
                Spacer()
                if let cid = details?.channelId {
                    Button {
                        guard appState.isLoggedIn else { appState.showLoginSheet = true; return }
                        isSubscribed.toggle()
                        Task { _ = await InnerTubeClient.shared.setSubscribe(channelId: cid, subscribe: isSubscribed) }
                    } label: {
                        Text(isSubscribed ? "Subscribed" : "Subscribe")
                            .font(.subheadline.weight(.semibold))
                            .padding(.horizontal, 14)
                            .padding(.vertical, 8)
                            .background(isSubscribed ? Color.white.opacity(0.14) : appState.theme.accent)
                            .foregroundColor(.white)
                            .clipShape(Capsule())
                    }
                }
            }

            // RYD Like/Dislike ratio bar
            if appState.rydEnabled, let d = dislikes, (d.likes + d.dislikes) > 0 {
                let ratio = Double(d.likes) / Double(d.likes + d.dislikes)
                VStack(alignment: .leading, spacing: 4) {
                    GeometryReader { g in
                        ZStack(alignment: .leading) {
                            Capsule().fill(Color.white.opacity(0.18))
                            Capsule().fill(appState.theme.accent).frame(width: g.size.width * ratio)
                        }
                    }
                    .frame(height: 5)
                    Text("\(d.likes.formatted()) likes • \(d.dislikes.formatted()) dislikes")
                        .font(.caption2)
                        .foregroundColor(.white.opacity(0.65))
                }
            }

            // Action chips
            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 8) {
                    actionChip(isLiked ? "Liked" : (details?.likeCountText ?? "Like"), icon: isLiked ? "hand.thumbsup.fill" : "hand.thumbsup") {
                        guard appState.isLoggedIn else { appState.showLoginSheet = true; return }
                        isLiked.toggle()
                        Task { _ = await InnerTubeClient.shared.setLike(videoId: video.videoId, liked: isLiked) }
                    }
                    actionChip("Comments", icon: "text.bubble") { showComments = true }
                    actionChip("Download", icon: "arrow.down.circle") { downloads.enqueue(video: video) }
                    actionChip(appState.isSaved(video.videoId) ? "Saved" : "Save", icon: appState.isSaved(video.videoId) ? "bookmark.fill" : "bookmark") { appState.toggleSaved(video) }
                    actionChip("Speed \(player.playbackRate)x", icon: "speedometer") { showSpeed = true }
                    actionChip(gravity == .resizeAspect ? "Fit" : "Zoom", icon: "arrow.up.left.and.arrow.down.right") {
                        gravity = (gravity == .resizeAspect) ? .resizeAspectFill : .resizeAspect
                    }
                    actionChip("Loop", icon: player.isLooping ? "repeat.1" : "repeat") { player.isLooping.toggle() }
                    actionChip("Sleep", icon: "moon.zzz") { showSleep = true }
                    actionChip("Lyrics Studio", icon: "sparkles") { showLyricsStudio = true }
                    actionChip("About", icon: "info.circle") { showAbout = true }
                }
            }

            if let desc = details?.description, !desc.isEmpty {
                Text(desc)
                    .font(.caption)
                    .foregroundColor(.white.opacity(0.75))
                    .lineLimit(5)
                    .padding(12)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .background(Color.white.opacity(0.05))
                    .clipShape(RoundedRectangle(cornerRadius: 12))
            }
        }
    }

    private var upNextRail: some View {
        VStack(alignment: .leading, spacing: 10) {
            Text("Up Next").font(.headline)
            let list = details?.related ?? appState.queue.filter { $0.videoId != player.currentVideo?.videoId }
            ScrollView(showsIndicators: false) {
                LazyVStack(spacing: 10) {
                    ForEach(list) { v in
                        VideoCardView(
                            video: v,
                            layout: .compact,
                            theme: appState.theme,
                            amoled: appState.amoledEnabled,
                            onPlay: { appState.play(v, queue: list) },
                            onDownload: { downloads.enqueue(video: v) },
                            onSave: { appState.toggleSaved(v) },
                            onNotInterested: { appState.hideVideo(v) },
                            onHideChannel: { appState.hideChannel(v.channelName) }
                        )
                    }
                }
            }
        }
    }

    private func actionChip(_ label: String, icon: String, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Label(label, systemImage: icon)
                .font(.caption.weight(.semibold))
                .padding(.horizontal, 12)
                .padding(.vertical, 8)
                .background(Color.white.opacity(0.09))
                .foregroundColor(.white)
                .clipShape(Capsule())
        }
    }

    private var commentsSheet: some View {
        NavigationStack {
            List(comments) { c in
                VStack(alignment: .leading, spacing: 4) {
                    HStack {
                        Text(c.author).font(.subheadline.weight(.semibold))
                        Spacer()
                        if let pub = c.publishedText { Text(pub).font(.caption2).foregroundColor(.secondary) }
                    }
                    Text(c.text.isEmpty ? "(formatted comment)" : c.text).font(.subheadline)
                    if let likes = c.likeCount, !likes.isEmpty {
                        Label(likes, systemImage: "hand.thumbsup").font(.caption2).foregroundColor(.secondary)
                    }
                }
                .padding(.vertical, 4)
            }
            .navigationTitle("Comments")
            .task {
                if comments.isEmpty, let tok = commentsToken {
                    let res = await InnerTubeClient.shared.fetchComments(token: tok)
                    await MainActor.run {
                        comments = res.0
                        commentsToken = res.1
                    }
                }
            }
        }
    }

    private var aboutVideoSheet: some View {
        NavigationStack {
            List {
                if let v = player.currentVideo {
                    LabeledContent("Video ID", value: v.videoId)
                    LabeledContent("Channel", value: v.channelName)
                }
                if let r = player.resolved {
                    LabeledContent("Extractor", value: "LazyLuno (\(r.clientUsed))")
                    LabeledContent("Stream", value: r.defaultOption.label)
                    LabeledContent("HLS", value: r.isHLS ? "Yes" : "No")
                    LabeledContent("Age-gated", value: r.isAgeRestricted ? "Yes" : "No")
                }
                if let d = dislikes {
                    LabeledContent("RYD Likes", value: "\(d.likes.formatted())")
                    LabeledContent("RYD Dislikes", value: "\(d.dislikes.formatted())")
                    LabeledContent("Rating", value: String(format: "%.2f / 5", d.rating))
                }
                LabeledContent("SponsorBlock Segments", value: "\(player.sponsorSegments.count)")
            }
            .navigationTitle("About Video")
        }
    }

    private var keyboardShortcuts: some View {
        Group {
            Button("") { player.togglePlayPause() }.keyboardShortcut(.space, modifiers: [])
            Button("") { player.skip(by: -10) }.keyboardShortcut("j", modifiers: [])
            Button("") { player.skip(by: 10) }.keyboardShortcut("l", modifiers: [])
            Button("") { player.toggleMute() }.keyboardShortcut("m", modifiers: [])
            Button("") { appState.isMusicMode.toggle() }.keyboardShortcut("v", modifiers: [])
        }
        .opacity(0)
    }

    private func loadMeta(for video: VideoItem) async {
        details = nil
        dislikes = nil
        lyrics = nil
        comments = []
        async let wTask = InnerTubeClient.shared.fetchWatch(videoId: video.videoId)
        async let dTask: DislikeCounts? = appState.rydEnabled ? CompanionAPIs.fetchDislikes(videoId: video.videoId) : nil
        async let lTask: LyricsData? = appState.lyricsEnabled ? CompanionAPIs.fetchLyrics(title: video.title, channel: video.channelName, durationSeconds: player.duration) : nil
        let (w, d, l) = await (wTask, dTask, lTask)
        await MainActor.run {
            details = w
            isLiked = w?.isLiked ?? false
            isSubscribed = w?.isSubscribed ?? false
            commentsToken = w?.commentsToken
            dislikes = d
            lyrics = l
        }
    }
}
