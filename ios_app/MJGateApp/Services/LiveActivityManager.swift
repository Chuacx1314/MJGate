import ActivityKit
import Foundation
import MJGateCore
import Observation

/// Local-only ActivityKit manager (zero APNs push server, zero App Group entitlement).
/// Every state type is individually gated by user preferences in `DeviceStore`.
@MainActor
@Observable
final class LiveActivityManager {
    private static let sageHex: UInt32 = 0x6DD58C
    private static let amberHex: UInt32 = 0xE2A03F
    private static let coralHex: UInt32 = 0xE56B6F

    private var autoEndTasks: [String: Task<Void, Never>] = [:]
    var activeCount: Int = 0
    var lastError: String?

    var areActivitiesEnabled: Bool {
        ActivityAuthorizationInfo().areActivitiesEnabled
    }

    init() {
        refreshCount()
    }

    func refreshCount() {
        activeCount = Activity<GateActivityAttributes>.activities.count
    }

    // MARK: - Real Gate Events (gated by per-feature toggles)

    func showTriggerSending(profile: GateDeviceProfile, channel: Int, store: DeviceStore) {
        guard store.liveActivityEnabled, store.liveActivityInchingReceipt, areActivitiesEnabled else { return }
        if let existing = findActivity(deviceId: profile.deviceId, channel: channel, isDemo: false),
           existing.content.state.kind == .latchOpen {
            return
        }
        let state = GateActivityAttributes.ContentState(
            kind: .triggerReceipt,
            statusText: "发送中...",
            accentHex: Self.amberHex,
            startDate: Date(),
            endDate: nil,
            showQuickAction: false,
            quickActionTitle: ""
        )
        upsert(
            deviceId: profile.deviceId,
            deviceName: profile.displayName,
            channel: channel,
            channelLabel: profile.channelLabel(channel),
            isDemo: false,
            state: state,
            staleDate: Date().addingTimeInterval(15)
        )
    }

    func showTriggerResult(
        profile: GateDeviceProfile,
        channel: Int,
        success: Bool,
        message: String,
        store: DeviceStore
    ) {
        guard store.liveActivityEnabled, store.liveActivityInchingReceipt, areActivitiesEnabled else { return }
        if let existing = findActivity(deviceId: profile.deviceId, channel: channel, isDemo: false),
           existing.content.state.kind == .latchOpen {
            return
        }
        let state = GateActivityAttributes.ContentState(
            kind: .triggerReceipt,
            statusText: message,
            accentHex: success ? Self.sageHex : Self.coralHex,
            startDate: Date(),
            endDate: nil,
            showQuickAction: store.liveActivityShowQuickAction,
            quickActionTitle: success ? "再按一次" : "重试",
            isError: !success
        )
        upsert(
            deviceId: profile.deviceId,
            deviceName: profile.displayName,
            channel: channel,
            channelLabel: profile.channelLabel(channel),
            isDemo: false,
            state: state,
            staleDate: Date().addingTimeInterval(10),
            autoEndAfterSec: 4.0
        )
    }

    func updateLatchState(profile: GateDeviceProfile, channel: Int, isOpen: Bool, store: DeviceStore) {
        let key = keyFor(deviceId: profile.deviceId, channel: channel, isDemo: false)
        guard isOpen else {
            end(matching: key, kind: .latchOpen)
            return
        }
        guard store.liveActivityEnabled, store.liveActivityLatchOpen, areActivitiesEnabled else { return }
        // Avoid resetting startDate if already showing latchOpen for this channel.
        if let existing = findActivity(deviceId: profile.deviceId, channel: channel, isDemo: false),
           existing.content.state.kind == .latchOpen {
            return
        }
        let state = GateActivityAttributes.ContentState(
            kind: .latchOpen,
            statusText: "常开吸合中（防忘关提醒）",
            accentHex: Self.amberHex,
            startDate: Date(),
            endDate: nil,
            showQuickAction: store.liveActivityShowQuickAction,
            quickActionTitle: "关闭"
        )
        upsert(
            deviceId: profile.deviceId,
            deviceName: profile.displayName,
            channel: channel,
            channelLabel: profile.channelLabel(channel),
            isDemo: false,
            state: state,
            staleDate: Date().addingTimeInterval(8 * 3600)
        )
    }

    func updateCountdownState(profile: GateDeviceProfile, channel: Int, remainingMs: Int64, store: DeviceStore) {
        let key = keyFor(deviceId: profile.deviceId, channel: channel, isDemo: false)
        guard remainingMs >= 1000 else {
            end(matching: key, kind: .countdown)
            return
        }
        guard store.liveActivityEnabled, store.liveActivityCountdown, areActivitiesEnabled else { return }
        let now = Date()
        let endDate = now.addingTimeInterval(Double(remainingMs) / 1000.0)
        let state = GateActivityAttributes.ContentState(
            kind: .countdown,
            statusText: "倒计时自动关闭",
            accentHex: Self.sageHex,
            startDate: now,
            endDate: endDate,
            showQuickAction: store.liveActivityShowQuickAction,
            quickActionTitle: "立即关闭"
        )
        upsert(
            deviceId: profile.deviceId,
            deviceName: profile.displayName,
            channel: channel,
            channelLabel: profile.channelLabel(channel),
            isDemo: false,
            state: state,
            staleDate: endDate.addingTimeInterval(3),
            autoEndAfterSec: Double(remainingMs) / 1000.0 + 1.5
        )
    }

    func showCooldown(profile: GateDeviceProfile, channel: Int, durationMs: Int, statusPrefix: String? = nil, store: DeviceStore) {
        guard store.liveActivityEnabled, store.liveActivityCooldown, areActivitiesEnabled else { return }
        guard durationMs >= 1000 else { return }
        if let existing = findActivity(deviceId: profile.deviceId, channel: channel, isDemo: false),
           existing.content.state.kind == .latchOpen {
            return
        }
        let now = Date()
        let endDate = now.addingTimeInterval(Double(durationMs) / 1000.0)
        let text = statusPrefix.map { "\($0) · 冷却中" } ?? "冷却保护中"
        let state = GateActivityAttributes.ContentState(
            kind: .cooldown,
            statusText: text,
            accentHex: Self.amberHex,
            startDate: now,
            endDate: endDate,
            showQuickAction: false,
            quickActionTitle: ""
        )
        upsert(
            deviceId: profile.deviceId,
            deviceName: profile.displayName,
            channel: channel,
            channelLabel: profile.channelLabel(channel),
            isDemo: false,
            state: state,
            staleDate: endDate.addingTimeInterval(2),
            autoEndAfterSec: Double(durationMs) / 1000.0 + 0.5
        )
    }

    // MARK: - Demo Test Lab (NEVER sends any real hardware command)

    func startDemoCountdown(seconds: TimeInterval, showQuickAction: Bool) {
        let now = Date()
        let endDate = now.addingTimeInterval(seconds)
        let state = GateActivityAttributes.ContentState(
            kind: .countdown,
            statusText: "倒计时自动关闭（模拟 \(Int(seconds))s）",
            accentHex: Self.sageHex,
            startDate: now,
            endDate: endDate,
            showQuickAction: showQuickAction,
            quickActionTitle: "结束演示"
        )
        upsert(
            deviceId: "DEMO",
            deviceName: "MJGate 演示",
            channel: 1,
            channelLabel: "大门（演示）",
            isDemo: true,
            state: state,
            staleDate: endDate.addingTimeInterval(3),
            autoEndAfterSec: seconds + 1.5
        )
    }

    func startDemoLatch(showQuickAction: Bool) {
        let state = GateActivityAttributes.ContentState(
            kind: .latchOpen,
            statusText: "常开吸合中（防忘关提醒）",
            accentHex: Self.amberHex,
            startDate: Date(),
            endDate: nil,
            showQuickAction: showQuickAction,
            quickActionTitle: "结束演示"
        )
        upsert(
            deviceId: "DEMO",
            deviceName: "MJGate 演示",
            channel: 1,
            channelLabel: "主门（演示）",
            isDemo: true,
            state: state,
            staleDate: Date().addingTimeInterval(3600)
        )
    }

    func startDemoCooldown(seconds: TimeInterval) {
        let now = Date()
        let endDate = now.addingTimeInterval(seconds)
        let state = GateActivityAttributes.ContentState(
            kind: .cooldown,
            statusText: "冷却保护中（模拟 \(Int(seconds))s）",
            accentHex: Self.amberHex,
            startDate: now,
            endDate: endDate,
            showQuickAction: false,
            quickActionTitle: ""
        )
        upsert(
            deviceId: "DEMO",
            deviceName: "MJGate 演示",
            channel: 2,
            channelLabel: "侧门（演示）",
            isDemo: true,
            state: state,
            staleDate: endDate.addingTimeInterval(2),
            autoEndAfterSec: seconds + 0.5
        )
    }

    func startDemoInchingReceipt(showQuickAction: Bool) {
        let sending = GateActivityAttributes.ContentState(
            kind: .triggerReceipt,
            statusText: "发送中（模拟）...",
            accentHex: Self.amberHex,
            startDate: Date(),
            endDate: nil,
            showQuickAction: false,
            quickActionTitle: ""
        )
        upsert(
            deviceId: "DEMO",
            deviceName: "MJGate 演示",
            channel: 1,
            channelLabel: "点动回执",
            isDemo: true,
            state: sending,
            staleDate: Date().addingTimeInterval(15)
        )
        let key = keyFor(deviceId: "DEMO", channel: 1, isDemo: true)
        autoEndTasks[key]?.cancel()
        autoEndTasks[key] = Task { [weak self] in
            try? await Task.sleep(for: .milliseconds(900))
            guard !Task.isCancelled, let self else { return }
            let done = GateActivityAttributes.ContentState(
                kind: .triggerReceipt,
                statusText: "✓ 已触发 · LAN 38ms（模拟）",
                accentHex: Self.sageHex,
                startDate: Date(),
                endDate: nil,
                showQuickAction: showQuickAction,
                quickActionTitle: "结束演示"
            )
            self.upsert(
                deviceId: "DEMO",
                deviceName: "MJGate 演示",
                channel: 1,
                channelLabel: "点动回执",
                isDemo: true,
                state: done,
                staleDate: Date().addingTimeInterval(10),
                autoEndAfterSec: 4.0
            )
        }
    }

    func endAllDemoActivities() {
        for act in Activity<GateActivityAttributes>.activities where act.attributes.isDemo {
            let key = keyFor(deviceId: act.attributes.deviceId, channel: act.attributes.channel, isDemo: true)
            autoEndTasks[key]?.cancel()
            autoEndTasks.removeValue(forKey: key)
            Task {
                await act.end(nil, dismissalPolicy: .immediate)
                self.refreshCount()
            }
        }
    }

    func endAllActivities() {
        autoEndTasks.values.forEach { $0.cancel() }
        autoEndTasks.removeAll()
        for act in Activity<GateActivityAttributes>.activities {
            Task {
                await act.end(nil, dismissalPolicy: .immediate)
                self.refreshCount()
            }
        }
        refreshCount()
    }

    // MARK: - Internal Helpers

    private func upsert(
        deviceId: String,
        deviceName: String,
        channel: Int,
        channelLabel: String,
        isDemo: Bool,
        state: GateActivityAttributes.ContentState,
        staleDate: Date?,
        autoEndAfterSec: TimeInterval? = nil
    ) {
        guard areActivitiesEnabled else {
            lastError = "系统「实时活动」权限未开启，请前往系统设置 → MJGate 开启"
            return
        }
        lastError = nil
        let key = keyFor(deviceId: deviceId, channel: channel, isDemo: isDemo)
        autoEndTasks[key]?.cancel()
        autoEndTasks.removeValue(forKey: key)

        let content = ActivityContent(state: state, staleDate: staleDate)
        if let existing = findActivity(deviceId: deviceId, channel: channel, isDemo: isDemo) {
            Task {
                await existing.update(content)
                self.refreshCount()
            }
        } else {
            let attrs = GateActivityAttributes(
                deviceId: deviceId,
                deviceName: deviceName,
                channel: channel,
                channelLabel: channelLabel,
                isDemo: isDemo
            )
            do {
                _ = try Activity<GateActivityAttributes>.request(attributes: attrs, content: content, pushType: nil)
                refreshCount()
            } catch {
                lastError = "启动实时活动失败：\(error.localizedDescription)"
            }
        }

        if let sec = autoEndAfterSec, sec > 0 {
            autoEndTasks[key] = Task { [weak self] in
                try? await Task.sleep(for: .milliseconds(Int(sec * 1000)))
                guard !Task.isCancelled, let self else { return }
                self.end(matching: key, kind: nil)
            }
        }
    }

    private func end(matching key: String, kind: GateActivityKind?) {
        autoEndTasks[key]?.cancel()
        autoEndTasks.removeValue(forKey: key)
        for act in Activity<GateActivityAttributes>.activities {
            let aKey = keyFor(deviceId: act.attributes.deviceId, channel: act.attributes.channel, isDemo: act.attributes.isDemo)
            guard aKey == key else { continue }
            if let kind, act.content.state.kind != kind { continue }
            Task {
                await act.end(nil, dismissalPolicy: .immediate)
                self.refreshCount()
            }
        }
    }

    private func findActivity(deviceId: String, channel: Int, isDemo: Bool) -> Activity<GateActivityAttributes>? {
        Activity<GateActivityAttributes>.activities.first {
            $0.attributes.deviceId == deviceId &&
                $0.attributes.channel == channel &&
                $0.attributes.isDemo == isDemo
        }
    }

    private func keyFor(deviceId: String, channel: Int, isDemo: Bool) -> String {
        "\(isDemo ? "DEMO" : "LIVE")|\(deviceId)|\(channel)"
    }
}
