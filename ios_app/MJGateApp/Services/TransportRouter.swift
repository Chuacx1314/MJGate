import Foundation
import MJGateCore
import Network

struct CommandExecutionResult: Sendable {
    let json: [String: Any]
    let link: TransportLink
    let rssi: Int?
    let latencyMs: Int64
    let endpoint: String
}

struct BlePingResult: Sendable {
    let ok: Bool
    let rssi: Int?
    let mtu: Int
    let statusFlags: UInt8?
    let uptimeS: Int64?
    let totalMs: Int64
    let stage: String
    let error: String
}

/// 4-layer AUTO routing engine matching Android TransportRouter.kt + LinkDispatchPlanner:
/// - Priority: LAN > REMOTE > BLE > AP with 900ms HTTP grace window when BLE finishes first.
/// - Pure BLE / offline dispatches immediately (0ms grace).
/// - Mutating commands never auto-retry once encrypted bytes have started leaving the client.
/// - SoftAP on free personal signing prompts user to join manually (NEHotspotConfiguration unavailable).
final class TransportRouter: @unchecked Sendable {
    let store: DeviceStore
    let http = HttpTransport()
    let bonjour = BonjourBrowser()
    let ble = BleClientManager()
    let location = LocationManager()
    lazy var go2rtc = Go2RtcClient(
        location: location,
        isWifiActiveProvider: { [weak self] in
            guard let self else { return false }
            let st = self.pathSnapshot()
            return !st.received || st.wifi
        },
        localCamTokenProvider: { [weak self] deviceId in
            self?.store.localCamAdminToken(for: deviceId) ?? ""
        }
    )

    private let pathMonitor = NWPathMonitor()
    private let monitorQueue = DispatchQueue(label: "com.mjgate.pathmonitor")
    private let cacheLock = NSLock()
    private var probeCache: [String: [TransportLink: ProbedLink]] = [:]
    private var networkFingerprint: String = "init"
    private(set) var hasReceivedPathUpdate = false
    private(set) var hasWifiOrEthernet = false
    private(set) var hasCellular = false
    private(set) var hasInternet = false

    deinit {
        pathMonitor.cancel()
    }

    private func pathSnapshot() -> (received: Bool, wifi: Bool, internet: Bool) {
        cacheLock.lock()
        defer { cacheLock.unlock() }
        return (hasReceivedPathUpdate, hasWifiOrEthernet, hasInternet)
    }

    private func setLastLinkLabel(_ label: String) {
        DispatchQueue.main.async { [weak store] in
            store?.lastLinkLabel = label
        }
    }

    private static func isPreConnectError(_ error: Error) -> Bool {
        let ns = error as NSError
        guard ns.domain == NSURLErrorDomain else { return false }
        switch ns.code {
        case NSURLErrorCannotFindHost,
             NSURLErrorCannotConnectToHost,
             NSURLErrorDNSLookupFailed,
             NSURLErrorNotConnectedToInternet,
             NSURLErrorNetworkConnectionLost,
             NSURLErrorInternationalRoamingOff,
             NSURLErrorCallIsActive,
             NSURLErrorDataNotAllowed:
            return true
        default:
            return false
        }
    }

    init(store: DeviceStore) {
        self.store = store
        pathMonitor.pathUpdateHandler = { [weak self] path in
            guard let self else { return }
            let wifi = path.usesInterfaceType(.wifi) || path.usesInterfaceType(.wiredEthernet)
            let cell = path.usesInterfaceType(.cellular)
            let satisfied = path.status == .satisfied
            let fp = "\(satisfied)|\(wifi)|\(cell)|\(path.availableInterfaces.map(\.name).joined(separator: ","))"
            self.cacheLock.lock()
            let changed = (fp != self.networkFingerprint)
            self.networkFingerprint = fp
            self.hasReceivedPathUpdate = true
            self.hasWifiOrEthernet = wifi
            self.hasCellular = cell
            self.hasInternet = satisfied
            if changed {
                self.probeCache.removeAll()
                self.bonjour.invalidate()
            }
            self.cacheLock.unlock()
        }
        pathMonitor.start(queue: monitorQueue)
    }

    var networkSummary: String {
        cacheLock.lock()
        defer { cacheLock.unlock() }
        guard hasReceivedPathUpdate else { return "检测中..." }
        var parts: [String] = []
        if hasWifiOrEthernet { parts.append("Wi-Fi/以太网") }
        if hasCellular { parts.append("蜂窝") }
        if parts.isEmpty { parts.append(hasInternet ? "其他网络" : "无外网") }
        return parts.joined(separator: " + ")
    }

    func invalidateProbes(profileId: String? = nil) {
        cacheLock.lock()
        if let profileId {
            probeCache.removeValue(forKey: profileId)
        } else {
            probeCache.removeAll()
        }
        cacheLock.unlock()
    }

    func lastProbeSnapshot(for profileId: String) -> [TransportLink: ProbedLink] {
        cacheLock.lock()
        defer { cacheLock.unlock() }
        return probeCache[profileId] ?? [:]
    }

    func probeAllLinks(profile: GateDeviceProfile) async -> [ProbedLink] {
        async let lanProbe = probeLanFast(profile: profile)
        async let bleProbe = probeBlePassive(profile: profile)
        async let remoteProbe = probeRemoteFast(profile: profile)
        let all = await [lanProbe, remoteProbe, bleProbe]
        cacheLock.lock()
        var map = probeCache[profile.id] ?? [:]
        for p in all { map[p.link] = p }
        probeCache[profile.id] = map
        cacheLock.unlock()
        return all
    }

    func executeCommand(
        profile: GateDeviceProfile,
        cmd: String,
        args: [String: Any]? = nil,
        allowSoftAp: Bool = true,
        modeOverride: TransportMode? = nil
    ) async throws -> CommandExecutionResult {
        try RbacGuard.requireAdmin(role: profile.role, cmd: cmd)

        let mode = modeOverride ?? store.transportMode
        let mutating = LinkDispatchPlanner.isMutatingCommand(cmd)
        let plaintext = try GateCommandCodec.encodeCommand(cmd: cmd, args: args)
        let key = try profile.keyBytes()
        var errors: [String] = []

        func cacheFw(_ res: CommandExecutionResult) {
            if cmd == "status" || cmd == "ota_status",
               let fw = res.json["fw"] as? String, !fw.isEmpty {
                store.updateCachedFwVersion(profileId: profile.id, fw: fw)
            }
        }

        func tryLanHost(_ host: String, link: TransportLink) async throws -> CommandExecutionResult? {
            var frameSent = false
            do {
                let t0 = Self.nowMs()
                let nonce = try await http.getLanChallenge(host: host)
                let counter = store.allocateNextCounter(profileId: profile.id)
                let frame = try GateCrypto.sealFrame(key: key, dirFlags: GateCrypto.dirClientCmd, slotId: profile.slotId, counter: counter, nonce: nonce, plaintext: plaintext)
                let respBytes = try await http.postLanFrame(host: host, path: "/api/cmd", frame: frame, onBeforeSend: { frameSent = true })
                let respStr = try GateCrypto.openVerifiedResponse(key: key, frame: respBytes, expectedDirFlags: GateCrypto.dirEspResp, expectedSlotId: profile.slotId, expectedCounter: counter, requestNonce: nonce)
                let json = try GateCommandCodec.parseJsonObject(respStr)
                try GateCommandCodec.throwIfError(json)
                let res = CommandExecutionResult(json: json, link: link, rssi: nil, latencyMs: Self.nowMs() - t0, endpoint: host)
                setLastLinkLabel(link == .ap ? "AP" : "LAN · \(host)")
                cacheFw(res)
                return res
            } catch let err as GateApiError {
                // Firmware v1.0.13+ buckets lockouts per (source, slot_id); let AUTO try another link on ERR_LOCKED_OUT.
                if err.code != "ERR_LOCKED_OUT" && LinkDispatchPlanner.isTerminalDeviceError(err.code) { throw err }
                if mutating && frameSent {
                    throw GateApiError(code: "ERR_DELIVERY_UNKNOWN", detail: "指令已发出但未收到回执，为防双触发已停止重试")
                }
                errors.append("\(link.shortCode)(\(host)): \(err.code)")
                return nil
            } catch is CancellationError {
                throw CancellationError()
            } catch {
                if mutating && frameSent && !Self.isPreConnectError(error) {
                    throw GateApiError(code: "ERR_DELIVERY_UNKNOWN", detail: "指令已发出但回执中断，为防双触发已停止重试")
                }
                errors.append("\(link.shortCode)(\(host)): \(error.localizedDescription)")
                return nil
            }
        }

        func tryLanCandidates(endpointHint: String? = nil) async throws -> CommandExecutionResult? {
            var candidates: [String] = []
            if let endpointHint, !endpointHint.isEmpty { candidates.append(endpointHint) }
            if !profile.staticIp.isEmpty, !candidates.contains(profile.staticIp) { candidates.append(profile.staticIp) }
            if let cached = bonjour.cachedIp(for: profile.deviceId), !candidates.contains(cached) { candidates.append(cached) }
            for host in candidates {
                if let res = try await tryLanHost(host, link: .lan) { return res }
            }
            if let discovered = await bonjour.discoverIPv4(targetDeviceId: profile.deviceId, timeoutMs: 1200),
               !candidates.contains(discovered) {
                if let res = try await tryLanHost(discovered, link: .lan) { return res }
            }
            return nil
        }

        func tryRemote(strict: Bool) async throws -> CommandExecutionResult? {
            guard profile.hasRemoteConfig else {
                if strict { throw GateApiError(code: "ERR_REMOTE_UNCONFIGURED", detail: "未配置远程加密通道地址") }
                errors.append("REM: 未配置")
                return nil
            }
            var frameSent = false
            do {
                let t0 = Self.nowMs()
                let nonce = try await http.getRemoteChallenge(profile: profile)
                let counter = store.allocateNextCounter(profileId: profile.id)
                let frame = try GateCrypto.sealFrame(key: key, dirFlags: GateCrypto.dirClientCmd, slotId: profile.slotId, counter: counter, nonce: nonce, plaintext: plaintext)
                let respBytes = try await http.postRemoteFrame(profile: profile, path: "/api/cmd", frame: frame, onBeforeSend: { frameSent = true })
                let respStr = try GateCrypto.openVerifiedResponse(key: key, frame: respBytes, expectedDirFlags: GateCrypto.dirEspResp, expectedSlotId: profile.slotId, expectedCounter: counter, requestNonce: nonce)
                let json = try GateCommandCodec.parseJsonObject(respStr)
                try GateCommandCodec.throwIfError(json)
                let res = CommandExecutionResult(json: json, link: .remote, rssi: nil, latencyMs: Self.nowMs() - t0, endpoint: HttpTransport.extractHostDisplay(profile.remoteUrl))
                setLastLinkLabel("REM")
                cacheFw(res)
                return res
            } catch let err as GateApiError {
                if err.code != "ERR_LOCKED_OUT" && LinkDispatchPlanner.isTerminalDeviceError(err.code) { throw err }
                if mutating && frameSent {
                    throw GateApiError(code: "ERR_DELIVERY_UNKNOWN", detail: "远程指令已发出但未收到回执，为防双触发已停止重试")
                }
                errors.append("REM: \(err.detail)")
                if strict { throw err }
                return nil
            } catch is CancellationError {
                throw CancellationError()
            } catch {
                if mutating && frameSent && !Self.isPreConnectError(error) {
                    throw GateApiError(code: "ERR_DELIVERY_UNKNOWN", detail: "远程指令已发出但回执中断，为防双触发已停止重试")
                }
                errors.append("REM: \(error.localizedDescription)")
                if strict { throw GateApiError(code: "ERR_REMOTE_UNREACHABLE", detail: error.localizedDescription) }
                return nil
            }
        }

        func tryBle() async throws -> CommandExecutionResult? {
            var frameSent = false
            do {
                var sentCounter: UInt32 = 0
                var sentNonce = Data()
                let ex = try await ble.exchangeEncrypted(
                    targetDeviceId: profile.deviceId,
                    onBeforeSend: { frameSent = true }
                ) { nonce in
                    sentNonce = nonce
                    sentCounter = self.store.allocateNextCounter(profileId: profile.id)
                    return try GateCrypto.sealFrame(key: key, dirFlags: GateCrypto.dirClientCmd, slotId: profile.slotId, counter: sentCounter, nonce: nonce, plaintext: plaintext)
                }
                let respStr = try GateCrypto.openVerifiedResponse(key: key, frame: ex.responseBytes, expectedDirFlags: GateCrypto.dirEspResp, expectedSlotId: profile.slotId, expectedCounter: sentCounter, requestNonce: sentNonce)
                let json = try GateCommandCodec.parseJsonObject(respStr)
                try GateCommandCodec.throwIfError(json)
                let res = CommandExecutionResult(json: json, link: .ble, rssi: ex.rssi, latencyMs: ex.totalMs, endpoint: profile.deviceId)
                setLastLinkLabel("BLE")
                cacheFw(res)
                return res
            } catch let err as GateApiError {
                if err.code != "ERR_LOCKED_OUT" && LinkDispatchPlanner.isTerminalDeviceError(err.code) { throw err }
                if mutating && frameSent {
                    throw GateApiError(code: "ERR_DELIVERY_UNKNOWN", detail: "蓝牙指令已发出但未收到回执，为防双触发已停止重试")
                }
                errors.append("BLE: \(err.detail)")
                return nil
            } catch is CancellationError {
                throw CancellationError()
            } catch {
                if mutating && frameSent {
                    throw GateApiError(code: "ERR_DELIVERY_UNKNOWN", detail: "蓝牙指令已发出但回执中断，为防双触发已停止重试")
                }
                errors.append("BLE: \(error.localizedDescription)")
                return nil
            }
        }

        switch mode {
        case .ble:
            if let r = try await tryBle() { return r }
            throw GateApiError(code: "ERR_UNREACHABLE", detail: errors.joined(separator: "；"))
        case .lan:
            if let r = try await tryLanCandidates() { return r }
            throw GateApiError(code: "ERR_UNREACHABLE", detail: errors.isEmpty ? "局域网未响应" : errors.joined(separator: "；"))
        case .ap:
            if !allowSoftAp {
                throw GateApiError(code: "ERR_AP_SKIPPED", detail: "当前处于仅 AP 模式，请切换至自动或 LAN/远程后读取配置")
            }
            if let r = try await tryLanHost("192.168.4.1", link: .ap) { return r }
            throw GateApiError(code: "ERR_AP_NEED_MANUAL", detail: "请前往「系统设置 → 无线局域网」手动连接门控热点 \(profile.apSsid.isEmpty ? "MJGate-xxxx" : profile.apSsid) 后重试")
        case .remote:
            if let r = try await tryRemote(strict: true) { return r }
            throw GateApiError(code: "ERR_UNREACHABLE", detail: errors.joined(separator: "；"))
        case .auto:
            // 0. Fast check for active SoftAP gateway only when Wi-Fi is active and no internet (or path unknown).
            let pathSt = pathSnapshot()
            if allowSoftAp && (!pathSt.received || (pathSt.wifi && !pathSt.internet)),
               let apInfo = try? await http.getLanInfo(host: "192.168.4.1", probe: true, fastSoftApCheck: true),
               apInfo.deviceId.caseInsensitiveCompare(profile.deviceId) == .orderedSame {
                if let r = try await tryLanHost("192.168.4.1", link: .ap) { return r }
            }

            // 1. Check fresh cached READY links sorted by LAN > REMOTE > BLE > AP.
            let fresh = getFreshReadyLinks(profileId: profile.id)
            var tried: Set<TransportLink> = []
            for candidate in fresh {
                tried.insert(candidate.link)
                switch candidate.link {
                case .lan:
                    if let r = try await tryLanCandidates(endpointHint: candidate.endpoint) { return r }
                case .remote:
                    if let r = try await tryRemote(strict: false) { return r }
                case .ble:
                    if let r = try await tryBle() { return r }
                default:
                    break
                }
            }

            // 2. Parallel Happy-Eyeballs probe with 900ms HTTP grace when BLE wins first.
            let ordered = await raceOrderedLinks(profile: profile, excluding: tried)
            for candidate in ordered {
                guard !tried.contains(candidate.link) else { continue }
                tried.insert(candidate.link)
                switch candidate.link {
                case .lan:
                    if let r = try await tryLanCandidates(endpointHint: candidate.endpoint) { return r }
                case .remote:
                    if let r = try await tryRemote(strict: false) { return r }
                case .ble:
                    if let r = try await tryBle() { return r }
                default:
                    break
                }
            }

            throw GateApiError(code: "ERR_UNREACHABLE", detail: errors.isEmpty ? "无法连接门控设备（可尝试手动连接热点或切换链路）" : errors.joined(separator: "；"))
        }
    }

    func pairBindOwner(hostHint: String, setupPin: String, keyName: String, deviceDisplayName: String) async throws -> GateDeviceProfile {
        let payload = try GateCommandCodec.encodeCommand(cmd: "pair_bind", args: ["name": keyName.isEmpty ? "OwnerPhone" : keyName])
        let cleanHint = hostHint.trimmingCharacters(in: .whitespacesAndNewlines)
        var candidates: [String] = []
        if !cleanHint.isEmpty { candidates.append(cleanHint) }
        if !candidates.contains("mjgate.local") { candidates.append("mjgate.local") }
        if !candidates.contains("192.168.4.1") { candidates.append("192.168.4.1") }

        var respJson: [String: Any]?
        var usedStaticIp = ""
        var errors: [String] = []

        func tryHttp(_ host: String) async throws -> Bool {
            do {
                let nonce = try await http.getLanChallenge(host: host)
                let pairKey = try GateCrypto.derivePairKey(setupPin: setupPin, nonce: nonce)
                let frame = try GateCrypto.sealFrame(key: pairKey, dirFlags: GateCrypto.dirPairBind, slotId: 0, counter: 1, nonce: nonce, plaintext: payload)
                let respBytes = try await http.postLanFrame(host: host, path: "/api/pair/bind", frame: frame)
                let str = try GateCrypto.openVerifiedResponse(key: pairKey, frame: respBytes, expectedDirFlags: GateCrypto.dirPairResp, expectedSlotId: 0, expectedCounter: 1, requestNonce: nonce)
                let j = try GateCommandCodec.parseJsonObject(str)
                try GateCommandCodec.throwIfError(j)
                respJson = j
                if host != "192.168.4.1" && host != "mjgate.local" {
                    usedStaticIp = host
                }
                return true
            } catch let err as GateApiError {
                if ["ERR_LOCKED_OUT", "ERR_PAIR_CLOSED", "ERR_AUTH_FAILED", "ERR_NONCE_INVALID"].contains(err.code) {
                    throw err
                }
                errors.append("\(host)(\(err.code))")
                return false
            } catch {
                errors.append("\(host)(超时)")
                return false
            }
        }

        func tryBlePair() async throws -> Bool {
            do {
                var pairKey = Data()
                var reqNonce = Data()
                let ex = try await ble.exchangeEncrypted(targetDeviceId: nil) { nonce in
                    reqNonce = nonce
                    pairKey = try GateCrypto.derivePairKey(setupPin: setupPin, nonce: nonce)
                    return try GateCrypto.sealFrame(key: pairKey, dirFlags: GateCrypto.dirPairBind, slotId: 0, counter: 1, nonce: nonce, plaintext: payload)
                }
                let str = try GateCrypto.openVerifiedResponse(key: pairKey, frame: ex.responseBytes, expectedDirFlags: GateCrypto.dirPairResp, expectedSlotId: 0, expectedCounter: 1, requestNonce: reqNonce)
                let j = try GateCommandCodec.parseJsonObject(str)
                try GateCommandCodec.throwIfError(j)
                respJson = j
                return true
            } catch let err as GateApiError {
                if ["ERR_LOCKED_OUT", "ERR_PAIR_CLOSED", "ERR_AUTH_FAILED", "ERR_NONCE_INVALID"].contains(err.code) {
                    throw err
                }
                errors.append("BLE(\(err.detail))")
                return false
            } catch {
                errors.append("BLE(\(error.localizedDescription))")
                return false
            }
        }

        if !cleanHint.isEmpty {
            for h in candidates where respJson == nil {
                _ = try await tryHttp(h)
            }
            if respJson == nil { _ = try await tryBlePair() }
        } else {
            if !(try await tryBlePair()) {
                for h in candidates where respJson == nil {
                    _ = try await tryHttp(h)
                }
            }
        }

        guard let j = respJson,
              let devId = (j["device_id"] as? String)?.uppercased(),
              let keyB64 = j["key_b64"] as? String else {
            throw GateApiError(code: "ERR_PAIR_FAILED", detail: "绑定失败：\(errors.joined(separator: "；"))。请确认长按 K1 键 3 秒开启 60 秒配对窗")
        }
        let nextCounter = (j["next_counter"] as? NSNumber)?.uint64Value ?? 2
        let profile = GateDeviceProfile(
            id: "\(devId)_0",
            displayName: deviceDisplayName.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ? "MJGate" : deviceDisplayName,
            deviceId: devId,
            slotId: (j["slot_id"] as? NSNumber)?.intValue ?? 0,
            role: KeyRole.parse(j["role"] as? String),
            keyB64: keyB64,
            lastSentCounter: nextCounter > 0 ? nextCounter - 1 : 1,
            staticIp: usedStaticIp,
            mdnsHost: "mjgate.local",
            apSsid: (j["ap_ssid"] as? String) ?? "",
            apPass: (j["ap_pass"] as? String) ?? "",
            keyLabel: (j["name"] as? String) ?? (keyName.isEmpty ? "OwnerPhone" : keyName)
        )
        store.upsertDevice(profile, setActive: true)
        store.syncCounterAtLeast(profileId: profile.id, nextCounterToSend: nextCounter)
        return profile
    }

    func uploadOtaFirmware(
        profile: GateDeviceProfile,
        firmwareData: Data,
        onStage: @escaping @Sendable (String) -> Void,
        onProgress: @escaping @Sendable (Int) -> Void
    ) async throws -> [String: Any] {
        try RbacGuard.requireAdmin(role: profile.role, cmd: "ota_upload")
        guard !firmwareData.isEmpty else {
            throw GateApiError(code: "ERR_BAD_PARAM", detail: "固件文件为空")
        }
        onStage("正在计算 SHA-256 校验值...")
        let sha256 = GateCrypto.sha256Hex(firmwareData)
        let pt = try GateCommandCodec.encodeCommand(cmd: "ota_upload", args: [
            "size": firmwareData.count,
            "sha256": sha256
        ])
        let key = try profile.keyBytes()

        func tryRemoteOta() async throws -> [String: Any] {
            let hostLabel = HttpTransport.extractHostDisplay(profile.remoteUrl)
            onStage("正在连接远程通道 \(hostLabel)...")
            let nonce = try await http.getRemoteChallenge(profile: profile)
            let counter = store.allocateNextCounter(profileId: profile.id)
            let authFrame = try GateCrypto.sealFrame(key: key, dirFlags: GateCrypto.dirClientCmd, slotId: profile.slotId, counter: counter, nonce: nonce, plaintext: pt)
            onStage("正在经远程通道写入固件...")
            let respRaw = try await http.uploadRemoteOta(profile: profile, authFrame: authFrame, firmwareData: firmwareData, onProgress: onProgress)
            let respStr = try GateCrypto.openVerifiedResponse(key: key, frame: respRaw, expectedDirFlags: GateCrypto.dirEspResp, expectedSlotId: profile.slotId, expectedCounter: counter, requestNonce: nonce)
            let json = try GateCommandCodec.parseJsonObject(respStr)
            try GateCommandCodec.throwIfError(json)
            return json
        }

        if store.transportMode == .remote {
            return try await tryRemoteOta()
        }

        var candidates: [String] = []
        if !profile.staticIp.isEmpty { candidates.append(profile.staticIp) }
        if let cached = bonjour.cachedIp(for: profile.deviceId), !candidates.contains(cached) { candidates.append(cached) }
        if let discovered = await bonjour.discoverIPv4(targetDeviceId: profile.deviceId, timeoutMs: 1200), !candidates.contains(discovered) {
            candidates.append(discovered)
        }
        if !candidates.contains("192.168.4.1") { candidates.append("192.168.4.1") }

        var lastError: Error?
        for host in candidates {
            do {
                onStage("正在连接 \(host)...")
                let nonce = try await http.getLanChallenge(host: host)
                let counter = store.allocateNextCounter(profileId: profile.id)
                let authFrame = try GateCrypto.sealFrame(key: key, dirFlags: GateCrypto.dirClientCmd, slotId: profile.slotId, counter: counter, nonce: nonce, plaintext: pt)
                onStage("正在写入固件至 \(host)...")
                let respRaw = try await http.uploadLanOta(host: host, authFrame: authFrame, firmwareData: firmwareData, onProgress: onProgress)
                let respStr = try GateCrypto.openVerifiedResponse(key: key, frame: respRaw, expectedDirFlags: GateCrypto.dirEspResp, expectedSlotId: profile.slotId, expectedCounter: counter, requestNonce: nonce)
                let json = try GateCommandCodec.parseJsonObject(respStr)
                try GateCommandCodec.throwIfError(json)
                return json
            } catch let err as GateApiError {
                lastError = err
                if LinkDispatchPlanner.isTerminalDeviceError(err.code) || err.code == "ERR_DELIVERY_UNKNOWN" {
                    throw err
                }
            } catch {
                lastError = error
            }
        }

        if profile.hasRemoteConfig && store.transportMode == .auto {
            return try await tryRemoteOta()
        }

        throw lastError ?? GateApiError(code: "ERR_OTA_FAILED", detail: "OTA 直传失败")
    }

    func testBlePing(profile: GateDeviceProfile) async -> BlePingResult {
        let t0 = Self.nowMs()
        do {
            let pt = try GateCommandCodec.encodeCommand(cmd: "ping")
            let key = try profile.keyBytes()
            var sentCounter: UInt32 = 0
            var sentNonce = Data()
            let ex = try await ble.exchangeEncrypted(targetDeviceId: profile.deviceId) { nonce in
                sentNonce = nonce
                sentCounter = self.store.allocateNextCounter(profileId: profile.id)
                return try GateCrypto.sealFrame(key: key, dirFlags: GateCrypto.dirClientCmd, slotId: profile.slotId, counter: sentCounter, nonce: nonce, plaintext: pt)
            }
            let str = try GateCrypto.openVerifiedResponse(key: key, frame: ex.responseBytes, expectedDirFlags: GateCrypto.dirEspResp, expectedSlotId: profile.slotId, expectedCounter: sentCounter, requestNonce: sentNonce)
            let j = try GateCommandCodec.parseJsonObject(str)
            try GateCommandCodec.throwIfError(j)
            return BlePingResult(
                ok: true,
                rssi: ex.rssi,
                mtu: ex.mtu,
                statusFlags: ex.statusFlags,
                uptimeS: (j["uptime_s"] as? NSNumber)?.int64Value,
                totalMs: Self.nowMs() - t0,
                stage: "加密通信成功",
                error: ""
            )
        } catch {
            return BlePingResult(
                ok: false,
                rssi: ble.lastRssi,
                mtu: ble.lastMtu,
                statusFlags: ble.lastStatusFlags,
                uptimeS: nil,
                totalMs: Self.nowMs() - t0,
                stage: "连接/校验",
                error: error.localizedDescription
            )
        }
    }

    // MARK: - Parallel Probe Helpers

    private func getFreshReadyLinks(profileId: String) -> [ProbedLink] {
        let now = Self.nowMs()
        cacheLock.lock()
        let map = probeCache[profileId] ?? [:]
        cacheLock.unlock()
        let fresh = map.values.filter { p in
            p.state == .ready && (now - p.timestampMs) <= LinkDispatchPlanner.ttlMs(for: p.link)
        }
        return LinkDispatchPlanner.sortReadyLinks(fresh, preferHttp: true)
    }

    private func raceOrderedLinks(profile: GateDeviceProfile, excluding: Set<TransportLink>) async -> [ProbedLink] {
        await withCheckedContinuation { cont in
            final class RaceState: @unchecked Sendable {
                let lock = NSLock()
                var pending: Set<TransportLink>
                var completed: [TransportLink: ProbedLink] = [:]
                var finished = false
                var graceScheduled = false
                var graceWork: DispatchWorkItem?
                var tasks: [Task<Void, Never>] = []
                init(pending: Set<TransportLink>) { self.pending = pending }
            }
            let rs = RaceState(pending: Set([.lan, .ble, .remote]).subtracting(excluding))

            @Sendable func finishNow() {
                rs.lock.lock()
                guard !rs.finished else { rs.lock.unlock(); return }
                rs.finished = true
                let gw = rs.graceWork
                rs.graceWork = nil
                let toCancel = rs.tasks
                rs.tasks.removeAll()
                let ready = rs.completed.values.filter { $0.state == .ready && !excluding.contains($0.link) }
                let ordered = LinkDispatchPlanner.sortReadyLinks(ready, preferHttp: true)
                rs.lock.unlock()
                gw?.cancel()
                toCancel.forEach { $0.cancel() }
                cont.resume(returning: ordered)
            }

            @Sendable func record(_ probe: ProbedLink) {
                self.cacheLock.lock()
                var map = self.probeCache[profile.id] ?? [:]
                map[probe.link] = probe
                self.probeCache[profile.id] = map
                self.cacheLock.unlock()

                rs.lock.lock()
                rs.pending.remove(probe.link)
                rs.completed[probe.link] = probe

                if rs.finished {
                    rs.lock.unlock()
                    return
                }
                if probe.state == .ready && probe.link == .lan {
                    rs.lock.unlock()
                    finishNow()
                    return
                }
                if probe.state == .ready && probe.link == .remote && !rs.pending.contains(.lan) {
                    rs.lock.unlock()
                    finishNow()
                    return
                }
                if probe.state == .ready && probe.link == .ble {
                    if !LinkDispatchPlanner.shouldWaitForHttpGrace(winner: probe, pendingLinks: rs.pending) {
                        rs.lock.unlock()
                        finishNow()
                        return
                    }
                    if !rs.graceScheduled {
                        rs.graceScheduled = true
                        let gw = DispatchWorkItem { finishNow() }
                        rs.graceWork = gw
                        rs.lock.unlock()
                        DispatchQueue.global().asyncAfter(deadline: .now() + .milliseconds(Int(LinkDispatchPlanner.httpGraceMs)), execute: gw)
                        return
                    }
                }
                if rs.pending.isEmpty {
                    rs.lock.unlock()
                    finishNow()
                    return
                }
                rs.lock.unlock()
            }

            if rs.pending.isEmpty {
                finishNow()
                return
            }
            if rs.pending.contains(.lan) {
                let t = Task { record(await self.probeLanFast(profile: profile)) }
                rs.lock.lock(); rs.tasks.append(t); rs.lock.unlock()
            }
            if rs.pending.contains(.remote) {
                let t = Task { record(await self.probeRemoteFast(profile: profile)) }
                rs.lock.lock(); rs.tasks.append(t); rs.lock.unlock()
            }
            if rs.pending.contains(.ble) {
                let t = Task { record(await self.probeBlePassive(profile: profile)) }
                rs.lock.lock(); rs.tasks.append(t); rs.lock.unlock()
            }
        }
    }

    private func probeLanFast(profile: GateDeviceProfile) async -> ProbedLink {
        let now = Self.nowMs()
        if location.evaluateZone(for: profile).zone == .far {
            return ProbedLink(link: .lan, state: .skipped, latencyMs: .max, timestampMs: now, detail: "GPS 远距已跳过")
        }
        var candidates: [String] = []
        if !profile.staticIp.isEmpty { candidates.append(profile.staticIp) }
        if let cached = bonjour.cachedIp(for: profile.deviceId), !candidates.contains(cached) { candidates.append(cached) }

        var lastErrDetail = ""
        for ip in candidates {
            let t0 = Self.nowMs()
            do {
                let info = try await http.getLanInfo(host: ip, probe: true)
                if profile.deviceId.isEmpty || info.deviceId.isEmpty || info.deviceId.caseInsensitiveCompare(profile.deviceId) == .orderedSame {
                    let dt = Self.nowMs() - t0
                    store.updateCachedFwVersion(profileId: profile.id, fw: info.fw)
                    return ProbedLink(link: .lan, state: .ready, latencyMs: dt, timestampMs: Self.nowMs(), endpoint: ip, detail: "\(ip) (\(dt)ms)")
                } else {
                    lastErrDetail = "\(ip) 设备ID不匹配(\(info.deviceId))"
                }
            } catch {
                let ns = error as NSError
                lastErrDetail = "\(ip) [\(ns.code)] \(ns.localizedDescription)"
            }
        }
        // Always allow Bonjour discovery when path hasn't settled yet or Wi-Fi/Ethernet is active.
        let pSt = pathSnapshot()
        if !pSt.received || pSt.wifi {
            if let discovered = await bonjour.discoverIPv4(targetDeviceId: profile.deviceId, timeoutMs: 1600) {
                let t0 = Self.nowMs()
                do {
                    let info = try await http.getLanInfo(host: discovered, probe: true)
                    if profile.deviceId.isEmpty || info.deviceId.isEmpty || info.deviceId.caseInsensitiveCompare(profile.deviceId) == .orderedSame {
                        let dt = Self.nowMs() - t0
                        store.updateCachedFwVersion(profileId: profile.id, fw: info.fw)
                        return ProbedLink(link: .lan, state: .ready, latencyMs: dt, timestampMs: Self.nowMs(), endpoint: discovered, detail: "\(discovered) (\(dt)ms)")
                    }
                } catch {
                    let ns = error as NSError
                    lastErrDetail = "mDNS \(discovered) [\(ns.code)] \(ns.localizedDescription)"
                }
            }
        }
        let reason = lastErrDetail.isEmpty
            ? (candidates.isEmpty ? "未设静态 IP 且 Bonjour 未发现（请检查「系统设置 → MJGate → 本地网络」权限）" : "局域网未响应")
            : lastErrDetail
        return ProbedLink(link: .lan, state: .failed, latencyMs: .max, timestampMs: now, detail: reason)
    }

    private func probeRemoteFast(profile: GateDeviceProfile) async -> ProbedLink {
        let now = Self.nowMs()
        guard profile.hasRemoteConfig else {
            return ProbedLink(link: .remote, state: .skipped, latencyMs: .max, timestampMs: now, detail: "未配置远程地址")
        }
        let r = await http.probeRemote(profile: profile)
        if r.ok, let info = r.info {
            store.updateCachedFwVersion(profileId: profile.id, fw: info.fw)
            return ProbedLink(link: .remote, state: .ready, latencyMs: r.latencyMs, timestampMs: Self.nowMs(), endpoint: profile.remoteUrl, detail: r.detail)
        }
        let host = HttpTransport.extractHostDisplay(profile.remoteUrl)
        return ProbedLink(link: .remote, state: .failed, latencyMs: .max, timestampMs: Self.nowMs(), detail: "\(host) · \(r.detail)")
    }

    private func probeBlePassive(profile: GateDeviceProfile) async -> ProbedLink {
        if location.evaluateZone(for: profile).zone == .far {
            return ProbedLink(link: .ble, state: .skipped, latencyMs: .max, timestampMs: Self.nowMs(), detail: "GPS 远距已跳过")
        }
        let r = await ble.probeDevice(deviceId: profile.deviceId, timeoutMs: 1600)
        if r.found {
            return ProbedLink(
                link: .ble,
                state: .ready,
                latencyMs: r.scanMs + LinkDispatchPlanner.bleHandshakeEstimateMs,
                timestampMs: Self.nowMs(),
                endpoint: profile.deviceId,
                rssi: r.rssi,
                detail: r.detail
            )
        }
        return ProbedLink(link: .ble, state: .failed, latencyMs: .max, timestampMs: Self.nowMs(), detail: r.detail)
    }

    private static func nowMs() -> Int64 {
        Int64(Date().timeIntervalSince1970 * 1000)
    }
}
