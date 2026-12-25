import Foundation

/// Encodes compact command JSON frames and parses ESP32 v1.0.11 responses.
public enum GateCommandCodec {
    public static func encodeCommand(cmd: String, args: [String: Any]? = nil) throws -> Data {
        var obj: [String: Any] = ["cmd": cmd]
        if let args {
            obj["args"] = args
        }
        return try JSONSerialization.data(withJSONObject: obj)
    }

    public static func parseJsonObject(_ text: String) throws -> [String: Any] {
        guard let data = text.data(using: .utf8),
              let obj = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] else {
            throw MJGateCoreError.invalidFormat("设备返回非 JSON 响应")
        }
        return obj
    }

    public static func throwIfError(_ j: [String: Any]) throws {
        if let ok = j["ok"] as? Bool, !ok {
            let code = (j["err"] as? String) ?? "ERR_INTERNAL"
            let msg = (j["msg"] as? String) ?? code
            let retryMs = (j["retry_ms"] as? NSNumber)?.int64Value ?? 0
            throw GateApiError(code: code, detail: msg, retryMs: retryMs)
        }
    }

    public static func parseDeviceInfo(_ j: [String: Any], fallbackLink: String = "LAN") -> DeviceInfo {
        DeviceInfo(
            deviceId: ((j["device_id"] as? String) ?? "").uppercased(),
            model: (j["model"] as? String) ?? "MJ-WIFI-2CH",
            fw: (j["fw"] as? String) ?? "?",
            proto: (j["proto"] as? NSNumber)?.intValue ?? 1,
            pairOpen: (j["pair_open"] as? Bool) ?? false,
            slot0Bound: (j["slot0_bound"] as? Bool) ?? false,
            link: (j["link"] as? String) ?? fallbackLink,
            lockedOut: (j["locked_out"] as? Bool) ?? false
        )
    }

    public static func parseStatus(_ j: [String: Any]) -> DeviceStatus {
        DeviceStatus(
            fw: (j["fw"] as? String) ?? "1.0.0",
            proto: (j["proto"] as? NSNumber)?.intValue ?? 1,
            uptimeS: (j["uptime_s"] as? NSNumber)?.int64Value ?? 0,
            ch1: (j["ch1"] as? Bool) ?? false,
            ch2: (j["ch2"] as? Bool) ?? false,
            ch1RemMs: (j["ch1_rem_ms"] as? NSNumber)?.int64Value ?? 0,
            ch2RemMs: (j["ch2_rem_ms"] as? NSNumber)?.int64Value ?? 0,
            link: (j["link"] as? String) ?? "LAN",
            staOk: (j["sta_ok"] as? Bool) ?? false,
            staIp: (j["sta_ip"] as? String) ?? "",
            rssi: (j["rssi"] as? NSNumber)?.intValue ?? 0,
            apOn: (j["ap_on"] as? Bool) ?? false,
            apIp: (j["ap_ip"] as? String) ?? "",
            pairOpen: (j["pair_open"] as? Bool) ?? false,
            mqttOk: (j["mqtt_ok"] as? Bool) ?? false,
            otaPart: (j["ota_part"] as? String) ?? "ota_0",
            otaPending: (j["ota_pending"] as? Bool) ?? false,
            bleTxDbm: (j["ble_tx_dbm"] as? NSNumber)?.intValue
        )
    }

    public static func parseKeys(_ j: [String: Any]) -> [KeySlotInfo] {
        guard let arr = j["keys"] as? [[String: Any]] else { return [] }
        return arr.map { o in
            KeySlotInfo(
                slotId: (o["slot_id"] as? NSNumber)?.intValue ?? 0,
                role: KeyRole.parse(o["role"] as? String),
                name: (o["name"] as? String) ?? "User",
                lastCounter: (o["last_counter"] as? NSNumber)?.uint64Value ?? 0,
                useCount: (o["use_count"] as? NSNumber)?.uint64Value ?? 0
            )
        }
    }

    public static func parseOtaStatus(_ j: [String: Any]) -> OtaStatusModel {
        OtaStatusModel(
            fw: (j["fw"] as? String) ?? "1.0.0",
            part: (j["part"] as? String) ?? "ota_0",
            pendingVerify: (j["pending_verify"] as? Bool) ?? false,
            state: (j["state"] as? String) ?? "IDLE",
            progress: (j["progress"] as? NSNumber)?.intValue ?? 0,
            err: (j["err"] as? String) ?? ""
        )
    }

    public static func parseRelayConfig(_ j: [String: Any]) throws -> RelayAllConfig {
        guard let arr = j["channels"] as? [[String: Any]] else {
            throw MJGateCoreError.invalidFormat("继电器配置缺少 channels")
        }
        var channels: [RelayChannelConfig] = []
        channels.reserveCapacity(2)
        for (idx, o) in arr.enumerated() {
            channels.append(
                RelayChannelConfig(
                    ch: (o["ch"] as? NSNumber)?.intValue ?? (idx + 1),
                    label: (o["label"] as? String) ?? (idx == 0 ? "大门" : "单扇门"),
                    mode: RelayMode.parse(o["mode"] as? String),
                    inchingMs: (o["inching_ms"] as? NSNumber)?.intValue ?? 500,
                    cooldownMs: (o["cooldown_ms"] as? NSNumber)?.intValue ?? 800,
                    maxOnSec: (o["max_on_sec"] as? NSNumber)?.intValue ?? 0,
                    interlockDeadMs: (o["interlock_dead_ms"] as? NSNumber)?.intValue ?? 250,
                    countdownSec: (o["countdown_sec"] as? NSNumber)?.intValue ?? 60,
                    powerPolicy: PowerPolicy.parse(o["power_policy"] as? String)
                )
            )
        }
        let lk = j["linkage"] as? [String: Any]
        let linkage = LinkageConfig(
            enabled: (lk?["enabled"] as? Bool) ?? false,
            triggerCh: (lk?["trigger_ch"] as? NSNumber)?.intValue ?? 1,
            targetCh: (lk?["target_ch"] as? NSNumber)?.intValue ?? 2,
            delayMs: (lk?["delay_ms"] as? NSNumber)?.intValue ?? 1500,
            targetOffSec: (lk?["target_off_sec"] as? NSNumber)?.intValue ?? 30
        )
        return RelayAllConfig(channels: channels, linkage: linkage)
    }

    public static func buildRelayChannelArgs(
        _ channel: RelayChannelConfig,
        includeLinkage: Bool,
        linkage: LinkageConfig? = nil
    ) -> [String: Any] {
        var args: [String: Any] = [
            "ch": channel.ch,
            "mode": channel.mode.wireName,
            "inching_ms": channel.inchingMs,
            "cooldown_ms": channel.cooldownMs,
            "max_on_sec": channel.maxOnSec,
            "interlock_dead_ms": channel.interlockDeadMs,
            "countdown_sec": channel.countdownSec,
            "label": channel.label,
            "power_policy": channel.powerPolicy.wireName
        ]
        if includeLinkage, let lk = linkage {
            args["linkage"] = [
                "enabled": lk.enabled,
                "trigger_ch": lk.triggerCh,
                "target_ch": lk.targetCh,
                "delay_ms": lk.delayMs,
                "target_off_sec": lk.targetOffSec
            ]
        }
        return args
    }

    public static func parseNetConfig(_ j: [String: Any]) -> NetConfigModel {
        NetConfigModel(
            wifiEnabled: (j["wifi_enabled"] as? Bool) ?? true,
            staSsid: (j["sta_ssid"] as? String) ?? "",
            staIp: (j["sta_ip"] as? String) ?? "",
            useStaticIp: (j["use_static_ip"] as? Bool) ?? false,
            staticIp: (j["static_ip"] as? String) ?? "",
            staticGw: (j["static_gw"] as? String) ?? "",
            staticMask: (j["static_mask"] as? String) ?? "255.255.255.0",
            staticDns: (j["static_dns"] as? String) ?? "",
            apSsid: (j["ap_ssid"] as? String) ?? "MJGate",
            apAlwaysOn: (j["ap_always_on"] as? Bool) ?? false,
            apOfflineDelaySec: (j["ap_offline_delay_sec"] as? NSNumber)?.intValue ?? 60,
            mdnsHost: (j["mdns_host"] as? String) ?? "mjgate.local",
            bleName: (j["ble_name"] as? String) ?? ""
        )
    }

    public static func parseMqttConfig(_ j: [String: Any]) -> MqttConfigModel {
        MqttConfigModel(
            enabled: (j["enabled"] as? Bool) ?? false,
            connected: (j["connected"] as? Bool) ?? false,
            host: (j["host"] as? String) ?? "",
            port: (j["port"] as? NSNumber)?.intValue ?? 1883,
            user: (j["user"] as? String) ?? "",
            topicPrefix: (j["topic_prefix"] as? String) ?? "mjgate"
        )
    }

    public static func parsePeriphConfig(_ j: [String: Any]) -> PeriphConfigModel {
        PeriphConfigModel(
            buttonLock: (j["button_lock"] as? Bool) ?? false,
            ttlLocked: (j["ttl_locked"] as? Bool) ?? false,
            rf433Enabled: (j["rf433_enabled"] as? Bool) ?? false,
            ledEnabled: (j["led_enabled"] as? Bool) ?? true
        )
    }

    public static func parseIssuedKey(_ j: [String: Any]) throws -> IssuedKeyResult {
        guard let slotId = (j["slot_id"] as? NSNumber)?.intValue,
              let keyB64 = j["key_b64"] as? String, !keyB64.isEmpty else {
            throw MJGateCoreError.invalidFormat("签发响应缺少 slot_id 或 key_b64")
        }
        return IssuedKeyResult(
            slotId: slotId,
            role: KeyRole.parse(j["role"] as? String),
            name: (j["name"] as? String) ?? "User",
            keyB64: keyB64
        )
    }

    public static func parseAuditLogs(_ j: [String: Any]) -> (entries: [AuditLogEntry], hasMore: Bool, nextBeforeSeq: UInt64) {
        let arr = (j["logs"] as? [[String: Any]]) ?? []
        let entries = arr.map { o in
            AuditLogEntry(
                seq: (o["seq"] as? NSNumber)?.uint64Value ?? 0,
                uptimeS: (o["uptime_s"] as? NSNumber)?.int64Value ?? 0,
                src: (o["src"] as? String) ?? "SYS",
                ch: (o["ch"] as? NSNumber)?.intValue ?? 0,
                slotId: (o["slot_id"] as? NSNumber)?.intValue,
                actor: (o["actor"] as? String) ?? "",
                action: (o["action"] as? String) ?? "",
                detail: (o["detail"] as? String) ?? ""
            )
        }
        let hasMore = (j["has_more"] as? Bool) ?? false
        let nextBefore = (j["next_before_seq"] as? NSNumber)?.uint64Value ?? 0
        return (entries, hasMore, nextBefore)
    }
}
