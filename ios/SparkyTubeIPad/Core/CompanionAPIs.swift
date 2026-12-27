import Foundation
import CryptoKit

/// SponsorBlock, DeArrow, Return YouTube Dislike, and LunoLyrics services for iPadOS.
enum CompanionAPIs {
    private static let session: URLSession = {
        let cfg = URLSessionConfiguration.default
        cfg.timeoutIntervalForRequest = 8
        return URLSession(configuration: cfg)
    }()

    // MARK: - SponsorBlock
    static func fetchSponsorSegments(videoId: String) async -> [SponsorSegment] {
        let hash = SHA256.hash(data: Data(videoId.utf8)).map { String(format: "%02x", $0) }.joined()
        let prefix = String(hash.prefix(4))
        let cats = "[\"sponsor\",\"selfpromo\",\"interaction\",\"intro\",\"outro\",\"preview\",\"filler\"]"
        guard let encCats = cats.addingPercentEncoding(withAllowedCharacters: .urlQueryAllowed),
              let url = URL(string: "https://sponsor.ajay.app/api/skipSegments/\(prefix)?categories=\(encCats)") else {
            return []
        }
        do {
            let (data, resp) = try await session.data(from: url)
            guard (resp as? HTTPURLResponse)?.statusCode == 200,
                  let arr = try JSONSerialization.jsonObject(with: data) as? [[String: Any]] else {
                return []
            }
            guard let entry = arr.first(where: { ($0["videoID"] as? String) == videoId }),
                  let segs = entry["segments"] as? [[String: Any]] else { return [] }
            return segs.compactMap { s in
                guard let pair = s["segment"] as? [Double], pair.count == 2,
                      let cat = s["category"] as? String else { return nil }
                return SponsorSegment(
                    id: (s["UUID"] as? String) ?? UUID().uuidString,
                    category: cat,
                    startSeconds: pair[0],
                    endSeconds: pair[1]
                )
            }
        } catch {
            return []
        }
    }

    // MARK: - Return YouTube Dislike
    static func fetchDislikes(videoId: String) async -> DislikeCounts? {
        guard let url = URL(string: "https://returnyoutubedislikeapi.com/votes?videoId=\(videoId)") else { return nil }
        do {
            let (data, resp) = try await session.data(from: url)
            guard (resp as? HTTPURLResponse)?.statusCode == 200,
                  let obj = try JSONSerialization.jsonObject(with: data) as? [String: Any] else { return nil }
            let likes = (obj["likes"] as? Int) ?? 0
            let dislikes = (obj["dislikes"] as? Int) ?? 0
            let rating = (obj["rating"] as? Double) ?? 0
            return DislikeCounts(likes: likes, dislikes: dislikes, rating: rating)
        } catch {
            return nil
        }
    }

    // MARK: - DeArrow
    static func fetchDeArrowTitle(videoId: String) async -> String? {
        guard let url = URL(string: "https://sponsor.ajay.app/api/branding?videoID=\(videoId)") else { return nil }
        do {
            let (data, resp) = try await session.data(from: url)
            guard (resp as? HTTPURLResponse)?.statusCode == 200,
                  let obj = try JSONSerialization.jsonObject(with: data) as? [String: Any],
                  let titles = obj["titles"] as? [[String: Any]],
                  let first = titles.first,
                  let t = first["title"] as? String, !t.isEmpty else { return nil }
            return t.replacingOccurrences(of: ">", with: "")
        } catch {
            return nil
        }
    }

    // MARK: - LunoLyrics (lrclib.net + lyrics-api.boidu.dev)
    static func fetchLyrics(title: String, channel: String, durationSeconds: Double) async -> LyricsData? {
        let cleanTitle = cleanQuery(title)
        let cleanArtist = cleanQuery(channel.replacingOccurrences(of: " - Topic", with: ""))
        if let boidu = await fetchBoiduLyrics(title: cleanTitle, artist: cleanArtist, duration: Int(durationSeconds)) {
            return boidu
        }
        return await fetchLrclibLyrics(title: cleanTitle, artist: cleanArtist, duration: Int(durationSeconds))
    }

    private static func cleanQuery(_ raw: String) -> String {
        let patterns = [
            "\\s*\\((official|lyric|audio|video|hd|4k|visualizer|slowed|reverb|mv)[^)]*\\)",
            "\\s*\\[(official|lyric|audio|video|hd|4k|visualizer|mv)[^\\]]*\\]",
            "\\s*\\|.*$",
        ]
        var s = raw
        for p in patterns {
            if let rx = try? NSRegularExpression(pattern: p, options: [.caseInsensitive]) {
                s = rx.stringByReplacingMatches(in: s, range: NSRange(s.startIndex..., in: s), withTemplate: "")
            }
        }
        return s.trimmingCharacters(in: .whitespacesAndNewlines)
    }

    private static func fetchBoiduLyrics(title: String, artist: String, duration: Int) async -> LyricsData? {
        var comps = URLComponents(string: "https://lyrics-api.boidu.dev/getLyrics")
        var items = [URLQueryItem(name: "s", value: title)]
        if !artist.isEmpty { items.append(URLQueryItem(name: "a", value: artist)) }
        if duration > 0 { items.append(URLQueryItem(name: "d", value: String(duration))) }
        comps?.queryItems = items
        guard let url = comps?.url else { return nil }
        do {
            var req = URLRequest(url: url)
            req.setValue("SparkyTube-iPad/1.0", forHTTPHeaderField: "User-Agent")
            let (data, resp) = try await session.data(for: req)
            guard (resp as? HTTPURLResponse)?.statusCode == 200,
                  let obj = try JSONSerialization.jsonObject(with: data) as? [String: Any] else { return nil }
            if let ttml = obj["ttml"] as? String, !ttml.isEmpty,
               let parsed = parseSimpleSyncedText(ttml, durationMs: Int64(duration * 1000)) {
                return parsed
            }
            if let lrc = obj["lyrics"] as? String, lrc.contains("[") {
                return parseLRC(lrc, durationMs: Int64(duration * 1000))
            }
        } catch {}
        return nil
    }

    private static func fetchLrclibLyrics(title: String, artist: String, duration: Int) async -> LyricsData? {
        var comps = URLComponents(string: "https://lrclib.net/api/search")
        var items = [URLQueryItem(name: "track_name", value: title)]
        if !artist.isEmpty { items.append(URLQueryItem(name: "artist_name", value: artist)) }
        comps?.queryItems = items
        guard let url = comps?.url else { return nil }
        do {
            var req = URLRequest(url: url)
            req.setValue("SparkyTube-iPad/1.0 (https://github.com/sparkynox/SparkyTube)", forHTTPHeaderField: "User-Agent")
            let (data, resp) = try await session.data(for: req)
            guard (resp as? HTTPURLResponse)?.statusCode == 200,
                  let arr = try JSONSerialization.jsonObject(with: data) as? [[String: Any]] else { return nil }
            let hit = arr.first(where: { ($0["syncedLyrics"] as? String)?.isEmpty == false }) ?? arr.first
            guard let hit else { return nil }
            if let synced = hit["syncedLyrics"] as? String, !synced.isEmpty {
                return parseLRC(synced, durationMs: Int64(duration * 1000))
            }
            if let plain = hit["plainLyrics"] as? String, !plain.isEmpty {
                let rawLines = plain.components(separatedBy: .newlines).map { $0.trimmingCharacters(in: .whitespaces) }.filter { !$0.isEmpty }
                let perLine: Int64 = duration > 0 ? Int64(duration * 1000) / Int64(max(1, rawLines.count)) : 3500
                let lines = rawLines.enumerated().map { idx, txt in
                    LyricLine(id: idx, timeMs: Int64(idx) * perLine, endMs: Int64(idx + 1) * perLine, text: txt, words: nil)
                }
                return LyricsData(lines: lines, synced: false)
            }
        } catch {}
        return nil
    }

    private static func parseSimpleSyncedText(_ raw: String, durationMs: Int64) -> LyricsData? {
        guard let rx = try? NSRegularExpression(pattern: "<p[^>]*begin=\"([^\"]+)\"[^>]*>(.*?)</p>", options: [.dotMatchesLineSeparators]) else {
            return nil
        }
        let ns = raw as NSString
        let matches = rx.matches(in: raw, range: NSRange(location: 0, length: ns.length))
        var lines: [LyricLine] = []
        for (i, m) in matches.enumerated() where m.numberOfRanges >= 3 {
            let tStr = ns.substring(with: m.range(at: 1))
            let txt = ns.substring(with: m.range(at: 2))
                .replacingOccurrences(of: "<[^>]+>", with: "", options: .regularExpression)
                .trimmingCharacters(in: .whitespacesAndNewlines)
            if !txt.isEmpty, let ms = parseTimestamp(tStr) {
                lines.append(LyricLine(id: i, timeMs: ms, endMs: ms + 3500, text: txt, words: nil))
            }
        }
        guard !lines.isEmpty else { return nil }
        for i in 0..<(lines.count - 1) { lines[i].endMs = max(lines[i].timeMs + 400, lines[i + 1].timeMs) }
        if durationMs > 0 { lines[lines.count - 1].endMs = max(lines[lines.count - 1].timeMs + 1000, durationMs) }
        return LyricsData(lines: lines, synced: true)
    }

    private static func parseTimestamp(_ raw: String) -> Int64? {
        let parts = raw.split(separator: ":").compactMap { Double($0) }
        guard !parts.isEmpty else { return nil }
        let sec: Double
        if parts.count == 3 { sec = parts[0] * 3600 + parts[1] * 60 + parts[2] }
        else if parts.count == 2 { sec = parts[0] * 60 + parts[1] }
        else { sec = parts[0] }
        return Int64(sec * 1000.0)
    }

    static func parseLRC(_ lrc: String, durationMs: Int64) -> LyricsData? {
        guard let rx = try? NSRegularExpression(pattern: "\\[(\\d+):(\\d+(?:\\.\\d+)?)\\]\\s*(.*)") else { return nil }
        var lines: [LyricLine] = []
        for raw in lrc.components(separatedBy: .newlines) {
            let ns = raw as NSString
            guard let m = rx.firstMatch(in: raw, range: NSRange(location: 0, length: ns.length)),
                  m.numberOfRanges >= 4 else { continue }
            let min = Double(ns.substring(with: m.range(at: 1))) ?? 0
            let sec = Double(ns.substring(with: m.range(at: 2))) ?? 0
            let txt = ns.substring(with: m.range(at: 3)).trimmingCharacters(in: .whitespaces)
            if !txt.isEmpty {
                let ms = Int64((min * 60 + sec) * 1000)
                lines.append(LyricLine(id: lines.count, timeMs: ms, endMs: ms + 3500, text: txt, words: nil))
            }
        }
        lines.sort { $0.timeMs < $1.timeMs }
        guard !lines.isEmpty else { return nil }
        for i in 0..<(lines.count - 1) {
            lines[i].endMs = max(lines[i].timeMs + 400, lines[i + 1].timeMs)
        }
        if durationMs > 0 {
            lines[lines.count - 1].endMs = max(lines[lines.count - 1].timeMs + 1000, durationMs)
        }
        return LyricsData(lines: lines, synced: true)
    }

    // MARK: - Feed Cleanup Filter Keywords
    static let musicKeywords = ["official video", "official audio", "lyric video", "lyrics video", "music video", "full song", "jukebox", "lo-fi", "slowed + reverb"]
    static let movieKeywords = ["full movie", "official trailer", "teaser trailer", "hindi dubbed", "box office", "movie clip"]
    static let aiSlopKeywords = ["ai generated", "brainrot", "skibidi", "ai animation", "ai story", "cat ai", "talking fruit", "satisfying 3d loop"]
}
