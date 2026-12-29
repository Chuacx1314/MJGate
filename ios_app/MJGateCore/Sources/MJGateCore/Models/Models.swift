import Foundation

public enum KeyRole: String, Codable, CaseIterable, Sendable {
    case user = "USER"
    case admin = "ADMIN"

    public var wireName: String { rawValue }
    public var shortCode: String { self == .admin ? "A" : "U" }
    public var displayName: String { self == .admin ? "管理员" : "普通用户" }

    public static func parse(_ raw: String?) -> KeyRole {
        guard let v = raw?.trimmingCharacters(in: .whitespacesAndNewlines).uppercased() else {
            return .user
        }
        return (v == "ADMIN" || v == "A") ? .admin : .user
    }
}

public enum TransportLink: String, Codable, CaseIterable, Sendable {
    case lan = "LAN"
    case ble = "BLE"
    case ap = "AP"
    case remote = "REM"
    case offline = "OFF"

    public var shortCode: String { rawValue }
    public var displayLabel: String {
        switch self {
        case .lan: return "LAN 已连接"
        case .ble: return "BLE 已连接"
        case .ap: return "热点已连接"
        case .remote: return "远程已连接"
        case .offline: return "未连接"
        }
    }
}

public enum TransportMode: String, Codable, CaseIterable, Identifiable, Sendable {
    case auto = "AUTO"
    case ble = "BLE"
    case lan = "LAN"
    case ap = "AP"
    case remote = "REMOTE"

    public var id: String { rawValue }
    public var wireName: String { rawValue }

    public var shortLabel: String {
        switch self {
        case .auto: return "自动"
        case .ble: return "蓝牙"
        case .lan: return "LAN"
        case .ap: return "AP"
        case .remote: return "远程"
        }
    }

    public var fullLabel: String {
        switch self {
        case .auto: return "自动（优先 LAN / 远程 / 蓝牙）"
        case .ble: return "仅蓝牙（BLE）"
        case .lan: return "仅局域网（LAN）"
        case .ap: return "仅热点（SoftAP）"
        case .remote: return "仅远程（加密通道）"
        }
    }

    public static func parse(_ raw: String?) -> TransportMode {
        guard let v = raw?.trimmingCharacters(in: .whitespacesAndNewlines).uppercased() else {
            return .auto
        }
        if v == "HA" { return .remote }
        return TransportMode(rawValue: v) ?? .auto
    }
}

public enum RelayMode: String, Codable, CaseIterable, Identifiable, Sendable {
    case inching = "INCHING"
    case latch = "LATCH"
    case momentaryHold = "MOMENTARY_HOLD"
    case interlock = "INTERLOCK"
    case linkage = "LINKAGE"
    case countdown = "COUNTDOWN"

    public var id: String { rawValue }
    public var wireName: String { rawValue }

    public var title: String {
        switch self {
        case .inching: return "点动"
        case .latch: return "自锁"
        case .momentaryHold: return "长按吸合"
        case .interlock: return "双路互锁"
        case .linkage: return "通道联动"
        case .countdown: return "倒计时"
        }
    }

    public var subtitle: String {
        switch self {
        case .inching: return "定时吸合断开"
        case .latch: return "开关翻转"
        case .momentaryHold: return "松开自动断开"
        case .interlock: return "防同时吸合"
        case .linkage: return "触发联动另一路"
        case .countdown: return "定时自动关闭"
        }
    }

    public static func parse(_ raw: String?) -> RelayMode {
        guard let v = raw?.trimmingCharacters(in: .whitespacesAndNewlines).uppercased() else {
            return .inching
        }
        return RelayMode(rawValue: v) ?? .inching
    }
}

public enum PowerPolicy: String, Codable, CaseIterable, Identifiable, Sendable {
    case forceOff = "FORCE_OFF"
    case restore = "RESTORE"
    case on = "ON"

    public var id: String { rawValue }
    public var wireName: String { rawValue }

    public var title: String {
        switch self {
        case .forceOff: return "强制断开"
        case .restore: return "恢复上次"
        case .on: return "吸合"
        }
    }

    public static func parse(_ raw: String?) -> PowerPolicy {
        guard let v = raw?.trimmingCharacters(in: .whitespacesAndNewlines).uppercased() else {
            return .forceOff
        }
        return PowerPolicy(rawValue: v) ?? .forceOff
    }
}

public enum ButtonCircleStyle: String, Codable, CaseIterable, Identifiable, Sendable {
    case white = "W"
    case dark = "D"

    public var id: String { rawValue }
    public var wireCode: String { rawValue }
    public var label: String { self == .white ? "浅色圆钮" : "深色圆钮" }

    public static func parse(_ raw: String?) -> ButtonCircleStyle {
        switch raw?.trimmingCharacters(in: .whitespacesAndNewlines).uppercased() {
        case "D", "DARK", "TONAL": return .dark
        default: return .white
        }
    }
}

public struct GateApiError: Error, LocalizedError, Equatable, Sendable {
    public let code: String
    public let detail: String
    public let retryMs: Int64

    public init(code: String, detail: String = "", retryMs: Int64 = 0) {
        self.code = code
        self.detail = detail.isEmpty ? code : detail
        self.retryMs = retryMs
    }

    public var errorDescription: String? {
        detail.isEmpty ? code : detail
    }
}

public enum RbacGuard {
    /// Includes firmware v1.0.11 `key_reset_counts` and `led_demo`.
    public static let adminCommands: Set<String> = [
        "relay_config_get", "relay_config_set",
        "net_get", "net_set",
        "mqtt_get", "mqtt_set",
        "periph_get", "periph_set",
        "key_list", "key_add", "key_del", "key_rename", "key_reset_counts",
        "logs_get",
        "ota_status", "ota_url", "ota_confirm", "ota_upload",
        "led_demo",
        "reboot", "factory_reset"
    ]

    public static func isAdminCommand(_ cmd: String) -> Bool {
        adminCommands.contains(cmd)
    }

    public static func requireAdmin(role: KeyRole, cmd: String) throws {
        if isAdminCommand(cmd) && role != .admin {
            throw GateApiError(code: "ERR_FORBIDDEN", detail: "需要管理员权限: \(cmd)")
        }
    }
}

/// Home Wi-Fi proximity entry retained for Android <-> iOS interoperability.
public struct HomeWifiEntry: Equatable, Hashable, Codable, Sendable {
    public static let maxEntries = 16
    private static let placeholderBssids: Set<String> = [
        "00:00:00:00:00:00",
        "02:00:00:00:00:00",
        "FF:FF:FF:FF:FF:FF"
    ]

    public let ssid: String
    public let bssid: String

    public init(ssid: String = "", bssid: String = "") {
        self.ssid = ssid
        self.bssid = bssid
    }

    public var isValid: Bool { !ssid.isEmpty || !bssid.isEmpty }
    public var isLocked: Bool { !bssid.isEmpty }

    public var displayLabel: String {
        if !ssid.isEmpty && !bssid.isEmpty {
            return "\(ssid) (锁 ..:\(bssid.suffix(5)))"
        } else if !bssid.isEmpty {
            return "隐藏路由 (..:\(bssid.suffix(5)))"
        } else {
            return ssid
        }
    }

    public var compactWire: String {
        bssid.isEmpty ? ssid : "\(ssid)|\(bssid)"
    }

    public func toJsonObject() -> [String: Any] {
        var obj: [String: Any] = [:]
        if !ssid.isEmpty { obj["ssid"] = ssid }
        if !bssid.isEmpty { obj["bssid"] = bssid }
        return obj
    }

    public static func normalizeSsid(_ raw: String?) -> String {
        var clean = raw?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        if clean.count >= 2 && clean.hasPrefix("\"") && clean.hasSuffix("\"") {
            clean.removeFirst()
            clean.removeLast()
        }
        clean = clean.trimmingCharacters(in: .whitespacesAndNewlines)
        return clean.caseInsensitiveCompare("<unknown ssid>") == .orderedSame ? "" : clean
    }

    public static func normalizeBssid(_ raw: String?) -> String {
        let clean = (raw ?? "")
            .trimmingCharacters(in: .whitespacesAndNewlines)
            .uppercased()
            .replacingOccurrences(of: "-", with: ":")
        let parts = clean.split(separator: ":", omittingEmptySubsequences: false)
        guard parts.count == 6,
              parts.allSatisfy({ p in p.count == 2 && p.allSatisfy({ ("0"..."9").contains($0) || ("A"..."F").contains($0) }) }),
              !placeholderBssids.contains(clean) else {
            return ""
        }
        return clean
    }

    public static func create(ssid: String?, bssid: String?) -> HomeWifiEntry? {
        let s = normalizeSsid(ssid)
        let b = normalizeBssid(bssid)
        guard !s.isEmpty || !b.isEmpty else { return nil }
        return HomeWifiEntry(ssid: s, bssid: b)
    }

    public static func parseManualInput(_ raw: String?) -> HomeWifiEntry? {
        let trimmed = raw?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        guard !trimmed.isEmpty else { return nil }
        let asBssid = normalizeBssid(trimmed)
        return asBssid.isEmpty ? create(ssid: trimmed, bssid: nil) : HomeWifiEntry(ssid: "", bssid: asBssid)
    }

    public static func fromCompactWire(_ raw: String?) -> HomeWifiEntry? {
        let clean = raw?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        guard !clean.isEmpty else { return nil }
        if let idx = clean.firstIndex(of: "|") {
            return create(ssid: String(clean[..<idx]), bssid: String(clean[clean.index(after: idx)...]))
        }
        return create(ssid: clean, bssid: nil)
    }

    public static func fromJsonObject(_ obj: [String: Any]) -> HomeWifiEntry? {
        create(ssid: obj["ssid"] as? String, bssid: obj["bssid"] as? String)
    }

    public static func mergeDedupe(_ list: [HomeWifiEntry], extra: HomeWifiEntry? = nil) -> [HomeWifiEntry] {
        var out: [HomeWifiEntry] = []
        var seen: Set<String> = []
        func tryAdd(_ e: HomeWifiEntry?) {
            guard let e, e.isValid, let norm = create(ssid: e.ssid, bssid: e.bssid) else { return }
            let key = norm.bssid.isEmpty ? "S:\(norm.ssid)" : "B:\(norm.bssid)"
            if seen.insert(key).inserted && out.count < maxEntries {
                out.append(norm)
            }
        }
        for item in list { tryAdd(item) }
        tryAdd(extra)
        return out
    }
}

public struct GateDeviceProfile: Equatable, Identifiable, Codable, Sendable {
    public static let defaultRemoteHeader = "X-Gate-Key"
    public static let defaultGeofenceRadiusM = 300
    public static let minGeofenceRadiusM = 100
    public static let maxGeofenceRadiusM = 5000

    public var id: String
    public var displayName: String
    public var deviceId: String
    public var slotId: Int
    public var role: KeyRole
    public var keyB64: String
    public var lastSentCounter: UInt64
    public var staticIp: String
    public var mdnsHost: String
    public var apSsid: String
    public var apPass: String
    public var remoteUrl: String
    public var remoteHeaderName: String
    public var remoteHeaderValue: String
    public var cfAccessClientId: String
    public var cfAccessClientSecret: String
    public var gateLat: Double?
    public var gateLng: Double?
    public var geofenceRadiusM: Int
    public var ch1Label: String
    public var ch2Label: String
    public var ch1Icon: String
    public var ch2Icon: String
    public var ch1Style: ButtonCircleStyle
    public var ch2Style: ButtonCircleStyle
    public var ch1Mode: RelayMode
    public var ch2Mode: RelayMode
    public var ch1InchingMs: Int
    public var ch2InchingMs: Int
    public var ch1CooldownMs: Int
    public var ch2CooldownMs: Int
    public var ch1CountdownSec: Int
    public var ch2CountdownSec: Int
    public var keyLabel: String
    public var lastFwVersion: String
    public var camLanUrl: String
    public var camRemoteUrl: String
    public var camStreamSd: String
    public var camStreamHd: String
    public var camHeaderName: String
    public var camHeaderValue: String
    public var camReuseGateAuth: Bool
    public var camBasicUser: String
    public var camBasicPass: String
    public var homeWifis: [HomeWifiEntry]

    public init(
        id: String,
        displayName: String = "MJGate",
        deviceId: String,
        slotId: Int,
        role: KeyRole,
        keyB64: String,
        lastSentCounter: UInt64 = 0,
        staticIp: String = "",
        mdnsHost: String = "mjgate.local",
        apSsid: String = "",
        apPass: String = "",
        remoteUrl: String = "",
        remoteHeaderName: String = GateDeviceProfile.defaultRemoteHeader,
        remoteHeaderValue: String = "",
        cfAccessClientId: String = "",
        cfAccessClientSecret: String = "",
        gateLat: Double? = nil,
        gateLng: Double? = nil,
        geofenceRadiusM: Int = GateDeviceProfile.defaultGeofenceRadiusM,
        ch1Label: String = "大门",
        ch2Label: String = "单扇门",
        ch1Icon: String = GateIconCatalog.defaultCh1Icon,
        ch2Icon: String = GateIconCatalog.defaultCh2Icon,
        ch1Style: ButtonCircleStyle = .white,
        ch2Style: ButtonCircleStyle = .white,
        ch1Mode: RelayMode = .inching,
        ch2Mode: RelayMode = .inching,
        ch1InchingMs: Int = 500,
        ch2InchingMs: Int = 500,
        ch1CooldownMs: Int = 800,
        ch2CooldownMs: Int = 800,
        ch1CountdownSec: Int = 60,
        ch2CountdownSec: Int = 60,
        keyLabel: String = "OwnerPhone",
        lastFwVersion: String = "",
        camLanUrl: String = "",
        camRemoteUrl: String = "",
        camStreamSd: String = "",
        camStreamHd: String = "",
        camHeaderName: String = CamProxyDefaults.headerName,
        camHeaderValue: String = "",
        camReuseGateAuth: Bool = true,
        camBasicUser: String = "",
        camBasicPass: String = "",
        homeWifis: [HomeWifiEntry] = []
    ) {
        self.id = id
        let trimmedName = displayName.trimmingCharacters(in: .whitespacesAndNewlines)
        self.displayName = trimmedName.isEmpty ? "MJGate" : trimmedName
        self.deviceId = deviceId.uppercased()
        self.slotId = slotId
        self.role = role
        self.keyB64 = keyB64
        self.lastSentCounter = lastSentCounter
        self.staticIp = staticIp
        self.mdnsHost = mdnsHost
        self.apSsid = apSsid
        self.apPass = apPass
        self.remoteUrl = remoteUrl
        let rh = remoteHeaderName.trimmingCharacters(in: .whitespacesAndNewlines)
        self.remoteHeaderName = rh.isEmpty ? Self.defaultRemoteHeader : rh
        self.remoteHeaderValue = remoteHeaderValue
        self.cfAccessClientId = cfAccessClientId
        self.cfAccessClientSecret = cfAccessClientSecret
        self.gateLat = gateLat
        self.gateLng = gateLng
        self.geofenceRadiusM = Self.clampGeofenceRadius(geofenceRadiusM)
        self.ch1Label = ch1Label
        self.ch2Label = ch2Label
        self.ch1Icon = GateIconCatalog.normalize(ch1Icon, defaultChannel: 1)
        self.ch2Icon = GateIconCatalog.normalize(ch2Icon, defaultChannel: 2)
        self.ch1Style = ch1Style
        self.ch2Style = ch2Style
        self.ch1Mode = ch1Mode
        self.ch2Mode = ch2Mode
        self.ch1InchingMs = ch1InchingMs
        self.ch2InchingMs = ch2InchingMs
        self.ch1CooldownMs = ch1CooldownMs
        self.ch2CooldownMs = ch2CooldownMs
        self.ch1CountdownSec = ch1CountdownSec
        self.ch2CountdownSec = ch2CountdownSec
        self.keyLabel = keyLabel
        self.lastFwVersion = lastFwVersion
        self.camLanUrl = camLanUrl
        self.camRemoteUrl = camRemoteUrl
        self.camStreamSd = camStreamSd
        self.camStreamHd = camStreamHd
        let ch = camHeaderName.trimmingCharacters(in: .whitespacesAndNewlines)
        self.camHeaderName = ch.isEmpty ? CamProxyDefaults.headerName : ch
        self.camHeaderValue = camHeaderValue
        self.camReuseGateAuth = camReuseGateAuth
        self.camBasicUser = camBasicUser
        self.camBasicPass = camBasicPass
        self.homeWifis = HomeWifiEntry.mergeDedupe(homeWifis)
    }

    public func keyBytes() throws -> Data {
        try Base64Codec.decode(keyB64)
    }

    public var shortSuffix: String {
        deviceId.count >= 4 ? String(deviceId.suffix(4)).uppercased() : deviceId.uppercased()
    }

    public var hasRemoteConfig: Bool {
        !remoteUrl.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
    }

    public var hasCameraConfig: Bool {
        let hasUrl = !camLanUrl.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
            || !camRemoteUrl.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
        let hasStream = !camStreamSd.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
            || !camStreamHd.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
        return hasUrl && hasStream
    }

    public var hasDualCameraStreams: Bool {
        let sd = camStreamSd.trimmingCharacters(in: .whitespacesAndNewlines)
        let hd = camStreamHd.trimmingCharacters(in: .whitespacesAndNewlines)
        return !sd.isEmpty && !hd.isEmpty && sd != hd
    }

    public func resolveCameraStream(preferHd: Bool) -> String {
        let sd = camStreamSd.trimmingCharacters(in: .whitespacesAndNewlines)
        let hd = camStreamHd.trimmingCharacters(in: .whitespacesAndNewlines)
        return preferHd ? (hd.isEmpty ? sd : hd) : (sd.isEmpty ? hd : sd)
    }

    public var hasGateLocation: Bool {
        guard let lat = gateLat, let lng = gateLng else { return false }
        return (-90.0...90.0).contains(lat) && (-180.0...180.0).contains(lng)
    }

    public func channelLabel(_ ch: Int) -> String { ch == 2 ? ch2Label : ch1Label }
    public func channelIcon(_ ch: Int) -> String { ch == 2 ? ch2Icon : ch1Icon }
    public func channelStyle(_ ch: Int) -> ButtonCircleStyle { ch == 2 ? ch2Style : ch1Style }
    public func channelMode(_ ch: Int) -> RelayMode { ch == 2 ? ch2Mode : ch1Mode }
    public func channelCooldownMs(_ ch: Int) -> Int { ch == 2 ? ch2CooldownMs : ch1CooldownMs }
    public func channelInchingMs(_ ch: Int) -> Int { ch == 2 ? ch2InchingMs : ch1InchingMs }
    public func channelCountdownSec(_ ch: Int) -> Int { ch == 2 ? ch2CountdownSec : ch1CountdownSec }

    public static func clampGeofenceRadius(_ raw: Int) -> Int {
        min(max(raw, minGeofenceRadiusM), maxGeofenceRadiusM)
    }

    /// Serializes using exact Android `GateDeviceProfile.toJson()` keys for `.mjgbak` compatibility.
    public func toJsonObject() -> [String: Any] {
        var j: [String: Any] = [
            "id": id,
            "displayName": displayName,
            "deviceId": deviceId,
            "slotId": slotId,
            "role": role.wireName,
            "keyB64": keyB64,
            "lastSentCounter": lastSentCounter,
            "staticIp": staticIp,
            "mdnsHost": mdnsHost,
            "apSsid": apSsid,
            "apPass": apPass,
            "remoteUrl": remoteUrl,
            "remoteHeaderName": remoteHeaderName.isEmpty ? Self.defaultRemoteHeader : remoteHeaderName,
            "remoteHeaderValue": remoteHeaderValue,
            "cfAccessClientId": cfAccessClientId,
            "cfAccessClientSecret": cfAccessClientSecret,
            "geofenceRadiusM": Self.clampGeofenceRadius(geofenceRadiusM),
            "ch1Label": ch1Label,
            "ch2Label": ch2Label,
            "ch1Icon": ch1Icon,
            "ch2Icon": ch2Icon,
            "ch1Style": ch1Style.wireCode,
            "ch2Style": ch2Style.wireCode,
            "ch1Mode": ch1Mode.wireName,
            "ch2Mode": ch2Mode.wireName,
            "ch1InchingMs": ch1InchingMs,
            "ch2InchingMs": ch2InchingMs,
            "ch1CooldownMs": ch1CooldownMs,
            "ch2CooldownMs": ch2CooldownMs,
            "ch1CountdownSec": ch1CountdownSec,
            "ch2CountdownSec": ch2CountdownSec,
            "keyLabel": keyLabel,
            "lastFwVersion": lastFwVersion,
            "camLanUrl": camLanUrl,
            "camRemoteUrl": camRemoteUrl,
            "camStreamSd": camStreamSd,
            "camStreamHd": camStreamHd,
            "camHeaderName": camHeaderName.isEmpty ? CamProxyDefaults.headerName : camHeaderName,
            "camHeaderValue": camHeaderValue,
            "camReuseGateAuth": camReuseGateAuth,
            "camBasicUser": camBasicUser,
            "camBasicPass": camBasicPass
        ]
        if hasGateLocation, let lat = gateLat, let lng = gateLng {
            j["gateLat"] = lat
            j["gateLng"] = lng
        }
        let cleanHw = HomeWifiEntry.mergeDedupe(homeWifis)
        if !cleanHw.isEmpty {
            j["homeWifis"] = cleanHw.map { $0.toJsonObject() }
        }
        return j
    }

    public static func fromJsonObject(_ j: [String: Any]) throws -> GateDeviceProfile {
        guard let id = j["id"] as? String, !id.isEmpty,
              let deviceId = j["deviceId"] as? String, !deviceId.isEmpty,
              let keyB64 = j["keyB64"] as? String, !keyB64.isEmpty,
              let slotNum = j["slotId"] as? NSNumber,
              CFGetTypeID(slotNum) != CFBooleanGetTypeID(),
              (0...15).contains(slotNum.intValue),
              (try? Base64Codec.decode(keyB64))?.count == GateCrypto.keyLength else {
            throw MJGateCoreError.invalidFormat("设备配置缺少必要字段或密钥无效")
        }
        let rawLat = (j["gateLat"] as? NSNumber)?.doubleValue
        let rawLng = (j["gateLng"] as? NSNumber)?.doubleValue
        let validGeo: Bool
        if let lat = rawLat, let lng = rawLng {
            validGeo = (-90.0...90.0).contains(lat) && (-180.0...180.0).contains(lng)
        } else {
            validGeo = false
        }

        var parsedHws: [HomeWifiEntry] = []
        if let arr = j["homeWifis"] as? [[String: Any]] {
            for item in arr {
                if let e = HomeWifiEntry.fromJsonObject(item) { parsedHws.append(e) }
            }
        }

        let displayNameRaw = (j["displayName"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        let keyLabelRaw = (j["keyLabel"] as? String) ?? "MJGate"
        let safeCounter: UInt64 = {
            guard let num = j["lastSentCounter"] as? NSNumber,
                  CFGetTypeID(num) != CFBooleanGetTypeID() else { return 0 }
            let d = num.doubleValue
            guard d.isFinite, d >= 0 else { return 0 }
            if d >= Double(UInt32.max) { return UInt64(UInt32.max) }
            return UInt64(d)
        }()
        let reuseGate = (j["camReuseGateAuth"] as? Bool) ?? true
        let rawCamHeader = (j["camHeaderName"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        let resolvedCamHeader: String
        if rawCamHeader.isEmpty || (!reuseGate && rawCamHeader.caseInsensitiveCompare(defaultRemoteHeader) == .orderedSame) {
            resolvedCamHeader = CamProxyDefaults.headerName
        } else {
            resolvedCamHeader = rawCamHeader
        }
        return GateDeviceProfile(
            id: id,
            displayName: displayNameRaw.isEmpty ? "MJGate" : displayNameRaw,
            deviceId: deviceId.uppercased(),
            slotId: slotNum.intValue,
            role: KeyRole.parse(j["role"] as? String),
            keyB64: keyB64,
            lastSentCounter: safeCounter,
            staticIp: j["staticIp"] as? String ?? "",
            mdnsHost: j["mdnsHost"] as? String ?? "mjgate.local",
            apSsid: j["apSsid"] as? String ?? "",
            apPass: j["apPass"] as? String ?? "",
            remoteUrl: j["remoteUrl"] as? String ?? "",
            remoteHeaderName: j["remoteHeaderName"] as? String ?? defaultRemoteHeader,
            remoteHeaderValue: j["remoteHeaderValue"] as? String ?? "",
            cfAccessClientId: j["cfAccessClientId"] as? String ?? "",
            cfAccessClientSecret: j["cfAccessClientSecret"] as? String ?? "",
            gateLat: validGeo ? rawLat : nil,
            gateLng: validGeo ? rawLng : nil,
            geofenceRadiusM: (j["geofenceRadiusM"] as? NSNumber)?.intValue ?? defaultGeofenceRadiusM,
            ch1Label: j["ch1Label"] as? String ?? "大门",
            ch2Label: j["ch2Label"] as? String ?? "单扇门",
            ch1Icon: GateIconCatalog.normalize(j["ch1Icon"] as? String, defaultChannel: 1),
            ch2Icon: GateIconCatalog.normalize(j["ch2Icon"] as? String, defaultChannel: 2),
            ch1Style: ButtonCircleStyle.parse(j["ch1Style"] as? String),
            ch2Style: ButtonCircleStyle.parse(j["ch2Style"] as? String),
            ch1Mode: RelayMode.parse(j["ch1Mode"] as? String),
            ch2Mode: RelayMode.parse(j["ch2Mode"] as? String),
            ch1InchingMs: (j["ch1InchingMs"] as? NSNumber)?.intValue ?? 500,
            ch2InchingMs: (j["ch2InchingMs"] as? NSNumber)?.intValue ?? 500,
            ch1CooldownMs: (j["ch1CooldownMs"] as? NSNumber)?.intValue ?? 800,
            ch2CooldownMs: (j["ch2CooldownMs"] as? NSNumber)?.intValue ?? 800,
            ch1CountdownSec: (j["ch1CountdownSec"] as? NSNumber)?.intValue ?? 60,
            ch2CountdownSec: (j["ch2CountdownSec"] as? NSNumber)?.intValue ?? 60,
            keyLabel: keyLabelRaw.isEmpty ? "MJGate" : keyLabelRaw,
            lastFwVersion: j["lastFwVersion"] as? String ?? "",
            camLanUrl: j["camLanUrl"] as? String ?? "",
            camRemoteUrl: j["camRemoteUrl"] as? String ?? "",
            camStreamSd: j["camStreamSd"] as? String ?? "",
            camStreamHd: j["camStreamHd"] as? String ?? "",
            camHeaderName: resolvedCamHeader,
            camHeaderValue: j["camHeaderValue"] as? String ?? "",
            camReuseGateAuth: reuseGate,
            camBasicUser: j["camBasicUser"] as? String ?? "",
            camBasicPass: j["camBasicPass"] as? String ?? "",
            homeWifis: parsedHws
        )
    }
}

public struct DeviceInfo: Equatable, Sendable {
    public let deviceId: String
    public let model: String
    public let fw: String
    public let proto: Int
    public let pairOpen: Bool
    public let slot0Bound: Bool
    public let link: String
    public let lockedOut: Bool

    public init(
        deviceId: String,
        model: String,
        fw: String,
        proto: Int,
        pairOpen: Bool,
        slot0Bound: Bool,
        link: String,
        lockedOut: Bool
    ) {
        self.deviceId = deviceId
        self.model = model
        self.fw = fw
        self.proto = proto
        self.pairOpen = pairOpen
        self.slot0Bound = slot0Bound
        self.link = link
        self.lockedOut = lockedOut
    }
}

public struct DeviceStatus: Equatable, Sendable {
    public let fw: String
    public let proto: Int
    public let uptimeS: Int64
    public let ch1: Bool
    public let ch2: Bool
    public let ch1RemMs: Int64
    public let ch2RemMs: Int64
    public let link: String
    public let staOk: Bool
    public let staIp: String
    public let rssi: Int
    public let apOn: Bool
    public let apIp: String
    public let pairOpen: Bool
    public let mqttOk: Bool
    public let otaPart: String
    public let otaPending: Bool
    /// Firmware v1.0.11+ BLE TX power in dBm (e.g. 9).
    public let bleTxDbm: Int?

    public init(
        fw: String,
        proto: Int,
        uptimeS: Int64,
        ch1: Bool,
        ch2: Bool,
        ch1RemMs: Int64,
        ch2RemMs: Int64,
        link: String,
        staOk: Bool,
        staIp: String,
        rssi: Int,
        apOn: Bool,
        apIp: String,
        pairOpen: Bool,
        mqttOk: Bool,
        otaPart: String,
        otaPending: Bool,
        bleTxDbm: Int? = nil
    ) {
        self.fw = fw
        self.proto = proto
        self.uptimeS = uptimeS
        self.ch1 = ch1
        self.ch2 = ch2
        self.ch1RemMs = ch1RemMs
        self.ch2RemMs = ch2RemMs
        self.link = link
        self.staOk = staOk
        self.staIp = staIp
        self.rssi = rssi
        self.apOn = apOn
        self.apIp = apIp
        self.pairOpen = pairOpen
        self.mqttOk = mqttOk
        self.otaPart = otaPart
        self.otaPending = otaPending
        self.bleTxDbm = bleTxDbm
    }
}

public struct RelayChannelConfig: Equatable, Sendable {
    public var ch: Int
    public var label: String
    public var mode: RelayMode
    public var inchingMs: Int
    public var cooldownMs: Int
    public var maxOnSec: Int
    public var interlockDeadMs: Int
    public var countdownSec: Int
    public var powerPolicy: PowerPolicy

    public init(
        ch: Int,
        label: String,
        mode: RelayMode,
        inchingMs: Int,
        cooldownMs: Int,
        maxOnSec: Int,
        interlockDeadMs: Int,
        countdownSec: Int,
        powerPolicy: PowerPolicy
    ) {
        self.ch = ch
        self.label = label
        self.mode = mode
        self.inchingMs = inchingMs
        self.cooldownMs = cooldownMs
        self.maxOnSec = maxOnSec
        self.interlockDeadMs = interlockDeadMs
        self.countdownSec = countdownSec
        self.powerPolicy = powerPolicy
    }
}

public struct LinkageConfig: Equatable, Sendable {
    public var enabled: Bool
    public var triggerCh: Int
    public var targetCh: Int
    public var delayMs: Int
    public var targetOffSec: Int

    public init(enabled: Bool, triggerCh: Int, targetCh: Int, delayMs: Int, targetOffSec: Int) {
        self.enabled = enabled
        self.triggerCh = triggerCh
        self.targetCh = targetCh
        self.delayMs = delayMs
        self.targetOffSec = targetOffSec
    }
}

public struct RelayAllConfig: Equatable, Sendable {
    public var channels: [RelayChannelConfig]
    public var linkage: LinkageConfig

    public init(channels: [RelayChannelConfig], linkage: LinkageConfig) {
        self.channels = channels
        self.linkage = linkage
    }
}

public enum RelayConfigValidator {
    public static func validate(_ channel: RelayChannelConfig) -> String? {
        guard (1...2).contains(channel.ch) else { return "通道编号必须为 1 或 2" }
        guard (100...60_000).contains(channel.inchingMs) else { return "点动时长范围 100~60000 ms" }
        guard (0...10_000).contains(channel.cooldownMs) else { return "防连击冷却范围 0~10000 ms" }
        guard (0...Int(Int32.max)).contains(channel.maxOnSec) else { return "最长通电保护范围 0~\(Int32.max) 秒" }
        guard (50...5_000).contains(channel.interlockDeadMs) else { return "互锁死区延时范围 50~5000 ms" }
        guard (1...86_400).contains(channel.countdownSec) else { return "倒计时范围 1~86400 秒" }
        return nil
    }

    public static func validate(_ linkage: LinkageConfig) -> String? {
        guard (1...2).contains(linkage.triggerCh), (1...2).contains(linkage.targetCh) else {
            return "联动通道必须为 1 或 2"
        }
        if linkage.enabled && linkage.triggerCh == linkage.targetCh {
            return "触发与目标通道不能相同"
        }
        guard (0...60_000).contains(linkage.delayMs) else { return "触发延时范围 0~60000 ms" }
        guard (0...86_400).contains(linkage.targetOffSec) else { return "目标自动关闭范围 0~86400 秒" }
        return nil
    }
}

public struct KeySlotInfo: Equatable, Identifiable, Sendable {
    public var id: Int { slotId }
    public let slotId: Int
    public let role: KeyRole
    public let name: String
    public let lastCounter: UInt64
    public let useCount: UInt64

    public init(slotId: Int, role: KeyRole, name: String, lastCounter: UInt64, useCount: UInt64) {
        self.slotId = slotId
        self.role = role
        self.name = name
        self.lastCounter = lastCounter
        self.useCount = useCount
    }
}

public struct IssuedKeyResult: Equatable, Sendable {
    public let slotId: Int
    public let role: KeyRole
    public let name: String
    public let keyB64: String

    public init(slotId: Int, role: KeyRole, name: String, keyB64: String) {
        self.slotId = slotId
        self.role = role
        self.name = name
        self.keyB64 = keyB64
    }
}

public struct NetConfigModel: Equatable, Sendable {
    public var wifiEnabled: Bool
    public var staSsid: String
    public var staIp: String
    public var useStaticIp: Bool
    public var staticIp: String
    public var staticGw: String
    public var staticMask: String
    public var staticDns: String
    public var apSsid: String
    public var apAlwaysOn: Bool
    public var apOfflineDelaySec: Int
    public var mdnsHost: String
    public var bleName: String

    public init(
        wifiEnabled: Bool,
        staSsid: String,
        staIp: String,
        useStaticIp: Bool,
        staticIp: String,
        staticGw: String,
        staticMask: String,
        staticDns: String,
        apSsid: String,
        apAlwaysOn: Bool,
        apOfflineDelaySec: Int,
        mdnsHost: String,
        bleName: String = ""
    ) {
        self.wifiEnabled = wifiEnabled
        self.staSsid = staSsid
        self.staIp = staIp
        self.useStaticIp = useStaticIp
        self.staticIp = staticIp
        self.staticGw = staticGw
        self.staticMask = staticMask
        self.staticDns = staticDns
        self.apSsid = apSsid
        self.apAlwaysOn = apAlwaysOn
        self.apOfflineDelaySec = apOfflineDelaySec
        self.mdnsHost = mdnsHost
        self.bleName = bleName
    }
}

public enum BleNameValidator {
    public static let maxUtf8Bytes = 23

    public static func validate(_ raw: String) -> String? {
        if raw.isEmpty { return nil }
        let byteCount = raw.utf8.count
        if byteCount > maxUtf8Bytes {
            return "蓝牙广播名不能超过 \(maxUtf8Bytes) 字节（当前 \(byteCount) 字节，中文约占 3 字节/字）"
        }
        for scalar in raw.unicodeScalars {
            if scalar.value < 0x20 || scalar.value == 0x7F {
                return "蓝牙广播名不能包含控制字符"
            }
        }
        return nil
    }
}

public struct MqttConfigModel: Equatable, Sendable {
    public var enabled: Bool
    public var connected: Bool
    public var host: String
    public var port: Int
    public var user: String
    public var topicPrefix: String

    public init(enabled: Bool, connected: Bool, host: String, port: Int, user: String, topicPrefix: String) {
        self.enabled = enabled
        self.connected = connected
        self.host = host
        self.port = port
        self.user = user
        self.topicPrefix = topicPrefix
    }
}

public struct PeriphConfigModel: Equatable, Sendable {
    public var buttonLock: Bool
    public var ttlLocked: Bool
    public var rf433Enabled: Bool
    public var ledEnabled: Bool

    public init(buttonLock: Bool, ttlLocked: Bool, rf433Enabled: Bool, ledEnabled: Bool = true) {
        self.buttonLock = buttonLock
        self.ttlLocked = ttlLocked
        self.rf433Enabled = rf433Enabled
        self.ledEnabled = ledEnabled
    }
}

public enum CamProxyDefaults {
    public static let headerName = "X-Cam-Token"
    public static let proxyPort = 1986
    public static let presetStreams: [String] = ["cw500_sub", "cw500"]
}

public struct AuditLogEntry: Equatable, Identifiable, Sendable {
    public var id: UInt64 { seq }
    public let seq: UInt64
    public let uptimeS: Int64
    public let src: String
    public let ch: Int
    public let slotId: Int?
    public let actor: String
    public let action: String
    public let detail: String

    public init(seq: UInt64, uptimeS: Int64, src: String, ch: Int, slotId: Int?, actor: String, action: String, detail: String) {
        self.seq = seq
        self.uptimeS = uptimeS
        self.src = src
        self.ch = ch
        self.slotId = slotId
        self.actor = actor
        self.action = action
        self.detail = detail
    }
}

public struct OtaStatusModel: Equatable, Sendable {
    public let fw: String
    public let part: String
    public let pendingVerify: Bool
    public let state: String
    public let progress: Int
    public let err: String

    public init(fw: String, part: String, pendingVerify: Bool, state: String, progress: Int, err: String) {
        self.fw = fw
        self.part = part
        self.pendingVerify = pendingVerify
        self.state = state
        self.progress = progress
        self.err = err
    }
}
