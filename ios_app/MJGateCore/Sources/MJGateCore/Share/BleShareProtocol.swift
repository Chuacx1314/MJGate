import Foundation

/// BLE peer-to-peer key transfer protocol matching Android BleShareProtocol.kt.
/// Dedicated 128-bit UUIDs isolated from ESP32 gate UUIDs.
public enum BleShareProtocol {
    public static let shareServiceUUIDString = "7b5a0001-6d4e-4c1a-9f8e-3c2b1a0d5e6f"
    public static let shareNonceUUIDString = "7b5a0002-6d4e-4c1a-9f8e-3c2b1a0d5e6f"
    public static let shareReqUUIDString = "7b5a0003-6d4e-4c1a-9f8e-3c2b1a0d5e6f"
    public static let shareRespUUIDString = "7b5a0004-6d4e-4c1a-9f8e-3c2b1a0d5e6f"

    public static let protoVersion: UInt8 = 0x01
    public static let dirBleShareReq: UInt8 = 0x11
    public static let dirBleShareResp: UInt8 = 0x12
    public static let maxShareFrameLen = 8192
    public static let maxPinAttempts = 5

    public static let ctrlAuthFailed: UInt8 = 0xFE
    public static let ctrlLocked: UInt8 = 0xFD

    public static func generateSessionPin() -> String {
        let raw = GateCrypto.randomBytes(count: 4)
        let bytes = Array(raw)
        let num = (UInt32(bytes[0]) << 24) | (UInt32(bytes[1]) << 16) | (UInt32(bytes[2]) << 8) | UInt32(bytes[3])
        return String(format: "%06u", num % 1_000_000)
    }

    public static func generateNonce() -> Data {
        GateCrypto.randomBytes(count: GateCrypto.nonceLength)
    }

    public static func buildNoncePacket(_ nonce: Data) throws -> Data {
        guard nonce.count == GateCrypto.nonceLength else {
            throw MJGateCoreError.invalidFormat("Nonce 长度必须为 \(GateCrypto.nonceLength) 字节")
        }
        var out = Data(capacity: 1 + nonce.count)
        out.append(protoVersion)
        out.append(nonce)
        return out
    }

    public static func parseNoncePacket(_ packet: Data) throws -> Data {
        guard packet.count >= 1 + GateCrypto.nonceLength else {
            throw MJGateCoreError.invalidFormat("BLE 配对 Nonce 长度异常 (\(packet.count))")
        }
        let bytes = Array(packet)
        guard bytes[0] == protoVersion else {
            throw MJGateCoreError.invalidFormat("不支持的 BLE 分享协议版本: \(bytes[0])")
        }
        return Data(bytes[1..<(1 + GateCrypto.nonceLength)])
    }

    public static func sealPullRequest(pin: String, sessionNonce: Data) throws -> Data {
        let key = try GateCrypto.derivePairKey(setupPin: pin.trimmingCharacters(in: .whitespacesAndNewlines), nonce: sessionNonce)
        let pt = try JSONSerialization.data(withJSONObject: ["cmd": "pull"])
        return try GateCrypto.sealFrame(
            key: key,
            dirFlags: dirBleShareReq,
            slotId: 0,
            counter: 1,
            nonce: sessionNonce,
            plaintext: pt,
            maxFrameLen: GateCrypto.maxFrameLength
        )
    }

    public static func verifyPullRequest(pin: String, expectedNonce: Data, reqFrame: Data) -> Bool {
        do {
            let key = try GateCrypto.derivePairKey(setupPin: pin.trimmingCharacters(in: .whitespacesAndNewlines), nonce: expectedNonce)
            let (hdr, pt) = try GateCrypto.openFrame(key: key, frame: reqFrame)
            guard hdr.dirFlags == dirBleShareReq, hdr.slotId == 0, hdr.counter == 1 else { return false }
            guard GateCrypto.constantTimeEquals(hdr.nonce, expectedNonce) else { return false }
            guard let j = (try? JSONSerialization.jsonObject(with: pt)) as? [String: Any] else { return false }
            return (j["cmd"] as? String) == "pull"
        } catch {
            return false
        }
    }

    public static func sealTokenResponse(pin: String, reqNonce: Data, shareToken: String) throws -> Data {
        let key = try GateCrypto.derivePairKey(setupPin: pin.trimmingCharacters(in: .whitespacesAndNewlines), nonce: reqNonce)
        let respNonce = try GateCrypto.makeResponseNonce(from: reqNonce)
        let obj: [String: Any] = [
            "ok": true,
            "tok": shareToken.trimmingCharacters(in: .whitespacesAndNewlines)
        ]
        let pt = try JSONSerialization.data(withJSONObject: obj)
        return try GateCrypto.sealFrame(
            key: key,
            dirFlags: dirBleShareResp,
            slotId: 0,
            counter: 1,
            nonce: respNonce,
            plaintext: pt,
            maxFrameLen: maxShareFrameLen
        )
    }

    public static func openVerifiedTokenResponse(pin: String, reqNonce: Data, respFrame: Data) throws -> String {
        let key = try GateCrypto.derivePairKey(setupPin: pin.trimmingCharacters(in: .whitespacesAndNewlines), nonce: reqNonce)
        let str = try GateCrypto.openVerifiedResponse(
            key: key,
            frame: respFrame,
            expectedDirFlags: dirBleShareResp,
            expectedSlotId: 0,
            expectedCounter: 1,
            requestNonce: reqNonce,
            maxFrameLen: maxShareFrameLen
        )
        guard let data = str.data(using: .utf8),
              let j = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] else {
            throw MJGateCoreError.invalidFormat("响应 JSON 格式无效")
        }
        guard (j["ok"] as? Bool) == true else {
            throw MJGateCoreError.security("发送端拒绝了请求")
        }
        guard let tok = (j["tok"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines),
              tok.hasPrefix(ShareToken.prefix) else {
            throw MJGateCoreError.invalidFormat("收到的分享口令格式无效")
        }
        return tok
    }

    public static func makeAuthFailedMarker(remainingAttempts: Int) -> Data {
        Data([ctrlAuthFailed, UInt8(min(max(remainingAttempts, 0), 255))])
    }

    public static func makeLockedMarker() -> Data {
        Data([ctrlLocked, 0x00])
    }
}
