import AppIntents
import Foundation

/// Main-process bridge so App Intents (Action Button, Back Tap, NFC & CarPlay automations)
/// execute safely inside the main app process without multi-process counter collisions.
final class PendingIntentBus: @unchecked Sendable {
    static let shared = PendingIntentBus()
    static let triggerNotification = Notification.Name("com.mjgate.intent.trigger")

    private let lock = NSLock()
    private var pendingChannel: Int?

    private init() {}

    func enqueue(channel: Int) {
        lock.lock()
        pendingChannel = channel
        lock.unlock()
        NotificationCenter.default.post(name: Self.triggerNotification, object: nil)
    }

    func consume() -> Int? {
        lock.lock()
        defer { lock.unlock() }
        let ch = pendingChannel
        pendingChannel = nil
        return ch
    }
}

struct TriggerChannel1Intent: AppIntent {
    static var title: LocalizedStringResource = "触发 MJGate 通道 1"
    static var description = IntentDescription("打开 MJGate 并触发当前设备通道 1（适合操作按钮、轻点背面、NFC 或 CarPlay 自动化）。")
    static var openAppWhenRun: Bool = true

    func perform() async throws -> some IntentResult {
        PendingIntentBus.shared.enqueue(channel: 1)
        return .result()
    }
}

struct TriggerChannel2Intent: AppIntent {
    static var title: LocalizedStringResource = "触发 MJGate 通道 2"
    static var description = IntentDescription("打开 MJGate 并触发当前设备通道 2。")
    static var openAppWhenRun: Bool = true

    func perform() async throws -> some IntentResult {
        PendingIntentBus.shared.enqueue(channel: 2)
        return .result()
    }
}

struct MJGateShortcutsProvider: AppShortcutsProvider {
    static var appShortcuts: [AppShortcut] {
        AppShortcut(
            intent: TriggerChannel1Intent(),
            phrases: [
                "用 \(.applicationName) 开大门",
                "触发 \(.applicationName) 通道一"
            ],
            shortTitle: "触发通道 1",
            systemImageName: "door.garage.open"
        )
        AppShortcut(
            intent: TriggerChannel2Intent(),
            phrases: [
                "用 \(.applicationName) 开小门",
                "触发 \(.applicationName) 通道二"
            ],
            shortTitle: "触发通道 2",
            systemImageName: "door.left.hand.open"
        )
    }
}
