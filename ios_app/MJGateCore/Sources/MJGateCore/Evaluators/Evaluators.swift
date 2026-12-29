import Foundation

// MARK: - GeoMath

public enum GeoZone: String, Equatable, Sendable {
    case near
    case far
    case unknown
}

public struct GeoCheckResult: Equatable, Sendable {
    public let zone: GeoZone
    public let distanceMeters: Double?
    public let accuracyMeters: Double?
    public let radiusMeters: Int
    public let note: String

    public init(zone: GeoZone, distanceMeters: Double? = nil, accuracyMeters: Double? = nil, radiusMeters: Int = GateDeviceProfile.defaultGeofenceRadiusM, note: String = "") {
        self.zone = zone
        self.distanceMeters = distanceMeters
        self.accuracyMeters = accuracyMeters
        self.radiusMeters = radiusMeters
        self.note = note
    }
}

public enum GeoMath {
    private static let earthRadiusM = 6_371_000.0
    public static let maxFixAgeMs: Int64 = 5 * 60 * 1000
    public static let maxFixAccuracyM: Double = 1000.0
    public static let maxClockSkewMs: Int64 = 60_000
    public static let defaultUnknownAccuracyM: Double = 50.0

    public static func normalizeFixAgeMs(nowMs: Int64, fixTimeMs: Int64) -> Int64? {
        guard fixTimeMs > 0 else { return nil }
        let raw = nowMs - fixTimeMs
        if raw >= -maxClockSkewMs && raw <= 0 { return 0 }
        if raw > 0 { return raw }
        return nil
    }

    public static func normalizeAccuracyM(hasAccuracy: Bool, rawAccuracy: Double) -> Double {
        if !hasAccuracy || rawAccuracy.isNaN || rawAccuracy <= 0 {
            return defaultUnknownAccuracyM
        }
        return rawAccuracy
    }

    public static func haversineMeters(lat1: Double, lng1: Double, lat2: Double, lng2: Double) -> Double {
        let dLat = (lat2 - lat1) * .pi / 180.0
        let dLng = (lng2 - lng1) * .pi / 180.0
        let rLat1 = lat1 * .pi / 180.0
        let rLat2 = lat2 * .pi / 180.0
        let a = pow(sin(dLat / 2.0), 2) + cos(rLat1) * cos(rLat2) * pow(sin(dLng / 2.0), 2)
        let clamped = min(max(a, 0.0), 1.0)
        return 2.0 * earthRadiusM * asin(sqrt(clamped))
    }

    public static func roundCoord5(_ value: Double) -> Double {
        (value * 100_000.0).rounded() / 100_000.0
    }

    public static func formatDistance(_ meters: Double) -> String {
        if meters >= 1000.0 {
            return String(format: "%.1fkm", meters / 1000.0)
        }
        return "\(Int(meters))m"
    }

    public static func evaluateZone(
        phoneLat: Double?,
        phoneLng: Double?,
        accuracyM: Double?,
        ageMs: Int64?,
        gateLat: Double?,
        gateLng: Double?,
        radiusM: Int
    ) -> GeoCheckResult {
        let clamped = GateDeviceProfile.clampGeofenceRadius(radiusM)
        guard let gLat = gateLat, let gLng = gateLng, (-90.0...90.0).contains(gLat), (-180.0...180.0).contains(gLng) else {
            return GeoCheckResult(zone: .unknown, radiusMeters: clamped, note: "未设置门控位置")
        }
        guard let pLat = phoneLat, let pLng = phoneLng, (-90.0...90.0).contains(pLat), (-180.0...180.0).contains(pLng) else {
            return GeoCheckResult(zone: .unknown, radiusMeters: clamped, note: "暂无缓存定位")
        }
        guard let ageMs, ageMs >= 0, ageMs <= maxFixAgeMs else {
            return GeoCheckResult(zone: .unknown, radiusMeters: clamped, note: "定位缓存已过期")
        }
        guard let acc = accuracyM, acc > 0, acc <= maxFixAccuracyM else {
            return GeoCheckResult(zone: .unknown, accuracyMeters: accuracyM, radiusMeters: clamped, note: "定位精度不足")
        }
        let dist = haversineMeters(lat1: pLat, lng1: pLng, lat2: gLat, lng2: gLng)
        let effective = max(0.0, dist - acc)
        if effective > Double(clamped) {
            return GeoCheckResult(
                zone: .far,
                distanceMeters: dist,
                accuracyMeters: acc,
                radiusMeters: clamped,
                note: "距约 \(formatDistance(dist))（已短路本地）"
            )
        }
        return GeoCheckResult(
            zone: .near,
            distanceMeters: dist,
            accuracyMeters: acc,
            radiusMeters: clamped,
            note: "距约 \(formatDistance(dist))"
        )
    }
}

// MARK: - Dirty Checkers

public struct NetworkFormState: Equatable, Sendable {
    public var wifiEnabled: Bool = true
    public var wifiSsid: String = ""
    public var wifiPass: String = ""
    public var dhcp: Bool = true
    public var ip: String = ""
    public var gw: String = ""
    public var mask: String = ""
    public var mdns: String = "mjgate.local"
    public var apSsid: String = ""
    public var apPass: String = ""
    public var apAlwaysOn: Bool = false
    public var apOfflineDelaySec: Int = 60
    public var bleName: String = ""
    public var mqttEnabled: Bool = false
    public var mqttHost: String = ""
    public var mqttPort: Int = 1883
    public var mqttUser: String = ""
    public var mqttPass: String = ""
    public var mqttPrefix: String = "mjgate"
    public var remoteUrl: String = ""
    public var remoteHeaderName: String = GateDeviceProfile.defaultRemoteHeader
    public var remoteHeaderValue: String = ""
    public var cfAccessClientId: String = ""
    public var cfAccessClientSecret: String = ""

    public init() {}
}

public struct NetworkDirtyDiff: Equatable, Sendable {
    public let localChanged: Bool
    public let netDeviceChanged: Bool
    public let mqttDeviceChanged: Bool
    public let deviceAttemptedWhileUnsynced: Bool

    public var hasAnyChange: Bool {
        localChanged || netDeviceChanged || mqttDeviceChanged || deviceAttemptedWhileUnsynced
    }
}

public enum NetworkDirtyChecker {
    public static func compute(
        initialProfile: GateDeviceProfile,
        loadedNet: NetConfigModel?,
        loadedMqtt: MqttConfigModel?,
        initialFormSnapshot: NetworkFormState,
        current: NetworkFormState
    ) -> NetworkDirtyDiff {
        func t(_ s: String) -> String { s.trimmingCharacters(in: .whitespacesAndNewlines) }
        let cleanIp = t(current.ip)
        let expectedStaticIp = (!current.dhcp && !cleanIp.isEmpty) ? cleanIp : t(initialProfile.staticIp)
        let mdnsOrDef = t(current.mdns).isEmpty ? "mjgate.local" : t(current.mdns)
        let initMdnsOrDef = t(initialProfile.mdnsHost).isEmpty ? "mjgate.local" : t(initialProfile.mdnsHost)
        let hdrOrDef = t(current.remoteHeaderName).isEmpty ? GateDeviceProfile.defaultRemoteHeader : t(current.remoteHeaderName)
        let initHdrOrDef = t(initialProfile.remoteHeaderName).isEmpty ? GateDeviceProfile.defaultRemoteHeader : t(initialProfile.remoteHeaderName)

        let localChanged =
            expectedStaticIp != t(initialProfile.staticIp) ||
            mdnsOrDef != initMdnsOrDef ||
            (!t(current.apSsid).isEmpty && t(current.apSsid) != t(initialProfile.apSsid)) ||
            (current.apPass.count >= 8 && current.apPass != initialProfile.apPass) ||
            t(current.remoteUrl) != t(initialProfile.remoteUrl) ||
            hdrOrDef != initHdrOrDef ||
            t(current.remoteHeaderValue) != t(initialProfile.remoteHeaderValue) ||
            t(current.cfAccessClientId) != t(initialProfile.cfAccessClientId) ||
            t(current.cfAccessClientSecret) != t(initialProfile.cfAccessClientSecret)

        let netDiffFromSnap =
            current.wifiEnabled != initialFormSnapshot.wifiEnabled ||
            t(current.wifiSsid) != t(initialFormSnapshot.wifiSsid) ||
            !current.wifiPass.isEmpty ||
            current.dhcp != initialFormSnapshot.dhcp ||
            t(current.ip) != t(initialFormSnapshot.ip) ||
            t(current.gw) != t(initialFormSnapshot.gw) ||
            t(current.mask) != t(initialFormSnapshot.mask) ||
            t(current.mdns) != t(initialFormSnapshot.mdns) ||
            t(current.apSsid) != t(initialFormSnapshot.apSsid) ||
            !current.apPass.isEmpty ||
            current.apAlwaysOn != initialFormSnapshot.apAlwaysOn ||
            current.apOfflineDelaySec != initialFormSnapshot.apOfflineDelaySec ||
            t(current.bleName) != t(initialFormSnapshot.bleName)

        let mqttDiffFromSnap =
            current.mqttEnabled != initialFormSnapshot.mqttEnabled ||
            t(current.mqttHost) != t(initialFormSnapshot.mqttHost) ||
            current.mqttPort != initialFormSnapshot.mqttPort ||
            t(current.mqttUser) != t(initialFormSnapshot.mqttUser) ||
            !current.mqttPass.isEmpty ||
            t(current.mqttPrefix) != t(initialFormSnapshot.mqttPrefix)

        if loadedNet == nil || loadedMqtt == nil {
            let unsynced = (loadedNet == nil && netDiffFromSnap) || (loadedMqtt == nil && mqttDiffFromSnap)
            let netChanged = loadedNet.map { computeNetChanged($0, current) } ?? false
            let mqttChanged = loadedMqtt.map { computeMqttChanged($0, current) } ?? false
            return NetworkDirtyDiff(
                localChanged: localChanged,
                netDeviceChanged: netChanged,
                mqttDeviceChanged: mqttChanged,
                deviceAttemptedWhileUnsynced: unsynced
            )
        }
        return NetworkDirtyDiff(
            localChanged: localChanged,
            netDeviceChanged: computeNetChanged(loadedNet!, current),
            mqttDeviceChanged: computeMqttChanged(loadedMqtt!, current),
            deviceAttemptedWhileUnsynced: false
        )
    }

    private static func computeNetChanged(_ loaded: NetConfigModel, _ cur: NetworkFormState) -> Bool {
        func t(_ s: String) -> String { s.trimmingCharacters(in: .whitespacesAndNewlines) }
        return cur.wifiEnabled != loaded.wifiEnabled ||
            t(cur.wifiSsid) != t(loaded.staSsid) ||
            !cur.wifiPass.isEmpty ||
            cur.dhcp != (!loaded.useStaticIp) ||
            t(cur.ip) != t(loaded.staticIp) ||
            t(cur.gw) != t(loaded.staticGw) ||
            (t(cur.mask).isEmpty ? "255.255.255.0" : t(cur.mask)) != (t(loaded.staticMask).isEmpty ? "255.255.255.0" : t(loaded.staticMask)) ||
            t(cur.apSsid) != t(loaded.apSsid) ||
            !cur.apPass.isEmpty ||
            cur.apAlwaysOn != loaded.apAlwaysOn ||
            cur.apOfflineDelaySec != loaded.apOfflineDelaySec ||
            t(cur.bleName) != t(loaded.bleName)
    }

    private static func computeMqttChanged(_ loaded: MqttConfigModel, _ cur: NetworkFormState) -> Bool {
        func t(_ s: String) -> String { s.trimmingCharacters(in: .whitespacesAndNewlines) }
        let pfx = t(cur.mqttPrefix).isEmpty ? "mjgate" : t(cur.mqttPrefix)
        let loadedPfx = t(loaded.topicPrefix).isEmpty ? "mjgate" : t(loaded.topicPrefix)
        return cur.mqttEnabled != loaded.enabled ||
            t(cur.mqttHost) != t(loaded.host) ||
            cur.mqttPort != loaded.port ||
            t(cur.mqttUser) != t(loaded.user) ||
            !cur.mqttPass.isEmpty ||
            pfx != loadedPfx
    }
}

public struct RelayDirtyDiff: Equatable, Sendable {
    public let ch1Changed: Bool
    public let ch2Changed: Bool
    public let linkageChanged: Bool
    public let iconChanged: Bool
    public let deviceAttemptedWhileUnsynced: Bool

    public var hasAnyChange: Bool {
        ch1Changed || ch2Changed || linkageChanged || iconChanged || deviceAttemptedWhileUnsynced
    }
}

public enum RelayDirtyChecker {
    public static func compute(
        loadedConfig: RelayAllConfig?,
        loadedIcons: (String, String),
        loadedStyles: (ButtonCircleStyle, ButtonCircleStyle),
        initialFormChannels: [RelayChannelConfig],
        initialFormLinkage: LinkageConfig,
        currentChannels: [RelayChannelConfig],
        currentLinkage: LinkageConfig,
        currentIcons: (String, String),
        currentStyles: (ButtonCircleStyle, ButtonCircleStyle)
    ) -> RelayDirtyDiff {
        let iconChanged = (currentIcons != loadedIcons) || (currentStyles != loadedStyles)
        guard let loadedConfig else {
            let hwTouched = (currentChannels != initialFormChannels) || (currentLinkage != initialFormLinkage)
            return RelayDirtyDiff(
                ch1Changed: false,
                ch2Changed: false,
                linkageChanged: false,
                iconChanged: iconChanged,
                deviceAttemptedWhileUnsynced: hwTouched
            )
        }
        let ch1Changed = currentChannels.first != loadedConfig.channels.first
        let ch2Changed = (currentChannels.count > 1 ? currentChannels[1] : nil) != (loadedConfig.channels.count > 1 ? loadedConfig.channels[1] : nil)
        let linkageChanged = currentLinkage != loadedConfig.linkage
        return RelayDirtyDiff(
            ch1Changed: ch1Changed,
            ch2Changed: ch2Changed,
            linkageChanged: linkageChanged,
            iconChanged: iconChanged,
            deviceAttemptedWhileUnsynced: false
        )
    }
}

// MARK: - OTA Poll Evaluator

public enum OtaPollAction: Equatable, Sendable {
    case `continue`
    case successRebooting
    case failed
}

public struct OtaPollDecision: Equatable, Sendable {
    public let action: OtaPollAction
    public let displayStage: String
    public let progress: Int
}

public enum OtaPollEvaluator {
    public static func evaluate(_ status: OtaStatusModel) -> OtaPollDecision {
        let stateUp = status.state.trimmingCharacters(in: .whitespacesAndNewlines).uppercased()
        let pct = min(max(status.progress, 0), 100)
        if !status.err.isEmpty || stateUp.contains("FAIL") || stateUp.contains("ERROR") || stateUp.hasPrefix("ERR") {
            let msg = status.err.isEmpty ? (status.state.isEmpty ? "升级失败" : status.state) : status.err
            return OtaPollDecision(action: .failed, displayStage: "升级失败：\(msg)", progress: pct)
        }
        let inIntermediateStage = stateUp.contains("DOWNLOAD") || stateUp.contains("FETCH") || stateUp.contains("VERIFY")
        if stateUp == "DONE" || stateUp == "SUCCESS" || stateUp == "REBOOTING" || stateUp == "OK" || (pct >= 100 && !inIntermediateStage) {
            return OtaPollDecision(action: .successRebooting, displayStage: "下载校验完成，设备重启中...", progress: 100)
        }
        let stage: String
        if stateUp.contains("DOWNLOAD") || stateUp.contains("FETCH") {
            stage = "设备正在拉取固件... \(pct)%"
        } else if stateUp.contains("FLASH") || stateUp.contains("WRITE") {
            stage = "正在写入新分区... \(pct)%"
        } else if stateUp.contains("VERIFY") {
            stage = "正在校验固件完整性... \(pct)%"
        } else if stateUp.isEmpty || stateUp == "IDLE" {
            stage = "等待设备开始拉取..."
        } else {
            stage = "状态：\(status.state) (\(pct)%)"
        }
        return OtaPollDecision(action: .continue, displayStage: stage, progress: pct)
    }

    public static func shouldTreatDisconnectAsReboot(lastProgress: Int) -> Bool {
        lastProgress >= 80
    }
}

// MARK: - App Update Parser (iOS .ipa priority + Same-Origin guard)

public struct AppReleaseInfo: Equatable, Sendable {
    public let versionCode: Int?
    public let versionName: String
    public let downloadUrl: String
    public let sha256: String?
    public let changelog: String
    public let sourceKind: String
    public let isIpaAsset: Bool
}

public enum AppUpdateParser {
    public static func normalizeCheckUrl(_ raw: String) -> String {
        let clean = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !clean.isEmpty else { return "" }
        guard let url = URL(string: clean),
              let host = url.host?.lowercased(),
              host == "github.com" else {
            return clean
        }
        let parts = url.pathComponents.filter { $0 != "/" && !$0.isEmpty }
        guard parts.count >= 2 else { return clean }
        let owner = parts[0]
        var repo = parts[1]
        if repo.hasSuffix(".git") {
            repo = String(repo.dropLast(4))
        }
        return "https://api.github.com/repos/\(owner)/\(repo)/releases/latest"
    }

    public static func normalizeReleasesListUrl(_ raw: String) -> String {
        let clean = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !clean.isEmpty else { return "" }
        guard let url = URL(string: clean),
              let host = url.host?.lowercased(),
              host == "github.com" else {
            return clean
        }
        let parts = url.pathComponents.filter { $0 != "/" && !$0.isEmpty }
        guard parts.count >= 2 else { return clean }
        let owner = parts[0]
        var repo = parts[1]
        if repo.hasSuffix(".git") {
            repo = String(repo.dropLast(4))
        }
        return "https://api.github.com/repos/\(owner)/\(repo)/releases?per_page=15"
    }

    public static func parseReleasesArray(sourceUrl: String, body: String) throws -> AppReleaseInfo {
        guard let data = body.trimmingCharacters(in: .whitespacesAndNewlines).data(using: .utf8),
              let arr = (try? JSONSerialization.jsonObject(with: data)) as? [[String: Any]] else {
            return try parseReleaseJson(sourceUrl: sourceUrl, body: body)
        }
        var best: AppReleaseInfo?
        for item in arr {
            guard (item["draft"] as? Bool) != true,
                  (item["prerelease"] as? Bool) != true else { continue }
            guard let tag = (item["tag_name"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines),
                  tag.lowercased().hasPrefix("ios-v") else {
                continue
            }
            guard let itemData = try? JSONSerialization.data(withJSONObject: item),
                  let itemStr = String(data: itemData, encoding: .utf8),
                  let parsed = try? parseReleaseJson(sourceUrl: sourceUrl, body: itemStr) else {
                continue
            }
            if let currentBest = best {
                if compareSemVer(parsed.versionName, currentBest.versionName) > 0 {
                    best = parsed
                }
            } else {
                best = parsed
            }
        }
        guard let best else {
            throw MJGateCoreError.invalidFormat("仓库中暂未找到已发布的 ios-v* (.ipa) 版本")
        }
        return best
    }

    public static func isNewerThan(_ candidate: AppReleaseInfo, currentVersion: String) -> Bool {
        compareSemVer(candidate.versionName, currentVersion) > 0
    }

    public static func isSameOrigin(_ urlA: String, _ urlB: String) -> Bool {
        guard let a = URL(string: urlA.trimmingCharacters(in: .whitespacesAndNewlines)),
              let b = URL(string: urlB.trimmingCharacters(in: .whitespacesAndNewlines)),
              let sa = a.scheme?.lowercased(),
              let sb = b.scheme?.lowercased(),
              let ha = a.host?.lowercased(),
              let hb = b.host?.lowercased() else {
            return false
        }
        func port(_ u: URL, _ scheme: String) -> Int {
            if let p = u.port { return p }
            return scheme == "https" ? 443 : (scheme == "http" ? 80 : -1)
        }
        return sa == sb && ha == hb && port(a, sa) == port(b, sb)
    }

    public static func parseReleaseJson(sourceUrl: String, body: String) throws -> AppReleaseInfo {
        guard let data = body.trimmingCharacters(in: .whitespacesAndNewlines).data(using: .utf8),
              let j = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] else {
            throw MJGateCoreError.invalidFormat("更新信息 JSON 格式无效")
        }

        if let tagRaw = j["tag_name"] as? String, let assets = j["assets"] as? [[String: Any]] {
            var ver = tagRaw.trimmingCharacters(in: .whitespacesAndNewlines)
            if ver.lowercased().hasPrefix("ios-v") { ver = String(ver.dropFirst(5)) }
            else if ver.hasPrefix("v") || ver.hasPrefix("V") { ver = String(ver.dropFirst()) }
            guard !ver.isEmpty else {
                throw MJGateCoreError.invalidFormat("GitHub Release 缺少版本号 tag_name")
            }
            var chosen: [String: Any]?
            for a in assets {
                let name = (a["name"] as? String ?? "").lowercased()
                guard name.hasSuffix(".ipa") else { continue }
                chosen = a
                break
            }
            guard let asset = chosen,
                  let dlUrl = (asset["browser_download_url"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines),
                  dlUrl.lowercased().hasPrefix("https://") || dlUrl.lowercased().hasPrefix("http://") else {
                throw MJGateCoreError.invalidFormat("最新 Release 中未找到 .ipa 安装包")
            }
            let releaseBody = (j["body"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
            let digestRaw = (asset["digest"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
            let digestStripped = digestRaw.lowercased().hasPrefix("sha256:") ? String(digestRaw.dropFirst(7)) : digestRaw
            let fromDigest = extractHex64(digestStripped)
            let fromBody = extractShaFromText(releaseBody)
            return AppReleaseInfo(
                versionCode: nil,
                versionName: ver,
                downloadUrl: dlUrl,
                sha256: fromDigest ?? fromBody,
                changelog: String(releaseBody.prefix(1500)),
                sourceKind: "GitHub Releases",
                isIpaAsset: true
            )
        }

        let vCode = (j["versionCode"] as? NSNumber)?.intValue
        var vName = (j["versionName"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        if vName.hasPrefix("v") || vName.hasPrefix("V") { vName = String(vName.dropFirst()) }
        guard !vName.isEmpty || (vCode ?? 0) > 0 else {
            throw MJGateCoreError.invalidFormat("version.json 缺少 versionCode 或 versionName")
        }
        let ipaUrlRaw = (j["ipaUrl"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        let apkUrlRaw = (j["apkUrl"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        let chosenRaw = !ipaUrlRaw.isEmpty ? ipaUrlRaw : apkUrlRaw
        guard !chosenRaw.isEmpty else {
            throw MJGateCoreError.invalidFormat("version.json 缺少 ipaUrl")
        }
        let resolved: String
        if chosenRaw.lowercased().hasPrefix("http://") || chosenRaw.lowercased().hasPrefix("https://") {
            resolved = chosenRaw
        } else if let base = URL(string: sourceUrl), let rel = URL(string: chosenRaw, relativeTo: base)?.absoluteURL {
            resolved = rel.absoluteString
        } else {
            resolved = chosenRaw
        }
        let rawSha = (j["sha256"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        let shaStripped = rawSha.lowercased().hasPrefix("sha256:") ? String(rawSha.dropFirst(7)) : rawSha
        let sha = extractHex64(shaStripped)
        return AppReleaseInfo(
            versionCode: vCode,
            versionName: vName.isEmpty ? "v\(vCode ?? 0)" : vName,
            downloadUrl: resolved,
            sha256: sha,
            changelog: String(((j["changelog"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines).prefix(1500)),
            sourceKind: "自建更新源",
            isIpaAsset: !ipaUrlRaw.isEmpty || resolved.lowercased().hasSuffix(".ipa")
        )
    }

    public static func compareSemVer(_ a: String, _ b: String) -> Int {
        func parts(_ s: String) -> [Int] {
            var clean = s.trimmingCharacters(in: .whitespacesAndNewlines)
            if clean.lowercased().hasPrefix("ios-v") { clean = String(clean.dropFirst(5)) }
            else if clean.hasPrefix("v") || clean.hasPrefix("V") { clean = String(clean.dropFirst()) }
            clean = clean.components(separatedBy: "-").first ?? clean
            clean = clean.components(separatedBy: "+").first ?? clean
            return clean.split(separator: ".").map { seg in
                Int(seg.prefix(while: { ("0"..."9").contains($0) })) ?? 0
            }
        }
        let pa = parts(a)
        let pb = parts(b)
        let maxLen = max(pa.count, pb.count)
        for i in 0..<maxLen {
            let va = i < pa.count ? pa[i] : 0
            let vb = i < pb.count ? pb[i] : 0
            if va != vb { return va < vb ? -1 : 1 }
        }
        return 0
    }

    private static func extractHex64(_ s: String) -> String? {
        let lower = s.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        guard lower.count == 64, lower.allSatisfy({ ("0"..."9").contains($0) || ("a"..."f").contains($0) }) else {
            return nil
        }
        return lower
    }

    private static func extractShaFromText(_ text: String) -> String? {
        let pattern = #"(?:sha-?256[:\s=]+)([0-9a-fA-F]{64})"#
        guard let regex = try? NSRegularExpression(pattern: pattern, options: [.caseInsensitive]),
              let match = regex.firstMatch(in: text, range: NSRange(text.startIndex..., in: text)),
              match.numberOfRanges >= 2,
              let range = Range(match.range(at: 1), in: text) else {
            return nil
        }
        return text[range].lowercased()
    }
}

// MARK: - Camera Handoff Matcher (M3)

public struct CameraHandoffTicket: Equatable, Sendable {
    public let deviceId: String
    public let streamName: String
    public let createdAtMs: Int64

    public init(deviceId: String, streamName: String, createdAtMs: Int64) {
        self.deviceId = deviceId
        self.streamName = streamName
        self.createdAtMs = createdAtMs
    }
}

public enum CameraHandoffMatcher {
    public static let watchdogMs: Int64 = 4_000

    public static func canReuse(
        ticket: CameraHandoffTicket?,
        deviceId: String,
        streamName: String,
        nowMs: Int64
    ) -> Bool {
        guard let ticket else { return false }
        let age = nowMs - ticket.createdAtMs
        guard age >= 0, age <= watchdogMs else { return false }
        return ticket.deviceId.caseInsensitiveCompare(deviceId) == .orderedSame &&
            ticket.streamName == streamName
    }
}

// MARK: - GateFeedbackPalette

public enum GateFeedbackPalette {
    public struct CirclePalette: Equatable, Sendable {
        public let bgHex: UInt32
        public let iconHex: UInt32

        public init(bgHex: UInt32, iconHex: UInt32) {
            self.bgHex = bgHex
            self.iconHex = iconHex
        }
    }

    public static let whiteIdle = CirclePalette(bgHex: 0xFFFFFF, iconHex: 0x131314)
    public static let whiteSendPulse = CirclePalette(bgHex: 0xDADCE0, iconHex: 0x131314)
    public static let darkIdle = CirclePalette(bgHex: 0x282A2C, iconHex: 0xE3E3E3)
    public static let darkSendPulse = CirclePalette(bgHex: 0x42464B, iconHex: 0xFFFFFF)

    public static let success = CirclePalette(bgHex: 0x6DD58C, iconHex: 0x131314)
    public static let successLan = CirclePalette(bgHex: 0x6DD58C, iconHex: 0x131314)
    public static let successBle = CirclePalette(bgHex: 0x7FB2D4, iconHex: 0x131314)
    public static let successAp = CirclePalette(bgHex: 0x5EC4C4, iconHex: 0x131314)
    public static let successRemote = CirclePalette(bgHex: 0xB497F0, iconHex: 0x131314)
    public static let error = CirclePalette(bgHex: 0xE56B6F, iconHex: 0xFFFFFF)
    public static let cooldown = CirclePalette(bgHex: 0x3C3F43, iconHex: 0x9AA0A6)

    public static func success(for link: TransportLink?) -> CirclePalette {
        switch link {
        case .lan: return successLan
        case .ble: return successBle
        case .ap: return successAp
        case .remote: return successRemote
        default: return successLan
        }
    }

    public static func idle(for style: ButtonCircleStyle) -> CirclePalette {
        style == .white ? whiteIdle : darkIdle
    }

    public static func pulseTarget(for style: ButtonCircleStyle) -> CirclePalette {
        style == .white ? whiteSendPulse : darkSendPulse
    }

    public static func relativeLuminance(_ rgb: UInt32) -> Double {
        func ch(_ v: UInt32) -> Double {
            let s = Double(v & 0xFF) / 255.0
            return s <= 0.03928 ? s / 12.92 : pow((s + 0.055) / 1.055, 2.4)
        }
        return 0.2126 * ch(rgb >> 16) + 0.7152 * ch(rgb >> 8) + 0.0722 * ch(rgb)
    }

    public static func contrastRatio(fg: UInt32, bg: UInt32) -> Double {
        let l1 = relativeLuminance(fg)
        let l2 = relativeLuminance(bg)
        return (max(l1, l2) + 0.05) / (min(l1, l2) + 0.05)
    }
}

// MARK: - Backup Payload Codec (.mjgbak inner JSON v2, backwards-compatible with v1)

public struct BackupLocalSecrets: Equatable, Sendable {
    public var camAdminTokens: [String: String]
    public var homeWifiPasswords: [String: String]
    public var intentBroadcastToken: String

    public init(
        camAdminTokens: [String: String] = [:],
        homeWifiPasswords: [String: String] = [:],
        intentBroadcastToken: String = ""
    ) {
        self.camAdminTokens = camAdminTokens
        self.homeWifiPasswords = homeWifiPasswords
        self.intentBroadcastToken = intentBroadcastToken
    }

    public var nonEmptyCount: Int {
        camAdminTokens.count + homeWifiPasswords.count + (intentBroadcastToken.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ? 0 : 1)
    }

    public var summaryText: String {
        var parts: [String] = []
        if !camAdminTokens.isEmpty { parts.append("Admin 令牌 \(camAdminTokens.count) 项") }
        if !homeWifiPasswords.isEmpty { parts.append("Wi-Fi 密码 \(homeWifiPasswords.count) 项") }
        if !intentBroadcastToken.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty { parts.append("快捷口令 1 项") }
        return parts.joined(separator: " / ")
    }
}

public struct BackupPayload: Equatable, Sendable {
    public static let payloadVersion = 2

    public let activeDeviceId: String?
    public let devices: [GateDeviceProfile]
    /// `nil` for legacy v1 backups without a `localSecrets` block (must NEVER wipe existing local secrets).
    public let localSecrets: BackupLocalSecrets?
    public let exportedAtMs: Int64

    public init(
        activeDeviceId: String?,
        devices: [GateDeviceProfile],
        localSecrets: BackupLocalSecrets? = BackupLocalSecrets(),
        exportedAtMs: Int64 = Int64(Date().timeIntervalSince1970 * 1000)
    ) {
        self.activeDeviceId = activeDeviceId
        self.devices = devices
        self.localSecrets = localSecrets
        self.exportedAtMs = exportedAtMs
    }

    public func encodePlaintextJson() throws -> String {
        var camTokObj: [String: String] = [:]
        var wifiPassObj: [String: String] = [:]
        var intentTok = ""
        if let sec = localSecrets {
            for (k, v) in sec.camAdminTokens {
                let ck = k.trimmingCharacters(in: .whitespacesAndNewlines).uppercased()
                let cv = v.trimmingCharacters(in: .whitespacesAndNewlines)
                if !ck.isEmpty && !cv.isEmpty { camTokObj[ck] = cv }
            }
            for (k, v) in sec.homeWifiPasswords {
                let ck = k.trimmingCharacters(in: .whitespacesAndNewlines)
                let cv = v.trimmingCharacters(in: .whitespacesAndNewlines)
                if !ck.isEmpty && !cv.isEmpty { wifiPassObj[ck] = cv }
            }
            intentTok = sec.intentBroadcastToken.trimmingCharacters(in: .whitespacesAndNewlines)
        }

        let obj: [String: Any] = [
            "type": "mjgate_devices_only",
            "v": Self.payloadVersion,
            "exportedAtMs": exportedAtMs,
            "activeDeviceId": activeDeviceId ?? "",
            "devices": devices.map { $0.toJsonObject() },
            "localSecrets": [
                "camAdminTokens": camTokObj,
                "homeWifiPasswords": wifiPassObj,
                "intentBroadcastToken": intentTok
            ]
        ]
        let data = try JSONSerialization.data(withJSONObject: obj)
        guard let str = String(data: data, encoding: .utf8) else {
            throw MJGateCoreError.invalidFormat("无法序列化备份内容")
        }
        return str
    }

    public static func decodePlaintextJson(_ raw: String) throws -> BackupPayload {
        guard let data = raw.data(using: .utf8),
              let j = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any],
              let rawArr = j["devices"] as? [Any] else {
            throw MJGateCoreError.invalidFormat("备份内容缺少设备列表")
        }
        if let vNum = j["v"] as? NSNumber, CFGetTypeID(vNum) != CFBooleanGetTypeID(), vNum.intValue > Self.payloadVersion {
            throw MJGateCoreError.invalidFormat("备份版本较新 (v\(vNum.intValue))，请先升级 MJGate")
        }
        var devices: [GateDeviceProfile] = []
        for elem in rawArr {
            guard let item = elem as? [String: Any] else { continue }
            devices.append(try GateDeviceProfile.fromJsonObject(item))
        }
        guard !devices.isEmpty else {
            throw MJGateCoreError.invalidFormat("备份文件中没有可恢复的门控设备")
        }
        let activeRaw = (j["activeDeviceId"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        let exported = (j["exportedAtMs"] as? NSNumber)?.int64Value ?? 0

        let parsedSecrets: BackupLocalSecrets?
        if let rawSecrets = j["localSecrets"], !(rawSecrets is NSNull) {
            guard let s = rawSecrets as? [String: Any] else {
                throw MJGateCoreError.invalidFormat("备份文件 localSecrets 格式无效")
            }
            var camMap: [String: String] = [:]
            if let m = s["camAdminTokens"] as? [String: Any] {
                for (rawKey, rawVal) in m {
                    let ck = rawKey.trimmingCharacters(in: .whitespacesAndNewlines).uppercased()
                    let cv = (rawVal as? String)?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
                    if !ck.isEmpty && !cv.isEmpty { camMap[ck] = cv }
                }
            }
            var wifiMap: [String: String] = [:]
            if let m = s["homeWifiPasswords"] as? [String: Any] {
                for (rawKey, rawVal) in m {
                    let ck = rawKey.trimmingCharacters(in: .whitespacesAndNewlines)
                    let cv = (rawVal as? String)?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
                    if !ck.isEmpty && !cv.isEmpty { wifiMap[ck] = cv }
                }
            }
            let intentTok = (s["intentBroadcastToken"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
            parsedSecrets = BackupLocalSecrets(
                camAdminTokens: camMap,
                homeWifiPasswords: wifiMap,
                intentBroadcastToken: intentTok
            )
        } else {
            parsedSecrets = nil
        }

        return BackupPayload(
            activeDeviceId: activeRaw.isEmpty ? nil : activeRaw,
            devices: devices,
            localSecrets: parsedSecrets,
            exportedAtMs: exported
        )
    }
}
