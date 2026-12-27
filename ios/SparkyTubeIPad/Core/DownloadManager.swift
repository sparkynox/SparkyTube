import Foundation

/// Offline video downloader storing MP4 files in Documents/Downloads/ with live progress updates.
final class DownloadManager: NSObject, ObservableObject, URLSessionDownloadDelegate {
    static let shared = DownloadManager()

    @Published private(set) var items: [DownloadItem] = []

    private var taskMap: [Int: String] = [:]
    private let listKey = "sparky_ipad_downloads"
    private lazy var session: URLSession = {
        let cfg = URLSessionConfiguration.default
        cfg.timeoutIntervalForResource = 3600
        return URLSession(configuration: cfg, delegate: self, delegateQueue: nil)
    }()

    var downloadsDirectory: URL {
        let docs = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask).first!
        let dir = docs.appendingPathComponent("Downloads", isDirectory: true)
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        return dir
    }

    override private init() {
        super.init()
        loadList()
    }

    func enqueue(video: VideoItem) {
        let id = "\(video.videoId)_\(Int(Date().timeIntervalSince1970))"
        let entry = DownloadItem(
            id: id,
            videoId: video.videoId,
            title: video.title,
            channelName: video.channelName,
            qualityLabel: "Resolving…",
            thumbnailURL: video.thumbnailURL,
            progress: 0,
            status: "downloading",
            localFileName: nil,
            createdAt: Date()
        )
        DispatchQueue.main.async {
            self.items.insert(entry, at: 0)
            self.saveList()
        }

        Task {
            guard let resolved = await StreamService.resolve(videoId: video.videoId),
                  let best = resolved.qualities.first(where: { $0.isMuxed && !$0.isHLS }) ?? resolved.qualities.first,
                  let url = URL(string: best.url) else {
                self.updateItem(id: id) { $0.status = "failed" }
                return
            }
            var req = URLRequest(url: url)
            for (k, v) in StreamService.headers(for: url) { req.setValue(v, forHTTPHeaderField: k) }
            let task = self.session.downloadTask(with: req)
            self.taskMap[task.taskIdentifier] = id
            self.updateItem(id: id) {
                $0 = DownloadItem(
                    id: $0.id, videoId: $0.videoId, title: $0.title, channelName: $0.channelName,
                    qualityLabel: best.label, thumbnailURL: $0.thumbnailURL,
                    progress: 0, status: "downloading", localFileName: nil, createdAt: $0.createdAt
                )
            }
            task.resume()
            LogStore.shared.i("Download", "started \(video.title) (\(best.label))")
        }
    }

    func fileURL(for item: DownloadItem) -> URL? {
        guard let fn = item.localFileName else { return nil }
        let url = downloadsDirectory.appendingPathComponent(fn)
        return FileManager.default.fileExists(atPath: url.path) ? url : nil
    }

    func remove(_ item: DownloadItem) {
        if let url = fileURL(for: item) { try? FileManager.default.removeItem(at: url) }
        DispatchQueue.main.async {
            self.items.removeAll { $0.id == item.id }
            self.saveList()
        }
    }

    private func updateItem(id: String, _ mutate: @escaping (inout DownloadItem) -> Void) {
        DispatchQueue.main.async {
            if let idx = self.items.firstIndex(where: { $0.id == id }) {
                mutate(&self.items[idx])
                self.saveList()
            }
        }
    }

    private func safeFileName(_ raw: String, videoId: String) -> String {
        let cleaned = raw.components(separatedBy: CharacterSet(charactersIn: "/\\:*?\"<>|")).joined(separator: "_")
        let trimmed = String(cleaned.prefix(64)).trimmingCharacters(in: .whitespacesAndNewlines)
        return "\(trimmed.isEmpty ? videoId : trimmed)_\(videoId).mp4"
    }

    // MARK: - URLSessionDownloadDelegate
    func urlSession(_ session: URLSession, downloadTask: URLSessionDownloadTask, didWriteData bytesWritten: Int64, totalBytesWritten: Int64, totalBytesExpectedToWrite: Int64) {
        guard let id = taskMap[downloadTask.taskIdentifier], totalBytesExpectedToWrite > 0 else { return }
        let p = Double(totalBytesWritten) / Double(totalBytesExpectedToWrite)
        DispatchQueue.main.async {
            if let idx = self.items.firstIndex(where: { $0.id == id }) {
                self.items[idx].progress = p
            }
        }
    }

    func urlSession(_ session: URLSession, downloadTask: URLSessionDownloadTask, didFinishDownloadingTo location: URL) {
        guard let id = taskMap.removeValue(forKey: downloadTask.taskIdentifier) else { return }
        guard let item = items.first(where: { $0.id == id }) else { return }
        let fn = safeFileName(item.title, videoId: item.videoId)
        let dest = downloadsDirectory.appendingPathComponent(fn)
        do {
            if FileManager.default.fileExists(atPath: dest.path) { try FileManager.default.removeItem(at: dest) }
            try FileManager.default.moveItem(at: location, to: dest)
            updateItem(id: id) {
                $0.progress = 1.0
                $0.status = "done"
                $0.localFileName = fn
            }
            LogStore.shared.i("Download", "saved \(fn)")
        } catch {
            updateItem(id: id) { $0.status = "failed" }
            LogStore.shared.w("Download", "save failed: \(error.localizedDescription)")
        }
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        guard error != nil, let id = taskMap.removeValue(forKey: task.taskIdentifier) else { return }
        updateItem(id: id) { $0.status = "failed" }
    }

    private func saveList() {
        if let data = try? JSONEncoder().encode(items) {
            UserDefaults.standard.set(data, forKey: listKey)
        }
    }

    private func loadList() {
        if let data = UserDefaults.standard.data(forKey: listKey),
           let decoded = try? JSONDecoder().decode([DownloadItem].self, from: data) {
            items = decoded
        }
    }
}
