import AppIntents
import Foundation

/// Main-process bridge so App Intents (Home Screen Widgets, Control Center controls,
/// Action Button, Back Tap, NFC & CarPlay automations) execute safely inside the main app
/// process without App Group requirements or multi-process counter collisions.
public final class PendingIntentBus: @unchecked Sendable {
    public static let shared = PendingIntentBus()
    public static let triggerNotification = Notification.Name("com.mjgate.intent.trigger")

    private let lock = NSLock()
    private var pending: (channel: Int, enqueuedAt: Date)?

    private init() {}

    public func enqueue(channel: Int) {
        guard (1...2).contains(channel) else { return }
        lock.lock()
        pending = (channel, Date())
        lock.unlock()
        NotificationCenter.default.post(name: Self.triggerNotification, object: nil)
    }

    public func peek() -> Int? {
        lock.lock()
        defer { lock.unlock() }
        guard let item = pending else { return nil }
        if Date().timeIntervalSince(item.enqueuedAt) > 15 {
            pending = nil
            return nil
        }
        return item.channel
    }

    public func consume() -> Int? {
        lock.lock()
        defer { lock.unlock() }
        guard let item = pending else { return nil }
        pending = nil
        if Date().timeIntervalSince(item.enqueuedAt) > 15 { return nil }
        return item.channel
    }
}

public struct TriggerChannel1Intent: AppIntent {
    public static var title: LocalizedStringResource = "触发 MJGate 通道 1"
    public static var description = IntentDescription("打开 MJGate 并触发当前设备通道 1（适合桌面小组件、控制中心、操作按钮、轻点背面、NFC 或 CarPlay 自动化）。")
    public static var openAppWhenRun: Bool = true

    public init() {}

    public func perform() async throws -> some IntentResult {
        PendingIntentBus.shared.enqueue(channel: 1)
        return .result()
    }
}

public struct TriggerChannel2Intent: AppIntent {
    public static var title: LocalizedStringResource = "触发 MJGate 通道 2"
    public static var description = IntentDescription("打开 MJGate 并触发当前设备通道 2。")
    public static var openAppWhenRun: Bool = true

    public init() {}

    public func perform() async throws -> some IntentResult {
        PendingIntentBus.shared.enqueue(channel: 2)
        return .result()
    }
}
