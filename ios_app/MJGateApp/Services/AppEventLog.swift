import Foundation
import MJGateCore

/// Lightweight in-memory sanitized diagnostic ring buffer (max 200 entries).
/// Strictly strips URLs with userinfo and sensitive header values via `CameraErrorFormatter.sanitize`.
final class AppEventLog: @unchecked Sendable {
    struct Entry: Identifiable, Sendable {
        let id = UUID()
        let timestamp: Date
        let tag: String
        let message: String
    }

    static let shared = AppEventLog()
    private static let maxEntries = 200

    private let lock = NSLock()
    private var entries: [Entry] = []

    private init() {}

    func record(_ tag: String, _ message: String) {
        let cleanTag = tag.trimmingCharacters(in: .whitespacesAndNewlines).uppercased()
        let cleanMsg = CameraErrorFormatter.sanitize(message)
        guard !cleanMsg.isEmpty else { return }
        lock.lock()
        entries.append(Entry(timestamp: Date(), tag: cleanTag.isEmpty ? "APP" : cleanTag, message: cleanMsg))
        if entries.count > Self.maxEntries {
            entries.removeFirst(entries.count - Self.maxEntries)
        }
        lock.unlock()
    }

    func snapshot() -> [Entry] {
        lock.lock()
        defer { lock.unlock() }
        return Array(entries.reversed())
    }

    private static let timeFormatter: DateFormatter = {
        let df = DateFormatter()
        df.locale = Locale(identifier: "en_US_POSIX")
        df.dateFormat = "HH:mm:ss.SSS"
        return df
    }()

    func formattedText() -> String {
        snapshot().map { "[\(Self.timeFormatter.string(from: $0.timestamp))] [\($0.tag)] \($0.message)" }.joined(separator: "\n")
    }

    func clear() {
        lock.lock()
        entries.removeAll()
        lock.unlock()
    }
}
