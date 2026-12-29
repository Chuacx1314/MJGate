import Foundation
import LocalAuthentication
import MJGateCore
import Observation
import SwiftUI

enum StatusBannerTone: Equatable {
    case idle
    case sending
    case success
    case error
}

@MainActor
@Observable
final class AppModel {
    let store = DeviceStore()
    let router: TransportRouter
    let cameraSession = SharedCameraSession()
    let liveActivity = LiveActivityManager()

    // Live device status & link state
    var deviceStatus: DeviceStatus?
    var activeLink: TransportLink = .offline
    var isRefreshingStatus = false
    var lastStatusError: String?

    // Per-channel button feedback state (zero-jump v2.3.5 + 4-link colors v2.3.10)
    var ch1Visual: GateButtonVisualState = .idle
    var ch2Visual: GateButtonVisualState = .idle
    var ch1LastLink: TransportLink?
    var ch2LastLink: TransportLink?
    var ch1Badge: String?
    var ch2Badge: String?

    // Fixed bottom single-line status bar
    var bannerText: String = ""
    var bannerTone: StatusBannerTone = .idle
    var bannerLink: TransportLink?

    // Sheets & security
    var showAddDevice = false
    var showSettings = false
    var showManualApPrompt = false
    var showCameraFullscreen = false
    var fullscreenPreferHd = false
    var fullscreenBackdrop: UIImage?
    var manualApSsidHint = ""
    var pendingConfirmChannel: Int?
    var isUnlocked = true

    // Share / Diagnostic state
    var lastDiagnosticError = ""
    var holdTask: Task<Void, Never>?
    private var bannerResetTask: Task<Void, Never>?
    private var ch1ResetTask: Task<Void, Never>?
    private var ch2ResetTask: Task<Void, Never>?
    private var cooldownTasks: [Int: Task<Void, Never>] = [:]

    init() {
        self.router = TransportRouter(store: store)
        if store.appLockEnabled {
            self.isUnlocked = false
        }
        self.bannerText = store.lastEventText
    }

    var preferredColorScheme: ColorScheme? {
        switch store.appearance {
        case .system: return nil
        case .dark: return .dark
        case .light: return .light
        }
    }

    func handleScenePhase(_ phase: ScenePhase) {
        switch phase {
        case .active:
            if store.appLockEnabled && !isUnlocked {
                Task { await authenticateFaceId() }
            }
            drainPendingIntent()
            drainPendingActivityAction()
            liveActivity.refreshCount()
            Task { await refreshStatus(silent: true) }
        case .background:
            holdTask?.cancel()
            holdTask = nil
            // Immediately release ESP32's single BLE slot and tear down live camera stream on background!
            router.ble.disconnectImmediately()
            cameraSession.stop()
            if store.appLockEnabled {
                isUnlocked = false
            }
        case .inactive:
            break
        @unknown default:
            break
        }
    }

    func drainPendingIntent() {
        guard !store.appLockEnabled || isUnlocked else { return }
        guard let ch = PendingIntentBus.shared.consume() else { return }
        Task { await triggerChannel(ch, bypassConfirm: true) }
    }

    func drainPendingActivityAction() {
        if let peeked = PendingActivityActionBus.shared.peek(), peeked.isDemo {
            _ = PendingActivityActionBus.shared.consume()
            liveActivity.endAllDemoActivities()
            return
        }
        guard !store.appLockEnabled || isUnlocked else { return }
        guard let action = PendingActivityActionBus.shared.consume() else { return }
        let target: GateDeviceProfile?
        if action.deviceId.isEmpty {
            target = store.activeDevice
        } else {
            target = store.devices.first(where: { $0.deviceId.caseInsensitiveCompare(action.deviceId) == .orderedSame })
        }
        guard let target else {
            showBanner("未找到对应门控设备", tone: .error, restoreAfterSec: 3.0)
            return
        }
        if action.actionKind == "close" {
            Task { await closeChannel(action.channel, on: target) }
        } else {
            store.setActiveDevice(id: target.id)
            Task { await triggerChannel(action.channel, bypassConfirm: true) }
        }
    }

    private func closeChannel(_ ch: Int, on profile: GateDeviceProfile) async {
        let label = profile.channelLabel(ch)
        setVisual(.sending, for: ch)
        showBanner("\(label) · 关闭中...", tone: .sending, restoreAfterSec: nil)
        do {
            let res = try await router.executeCommand(profile: profile, cmd: "relay_set", args: ["ch": ch, "on": false])
            activeLink = res.link
            if profile.id == store.activeDevice?.id {
                if ch == 1 { ch1LastLink = res.link } else { ch2LastLink = res.link }
                setBadge(nil, for: ch)
                setVisual(.success, for: ch, restoreAfterSec: 1.2)
            }
            liveActivity.updateLatchState(profile: profile, channel: ch, isOpen: false, store: store)
            liveActivity.updateCountdownState(profile: profile, channel: ch, remainingMs: 0, store: store)
            showBanner("✓ \(label) · 已关闭", tone: .success, link: res.link, restoreAfterSec: 1.5)
            HapticsManager.shared.successDoublePulse()
        } catch {
            if profile.id == store.activeDevice?.id {
                setVisual(.error, for: ch, restoreAfterSec: 1.2)
            }
            showBanner("\(label) · 关闭失败：\(error.localizedDescription)", tone: .error, restoreAfterSec: 3.0)
            HapticsManager.shared.errorThud()
        }
    }

    func authenticateFaceId(reason: String = "验证身份以解锁 MJGate") async {
        let context = LAContext()
        var err: NSError?
        guard context.canEvaluatePolicy(.deviceOwnerAuthentication, error: &err) else {
            isUnlocked = true
            drainPendingIntent()
            drainPendingActivityAction()
            return
        }
        do {
            let ok = try await context.evaluatePolicy(.deviceOwnerAuthentication, localizedReason: reason)
            isUnlocked = ok
            if ok {
                drainPendingIntent()
                drainPendingActivityAction()
            }
        } catch {
            isUnlocked = false
        }
    }

    func handleIncomingURL(_ url: URL) {
        guard let req = ShortcutAuth.parseTriggerURL(url) else { return }
        // Fail-Closed: reject unless configured shortcutToken matches in constant time.
        guard ShortcutAuth.isAuthorized(configuredToken: store.shortcutToken, providedToken: req.token) else {
            showBanner("外部快捷触发被拒绝（Token 未配置或不匹配）", tone: .error, restoreAfterSec: 3.0)
            HapticsManager.shared.errorThud()
            return
        }
        guard let target = store.device(matching: req.deviceHint) else {
            showBanner("未找到目标门控设备", tone: .error, restoreAfterSec: 3.0)
            return
        }
        store.setActiveDevice(id: target.id)
        Task { await triggerChannel(req.channel, bypassConfirm: true) }
    }

    func refreshStatus(silent: Bool = false) async {
        guard let profile = store.activeDevice else {
            deviceStatus = nil
            activeLink = .offline
            return
        }
        isRefreshingStatus = true
        defer { isRefreshingStatus = false }
        do {
            let res = try await router.executeCommand(profile: profile, cmd: "status")
            let st = GateCommandCodec.parseStatus(res.json)
            deviceStatus = st
            activeLink = res.link
            lastStatusError = nil
            updatePersistentBadges(from: st)
        } catch is CancellationError {
            // Never surface normal cancellation errors to the user.
        } catch {
            lastStatusError = error.localizedDescription
            lastDiagnosticError = error.localizedDescription
            if !silent {
                activeLink = .offline
                showBanner(error.localizedDescription, tone: .error, restoreAfterSec: 3.0)
            }
        }
    }

    func requestTrigger(_ ch: Int) {
        if store.confirmBeforeTrigger {
            pendingConfirmChannel = ch
        } else {
            Task { await triggerChannel(ch, bypassConfirm: true) }
        }
    }

    func triggerChannel(_ ch: Int, bypassConfirm: Bool = false) async {
        guard let profile = store.activeDevice else {
            showAddDevice = true
            return
        }
        if !bypassConfirm && store.confirmBeforeTrigger {
            pendingConfirmChannel = ch
            return
        }
        let label = profile.channelLabel(ch)
        setVisual(.sending, for: ch)
        showBanner("\(label) · 发送中...", tone: .sending, restoreAfterSec: nil)
        liveActivity.showTriggerSending(profile: profile, channel: ch, store: store)
        HapticsManager.shared.tapSending()

        do {
            let res = try await router.executeCommand(profile: profile, cmd: "relay_trigger", args: ["ch": ch])
            activeLink = res.link
            if ch == 1 { ch1LastLink = res.link } else { ch2LastLink = res.link }
            lastStatusError = nil
            let cooldownMs = profile.channelCooldownMs(ch)
            let isInchingCooldown = cooldownMs >= 1000 && profile.channelMode(ch) == .inching
            setVisual(.success, for: ch, restoreAfterSec: isInchingCooldown ? nil : 1.2)
            HapticsManager.shared.successDoublePulse()
            let summary = "✓ \(label) · \(res.link.shortCode) \(res.latencyMs)ms"
            store.lastEventText = "最近：\(label) · \(res.link.shortCode) \(res.latencyMs)ms"
            AppEventLog.shared.record("CMD", "CH\(ch) 成功 link=\(res.link.shortCode) rtt=\(res.latencyMs)ms")
            showBanner(summary, tone: .success, link: res.link, restoreAfterSec: 1.5)

            if let isOn = res.json["on"] as? Bool, profile.channelMode(ch) == .latch {
                setBadge(isOn ? "当前吸合" : nil, for: ch)
                liveActivity.updateLatchState(profile: profile, channel: ch, isOpen: isOn, store: store)
            } else if isInchingCooldown && store.liveActivityCooldown {
                liveActivity.showCooldown(profile: profile, channel: ch, durationMs: cooldownMs, statusPrefix: "✓ 已触发 · \(res.link.shortCode) \(res.latencyMs)ms", store: store)
            } else {
                liveActivity.showTriggerResult(profile: profile, channel: ch, success: true, message: "✓ 已触发 · \(res.link.shortCode) \(res.latencyMs)ms", store: store)
            }
            if cooldownMs > 0 && profile.channelMode(ch) == .inching {
                startCooldown(ch: ch, durationMs: cooldownMs)
            }
        } catch is CancellationError {
            setVisual(.idle, for: ch)
        } catch let apiErr as GateApiError {
            lastDiagnosticError = apiErr.detail
            AppEventLog.shared.record("CMD", "CH\(ch) 失败 code=\(apiErr.code) detail=\(apiErr.detail)")
            setVisual(.error, for: ch, restoreAfterSec: 1.2)
            HapticsManager.shared.errorThud()
            showBanner("\(label) · \(apiErr.detail)", tone: .error, restoreAfterSec: 3.0)
            liveActivity.showTriggerResult(profile: profile, channel: ch, success: false, message: apiErr.detail, store: store)
            if apiErr.code == "ERR_UNREACHABLE" || apiErr.code == "ERR_AP_NEED_MANUAL" {
                manualApSsidHint = profile.apSsid.isEmpty ? "MJGate-\(profile.shortSuffix)" : profile.apSsid
                if apiErr.code == "ERR_AP_NEED_MANUAL" {
                    showManualApPrompt = true
                }
            }
        } catch {
            lastDiagnosticError = error.localizedDescription
            AppEventLog.shared.record("CMD", "CH\(ch) 异常 \(error.localizedDescription)")
            setVisual(.error, for: ch, restoreAfterSec: 1.2)
            HapticsManager.shared.errorThud()
            showBanner("\(label) · \(error.localizedDescription)", tone: .error, restoreAfterSec: 3.0)
            liveActivity.showTriggerResult(profile: profile, channel: ch, success: false, message: error.localizedDescription, store: store)
        }
    }

    func holdStart(_ ch: Int) {
        guard let profile = store.activeDevice else { return }
        holdTask?.cancel()
        setVisual(.sending, for: ch)
        setBadge("长按吸合中", for: ch)
        showBanner("\(profile.channelLabel(ch)) · 长按吸合中", tone: .sending, restoreAfterSec: nil)
        HapticsManager.shared.tapSending()
        holdTask = Task {
            do {
                _ = try await router.executeCommand(profile: profile, cmd: "relay_hold_start", args: ["ch": ch])
                setVisual(.success, for: ch)
                while !Task.isCancelled {
                    try await Task.sleep(for: .milliseconds(300))
                    guard !Task.isCancelled else { break }
                    _ = try? await router.executeCommand(profile: profile, cmd: "relay_hold_ping", args: ["ch": ch])
                }
            } catch is CancellationError {
            } catch {
                setVisual(.error, for: ch, restoreAfterSec: 1.2)
                setBadge(nil, for: ch)
                showBanner(error.localizedDescription, tone: .error, restoreAfterSec: 3.0)
            }
        }
    }

    func holdStop(_ ch: Int) {
        let wasHolding = (holdTask != nil)
        holdTask?.cancel()
        holdTask = nil
        setBadge(nil, for: ch)
        if wasHolding {
            setVisual(.idle, for: ch)
        }
        guard let profile = store.activeDevice else { return }
        Task {
            let res = try? await router.executeCommand(profile: profile, cmd: "relay_hold_stop", args: ["ch": ch])
            if wasHolding, let res {
                showBanner("✓ \(profile.channelLabel(ch)) · 已松开", tone: .success, link: res.link, restoreAfterSec: 1.2)
            }
        }
    }

    func switchDevice(to profile: GateDeviceProfile) {
        guard store.activeDeviceId != profile.id else { return }
        holdTask?.cancel()
        holdTask = nil
        ch1ResetTask?.cancel()
        ch2ResetTask?.cancel()
        cooldownTasks.values.forEach { $0.cancel() }
        cooldownTasks.removeAll()
        cameraSession.stop(clearError: true)
        store.setActiveDevice(id: profile.id)
        deviceStatus = nil
        activeLink = .offline
        ch1Visual = .idle
        ch2Visual = .idle
        ch1LastLink = nil
        ch2LastLink = nil
        ch1Badge = nil
        ch2Badge = nil
        bannerLink = nil
        HapticsManager.shared.selection()
        Task { await refreshStatus(silent: true) }
    }

    func switchTransportMode(_ mode: TransportMode) {
        store.transportMode = mode
        router.invalidateProbes()
        HapticsManager.shared.selection()
        Task { await refreshStatus(silent: true) }
    }

    func importShareTokenString(_ raw: String) throws -> GateDeviceProfile {
        let token = try ShareToken.decode(raw)
        let profile = token.toDeviceProfile()
        store.upsertDevice(profile, setActive: true)
        deviceStatus = nil
        activeLink = .offline
        HapticsManager.shared.successDoublePulse()
        Task { await refreshStatus(silent: true) }
        return profile
    }

    func buildShareToken(for profile: GateDeviceProfile) throws -> String {
        let tok = ShareToken.fromDeviceProfile(
            profile,
            slotId: profile.slotId,
            role: profile.role,
            keyName: profile.keyLabel,
            keyB64: profile.keyB64
        )
        return try tok.encode()
    }

    // MARK: - Internal Helpers

    private func setVisual(_ state: GateButtonVisualState, for ch: Int, restoreAfterSec: Double? = nil) {
        if ch == 1 {
            ch1ResetTask?.cancel()
            ch1Visual = state
            if let delay = restoreAfterSec {
                ch1ResetTask = Task {
                    try? await Task.sleep(for: .milliseconds(Int(delay * 1000)))
                    guard !Task.isCancelled else { return }
                    if self.ch1Visual == state { self.ch1Visual = .idle }
                }
            }
        } else {
            ch2ResetTask?.cancel()
            ch2Visual = state
            if let delay = restoreAfterSec {
                ch2ResetTask = Task {
                    try? await Task.sleep(for: .milliseconds(Int(delay * 1000)))
                    guard !Task.isCancelled else { return }
                    if self.ch2Visual == state { self.ch2Visual = .idle }
                }
            }
        }
    }

    private func setBadge(_ text: String?, for ch: Int) {
        if ch == 1 { ch1Badge = text } else { ch2Badge = text }
    }

    private func updatePersistentBadges(from status: DeviceStatus) {
        func formatBadge(on: Bool, remMs: Int64) -> String? {
            if remMs >= 1000 {
                let sec = Int(remMs / 1000)
                return String(format: "倒计时 %02d:%02d", sec / 60, sec % 60)
            }
            return on ? "当前吸合" : nil
        }
        if ch1Visual != .cooldown { ch1Badge = formatBadge(on: status.ch1, remMs: status.ch1RemMs) }
        if ch2Visual != .cooldown { ch2Badge = formatBadge(on: status.ch2, remMs: status.ch2RemMs) }
        if let profile = store.activeDevice {
            syncLiveActivityStatus(profile: profile, ch: 1, on: status.ch1, remMs: status.ch1RemMs)
            syncLiveActivityStatus(profile: profile, ch: 2, on: status.ch2, remMs: status.ch2RemMs)
        }
    }

    private func syncLiveActivityStatus(profile: GateDeviceProfile, ch: Int, on: Bool, remMs: Int64) {
        if remMs >= 1000 {
            liveActivity.updateCountdownState(profile: profile, channel: ch, remainingMs: remMs, store: store)
        } else if profile.channelMode(ch) == .latch {
            liveActivity.updateLatchState(profile: profile, channel: ch, isOpen: on, store: store)
        } else {
            liveActivity.updateLatchState(profile: profile, channel: ch, isOpen: false, store: store)
        }
    }

    private func startCooldown(ch: Int, durationMs: Int) {
        cooldownTasks[ch]?.cancel()
        cooldownTasks[ch] = Task {
            let endMs = Int64(Date().timeIntervalSince1970 * 1000) + Int64(durationMs)
            try? await Task.sleep(for: .milliseconds(1200))
            guard !Task.isCancelled else { return }
            while !Task.isCancelled {
                let rem = endMs - Int64(Date().timeIntervalSince1970 * 1000)
                if rem <= 0 {
                    setVisual(.idle, for: ch)
                    setBadge(nil, for: ch)
                    break
                }
                setVisual(.cooldown, for: ch)
                setBadge(String(format: "冷却中 · %.1fs", Double(rem) / 1000.0), for: ch)
                try? await Task.sleep(for: .milliseconds(150))
            }
        }
    }

    private func showBanner(_ text: String, tone: StatusBannerTone, link: TransportLink? = nil, restoreAfterSec: Double?) {
        bannerResetTask?.cancel()
        withAnimation(.easeInOut(duration: 0.18)) {
            bannerText = text
            bannerTone = tone
            bannerLink = link
        }
        if let delay = restoreAfterSec {
            bannerResetTask = Task {
                try? await Task.sleep(for: .milliseconds(Int(delay * 1000)))
                guard !Task.isCancelled else { return }
                withAnimation(.easeInOut(duration: 0.28)) {
                    self.bannerTone = .idle
                    self.bannerLink = nil
                    self.bannerText = self.store.lastEventText
                }
            }
        }
    }
}
