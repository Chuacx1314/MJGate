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
}
