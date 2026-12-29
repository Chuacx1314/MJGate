import ActivityKit
import AppIntents
import Foundation

public enum GateActivityKind: String, Codable, Sendable {
    case countdown
    case latchOpen
    case cooldown
    case triggerReceipt
}

public struct GateActivityAttributes: ActivityAttributes, Sendable {
    public struct ContentState: Codable, Hashable, Sendable {
        public var kind: GateActivityKind
        public var statusText: String
        public var accentHex: UInt32
        public var startDate: Date
        public var endDate: Date?
        public var showQuickAction: Bool
        public var quickActionTitle: String
        public var isError: Bool

        public init(
            kind: GateActivityKind,
            statusText: String,
            accentHex: UInt32,
            startDate: Date,
            endDate: Date?,
            showQuickAction: Bool,
            quickActionTitle: String,
            isError: Bool = false
        ) {
            self.kind = kind
            self.statusText = statusText
            self.accentHex = accentHex
            self.startDate = startDate
            self.endDate = endDate
            self.showQuickAction = showQuickAction
            self.quickActionTitle = quickActionTitle
            self.isError = isError
        }
    }

    public var deviceId: String
    public var deviceName: String
    public var channel: Int
    public var channelLabel: String
    public var isDemo: Bool

    public init(
        deviceId: String,
        deviceName: String,
        channel: Int,
        channelLabel: String,
        isDemo: Bool = false
    ) {
        self.deviceId = deviceId
        self.deviceName = deviceName
        self.channel = channel
        self.channelLabel = channelLabel
        self.isDemo = isDemo
    }
}

/// Main-process action bridge for Live Activity buttons (zero App Group needed!).
public final class PendingActivityActionBus: @unchecked Sendable {
    public struct Action: Sendable {
        public let deviceId: String
        public let channel: Int
        public let actionKind: String // "close" or "trigger"
        public let isDemo: Bool
        public let enqueuedAt: Date

        public init(deviceId: String, channel: Int, actionKind: String, isDemo: Bool, enqueuedAt: Date = Date()) {
            self.deviceId = deviceId
            self.channel = channel
            self.actionKind = actionKind
            self.isDemo = isDemo
            self.enqueuedAt = enqueuedAt
        }
    }

    public static let shared = PendingActivityActionBus()
    public static let actionNotification = Notification.Name("com.mjgate.liveactivity.action")

    private let lock = NSLock()
    private var pending: Action?

    private init() {}

    public func enqueue(deviceId: String, channel: Int, actionKind: String, isDemo: Bool) {
        let clampedCh = (1...2).contains(channel) ? channel : 1
        lock.lock()
        pending = Action(deviceId: deviceId, channel: clampedCh, actionKind: actionKind, isDemo: isDemo)
        lock.unlock()
        NotificationCenter.default.post(name: Self.actionNotification, object: nil)
    }

    public func peek() -> Action? {
        lock.lock()
        defer { lock.unlock() }
        guard let item = pending else { return nil }
        if Date().timeIntervalSince(item.enqueuedAt) > 15 {
            pending = nil
            return nil
        }
        return item
    }

    public func consume() -> Action? {
        lock.lock()
        defer { lock.unlock() }
        guard let item = pending else { return nil }
        pending = nil
        if Date().timeIntervalSince(item.enqueuedAt) > 15 { return nil }
        return item
    }
}

/// Zero-App-Group interactive Live Activity button intent (wakes main app safely, respects Face ID lock).
public struct GateLiveActivityActionIntent: LiveActivityIntent {
    public static var title: LocalizedStringResource = "MJGate 实时活动快捷操作"
    public static var description = IntentDescription("打开 MJGate 并执行实时活动中的快捷操作。")
    public static var openAppWhenRun: Bool = true

    @Parameter(title: "设备 ID")
    public var deviceId: String

    @Parameter(title: "通道")
    public var channel: Int

    @Parameter(title: "操作类型")
    public var actionKind: String

    @Parameter(title: "演示模式")
    public var isDemo: Bool

    public init() {
        self.deviceId = ""
        self.channel = 1
        self.actionKind = "trigger"
        self.isDemo = false
    }

    public init(deviceId: String = "", channel: Int, actionKind: String = "trigger", isDemo: Bool) {
        self.deviceId = deviceId
        self.channel = (1...2).contains(channel) ? channel : 1
        self.actionKind = actionKind
        self.isDemo = isDemo
    }

    public func perform() async throws -> some IntentResult {
        PendingActivityActionBus.shared.enqueue(
            deviceId: deviceId,
            channel: channel,
            actionKind: actionKind,
            isDemo: isDemo
        )
        return .result()
    }
}
