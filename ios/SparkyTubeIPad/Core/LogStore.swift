import Foundation

/// Lightweight ring-buffer logger shown in Settings -> Logs.
final class LogStore: ObservableObject {
    static let shared = LogStore()

    @Published private(set) var entries: [String] = []
    private let queue = DispatchQueue(label: "dev.sparkynox.sparkytube.logs")
    private let maxEntries = 400
    private lazy var formatter: DateFormatter = {
        let f = DateFormatter()
        f.dateFormat = "HH:mm:ss.SSS"
        return f
    }()

    private init() {
        log("I", "App", "SparkyTube iPadOS Beta session started")
    }

    func log(_ level: String, _ tag: String, _ msg: String) {
        queue.async {
            let line = "\(self.formatter.string(from: Date())) \(level)/\(tag): \(msg)"
            DispatchQueue.main.async {
                self.entries.append(line)
                if self.entries.count > self.maxEntries {
                    self.entries.removeFirst(self.entries.count - self.maxEntries)
                }
            }
        }
    }

    func d(_ tag: String, _ msg: String) { log("D", tag, msg) }
    func i(_ tag: String, _ msg: String) { log("I", tag, msg) }
    func w(_ tag: String, _ msg: String) { log("W", tag, msg) }
    func e(_ tag: String, _ msg: String) { log("E", tag, msg) }

    func clear() {
        DispatchQueue.main.async { self.entries.removeAll() }
    }

    func exportText() -> String {
        entries.joined(separator: "\n")
    }
}
