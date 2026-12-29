import Foundation

/// Full MJG1: offline share token matching Android ShareToken.kt.
public struct ShareToken: Equatable, Sendable {
    public static let prefix = "MJG1:"

    public var v: Int
    public var deviceId: String
    public var slotId: Int
    public var role: KeyRole
    public var name: String
    public var keyB64: String
    public var ip: String?
    public var host: String?
    public var apSsid: String?
    public var apPass: String?
    public var displayName: String?
    public var ch1Label: String?
    public var ch2Label: String?
    public var ch1Icon: String?
    public var ch2Icon: String?
    public var ch1Style: ButtonCircleStyle?
    public var ch2Style: ButtonCircleStyle?
    public var ch1Mode: RelayMode?
    public var ch2Mode: RelayMode?
    public var ch1InchingMs: Int?
    public var ch2InchingMs: Int?
    public var remoteUrl: String?
    public var remoteHeaderName: String?
    public var remoteHeaderValue: String?
    public var cfAccessClientId: String?
    public var cfAccessClientSecret: String?
    public var gateLat: Double?
    public var gateLng: Double?
    public var geofenceRadiusM: Int?
    public var camLanUrl: String?
    public var camRemoteUrl: String?
    public var camStreamSd: String?
    public var camStreamHd: String?
    public var camHeaderName: String?
    public var camHeaderValue: String?
    public var camReuseGateAuth: Bool
    public var camBasicUser: String?
    public var camBasicPass: String?
    public var homeWifis: [HomeWifiEntry]?
    public var updateUrl: String?

    public init(
        v: Int = 1,
        deviceId: String,
        slotId: Int,
        role: KeyRole,
        name: String,
        keyB64: String,
        ip: String? = nil,
        host: String? = "mjgate.local",
        apSsid: String? = nil,
        apPass: String? = nil,
        displayName: String? = nil,
        ch1Label: String? = nil,
        ch2Label: String? = nil,
        ch1Icon: String? = nil,
        ch2Icon: String? = nil,
        ch1Style: ButtonCircleStyle? = nil,
        ch2Style: ButtonCircleStyle? = nil,
        ch1Mode: RelayMode? = nil,
        ch2Mode: RelayMode? = nil,
        ch1InchingMs: Int? = nil,
        ch2InchingMs: Int? = nil,
        remoteUrl: String? = nil,
        remoteHeaderName: String? = nil,
        remoteHeaderValue: String? = nil,
        cfAccessClientId: String? = nil,
        cfAccessClientSecret: String? = nil,
        gateLat: Double? = nil,
        gateLng: Double? = nil,
        geofenceRadiusM: Int? = nil,
        camLanUrl: String? = nil,
        camRemoteUrl: String? = nil,
        camStreamSd: String? = nil,
        camStreamHd: String? = nil,
        camHeaderName: String? = nil,
        camHeaderValue: String? = nil,
        camReuseGateAuth: Bool = true,
        camBasicUser: String? = nil,
        camBasicPass: String? = nil,
        homeWifis: [HomeWifiEntry]? = nil,
        updateUrl: String? = nil
    ) {
        self.v = v
        self.deviceId = deviceId
        self.slotId = slotId
        self.role = role
        self.name = name
        self.keyB64 = keyB64
        self.ip = ip
        self.host = host
        self.apSsid = apSsid
        self.apPass = apPass
        self.displayName = displayName
        self.ch1Label = ch1Label
        self.ch2Label = ch2Label
        self.ch1Icon = ch1Icon
        self.ch2Icon = ch2Icon
        self.ch1Style = ch1Style
        self.ch2Style = ch2Style
        self.ch1Mode = ch1Mode
        self.ch2Mode = ch2Mode
        self.ch1InchingMs = ch1InchingMs
        self.ch2InchingMs = ch2InchingMs
        self.remoteUrl = remoteUrl
        self.remoteHeaderName = remoteHeaderName
        self.remoteHeaderValue = remoteHeaderValue
        self.cfAccessClientId = cfAccessClientId
        self.cfAccessClientSecret = cfAccessClientSecret
        self.gateLat = gateLat
        self.gateLng = gateLng
        self.geofenceRadiusM = geofenceRadiusM
        self.camLanUrl = camLanUrl
        self.camRemoteUrl = camRemoteUrl
        self.camStreamSd = camStreamSd
        self.camStreamHd = camStreamHd
        self.camHeaderName = camHeaderName
        self.camHeaderValue = camHeaderValue
        self.camReuseGateAuth = camReuseGateAuth
        self.camBasicUser = camBasicUser
        self.camBasicPass = camBasicPass
        self.homeWifis = homeWifis
        self.updateUrl = updateUrl
    }

    public func encode() throws -> String {
        var j: [String: Any] = [
            "v": v,
            "id": deviceId.uppercased(),
            "s": slotId,
            "r": role.shortCode,
            "n": name,
            "k": keyB64
        ]
        func setNonBlank(_ key: String, _ val: String?) {
            guard let t = val?.trimmingCharacters(in: .whitespacesAndNewlines), !t.isEmpty else { return }
            j[key] = t
        }
        setNonBlank("ip", ip)
        setNonBlank("host", host)
        if let apSsid, !apSsid.isEmpty { j["ap"] = apSsid }
        if let apPass, !apPass.isEmpty { j["app"] = apPass }
        setNonBlank("dn", displayName)
        setNonBlank("l1", ch1Label)
        setNonBlank("l2", ch2Label)
        setNonBlank("i1", ch1Icon)
        setNonBlank("i2", ch2Icon)
        if let ch1Style, ch1Style != .white { j["s1"] = ch1Style.wireCode }
        if let ch2Style, ch2Style != .white { j["s2"] = ch2Style.wireCode }
        if let ch1Mode { j["m1"] = ch1Mode.wireName }
        if let ch2Mode { j["m2"] = ch2Mode.wireName }
        if let ch1InchingMs { j["ms1"] = ch1InchingMs }
        if let ch2InchingMs { j["ms2"] = ch2InchingMs }

        if let ru = remoteUrl?.trimmingCharacters(in: .whitespacesAndNewlines), !ru.isEmpty {
            j["ru"] = ru
            let hdr = remoteHeaderName?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
            if !hdr.isEmpty && hdr.caseInsensitiveCompare(GateDeviceProfile.defaultRemoteHeader) != .orderedSame {
                j["rhn"] = hdr
            }
            setNonBlank("rhv", remoteHeaderValue)
            setNonBlank("cfid", cfAccessClientId)
            setNonBlank("cfs", cfAccessClientSecret)
        }
        if let lat = gateLat, let lng = gateLng, (-90.0...90.0).contains(lat), (-180.0...180.0).contains(lng) {
            j["lat"] = GeoMath.roundCoord5(lat)
            j["lng"] = GeoMath.roundCoord5(lng)
            if let rad = geofenceRadiusM {
                j["rad"] = GateDeviceProfile.clampGeofenceRadius(rad)
            }
        }
        let hasCamLan = !(camLanUrl?.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ?? true)
        let hasCamRem = !(camRemoteUrl?.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ?? true)
        if hasCamLan || hasCamRem {
            setNonBlank("clu", camLanUrl)
            setNonBlank("cru", camRemoteUrl)
            setNonBlank("csd", camStreamSd)
            setNonBlank("chd", camStreamHd)
            if !camReuseGateAuth {
                j["cra"] = false
                let chn = camHeaderName?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
                if !chn.isEmpty && chn.caseInsensitiveCompare(CamProxyDefaults.headerName) != .orderedSame {
                    j["chn"] = chn
                }
                setNonBlank("chv", camHeaderValue)
            }
            setNonBlank("cbu", camBasicUser)
            if let camBasicPass, !camBasicPass.isEmpty { j["cbp"] = camBasicPass }
        }
        if let homeWifis {
            let clean = HomeWifiEntry.mergeDedupe(homeWifis)
            if !clean.isEmpty {
                j["hw"] = clean.map { $0.compactWire }
            }
        }
        setNonBlank("upd", updateUrl)

        let data = try JSONSerialization.data(withJSONObject: j, options: [.sortedKeys])
        return Self.prefix + Base64Codec.encodeURLNoPad(data)
    }

    public func toDeviceProfile(idPrefix: String? = nil) -> GateDeviceProfile {
        let upId = deviceId.uppercased()
        let dn = displayName?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        return GateDeviceProfile(
            id: idPrefix ?? "\(upId)_\(slotId)",
            displayName: dn.isEmpty ? "MJGate" : dn,
            deviceId: upId,
            slotId: slotId,
            role: role,
            keyB64: keyB64,
            lastSentCounter: 0,
            staticIp: ip ?? "",
            mdnsHost: host ?? "mjgate.local",
            apSsid: apSsid ?? "",
            apPass: apPass ?? "",
            remoteUrl: remoteUrl ?? "",
            remoteHeaderName: remoteHeaderName ?? GateDeviceProfile.defaultRemoteHeader,
            remoteHeaderValue: remoteHeaderValue ?? "",
            cfAccessClientId: cfAccessClientId ?? "",
            cfAccessClientSecret: cfAccessClientSecret ?? "",
            gateLat: gateLat,
            gateLng: gateLng,
            geofenceRadiusM: geofenceRadiusM ?? GateDeviceProfile.defaultGeofenceRadiusM,
            ch1Label: ch1Label ?? "大门",
            ch2Label: ch2Label ?? "单扇门",
            ch1Icon: ch1Icon ?? GateIconCatalog.defaultCh1Icon,
            ch2Icon: ch2Icon ?? GateIconCatalog.defaultCh2Icon,
            ch1Style: ch1Style ?? .white,
            ch2Style: ch2Style ?? .white,
            ch1Mode: ch1Mode ?? .inching,
            ch2Mode: ch2Mode ?? .inching,
            ch1InchingMs: ch1InchingMs ?? 500,
            ch2InchingMs: ch2InchingMs ?? 500,
            keyLabel: name,
            camLanUrl: camLanUrl ?? "",
            camRemoteUrl: camRemoteUrl ?? "",
            camStreamSd: camStreamSd ?? "",
            camStreamHd: camStreamHd ?? "",
            camHeaderName: camHeaderName ?? GateDeviceProfile.defaultRemoteHeader,
            camHeaderValue: camHeaderValue ?? "",
            camReuseGateAuth: camReuseGateAuth,
            camBasicUser: camBasicUser ?? "",
            camBasicPass: camBasicPass ?? "",
            homeWifis: homeWifis ?? []
        )
    }

    public static func fromDeviceProfile(_ p: GateDeviceProfile, slotId: Int, role: KeyRole, keyName: String, keyB64: String, updateUrl: String? = nil) -> ShareToken {
        ShareToken(
            deviceId: p.deviceId,
            slotId: slotId,
            role: role,
            name: keyName,
            keyB64: keyB64,
            ip: p.staticIp.isEmpty ? nil : p.staticIp,
            host: p.mdnsHost.isEmpty ? "mjgate.local" : p.mdnsHost,
            apSsid: p.apSsid.isEmpty ? nil : p.apSsid,
            apPass: p.apPass.isEmpty ? nil : p.apPass,
            displayName: p.displayName.isEmpty ? nil : p.displayName,
            ch1Label: p.ch1Label.isEmpty ? nil : p.ch1Label,
            ch2Label: p.ch2Label.isEmpty ? nil : p.ch2Label,
            ch1Icon: p.ch1Icon,
            ch2Icon: p.ch2Icon,
            ch1Style: p.ch1Style,
            ch2Style: p.ch2Style,
            ch1Mode: p.ch1Mode,
            ch2Mode: p.ch2Mode,
            ch1InchingMs: p.ch1InchingMs,
            ch2InchingMs: p.ch2InchingMs,
            remoteUrl: p.remoteUrl.isEmpty ? nil : p.remoteUrl,
            remoteHeaderName: p.remoteHeaderName,
            remoteHeaderValue: p.remoteHeaderValue.isEmpty ? nil : p.remoteHeaderValue,
            cfAccessClientId: p.cfAccessClientId.isEmpty ? nil : p.cfAccessClientId,
            cfAccessClientSecret: p.cfAccessClientSecret.isEmpty ? nil : p.cfAccessClientSecret,
            gateLat: p.gateLat,
            gateLng: p.gateLng,
            geofenceRadiusM: p.hasGateLocation ? p.geofenceRadiusM : nil,
            camLanUrl: p.camLanUrl.isEmpty ? nil : p.camLanUrl,
            camRemoteUrl: p.camRemoteUrl.isEmpty ? nil : p.camRemoteUrl,
            camStreamSd: p.camStreamSd.isEmpty ? nil : p.camStreamSd,
            camStreamHd: p.camStreamHd.isEmpty ? nil : p.camStreamHd,
            camHeaderName: p.camHeaderName,
            camHeaderValue: p.camHeaderValue.isEmpty ? nil : p.camHeaderValue,
            camReuseGateAuth: p.camReuseGateAuth,
            camBasicUser: p.camBasicUser.isEmpty ? nil : p.camBasicUser,
            camBasicPass: p.camBasicPass.isEmpty ? nil : p.camBasicPass,
            homeWifis: p.homeWifis.isEmpty ? nil : p.homeWifis,
            updateUrl: updateUrl
        )
    }

    public static func decode(_ raw: String) throws -> ShareToken {
        let trimmed = raw
            .trimmingCharacters(in: .whitespacesAndNewlines)
            .replacingOccurrences(of: "\n", with: "")
            .replacingOccurrences(of: "\r", with: "")
            .replacingOccurrences(of: " ", with: "")
        guard trimmed.hasPrefix(prefix) else {
            throw MJGateCoreError.invalidFormat("口令必须以 MJG1: 开头")
        }
        let body = String(trimmed.dropFirst(prefix.count))
        guard !body.isEmpty else {
            throw MJGateCoreError.invalidFormat("分享口令内容为空")
        }
        let data = try Base64Codec.decodeURL(body)
        guard let j = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] else {
            throw MJGateCoreError.invalidFormat("分享口令 JSON 格式无效")
        }
        guard let vNum = j["v"] as? NSNumber, CFGetTypeID(vNum) != CFBooleanGetTypeID() else {
            throw MJGateCoreError.invalidFormat("不支持的口令版本")
        }
        let v = vNum.intValue
        guard v == 1 else {
            throw MJGateCoreError.invalidFormat("不支持的口令版本: v=\(v)")
        }
        guard let rawId = j["id"] as? String else {
            throw MJGateCoreError.invalidFormat("缺少设备 ID")
        }
        let id = rawId.uppercased()
        guard id.count == 12, id.allSatisfy({ ("0"..."9").contains($0) || ("A"..."F").contains($0) }) else {
            throw MJGateCoreError.invalidFormat("无效的设备 ID: \(id)")
        }
        guard let slotNum = j["s"] as? NSNumber, CFGetTypeID(slotNum) != CFBooleanGetTypeID(),
              (0...15).contains(slotNum.intValue) else {
            throw MJGateCoreError.invalidFormat("无效槽位号")
        }
        let slotId = slotNum.intValue
        guard let roleRaw = (j["r"] as? String)?.uppercased() else {
            throw MJGateCoreError.invalidFormat("缺少角色字段")
        }
        let role: KeyRole
        switch roleRaw {
        case "A", "ADMIN": role = .admin
        case "U", "USER": role = .user
        default: throw MJGateCoreError.invalidFormat("无效角色: \(roleRaw)")
        }
        let rawName = (j["n"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        let name = rawName.isEmpty ? "MJGate User" : rawName
        guard let keyB64 = j["k"] as? String else {
            throw MJGateCoreError.invalidFormat("缺少密钥字段")
        }
        let keyBytes = try Base64Codec.decode(keyB64)
        guard keyBytes.count == GateCrypto.keyLength else {
            throw MJGateCoreError.invalidFormat("AES 密钥长度必须为 16 字节")
        }

        func nonEmpty(_ key: String) -> String? {
            guard let s = j[key] as? String, !s.isEmpty else { return nil }
            return s
        }
        let latNum = (j["lat"] as? NSNumber).flatMap { CFGetTypeID($0) != CFBooleanGetTypeID() ? $0 : nil }
        let lngNum = (j["lng"] as? NSNumber).flatMap { CFGetTypeID($0) != CFBooleanGetTypeID() ? $0 : nil }
        let rawLat = latNum?.doubleValue
        let rawLng = lngNum?.doubleValue
        let validGeo: Bool
        if let lat = rawLat, let lng = rawLng, lat.isFinite, lng.isFinite {
            validGeo = (-90.0...90.0).contains(lat) && (-180.0...180.0).contains(lng)
        } else {
            validGeo = false
        }
        let radNum = (j["rad"] as? NSNumber).flatMap { CFGetTypeID($0) != CFBooleanGetTypeID() ? $0 : nil }
        let rad = (validGeo && radNum != nil)
            ? GateDeviceProfile.clampGeofenceRadius(radNum!.intValue)
            : nil

        var hws: [HomeWifiEntry]? = nil
        if let arr = j["hw"] as? [String] {
            let parsed = arr.compactMap { HomeWifiEntry.fromCompactWire($0) }
            let merged = HomeWifiEntry.mergeDedupe(parsed)
            if !merged.isEmpty { hws = merged }
        }

        return ShareToken(
            v: v,
            deviceId: id,
            slotId: slotId,
            role: role,
            name: name,
            keyB64: keyB64,
            ip: nonEmpty("ip"),
            host: nonEmpty("host") ?? "mjgate.local",
            apSsid: nonEmpty("ap"),
            apPass: nonEmpty("app"),
            displayName: nonEmpty("dn"),
            ch1Label: nonEmpty("l1"),
            ch2Label: nonEmpty("l2"),
            ch1Icon: nonEmpty("i1"),
            ch2Icon: nonEmpty("i2"),
            ch1Style: nonEmpty("s1").map { ButtonCircleStyle.parse($0) },
            ch2Style: nonEmpty("s2").map { ButtonCircleStyle.parse($0) },
            ch1Mode: nonEmpty("m1").map { RelayMode.parse($0) },
            ch2Mode: nonEmpty("m2").map { RelayMode.parse($0) },
            ch1InchingMs: (j["ms1"] as? NSNumber)?.intValue,
            ch2InchingMs: (j["ms2"] as? NSNumber)?.intValue,
            remoteUrl: nonEmpty("ru"),
            remoteHeaderName: nonEmpty("rhn"),
            remoteHeaderValue: nonEmpty("rhv"),
            cfAccessClientId: nonEmpty("cfid"),
            cfAccessClientSecret: nonEmpty("cfs"),
            gateLat: validGeo ? rawLat : nil,
            gateLng: validGeo ? rawLng : nil,
            geofenceRadiusM: rad,
            camLanUrl: nonEmpty("clu"),
            camRemoteUrl: nonEmpty("cru"),
            camStreamSd: nonEmpty("csd"),
            camStreamHd: nonEmpty("chd"),
            camHeaderName: nonEmpty("chn"),
            camHeaderValue: nonEmpty("chv"),
            camReuseGateAuth: (j["cra"] as? Bool) ?? true,
            camBasicUser: nonEmpty("cbu"),
            camBasicPass: nonEmpty("cbp"),
            homeWifis: hws,
            updateUrl: nonEmpty("upd")
        )
    }
}
