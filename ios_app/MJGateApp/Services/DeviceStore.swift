import Foundation
import MJGateCore
import Observation

enum AppearancePreference: String, CaseIterable, Identifiable, Sendable {
    case system
    case dark
    case light

    var id: String { rawValue }
    var title: String {
        switch self {
        case .system: return "跟随系统"
        case .dark: return "深色"
        case .light: return "浅色"
        }
    }
}

/// Thread-safe Keychain-backed repository for devices, strict monotonic counters,
/// and non-sensitive local preferences. Mirrors Android DeviceRepository.kt.
@Observable
final class DeviceStore: @unchecked Sendable {
    private let keychain = KeychainStore.shared
    private let defaults = UserDefaults.standard
    private let lock = NSLock()

    private static let devicesAccount = "devices_json_v1"
    private static let shortcutTokenAccount = "shortcut_token_v1"
    private static let camAdminTokensAccount = "cam_admin_tokens_v1"
    private static let wifiPasswordsAccount = "home_wifi_passwords_v1"
    private static let activeIdKey = "mjgate.active_device_id"
    private static let lastEventKey = "mjgate.last_event_text"
    private static let lastLinkKey = "mjgate.last_link_label"
    private static let transportModeKey = "mjgate.transport_mode"
    private static let appearanceKey = "mjgate.appearance"
    private static let appLockKey = "mjgate.app_lock_enabled"
    private static let confirmTriggerKey = "mjgate.confirm_trigger"
    private static let updateUrlKey = "mjgate.update_url"
    private static let updateUseRemoteAuthKey = "mjgate.update_use_remote_auth"
    private static let camPreviewEnabledKey = "mjgate.cam_preview_enabled"
    private static let camDefaultHdKey = "mjgate.cam_default_hd"
    private static let dockExpandedKey = "mjgate.dock_expanded"
    private static let dockRightKey = "mjgate.dock_right"
    private static let dockSnappedKey = "mjgate.dock_snapped"
    private static let dockXFracKey = "mjgate.dock_x_frac"
    private static let dockYFracKey = "mjgate.dock_y_frac"
    private static let laEnabledKey = "mjgate.la_enabled"
    private static let laCountdownKey = "mjgate.la_countdown"
    private static let laLatchKey = "mjgate.la_latch"
    private static let laCooldownKey = "mjgate.la_cooldown"
    private static let laInchingKey = "mjgate.la_inching"
    private static let laQuickActionKey = "mjgate.la_quick_action"

    var devices: [GateDeviceProfile] = []
    var activeDeviceId: String?
    var transportMode: TransportMode = .auto {
        didSet { defaults.set(transportMode.wireName, forKey: Self.transportModeKey) }
    }
    var appearance: AppearancePreference = .system {
        didSet { defaults.set(appearance.rawValue, forKey: Self.appearanceKey) }
    }
    var appLockEnabled: Bool = false {
        didSet { defaults.set(appLockEnabled, forKey: Self.appLockKey) }
    }
    var confirmBeforeTrigger: Bool = false {
        didSet { defaults.set(confirmBeforeTrigger, forKey: Self.confirmTriggerKey) }
    }
    var updateUrl: String = "" {
        didSet { defaults.set(updateUrl, forKey: Self.updateUrlKey) }
    }
    var updateUseRemoteAuth: Bool = false {
        didSet { defaults.set(updateUseRemoteAuth, forKey: Self.updateUseRemoteAuthKey) }
    }
    /// Default false per spec §9.1 to keep legacy devices snappy & avoid unnecessary power draw.
    var cameraPreviewEnabled: Bool = false {
        didSet { defaults.set(cameraPreviewEnabled, forKey: Self.camPreviewEnabledKey) }
    }
    var cameraDefaultHd: Bool = false {
        didSet { defaults.set(cameraDefaultHd, forKey: Self.camDefaultHdKey) }
    }
    var floatingDockPlacement: DockPlacement = DockPlacement() {
        didSet {
            defaults.set(floatingDockPlacement.isExpanded, forKey: Self.dockExpandedKey)
            defaults.set(floatingDockPlacement.dockedRight, forKey: Self.dockRightKey)
            defaults.set(floatingDockPlacement.isSnappedToEdge, forKey: Self.dockSnappedKey)
            defaults.set(floatingDockPlacement.xFraction, forKey: Self.dockXFracKey)
            defaults.set(floatingDockPlacement.yFraction, forKey: Self.dockYFracKey)
        }
    }
    var liveActivityEnabled: Bool = true {
        didSet { defaults.set(liveActivityEnabled, forKey: Self.laEnabledKey) }
    }
    var liveActivityCountdown: Bool = true {
        didSet { defaults.set(liveActivityCountdown, forKey: Self.laCountdownKey) }
    }
    var liveActivityLatchOpen: Bool = true {
        didSet { defaults.set(liveActivityLatchOpen, forKey: Self.laLatchKey) }
    }
    var liveActivityCooldown: Bool = true {
        didSet { defaults.set(liveActivityCooldown, forKey: Self.laCooldownKey) }
    }
    var liveActivityInchingReceipt: Bool = true {
        didSet { defaults.set(liveActivityInchingReceipt, forKey: Self.laInchingKey) }
    }
    var liveActivityShowQuickAction: Bool = true {
        didSet { defaults.set(liveActivityShowQuickAction, forKey: Self.laQuickActionKey) }
    }
    var lastEventText: String = "" {
        didSet { defaults.set(lastEventText, forKey: Self.lastEventKey) }
    }
    var lastLinkLabel: String = "" {
        didSet { defaults.set(lastLinkLabel, forKey: Self.lastLinkKey) }
    }

    init() {
        self.transportMode = TransportMode.parse(defaults.string(forKey: Self.transportModeKey))
        self.appearance = AppearancePreference(rawValue: defaults.string(forKey: Self.appearanceKey) ?? "") ?? .system
        self.appLockEnabled = defaults.bool(forKey: Self.appLockKey)
        self.confirmBeforeTrigger = defaults.bool(forKey: Self.confirmTriggerKey)
        self.updateUrl = defaults.string(forKey: Self.updateUrlKey) ?? ""
        self.updateUseRemoteAuth = defaults.bool(forKey: Self.updateUseRemoteAuthKey)
        self.cameraPreviewEnabled = defaults.bool(forKey: Self.camPreviewEnabledKey)
        self.cameraDefaultHd = defaults.bool(forKey: Self.camDefaultHdKey)
        let dockExpanded = (defaults.object(forKey: Self.dockExpandedKey) as? Bool) ?? true
        let dockRight = (defaults.object(forKey: Self.dockRightKey) as? Bool) ?? true
        let dockSnapped = (defaults.object(forKey: Self.dockSnappedKey) as? Bool) ?? true
        let dockX = (defaults.object(forKey: Self.dockXFracKey) as? Double) ?? 1.0
        let dockY = (defaults.object(forKey: Self.dockYFracKey) as? Double) ?? 0.56
        self.floatingDockPlacement = DockPlacement(
            isExpanded: dockExpanded,
            dockedRight: dockRight,
            isSnappedToEdge: dockSnapped,
            xFraction: dockX,
            yFraction: dockY
        )
        self.liveActivityEnabled = (defaults.object(forKey: Self.laEnabledKey) as? Bool) ?? true
        self.liveActivityCountdown = (defaults.object(forKey: Self.laCountdownKey) as? Bool) ?? true
        self.liveActivityLatchOpen = (defaults.object(forKey: Self.laLatchKey) as? Bool) ?? true
        self.liveActivityCooldown = (defaults.object(forKey: Self.laCooldownKey) as? Bool) ?? true
        self.liveActivityInchingReceipt = (defaults.object(forKey: Self.laInchingKey) as? Bool) ?? true
        self.liveActivityShowQuickAction = (defaults.object(forKey: Self.laQuickActionKey) as? Bool) ?? true
        self.lastEventText = defaults.string(forKey: Self.lastEventKey) ?? ""
        self.lastLinkLabel = defaults.string(forKey: Self.lastLinkKey) ?? ""
        self.activeDeviceId = defaults.string(forKey: Self.activeIdKey)
        self.devices = loadDevicesLocked()
        if activeDeviceId == nil || !devices.contains(where: { $0.id == activeDeviceId }) {
            activeDeviceId = devices.first?.id
        }
    }

    var activeDevice: GateDeviceProfile? {
        guard !devices.isEmpty else { return nil }
        if let id = activeDeviceId, let found = devices.first(where: { $0.id == id }) {
            return found
        }
        return devices.first
    }

    func device(matching idOrMac: String?) -> GateDeviceProfile? {
        guard let raw = idOrMac, !raw.isEmpty else { return activeDevice }
        return devices.first(where: { $0.id == raw || $0.deviceId.caseInsensitiveCompare(raw) == .orderedSame }) ?? devices.first
    }

    func setActiveDevice(id: String) {
        lock.lock()
        defaults.set(id, forKey: Self.activeIdKey)
        lock.unlock()
        if Thread.isMainThread {
            activeDeviceId = id
        } else {
            DispatchQueue.main.async { self.activeDeviceId = id }
        }
    }

    func upsertDevice(_ profile: GateDeviceProfile, setActive: Bool = false) {
        lock.lock()
        guard let existingList = loadDevicesCheckedLocked() else {
            lock.unlock()
            return
        }
        var list = existingList
        if let idx = list.firstIndex(where: { $0.id == profile.id }) {
            let existing = list[idx]
            if existing.keyB64 == profile.keyB64 {
                var merged = profile
                merged.lastSentCounter = max(existing.lastSentCounter, profile.lastSentCounter)
                if merged.lastFwVersion.isEmpty {
                    merged.lastFwVersion = existing.lastFwVersion
                }
                list[idx] = merged
            } else {
                list[idx] = profile
            }
        } else {
            list.append(profile)
        }
        saveDevicesLocked(list)
        let shouldActivate = setActive || (activeDeviceId?.isEmpty ?? true)
        if shouldActivate {
            defaults.set(profile.id, forKey: Self.activeIdKey)
        }
        lock.unlock()

        DispatchQueue.main.async {
            self.devices = list
            if shouldActivate {
                self.activeDeviceId = profile.id
            }
        }
    }

    func deleteDevice(id: String) {
        lock.lock()
        guard let existingList = loadDevicesCheckedLocked() else {
            lock.unlock()
            return
        }
        let removedDevId = existingList.first(where: { $0.id == id })?.deviceId.uppercased()
        let list = existingList.filter { $0.id != id }
        saveDevicesLocked(list)
        // Clean up orphaned Admin cam_token when no remaining profile references that deviceId.
        if let removedDevId,
           !list.contains(where: { $0.deviceId.uppercased() == removedDevId }),
           var camMap = loadStringMapCheckedLocked(account: Self.camAdminTokensAccount) {
            if camMap.removeValue(forKey: removedDevId) != nil {
                saveStringMapLocked(camMap, account: Self.camAdminTokensAccount)
            }
        }
        let nextActive = (activeDeviceId == id) ? list.first?.id : activeDeviceId
        if let nextActive {
            defaults.set(nextActive, forKey: Self.activeIdKey)
        } else {
            defaults.removeObject(forKey: Self.activeIdKey)
        }
        lock.unlock()

        DispatchQueue.main.async {
            self.devices = list
            self.activeDeviceId = nextActive
        }
    }

    func renameDevice(id: String, newName: String) {
        let trimmed = newName.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return }
        updateDeviceProfile(id: id) { $0.displayName = trimmed }
    }

    /// Atomically updates non-counter profile fields on top of the latest Keychain record,
    /// guaranteeing `lastSentCounter` is never rolled back.
    func updateDeviceProfile(id: String, transform: (inout GateDeviceProfile) -> Void) {
        lock.lock()
        guard var list = loadDevicesCheckedLocked() else {
            lock.unlock()
            return
        }
        guard let idx = list.firstIndex(where: { $0.id == id }) else {
            lock.unlock()
            return
        }
        let savedCounter = list[idx].lastSentCounter
        var updated = list[idx]
        transform(&updated)
        updated.lastSentCounter = max(savedCounter, updated.lastSentCounter)
        list[idx] = updated
        saveDevicesLocked(list)
        lock.unlock()
        DispatchQueue.main.async { self.devices = list }
    }

    /// Synchronously allocates and persists the next strictly monotonic counter BEFORE transmission.
    func allocateNextCounter(profileId: String) -> UInt32 {
        lock.lock()
        defer { lock.unlock() }
        let nowSec = Int64(Date().timeIntervalSince1970)
        guard var list = loadDevicesCheckedLocked(),
              let idx = list.firstIndex(where: { $0.id == profileId }) else {
            return GateCrypto.computeNextCounter(lastSentCounter: 0, nowEpochSec: nowSec)
        }
        let next = GateCrypto.computeNextCounter(lastSentCounter: list[idx].lastSentCounter, nowEpochSec: nowSec)
        list[idx].lastSentCounter = UInt64(next)
        saveDevicesLocked(list)
        let snapshot = list
        DispatchQueue.main.async { self.devices = snapshot }
        return next
    }

    func syncCounterAtLeast(profileId: String, nextCounterToSend: UInt64) {
        lock.lock()
        defer { lock.unlock() }
        let minLastSent = nextCounterToSend > 0 ? nextCounterToSend - 1 : 0
        var list = loadDevicesLocked()
        guard let idx = list.firstIndex(where: { $0.id == profileId }),
              list[idx].lastSentCounter < minLastSent else { return }
        list[idx].lastSentCounter = minLastSent
        saveDevicesLocked(list)
        let snapshot = list
        DispatchQueue.main.async { self.devices = snapshot }
    }

    func updateGateLocation(id: String, lat: Double?, lng: Double?, radiusM: Int) {
        let clamped = GateDeviceProfile.clampGeofenceRadius(radiusM)
        updateDeviceProfile(id: id) { p in
            if let lat, let lng, (-90.0...90.0).contains(lat), (-180.0...180.0).contains(lng) {
                p.gateLat = GeoMath.roundCoord5(lat)
                p.gateLng = GeoMath.roundCoord5(lng)
            } else {
                p.gateLat = nil
                p.gateLng = nil
            }
            p.geofenceRadiusM = clamped
        }
    }

    func updateCachedFwVersion(profileId: String, fw: String) {
        let clean = fw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !clean.isEmpty, clean != "?" else { return }
        lock.lock()
        defer { lock.unlock() }
        var list = loadDevicesLocked()
        guard let idx = list.firstIndex(where: { $0.id == profileId }),
              list[idx].lastFwVersion != clean else { return }
        list[idx].lastFwVersion = clean
        saveDevicesLocked(list)
        let snapshot = list
        DispatchQueue.main.async { self.devices = snapshot }
    }

    // MARK: - Backup (.mjgbak v2 with localSecrets; backwards-compatible with v1)

    func exportBackupPlaintext() throws -> String {
        lock.lock()
        let list = loadDevicesLocked()
        let active = defaults.string(forKey: Self.activeIdKey)
        let secrets = BackupLocalSecrets(
            camAdminTokens: loadStringMapLocked(account: Self.camAdminTokensAccount),
            homeWifiPasswords: loadStringMapLocked(account: Self.wifiPasswordsAccount),
            intentBroadcastToken: keychain.getString(account: Self.shortcutTokenAccount) ?? ""
        )
        lock.unlock()
        guard !list.isEmpty else {
            throw MJGateCoreError.invalidFormat("当前没有可导出的门控设备")
        }
        return try BackupPayload(activeDeviceId: active, devices: list, localSecrets: secrets).encodePlaintextJson()
    }

    func restoreBackup(_ payload: BackupPayload, replaceAll: Bool) {
        lock.lock()
        let finalList: [GateDeviceProfile]
        if replaceAll {
            finalList = payload.devices
        } else {
            var merged = loadDevicesLocked()
            for incoming in payload.devices {
                if let idx = merged.firstIndex(where: { $0.id == incoming.id }) {
                    let existing = merged[idx]
                    if existing.keyB64 == incoming.keyB64 {
                        var m = incoming
                        m.lastSentCounter = max(existing.lastSentCounter, incoming.lastSentCounter)
                        if m.lastFwVersion.isEmpty { m.lastFwVersion = existing.lastFwVersion }
                        merged[idx] = m
                    } else {
                        merged[idx] = incoming
                    }
                } else {
                    merged.append(incoming)
                }
            }
            finalList = merged
        }
        saveDevicesLocked(finalList)

        // Restore v2 localSecrets when present; legacy v1 (nil) NEVER wipes existing local secrets.
        if let incomingSecrets = payload.localSecrets {
            var camMap = replaceAll ? [:] : loadStringMapLocked(account: Self.camAdminTokensAccount)
            for (k, v) in incomingSecrets.camAdminTokens {
                let ck = k.trimmingCharacters(in: .whitespacesAndNewlines).uppercased()
                let cv = v.trimmingCharacters(in: .whitespacesAndNewlines)
                if !ck.isEmpty && !cv.isEmpty { camMap[ck] = cv }
            }
            saveStringMapLocked(camMap, account: Self.camAdminTokensAccount)

            var wifiMap = replaceAll ? [:] : loadStringMapLocked(account: Self.wifiPasswordsAccount)
            for (k, v) in incomingSecrets.homeWifiPasswords {
                let ck = k.trimmingCharacters(in: .whitespacesAndNewlines)
                let cv = v.trimmingCharacters(in: .whitespacesAndNewlines)
                if !ck.isEmpty && !cv.isEmpty { wifiMap[ck] = cv }
            }
            saveStringMapLocked(wifiMap, account: Self.wifiPasswordsAccount)

            let tok = incomingSecrets.intentBroadcastToken.trimmingCharacters(in: .whitespacesAndNewlines)
            if replaceAll {
                if tok.isEmpty {
                    keychain.remove(account: Self.shortcutTokenAccount)
                } else {
                    keychain.setString(tok, account: Self.shortcutTokenAccount)
                }
            } else if !tok.isEmpty {
                keychain.setString(tok, account: Self.shortcutTokenAccount)
            }
        }

        let chosenActive: String?
        if replaceAll {
            chosenActive = payload.activeDeviceId.flatMap { id in finalList.contains(where: { $0.id == id }) ? id : nil }
                ?? finalList.first?.id
        } else {
            let current = defaults.string(forKey: Self.activeIdKey)
            if let current, finalList.contains(where: { $0.id == current }) {
                chosenActive = current
            } else {
                chosenActive = payload.activeDeviceId.flatMap { id in finalList.contains(where: { $0.id == id }) ? id : nil }
                    ?? finalList.first?.id
            }
        }
        if let chosenActive {
            defaults.set(chosenActive, forKey: Self.activeIdKey)
        }
        lock.unlock()

        DispatchQueue.main.async {
            self.devices = finalList
            self.activeDeviceId = chosenActive
        }
    }

    // MARK: - Local-Only MJCamProxy (:1986) Admin cam_token (Keychain; NEVER in ShareToken/logs)

    func localCamAdminToken(for deviceId: String) -> String {
        let key = deviceId.trimmingCharacters(in: .whitespacesAndNewlines).uppercased()
        guard !key.isEmpty else { return "" }
        lock.lock()
        defer { lock.unlock() }
        return loadStringMapLocked(account: Self.camAdminTokensAccount)[key] ?? ""
    }

    func setLocalCamAdminToken(_ token: String, for deviceId: String) {
        let key = deviceId.trimmingCharacters(in: .whitespacesAndNewlines).uppercased()
        guard !key.isEmpty else { return }
        let val = token.trimmingCharacters(in: .whitespacesAndNewlines)
        lock.lock()
        defer { lock.unlock() }
        guard var map = loadStringMapCheckedLocked(account: Self.camAdminTokensAccount) else { return }
        if val.isEmpty {
            map.removeValue(forKey: key)
        } else {
            map[key] = val
        }
        saveStringMapLocked(map, account: Self.camAdminTokensAccount)
    }

    // MARK: - Shortcut Token (Fail-Closed)

    var shortcutToken: String {
        keychain.getString(account: Self.shortcutTokenAccount) ?? ""
    }

    @discardableResult
    func regenerateShortcutToken() -> String {
        let token = ShortcutAuth.generateToken()
        keychain.setString(token, account: Self.shortcutTokenAccount)
        return token
    }

    func clearShortcutToken() {
        keychain.remove(account: Self.shortcutTokenAccount)
    }

    // MARK: - Keychain Serialization

    /// Returns `nil` ONLY when Keychain read fails with a non-`NotFound` error (so callers never overwrite valid data).
    private func loadDevicesCheckedLocked() -> [GateDeviceProfile]? {
        switch keychain.getStringResult(account: Self.devicesAccount) {
        case .failure:
            return nil
        case .success(let raw):
            guard let raw else { return [] }
            guard let data = raw.data(using: .utf8),
                  let arr = (try? JSONSerialization.jsonObject(with: data)) as? [[String: Any]] else {
                return nil
            }
            return arr.compactMap { try? GateDeviceProfile.fromJsonObject($0) }
        }
    }

    private func loadDevicesLocked() -> [GateDeviceProfile] {
        loadDevicesCheckedLocked() ?? devices
    }

    private func saveDevicesLocked(_ list: [GateDeviceProfile]) {
        let arr = list.map { $0.toJsonObject() }
        guard let data = try? JSONSerialization.data(withJSONObject: arr),
              let str = String(data: data, encoding: .utf8) else {
            return
        }
        _ = keychain.setString(str, account: Self.devicesAccount)
    }

    private func loadStringMapCheckedLocked(account: String) -> [String: String]? {
        switch keychain.getStringResult(account: account) {
        case .failure:
            return nil
        case .success(let raw):
            guard let raw else { return [:] }
            guard let data = raw.data(using: .utf8),
                  let obj = (try? JSONSerialization.jsonObject(with: data)) as? [String: String] else {
                return nil
            }
            return obj
        }
    }

    private func loadStringMapLocked(account: String) -> [String: String] {
        loadStringMapCheckedLocked(account: account) ?? [:]
    }

    private func saveStringMapLocked(_ map: [String: String], account: String) {
        if map.isEmpty {
            keychain.remove(account: account)
            return
        }
        guard let data = try? JSONSerialization.data(withJSONObject: map),
              let str = String(data: data, encoding: .utf8) else {
            return
        }
        _ = keychain.setString(str, account: account)
    }
}
