import Foundation

/// Resolves playable streams through SparkyTube's native LazyLuno C++ engine.
/// Prefers AVPlayer-native HLS or muxed H.264 MP4 streams so video+audio stay synced cleanly on iPadOS.
enum StreamService {
    static func resolve(videoId: String, clients: String = "") async -> ResolvedPlayback? {
        await withCheckedContinuation { cont in
            DispatchQueue.global(qos: .userInitiated).async {
                let cookie = InnerTubeClient.shared.cookieString
                let visitor = InnerTubeClient.shared.visitorData
                guard let obj = CoreEngine.shared.resolveLazyLunoJSON(
                    videoId: videoId,
                    cookie: cookie,
                    clients: clients,
                    visitorData: visitor
                ) else {
                    LogStore.shared.w("Stream", "LazyLuno returned nil for \(videoId)")
                    cont.resume(returning: nil)
                    return
                }
                guard (obj["ok"] as? Bool) == true else {
                    let err = (obj["error"] as? String) ?? "unknown error"
                    LogStore.shared.w("Stream", "LazyLuno failed (\(videoId)): \(err)")
                    cont.resume(returning: nil)
                    return
                }

                let title = (obj["title"] as? String) ?? ""
                let author = (obj["author"] as? String) ?? ""
                let durMs = (obj["durationMs"] as? NSNumber)?.doubleValue ?? 0
                let isLive = (obj["live"] as? Bool) ?? false
                let isAge = (obj["age"] as? Bool) ?? false
                let clientUsed = (obj["client"] as? String) ?? "UNKNOWN"
                let hls = obj["hls"] as? String

                var options: [StreamOption] = []
                let rawStreams = (obj["streams"] as? [[String: Any]]) ?? []

                // AVPlayer plays HLS natively with full adaptive quality switching (best for live & high res)
                if let hls, !hls.isEmpty {
                    options.append(StreamOption(
                        id: "hls_auto",
                        label: isLive ? "LIVE (Auto)" : "Auto (HLS)",
                        height: isLive ? 1080 : 720,
                        url: hls,
                        audioURL: nil,
                        isMuxed: true,
                        isHLS: true,
                        mime: "application/x-mpegURL",
                        bitrate: 0
                    ))
                }

                // Prefer H.264/MP4 muxed streams (AVPlayer decodes H.264+AAC hardware natively)
                let muxed = rawStreams.filter { ($0["kind"] as? String) == "muxed" }
                for s in muxed {
                    guard let url = s["url"] as? String, !url.isEmpty else { continue }
                    let h = (s["h"] as? Int) ?? 0
                    let mime = (s["mime"] as? String) ?? "video/mp4"
                    let label = h > 0 ? labelForHeight(h) : ((s["q"] as? String) ?? "Standard")
                    options.append(StreamOption(
                        id: "mux_\(h)_\(options.count)",
                        label: label,
                        height: h,
                        url: url,
                        audioURL: nil,
                        isMuxed: true,
                        isHLS: false,
                        mime: mime,
                        bitrate: (s["bitrate"] as? NSNumber)?.int64Value ?? 0
                    ))
                }

                // Fallback: adaptive MP4 video streams paired with best AAC/M4A audio if no muxed/HLS exists
                if options.isEmpty {
                    let audios = rawStreams.filter {
                        ($0["kind"] as? String) == "audio" && (($0["mime"] as? String)?.contains("mp4") == true)
                    }.sorted {
                        (($0["bitrate"] as? NSNumber)?.int64Value ?? 0) > (($1["bitrate"] as? NSNumber)?.int64Value ?? 0)
                    }
                    let bestAudio = audios.first?["url"] as? String
                    let videos = rawStreams.filter {
                        ($0["kind"] as? String) == "video" && (($0["mime"] as? String)?.contains("mp4") == true)
                    }
                    for v in videos {
                        guard let url = v["url"] as? String, !url.isEmpty else { continue }
                        let h = (v["h"] as? Int) ?? 0
                        options.append(StreamOption(
                            id: "adp_\(h)_\(options.count)",
                            label: labelForHeight(h),
                            height: h,
                            url: url,
                            audioURL: bestAudio,
                            isMuxed: false,
                            isHLS: false,
                            mime: (v["mime"] as? String) ?? "video/mp4",
                            bitrate: (v["bitrate"] as? NSNumber)?.int64Value ?? 0
                        ))
                    }
                }

                guard let def = options.first(where: { $0.isHLS && isLive })
                    ?? options.first(where: { $0.isMuxed && !$0.isHLS && $0.height >= 360 })
                    ?? options.first else {
                    LogStore.shared.w("Stream", "No AVPlayer-compatible streams for \(videoId)")
                    cont.resume(returning: nil)
                    return
                }

                LogStore.shared.i("Stream", "ok \(videoId) client=\(clientUsed) options=\(options.count) default=\(def.label)")
                cont.resume(returning: ResolvedPlayback(
                    videoId: videoId,
                    title: title,
                    author: author,
                    durationSeconds: durMs / 1000.0,
                    isLive: isLive,
                    isHLS: def.isHLS,
                    hlsURL: hls,
                    qualities: options.sorted { ($0.isHLS ? 9999 : $0.height) > ($1.isHLS ? 9999 : $1.height) },
                    defaultOption: def,
                    clientUsed: clientUsed,
                    isAgeRestricted: isAge
                ))
            }
        }
    }

    static func labelForHeight(_ h: Int) -> String {
        switch h {
        case 2160...: return "4K (2160p)"
        case 1440..<2160: return "2K (1440p)"
        default: return h > 0 ? "\(h)p" : "Auto"
        }
    }

    /// Matching User-Agent header tied to the googlevideo `c=` client param so AVPlayer doesn't get HTTP 403.
    static func headers(for url: URL) -> [String: String] {
        guard let host = url.host, host.hasSuffix("googlevideo.com"),
              let comps = URLComponents(url: url, resolvingAgainstBaseURL: false),
              let c = comps.queryItems?.first(where: { $0.name == "c" })?.value else {
            return [:]
        }
        let ua: String
        switch c {
        case "ANDROID":
            ua = "com.google.android.youtube/21.26.364 (Linux; U; Android 11) gzip"
        case "VISIONOS":
            ua = "com.google.visionos.youtube/1.04(RealityDevice17,1; U; CPU visionOS 26_6_0 like Mac OS X; US)"
        case "ANDROID_VR":
            ua = "com.google.android.apps.youtube.vr.oculus/1.65.10 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip"
        case "IOS":
            ua = "com.google.ios.youtube/21.26.4 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)"
        case "TVHTML5", "TVHTML5_SIMPLY", "TVHTML5_SIMPLY_EMBEDDED_PLAYER":
            ua = "Mozilla/5.0 (ChromiumStylePlatform) Cobalt/25.lts.30.1034943-gold (unlike Gecko), Unknown_TV_Unknown_0/Unknown (Unknown, Unknown)"
        default:
            ua = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.6 Safari/605.1.15"
        }
        return ["User-Agent": ua]
    }
}
