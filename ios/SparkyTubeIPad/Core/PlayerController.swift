import Foundation
import AVFoundation
import MediaPlayer
import Combine

/// Main AVPlayer controller backing Video Mode, Music Mode, background audio, lock-screen controls,
/// SponsorBlock auto-skip, resume position persistence, and sleep timer on iPadOS.
final class PlayerController: ObservableObject {
    static let shared = PlayerController()

    let player = AVPlayer()

    @Published var currentVideo: VideoItem?
    @Published var resolved: ResolvedPlayback?
    @Published var selectedQuality: StreamOption?
    @Published var isLoading = false
    @Published var isPlaying = false
    @Published var isMuted = false
    @Published var isLooping = false
    @Published var playbackRate: Float = 1.0
    @Published var currentTime: Double = 0
    @Published var duration: Double = 0
    @Published var errorMessage: String?
    @Published var sponsorSegments: [SponsorSegment] = []
    @Published var statusToast: String?
    @Published var sleepEndDate: Date?

    var onVideoEnded: (() -> Void)?
    var onNext: (() -> Void)?
    var onPrevious: (() -> Void)?

    private var timeObserver: Any?
    private var endObserver: NSObjectProtocol?
    private var skippedIds = Set<String>()
    private var sleepTimer: Timer?
    private let positionsKey = "sparky_ipad_positions"

    private init() {
        configureAudioSession()
        configureRemoteCommands()
        observePlayer()
    }

    private func configureAudioSession() {
        do {
            let s = AVAudioSession.sharedInstance()
            try s.setCategory(.playback, mode: .moviePlayback, options: [.allowAirPlay])
            try s.setActive(true)
        } catch {
            LogStore.shared.w("Audio", "session setup failed: \(error.localizedDescription)")
        }
    }

    private func configureRemoteCommands() {
        let cc = MPRemoteCommandCenter.shared()
        cc.playCommand.addTarget { [weak self] _ in self?.play(); return .success }
        cc.pauseCommand.addTarget { [weak self] _ in self?.pause(); return .success }
        cc.togglePlayPauseCommand.addTarget { [weak self] _ in self?.togglePlayPause(); return .success }
        cc.nextTrackCommand.addTarget { [weak self] _ in self?.onNext?(); return .success }
        cc.previousTrackCommand.addTarget { [weak self] _ in self?.onPrevious?(); return .success }
        cc.changePlaybackPositionCommand.addTarget { [weak self] event in
            guard let ev = event as? MPChangePlaybackPositionCommandEvent else { return .commandFailed }
            self?.seek(to: ev.positionTime)
            return .success
        }
    }

    private func observePlayer() {
        let interval = CMTime(seconds: 0.15, preferredTimescale: 600)
        var lastSaveTick = -1
        timeObserver = player.addPeriodicTimeObserver(forInterval: interval, queue: .main) { [weak self] time in
            guard let self else { return }
            let sec = time.seconds.isFinite ? max(0, time.seconds) : 0
            self.currentTime = sec
            if let d = self.player.currentItem?.duration.seconds, d.isFinite, d > 0 {
                self.duration = d
            }
            self.isPlaying = self.player.timeControlStatus == .playing
            self.checkSponsorBlock(at: sec)
            let secInt = Int(sec)
            if secInt > 2 && secInt % 4 == 0 && secInt != lastSaveTick, let vid = self.currentVideo?.videoId {
                lastSaveTick = secInt
                self.savePosition(videoId: vid, seconds: sec)
            }
            self.updateNowPlaying()
        }
        endObserver = NotificationCenter.default.addObserver(
            forName: .AVPlayerItemDidPlayToEndTime,
            object: nil,
            queue: .main
        ) { [weak self] note in
            guard let self, note.object as? AVPlayerItem === self.player.currentItem else { return }
            if self.isLooping {
                self.player.seek(to: .zero)
                self.player.play()
            } else {
                if let vid = self.currentVideo?.videoId { self.clearPosition(videoId: vid) }
                self.onVideoEnded?()
            }
        }
    }

    func load(video: VideoItem, sponsorEnabled: Bool = true, resume: Bool = true) {
        currentVideo = video
        resolved = nil
        selectedQuality = nil
        errorMessage = nil
        sponsorSegments = []
        skippedIds.removeAll()
        isLoading = true
        currentTime = 0
        duration = 0

        Task {
            async let resTask = StreamService.resolve(videoId: video.videoId)
            async let sbTask: [SponsorSegment] = sponsorEnabled ? CompanionAPIs.fetchSponsorSegments(videoId: video.videoId) : []
            let (res, segs) = await (resTask, sbTask)

            await MainActor.run {
                self.sponsorSegments = segs
                guard let res else {
                    self.isLoading = false
                    self.errorMessage = "Couldn't resolve playable stream for this video."
                    self.showToast("Couldn't play this video")
                    return
                }
                self.resolved = res
                self.selectedQuality = res.defaultOption
                let startAt = resume ? self.savedPosition(videoId: video.videoId) : 0
                self.prepare(option: res.defaultOption, seekTo: startAt)
            }
        }
    }

    func playOffline(url: URL, title: String, channel: String, videoId: String) {
        currentVideo = VideoItem(videoId: videoId, title: title, channelName: channel)
        errorMessage = nil
        isLoading = false
        let item = AVPlayerItem(url: url)
        player.replaceCurrentItem(with: item)
        player.play()
        player.rate = playbackRate
        isPlaying = true
        updateNowPlaying()
    }

    func switchQuality(to option: StreamOption) {
        let keepPos = currentTime
        selectedQuality = option
        prepare(option: option, seekTo: keepPos)
        showToast("Switched to \(option.label)")
    }

    private func prepare(option: StreamOption, seekTo: Double) {
        guard let url = URL(string: option.url) else {
            isLoading = false
            errorMessage = "Invalid stream URL"
            return
        }
        let headers = StreamService.headers(for: url)
        let asset = AVURLAsset(url: url, options: headers.isEmpty ? nil : ["AVURLAssetHTTPHeaderFieldsKey": headers])
        let item = AVPlayerItem(asset: asset)
        player.replaceCurrentItem(with: item)
        player.isMuted = isMuted
        if seekTo > 2 {
            player.seek(to: CMTime(seconds: seekTo, preferredTimescale: 600), toleranceBefore: .zero, toleranceAfter: .zero)
        }
        player.play()
        player.rate = playbackRate
        isLoading = false
        isPlaying = true
        updateNowPlaying()
    }

    func play() { player.play(); player.rate = playbackRate; isPlaying = true }
    func pause() { player.pause(); isPlaying = false }
    func togglePlayPause() { isPlaying ? pause() : play() }
    func toggleMute() { isMuted.toggle(); player.isMuted = isMuted }
    func setRate(_ rate: Float) {
        playbackRate = rate
        if isPlaying { player.rate = rate }
    }
    func seek(to seconds: Double) {
        let clamped = max(0, duration > 0 ? min(seconds, duration) : seconds)
        player.seek(to: CMTime(seconds: clamped, preferredTimescale: 600))
        currentTime = clamped
    }
    func skip(by delta: Double) { seek(to: currentTime + delta) }

    func stop() {
        player.pause()
        player.replaceCurrentItem(with: nil)
        currentVideo = nil
        resolved = nil
        isPlaying = false
        MPNowPlayingInfoCenter.default().nowPlayingInfo = nil
    }

    func setSleepTimer(minutes: Int?) {
        sleepTimer?.invalidate()
        sleepTimer = nil
        guard let minutes, minutes > 0 else { sleepEndDate = nil; return }
        let target = Date().addingTimeInterval(Double(minutes * 60))
        sleepEndDate = target
        sleepTimer = Timer.scheduledTimer(withTimeInterval: Double(minutes * 60), repeats: false) { [weak self] _ in
            self?.pause()
            self?.sleepEndDate = nil
            self?.showToast("Sleep timer paused playback")
        }
        showToast("Sleep timer set for \(minutes) min")
    }

    func showToast(_ msg: String) {
        DispatchQueue.main.async {
            self.statusToast = msg
            DispatchQueue.main.asyncAfter(deadline: .now() + 3.5) {
                if self.statusToast == msg { self.statusToast = nil }
            }
        }
    }

    private func checkSponsorBlock(at sec: Double) {
        guard !sponsorSegments.isEmpty else { return }
        for seg in sponsorSegments where !skippedIds.contains(seg.id) {
            if sec >= seg.startSeconds && sec < seg.endSeconds - 0.5 {
                skippedIds.insert(seg.id)
                seek(to: seg.endSeconds)
                let saved = max(0, Int(seg.endSeconds - seg.startSeconds))
                AppState.shared.recordSponsorSkip(seconds: saved)
                showToast("Skipped \(seg.category) (\(saved)s)")
                break
            }
        }
    }

    private func updateNowPlaying() {
        guard let v = currentVideo else { return }
        MPNowPlayingInfoCenter.default().nowPlayingInfo = [
            MPMediaItemPropertyTitle: v.title,
            MPMediaItemPropertyArtist: v.channelName,
            MPNowPlayingInfoPropertyElapsedPlaybackTime: currentTime,
            MPMediaItemPropertyPlaybackDuration: duration,
            MPNowPlayingInfoPropertyPlaybackRate: isPlaying ? Double(playbackRate) : 0.0,
        ]
    }

    // MARK: - Resume Position Persistence
    private func savedPosition(videoId: String) -> Double {
        let map = UserDefaults.standard.dictionary(forKey: positionsKey) as? [String: Double] ?? [:]
        return map[videoId] ?? 0
    }
    private func savePosition(videoId: String, seconds: Double) {
        var map = UserDefaults.standard.dictionary(forKey: positionsKey) as? [String: Double] ?? [:]
        map[videoId] = seconds
        if map.count > 120 {
            for k in Array(map.keys.prefix(20)) { map.removeValue(forKey: k) }
        }
        UserDefaults.standard.set(map, forKey: positionsKey)
    }
    private func clearPosition(videoId: String) {
        var map = UserDefaults.standard.dictionary(forKey: positionsKey) as? [String: Double] ?? [:]
        map.removeValue(forKey: videoId)
        UserDefaults.standard.set(map, forKey: positionsKey)
    }
}
