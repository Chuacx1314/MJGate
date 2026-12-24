import Foundation

/// MJGR1: LAN reverse QR key push protocol matching Android ReverseShareProtocol.kt.
public struct ReverseSharePayload: Equatable, Sendable {
    public static let prefix = "MJGR1:"
    public static let dirSharePush: UInt8 = 0x13
    public static let dirShareAck: UInt8 = 0x14
    public static let maxShareFrameLen = 8192
    public static let pushPath = "/mjgate_share"

    public let v: Int
    public let port: Int
    public let ips: [String]
    public let keyB64Url: String
    public let sid: String

    public init(v: Int = 1, port: Int, ips: [String], keyB64Url: String, sid: String) {
        self.v = v
        self.port = port
        self.ips = ips
        self.keyB64Url = keyB64Url
        self.sid = sid
    }

    public func keyBytes() throws -> Data {
        try Base64Codec.decodeURL(keyB64Url)
    }

    public func encode() throws -> String {
        let j: [String: Any] = [
            "v": v,
            "p": port,
            "ips": ips,
            "k": keyB64Url,
            "sid": sid
        ]
        let data = try JSONSerialization.data(withJSONObject: j, options: [.sortedKeys])
        return Self.prefix + Base64Codec.encodeURLNoPad(data)
    }

    public static func createSession(port: Int, candidateIps: [String]) -> ReverseSharePayload {
        let key = GateCrypto.randomBytes(count: GateCrypto.keyLength)
        let sidBytes = GateCrypto.randomBytes(count: 8)
        return ReverseSharePayload(
            v: 1,
            port: port,
            ips: sortCandidateIPv4s(candidateIps),
            keyB64Url: Base64Codec.encodeURLNoPad(key),
            sid: GateCrypto.bytesToHex(sidBytes)
        )
    }

    public static func decode(_ raw: String) throws -> ReverseSharePayload {
        let clean = raw
            .trimmingCharacters(in: .whitespacesAndNewlines)
            .replacingOccurrences(of: "\n", with: "")
            .replacingOccurrences(of: "\r", with: "")
            .replacingOccurrences(of: " ", with: "")
        guard clean.hasPrefix(prefix) else {
            throw MJGateCoreError.invalidFormat("反向二维码必须以 \(prefix) 开头")
        }
        let body = String(clean.dropFirst(prefix.count))
        guard !body.isEmpty else {
            throw MJGateCoreError.invalidFormat("反向二维码内容为空")
        }
        let data = try Base64Codec.decodeURL(body)
        guard let j = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] else {
            throw MJGateCoreError.invalidFormat("反向二维码 JSON 无效")
        }
        let v = (j["v"] as? NSNumber)?.intValue ?? 0
        guard v == 1 else {
            throw MJGateCoreError.invalidFormat("不支持的反向配对版本: v=\(v)")
        }
        guard let port = (j["p"] as? NSNumber)?.intValue, (1...65535).contains(port) else {
            throw MJGateCoreError.invalidFormat("无效端口")
        }
        let rawIps = (j["ips"] as? [String]) ?? []
        let ips = rawIps.map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }.filter { isValidIPv4Literal($0) }
        guard !ips.isEmpty else {
            throw MJGateCoreError.invalidFormat("接收端未提供有效的局域网地址")
        }
        guard let keyB64Url = j["k"] as? String else {
            throw MJGateCoreError.invalidFormat("缺少会话密钥")
        }
        let keyBytes = try Base64Codec.decodeURL(keyB64Url)
        guard keyBytes.count == GateCrypto.keyLength else {
            throw MJGateCoreError.invalidFormat("会话密钥长度无效")
        }
        guard let rawSid = j["sid"] as? String else {
            throw MJGateCoreError.invalidFormat("缺少会话标识")
        }
        let sid = rawSid.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        guard (8...32).contains(sid.count), sid.allSatisfy({ ("0"..."9").contains($0) || ("a"..."f").contains($0) }) else {
            throw MJGateCoreError.invalidFormat("会话标识无效")
        }
        return ReverseSharePayload(v: v, port: port, ips: ips, keyB64Url: keyB64Url, sid: sid)
    }

    public static func sealPushFrame(
        session: ReverseSharePayload,
        shareToken: String,
        nonce: Data = GateCrypto.randomBytes(count: GateCrypto.nonceLength)
    ) throws -> Data {
        let obj: [String: Any] = [
            "sid": session.sid,
            "tok": shareToken.trimmingCharacters(in: .whitespacesAndNewlines)
        ]
        let pt = try JSONSerialization.data(withJSONObject: obj)
        return try GateCrypto.sealFrame(
            key: session.keyBytes(),
            dirFlags: dirSharePush,
            slotId: 0,
            counter: 1,
            nonce: nonce,
            plaintext: pt,
            maxFrameLen: maxShareFrameLen
        )
    }

    public static func openPushFrame(session: ReverseSharePayload, frame: Data) throws -> (shareToken: String, reqNonce: Data) {
        guard (GateCrypto.minFrameLength...maxShareFrameLen).contains(frame.count) else {
            throw MJGateCoreError.invalidFormat("密文帧长度超出范围 (\(frame.count))")
        }
        let (hdr, pt) = try GateCrypto.openFrame(key: session.keyBytes(), frame: frame, maxFrameLen: maxShareFrameLen)
        guard hdr.dirFlags == dirSharePush else {
            throw MJGateCoreError.security("无效推送方向标志")
        }
        guard hdr.slotId == 0, hdr.counter == 1 else {
            throw MJGateCoreError.security("无效推送帧头参数")
        }
        guard let j = (try? JSONSerialization.jsonObject(with: pt)) as? [String: Any] else {
            throw MJGateCoreError.invalidFormat("推送明文格式无效")
        }
        let sid = (j["sid"] as? String)?.lowercased() ?? ""
        guard sid == session.sid.lowercased() else {
            throw MJGateCoreError.security("会话标识不匹配")
        }
        guard let tok = (j["tok"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines),
              tok.hasPrefix(ShareToken.prefix) else {
            throw MJGateCoreError.invalidFormat("收到的口令格式无效")
        }
        return (tok, hdr.nonce)
    }

    public static func sealAckFrame(session: ReverseSharePayload, reqNonce: Data) throws -> Data {
        let respNonce = try GateCrypto.makeResponseNonce(from: reqNonce)
        let obj: [String: Any] = ["ok": true, "sid": session.sid]
        let pt = try JSONSerialization.data(withJSONObject: obj)
        return try GateCrypto.sealFrame(
            key: session.keyBytes(),
            dirFlags: dirShareAck,
            slotId: 0,
            counter: 1,
            nonce: respNonce,
            plaintext: pt,
            maxFrameLen: maxShareFrameLen
        )
    }

    public static func verifyAckFrame(session: ReverseSharePayload, ackFrame: Data, reqNonce: Data) throws -> Bool {
        let str = try GateCrypto.openVerifiedResponse(
            key: session.keyBytes(),
            frame: ackFrame,
            expectedDirFlags: dirShareAck,
            expectedSlotId: 0,
            expectedCounter: 1,
            requestNonce: reqNonce,
            maxFrameLen: maxShareFrameLen
        )
        guard let data = str.data(using: .utf8),
              let j = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] else {
            return false
        }
        let ok = (j["ok"] as? Bool) ?? false
        let sid = (j["sid"] as? String) ?? ""
        return ok && sid.caseInsensitiveCompare(session.sid) == .orderedSame
    }

    public static func isValidIPv4Literal(_ ip: String) -> Bool {
        let parts = ip.split(separator: ".", omittingEmptySubsequences: false)
        guard parts.count == 4 else { return false }
        return parts.allSatisfy { p in
            !p.isEmpty && p.allSatisfy({ ("0"..."9").contains($0) }) && (Int(p).map { (0...255).contains($0) } ?? false)
        }
    }

    public static func sortCandidateIPv4s(_ rawIps: [String]) -> [String] {
        var seen: Set<String> = []
        let filtered = rawIps
            .map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }
            .filter { isValidIPv4Literal($0) }
            .filter { !$0.hasPrefix("127.") && !$0.hasPrefix("169.254.") && $0 != "0.0.0.0" }
            .filter { seen.insert($0).inserted }

        func rank(_ ip: String) -> Int {
            if ip.hasPrefix("192.168.43.") || ip.hasPrefix("192.168.") { return 0 }
            if ip.hasPrefix("10.") { return 1 }
            if ip.hasPrefix("172.") {
                let parts = ip.split(separator: ".")
                if parts.count >= 2, let second = Int(parts[1]), (16...31).contains(second) {
                    return 2
                }
                return 3
            }
            return 4
        }
        return filtered.sorted { rank($0) < rank($1) }
    }
}
