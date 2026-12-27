import Foundation

struct VideoItem: Identifiable, Hashable {
    var id: String { videoId }
    let videoId: String
    var title: String
    let channelName: String
    let channelId: String?
    let viewCountText: String?
    let publishedText: String?
    let durationText: String?
    var thumbnailURL: String?
    let channelAvatarURL: String?
    let isLive: Bool
    let isShort: Bool
    let isMembersOnly: Bool
    let isAgeRestricted: Bool
    let feedbackToken: String?

    init(
        videoId: String,
        title: String,
        channelName: String = "",
        channelId: String? = nil,
        viewCountText: String? = nil,
        publishedText: String? = nil,
        durationText: String? = nil,
        thumbnailURL: String? = nil,
        channelAvatarURL: String? = nil,
        isLive: Bool = false,
        isShort: Bool = false,
        isMembersOnly: Bool = false,
        isAgeRestricted: Bool = false,
        feedbackToken: String? = nil
    ) {
        self.videoId = videoId
        self.title = title
        self.channelName = channelName
        self.channelId = channelId
        self.viewCountText = viewCountText
        self.publishedText = publishedText
        self.durationText = durationText
        self.thumbnailURL = thumbnailURL ?? "https://i.ytimg.com/vi/\(videoId)/hqdefault.jpg"
        self.channelAvatarURL = channelAvatarURL
        self.isLive = isLive
        self.isShort = isShort
        self.isMembersOnly = isMembersOnly
        self.isAgeRestricted = isAgeRestricted
        self.feedbackToken = feedbackToken
    }
}

struct FeedChip: Identifiable, Hashable {
    var id: String { "\(title)|\(token ?? "")" }
    let title: String
    let token: String?
    let selected: Bool
}

struct AccountInfo: Equatable {
    let name: String
    let handle: String?
    let photoURL: String?
}

struct CommentItem: Identifiable, Hashable {
    let id: String
    let author: String
    let avatarURL: String?
    let text: String
    let likeCount: String?
    let publishedText: String?
}

struct WatchDetails {
    let title: String
    let channelName: String
    let channelId: String?
    let channelAvatarURL: String?
    let subscriberCount: String?
    let viewCountText: String?
    let dateText: String?
    let description: String
    let likeCountText: String?
    let isLiked: Bool
    let isSubscribed: Bool
    let subscribeParams: String?
    let related: [VideoItem]
    let commentsToken: String?
}

struct StreamOption: Identifiable, Hashable {
    let id: String
    let label: String
    let height: Int
    let url: String
    let audioURL: String?
    let isMuxed: Bool
    let isHLS: Bool
    let mime: String
    let bitrate: Int64
}

struct ResolvedPlayback {
    let videoId: String
    let title: String
    let author: String
    let durationSeconds: Double
    let isLive: Bool
    let isHLS: Bool
    let hlsURL: String?
    let qualities: [StreamOption]
    let defaultOption: StreamOption
    let clientUsed: String
    let isAgeRestricted: Bool
}

struct SponsorSegment: Identifiable, Hashable {
    let id: String
    let category: String
    let startSeconds: Double
    let endSeconds: Double
}

struct DislikeCounts {
    let likes: Int
    let dislikes: Int
    let rating: Double
}

struct LyricWord: Hashable {
    let text: String
    let startMs: Int64
    let endMs: Int64
}

struct LyricLine: Identifiable, Hashable {
    let id: Int
    let timeMs: Int64
    var endMs: Int64
    let text: String
    let words: [LyricWord]?
}

struct LyricsData {
    let lines: [LyricLine]
    let synced: Bool

    func indexAt(posMs: Int64) -> Int {
        var lo = 0
        var hi = lines.count - 1
        var ans = -1
        while lo <= hi {
            let mid = (lo + hi) >> 1
            if lines[mid].timeMs <= posMs {
                ans = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        return ans
    }
}

struct AudioFxState: Codable, Equatable {
    var enabled: Bool = false
    var eq: [Float] = Array(repeating: 0, count: 10)
    var bass: Float = 0
    var width: Float = 1
    var reverbMix: Float = 0
    var reverbRoom: Float = 0.5
    var reverbDamp: Float = 0.5
    var pan8DEnabled: Bool = false
    var pan8DPeriod: Float = 8
    var pan8DDepth: Float = 1
    var normalizeEnabled: Bool = false
    var normalizeTargetDb: Float = -16

    static let presets: [(String, AudioFxState)] = [
        ("Flat", AudioFxState()),
        ("Bass Boost", AudioFxState(enabled: true, eq: [6, 5, 3, 1, 0, 0, 1, 2, 2, 1], bass: 7)),
        ("Lofi Chill", AudioFxState(enabled: true, eq: [2, 2, 1, 0, -1, -2, -3, -4, -5, -6], bass: 3, width: 1.15, reverbMix: 0.22, reverbRoom: 0.6, reverbDamp: 0.7)),
        ("Slowed + Reverb", AudioFxState(enabled: true, eq: [3, 2, 1, 0, 0, -1, -1, -2, -2, -2], bass: 2, width: 1.25, reverbMix: 0.36, reverbRoom: 0.82, reverbDamp: 0.45)),
        ("Nightcore", AudioFxState(enabled: true, eq: [1, 1, 0, 0, 1, 2, 3, 4, 4, 3], bass: 2, width: 1.15)),
        ("8D Audio", AudioFxState(enabled: true, width: 1.35, reverbMix: 0.24, reverbRoom: 0.72, reverbDamp: 0.4, pan8DEnabled: true, pan8DPeriod: 8, pan8DDepth: 1)),
        ("Vocal Boost", AudioFxState(enabled: true, eq: [-2, -2, -1, 1, 4, 5, 4, 2, 1, 0], normalizeEnabled: true)),
    ]
}

struct DownloadItem: Identifiable, Codable, Equatable {
    let id: String
    let videoId: String
    let title: String
    let channelName: String
    let qualityLabel: String
    let thumbnailURL: String?
    var progress: Double
    var status: String // "downloading" | "done" | "failed"
    var localFileName: String?
    var createdAt: Date
}
