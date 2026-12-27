import Foundation
import CryptoKit

/// Native Swift client for YouTube's WEB InnerTube API, matching SparkyTube Android's InnerTubeClient.kt.
final class InnerTubeClient {
    static let shared = InnerTubeClient()

    private let origin = "https://www.youtube.com"
    private let baseURL = "https://www.youtube.com/youtubei/v1"
    private let apiKey = "AIzaSyAO_FJ2SlqU8Q4STEHLGCilw_Y9_11qcW8"
    private let fallbackVersion = "2.20261201.00.00"
    private let ua = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.6 Safari/605.1.15"

    private let session: URLSession = {
        let cfg = URLSessionConfiguration.default
        cfg.timeoutIntervalForRequest = 12
        cfg.timeoutIntervalForResource = 20
        cfg.httpMaximumConnectionsPerHost = 12
        return URLSession(configuration: cfg)
    }()

    static let trendingToken = "__sparky_trending__"
    static let subscribedToken = "__sparky_subscribed__"

    // MARK: - Session helpers
    var cookieString: String { KeychainStore.get("yt_cookie") ?? "" }
    var visitorData: String { KeychainStore.get("yt_visitor") ?? "" }
    var dataSyncId: String? { KeychainStore.get("yt_datasync") }
    var authUser: String { KeychainStore.get("yt_authuser") ?? "0" }
    var clientVersion: String { KeychainStore.get("yt_client_ver") ?? fallbackVersion }

    var isLoggedIn: Bool {
        let ck = cookieString
        return ck.contains("SAPISID=") || ck.contains("__Secure-3PAPISID=")
    }

    func saveSession(cookie: String, visitorData: String? = nil, dataSyncId: String? = nil, authUser: String? = nil) {
        KeychainStore.set(cookie, forKey: "yt_cookie")
        if let v = visitorData, !v.isEmpty { KeychainStore.set(v, forKey: "yt_visitor") }
        if let d = dataSyncId, !d.isEmpty { KeychainStore.set(d, forKey: "yt_datasync") }
        if let a = authUser, !a.isEmpty { KeychainStore.set(a, forKey: "yt_authuser") }
    }

    func clearSession() {
        ["yt_cookie", "yt_visitor", "yt_datasync", "yt_authuser"].forEach { KeychainStore.remove($0) }
    }

    private func sapisidHash(from cookie: String) -> String? {
        func value(_ name: String) -> String? {
            for part in cookie.split(separator: ";") {
                let p = part.trimmingCharacters(in: .whitespaces)
                if p.hasPrefix("\(name)=") {
                    return String(p.dropFirst(name.count + 1))
                }
            }
            return nil
        }
        guard let sid = value("SAPISID") ?? value("__Secure-3PAPISID") else { return nil }
        let ts = Int(Date().timeIntervalSince1970)
        let raw = "\(ts) \(sid) \(origin)"
        let digest = Insecure.SHA1.hash(data: Data(raw.utf8))
        let hex = digest.map { String(format: "%02x", $0) }.joined()
        return "SAPISIDHASH \(ts)_\(hex)"
    }

    private func post(_ endpoint: String, body: [String: Any]) async throws -> [String: Any] {
        guard let url = URL(string: "\(baseURL)/\(endpoint)?key=\(apiKey)&prettyPrint=false") else {
            throw URLError(.badURL)
        }
        var ctx: [String: Any] = [
            "client": [
                "clientName": "WEB",
                "clientVersion": clientVersion,
                "hl": Locale.current.language.languageCode?.identifier ?? "en",
                "gl": Locale.current.region?.identifier ?? "US",
                "utcOffsetMinutes": TimeZone.current.secondsFromGMT() / 60,
            ]
        ]
        if !visitorData.isEmpty {
            var cl = ctx["client"] as? [String: Any] ?? [:]
            cl["visitorData"] = visitorData
            ctx["client"] = cl
        }
        if let ds = dataSyncId, !ds.isEmpty {
            ctx["user"] = ["onBehalfOfUser": ds.components(separatedBy: "||").first ?? ds]
        }

        var payload = body
        payload["context"] = ctx

        var req = URLRequest(url: url)
        req.httpMethod = "POST"
        req.setValue("application/json", forHTTPHeaderField: "Content-Type")
        req.setValue(ua, forHTTPHeaderField: "User-Agent")
        req.setValue(origin, forHTTPHeaderField: "Origin")
        req.setValue("\(origin)/", forHTTPHeaderField: "Referer")
        req.setValue("1", forHTTPHeaderField: "X-YouTube-Client-Name")
        req.setValue(clientVersion, forHTTPHeaderField: "X-YouTube-Client-Version")
        req.setValue(authUser, forHTTPHeaderField: "X-Goog-AuthUser")
        if !visitorData.isEmpty { req.setValue(visitorData, forHTTPHeaderField: "X-Goog-Visitor-Id") }
        let ck = cookieString
        if !ck.isEmpty {
            req.setValue(ck, forHTTPHeaderField: "Cookie")
            if let auth = sapisidHash(from: ck) {
                req.setValue(auth, forHTTPHeaderField: "Authorization")
            }
        }
        req.httpBody = try JSONSerialization.data(withJSONObject: payload)

        let (data, resp) = try await session.data(for: req)
        let code = (resp as? HTTPURLResponse)?.statusCode ?? 0
        guard (200..<300).contains(code) else {
            LogStore.shared.w("InnerTube", "\(endpoint) HTTP \(code)")
            throw URLError(.badServerResponse)
        }
        return (try JSONSerialization.jsonObject(with: data) as? [String: Any]) ?? [:]
    }

    // MARK: - Public Endpoints
    struct FeedResponse {
        let items: [VideoItem]
        let chips: [FeedChip]
        let continuation: String?
    }

    func fetchHomeFeed(continuation: String? = nil) async -> FeedResponse {
        do {
            let root: [String: Any]
            if let tok = continuation, tok == Self.trendingToken {
                return await fetchTrending()
            } else if let tok = continuation, tok == Self.subscribedToken {
                root = try await post("browse", body: ["browseId": "FEsubscriptions"])
            } else if let tok = continuation, !tok.isEmpty {
                root = try await post("browse", body: ["continuation": tok])
            } else {
                root = try await post("browse", body: ["browseId": "FEwhat_to_watch"])
            }
            let items = parseVideos(from: root)
            let chips = parseChips(from: root)
            let next = findContinuation(in: root)
            LogStore.shared.d("InnerTube", "feed: \(items.count) items, \(chips.count) chips")
            return FeedResponse(items: items, chips: chips, continuation: next)
        } catch {
            LogStore.shared.w("InnerTube", "feed error: \(error.localizedDescription)")
            return FeedResponse(items: [], chips: [], continuation: nil)
        }
    }

    func fetchTrending() async -> FeedResponse {
        do {
            let root = try await post("search", body: ["query": "trending"])
            return FeedResponse(items: parseVideos(from: root), chips: [], continuation: findContinuation(in: root))
        } catch {
            return FeedResponse(items: [], chips: [], continuation: nil)
        }
    }

    func fetchSubscriptions() async -> [VideoItem] {
        do {
            let root = try await post("browse", body: ["browseId": "FEsubscriptions"])
            return parseVideos(from: root)
        } catch {
            return []
        }
    }

    func fetchHistory() async -> [VideoItem] {
        do {
            let root = try await post("browse", body: ["browseId": "FEhistory"])
            return parseVideos(from: root)
        } catch {
            return []
        }
    }

    func fetchShorts() async -> [VideoItem] {
        do {
            let root = try await post("search", body: ["query": "#shorts"])
            return parseVideos(from: root).map { item in
                VideoItem(
                    videoId: item.videoId,
                    title: item.title,
                    channelName: item.channelName,
                    channelId: item.channelId,
                    viewCountText: item.viewCountText,
                    publishedText: item.publishedText,
                    durationText: item.durationText,
                    thumbnailURL: item.thumbnailURL,
                    channelAvatarURL: item.channelAvatarURL,
                    isLive: item.isLive,
                    isShort: true,
                    isMembersOnly: item.isMembersOnly,
                    isAgeRestricted: item.isAgeRestricted,
                    feedbackToken: item.feedbackToken
                )
            }
        } catch {
            return []
        }
    }

    func search(query: String, continuation: String? = nil) async -> FeedResponse {
        do {
            let body: [String: Any] = continuation != nil ? ["continuation": continuation!] : ["query": query]
            let root = try await post("search", body: body)
            return FeedResponse(items: parseVideos(from: root), chips: [], continuation: findContinuation(in: root))
        } catch {
            return FeedResponse(items: [], chips: [], continuation: nil)
        }
    }

    func fetchSuggestions(query: String) async -> [String] {
        guard !query.trimmingCharacters(in: .whitespaces).isEmpty,
              let encoded = query.addingPercentEncoding(withAllowedCharacters: .urlQueryAllowed),
              let url = URL(string: "https://suggestqueries-clients6.youtube.com/complete/search?client=youtube&ds=yt&q=\(encoded)") else {
            return []
        }
        do {
            let (data, _) = try await session.data(from: url)
            guard let raw = String(data: data, encoding: .utf8),
                  let start = raw.firstIndex(of: "("),
                  let end = raw.lastIndex(of: ")") else { return [] }
            let jsonStr = String(raw[raw.index(after: start)..<end])
            guard let jd = jsonStr.data(using: .utf8),
                  let arr = try JSONSerialization.jsonObject(with: jd) as? [Any],
                  arr.count > 1,
                  let list = arr[1] as? [[Any]] else { return [] }
            return list.compactMap { $0.first as? String }
        } catch {
            return []
        }
    }

    func fetchWatch(videoId: String) async -> WatchDetails? {
        do {
            let root = try await post("next", body: ["videoId": videoId])
            var title = ""
            var channel = ""
            var channelId: String?
            var avatar: String?
            var subs: String?
            var views: String?
            var dateText: String?
            var desc = ""
            var likes: String?
            var isLiked = false
            var isSubscribed = false
            var subParams: String?

            if let primary = findDict(key: "videoPrimaryInfoRenderer", in: root) {
                title = textOf(primary["title"])
                views = textOf((primary["viewCount"] as? [String: Any])?["videoViewCountRenderer"].flatMap { ($0 as? [String: Any])?["viewCount"] })
                dateText = textOf(primary["dateText"])
                if let btn = findDict(key: "segmentedLikeDislikeButtonViewModel", in: primary) {
                    likes = textOf(findDict(key: "likeButtonViewModel", in: btn)?["title"])
                }
            }
            if let secondary = findDict(key: "videoSecondaryInfoRenderer", in: root) {
                desc = textOf(secondary["attributedDescription"])
                if let owner = (secondary["owner"] as? [String: Any])?["videoOwnerRenderer"] as? [String: Any] {
                    channel = textOf(owner["title"])
                    avatar = lastThumb(owner["thumbnail"])
                    subs = textOf(owner["subscriberCountText"])
                    channelId = ((owner["navigationEndpoint"] as? [String: Any])?["browseEndpoint"] as? [String: Any])?["browseId"] as? String
                }
                if let sb = findDict(key: "subscribeButtonRenderer", in: secondary) {
                    isSubscribed = (sb["subscribed"] as? Bool) ?? false
                    subParams = ((sb["onSubscribeEndpoints"] as? [[String: Any]])?.first?["subscribeEndpoint"] as? [String: Any])?["params"] as? String
                }
            }
            if let rawLike = findDict(key: "likeButtonRenderer", in: root) {
                isLiked = (rawLike["likeStatus"] as? String) == "LIKE"
            }

            let related = parseVideos(from: root).filter { $0.videoId != videoId }
            let commentsToken = findCommentsContinuation(in: root)
            return WatchDetails(
                title: title,
                channelName: channel,
                channelId: channelId,
                channelAvatarURL: avatar,
                subscriberCount: subs,
                viewCountText: views,
                dateText: dateText,
                description: desc,
                likeCountText: likes,
                isLiked: isLiked,
                isSubscribed: isSubscribed,
                subscribeParams: subParams,
                related: related,
                commentsToken: commentsToken
            )
        } catch {
            LogStore.shared.w("InnerTube", "watch error: \(error.localizedDescription)")
            return nil
        }
    }

    func fetchComments(token: String) async -> ([CommentItem], String?) {
        do {
            let root = try await post("next", body: ["continuation": token])
            var out: [CommentItem] = []
            collectDicts(key: "commentViewModel", in: root) { dict in
                let author = (dict["authorText"] as? String) ?? ""
                let cid = (dict["commentId"] as? String) ?? UUID().uuidString
                out.append(CommentItem(
                    id: cid,
                    author: author,
                    avatarURL: nil,
                    text: "",
                    likeCount: dict["likeCount"] as? String,
                    publishedText: dict["publishedTime"] as? String
                ))
            }
            if out.isEmpty {
                collectDicts(key: "commentRenderer", in: root) { dict in
                    let cid = (dict["commentId"] as? String) ?? UUID().uuidString
                    let author = textOf(dict["authorText"])
                    let text = textOf(dict["contentText"])
                    if !text.isEmpty {
                        out.append(CommentItem(
                            id: cid,
                            author: author,
                            avatarURL: lastThumb(dict["authorThumbnail"]),
                            text: text,
                            likeCount: textOf(dict["voteCount"]),
                            publishedText: textOf(dict["publishedTimeText"])
                        ))
                    }
                }
            }
            return (out, findContinuation(in: root))
        } catch {
            return ([], nil)
        }
    }

    func sendNotInterested(token: String) async -> Bool {
        do {
            _ = try await post("feedback", body: ["feedbackTokens": [token]])
            return true
        } catch {
            return false
        }
    }

    func setLike(videoId: String, liked: Bool) async -> Bool {
        do {
            _ = try await post(liked ? "like/like" : "like/removelike", body: ["target": ["videoId": videoId]])
            return true
        } catch {
            return false
        }
    }

    func setSubscribe(channelId: String, subscribe: Bool) async -> Bool {
        do {
            _ = try await post(subscribe ? "subscription/subscribe" : "subscription/unsubscribe", body: ["channelIds": [channelId]])
            return true
        } catch {
            return false
        }
    }

    func fetchAccountInfo() async -> AccountInfo? {
        guard isLoggedIn else { return nil }
        do {
            let root = try await post("account/account_menu", body: [:])
            guard let header = findDict(key: "activeAccountHeaderRenderer", in: root) else { return nil }
            return AccountInfo(
                name: textOf(header["accountName"]),
                handle: textOf(header["channelHandle"]),
                photoURL: lastThumb(header["accountPhoto"])
            )
        } catch {
            return nil
        }
    }

    // MARK: - Recursive JSON Parsers
    private func parseVideos(from root: Any) -> [VideoItem] {
        var seen = Set<String>()
        var out: [VideoItem] = []

        collectDicts(key: "videoRenderer", in: root) { d in
            if let item = makeVideoItem(from: d, isCompact: false), seen.insert(item.videoId).inserted {
                out.append(item)
            }
        }
        collectDicts(key: "compactVideoRenderer", in: root) { d in
            if let item = makeVideoItem(from: d, isCompact: true), seen.insert(item.videoId).inserted {
                out.append(item)
            }
        }
        collectDicts(key: "richItemRenderer", in: root) { d in
            if let vr = (d["content"] as? [String: Any])?["videoRenderer"] as? [String: Any],
               let item = makeVideoItem(from: vr, isCompact: false),
               seen.insert(item.videoId).inserted {
                out.append(item)
            }
        }
        return out
    }

    private func makeVideoItem(from d: [String: Any], isCompact: Bool) -> VideoItem? {
        guard let vid = d["videoId"] as? String, !vid.isEmpty else { return nil }
        let title = textOf(d["title"])
        guard !title.isEmpty else { return nil }
        let channel = textOf(d["ownerText"] ?? d["longBylineText"] ?? d["shortBylineText"])
        let channelId = findChannelId(in: d["ownerText"] ?? d["longBylineText"] ?? d["shortBylineText"] ?? [:])
        let views = textOf(d["shortViewCountText"] ?? d["viewCountText"])
        let pub = textOf(d["publishedTimeText"])
        let dur = textOf(d["lengthText"])
        let thumb = lastThumb(d["thumbnail"]) ?? "https://i.ytimg.com/vi/\(vid)/hqdefault.jpg"
        let avatar = lastThumb((d["channelThumbnailSupportedRenderers"] as? [String: Any])?["channelThumbnailWithLinkRenderer"].flatMap { ($0 as? [String: Any])?["thumbnail"] })
        let badges = (d["badges"] as? [[String: Any]]) ?? []
        let badgeBlob = badges.compactMap { (($0["metadataBadgeRenderer"] as? [String: Any])?["label"] as? String)?.lowercased() }.joined(separator: " ")
        let isLive = dur.isEmpty && (badgeBlob.contains("live") || views.lowercased().contains("watching"))
        let isMembers = badgeBlob.contains("members")
        let isAge = badgeBlob.contains("18+") || badgeBlob.contains("age")
        let fbToken = findFeedbackToken(in: d["menu"])
        return VideoItem(
            videoId: vid,
            title: title,
            channelName: channel,
            channelId: channelId,
            viewCountText: views.isEmpty ? nil : views,
            publishedText: pub.isEmpty ? nil : pub,
            durationText: dur.isEmpty ? nil : dur,
            thumbnailURL: thumb,
            channelAvatarURL: avatar,
            isLive: isLive,
            isShort: false,
            isMembersOnly: isMembers,
            isAgeRestricted: isAge,
            feedbackToken: fbToken
        )
    }

    private func parseChips(from root: Any) -> [FeedChip] {
        var out: [FeedChip] = []
        collectDicts(key: "chipCloudChipRenderer", in: root) { d in
            let title = textOf(d["text"])
            guard !title.isEmpty else { return }
            let token = ((d["navigationEndpoint"] as? [String: Any])?["continuationCommand"] as? [String: Any])?["token"] as? String
            let selected = (d["isSelected"] as? Bool) ?? false
            out.append(FeedChip(title: title, token: token, selected: selected))
        }
        return out
    }

    private func findContinuation(in root: Any) -> String? {
        var found: String?
        collectDicts(key: "continuationCommand", in: root) { d in
            if found == nil, let t = d["token"] as? String, !t.isEmpty { found = t }
        }
        return found
    }

    private func findCommentsContinuation(in root: Any) -> String? {
        var token: String?
        collectDicts(key: "itemSectionRenderer", in: root) { d in
            let secId = d["sectionIdentifier"] as? String ?? ""
            if secId.contains("comment"), token == nil {
                token = findContinuation(in: d)
            }
        }
        return token
    }

    private func findChannelId(in node: Any) -> String? {
        if let d = node as? [String: Any] {
            if let bid = d["browseId"] as? String, bid.hasPrefix("UC") { return bid }
            if let cid = d["channelId"] as? String, cid.hasPrefix("UC") { return cid }
            for v in d.values {
                if let f = findChannelId(in: v) { return f }
            }
        } else if let a = node as? [Any] {
            for v in a {
                if let f = findChannelId(in: v) { return f }
            }
        }
        return nil
    }

    private func findFeedbackToken(in node: Any?) -> String? {
        guard let node else { return nil }
        var found: String?
        collectDicts(key: "feedbackEndpoint", in: node) { d in
            if found == nil, let t = d["feedbackToken"] as? String, !t.isEmpty {
                found = t
            }
        }
        return found
    }

    private func findDict(key: String, in node: Any) -> [String: Any]? {
        if let d = node as? [String: Any] {
            if let match = d[key] as? [String: Any] { return match }
            for v in d.values {
                if let f = findDict(key: key, in: v) { return f }
            }
        } else if let a = node as? [Any] {
            for v in a {
                if let f = findDict(key: key, in: v) { return f }
            }
        }
        return nil
    }

    private func collectDicts(key: String, in node: Any, handler: ([String: Any]) -> Void) {
        if let d = node as? [String: Any] {
            if let match = d[key] as? [String: Any] {
                handler(match)
            }
            for (k, v) in d where k != key {
                collectDicts(key: key, in: v, handler: handler)
            }
        } else if let a = node as? [Any] {
            for v in a {
                collectDicts(key: key, in: v, handler: handler)
            }
        }
    }

    private func textOf(_ node: Any?) -> String {
        guard let node else { return "" }
        if let s = node as? String { return s }
        if let d = node as? [String: Any] {
            if let s = d["simpleText"] as? String { return s }
            if let s = d["content"] as? String { return s }
            if let runs = d["runs"] as? [[String: Any]] {
                return runs.compactMap { $0["text"] as? String }.joined()
            }
        }
        return ""
    }

    private func lastThumb(_ node: Any?) -> String? {
        guard let d = node as? [String: Any],
              let list = d["thumbnails"] as? [[String: Any]],
              let raw = list.last?["url"] as? String else { return nil }
        return raw.hasPrefix("//") ? "https:\(raw)" : raw
    }
}
