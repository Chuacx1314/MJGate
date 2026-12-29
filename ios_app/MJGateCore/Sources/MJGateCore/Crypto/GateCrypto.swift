import CryptoKit
import Foundation
import Security

/// MJGate Crypto v1 — byte-for-byte compatible with firmware/mj_gate_ctrl/src/crypto_auth.cpp
/// and android_app GateCrypto.kt.
public enum GateCrypto {
    public static let protoVersion: UInt8 = 0x01
    public static let dirClientCmd: UInt8 = 0x01
    public static let dirEspResp: UInt8 = 0x02
    public static let dirPairBind: UInt8 = 0x03
    public static let dirPairResp: UInt8 = 0x04

    public static let headerLength = 20
    public static let tagLength = 16
    public static let nonceLength = 12
    public static let keyLength = 16
    public static let minFrameLength = headerLength + tagLength
    public static let maxFrameLength = 1088
    public static let maxResponseFrameLength = 16384

    private static let pairPrefix = Data("MJGATE-PAIR-V1:".utf8)

    public struct EnvelopeHeader: Equatable, Sendable {
        public let version: UInt8
        public let dirFlags: UInt8
        public let slotId: Int
        public let reserved: UInt8
        public let counter: UInt32
        public let nonce: Data

        public init(version: UInt8, dirFlags: UInt8, slotId: Int, reserved: UInt8, counter: UInt32, nonce: Data) {
            self.version = version
            self.dirFlags = dirFlags
            self.slotId = slotId
            self.reserved = reserved
            self.counter = counter
            self.nonce = nonce
        }
    }

    public static func buildHeader(dirFlags: UInt8, slotId: Int, counter: UInt32, nonce: Data) throws -> Data {
        guard nonce.count == nonceLength else {
            throw MJGateCoreError.invalidFormat("Nonce 长度必须为 \(nonceLength) 字节")
        }
        guard (0...15).contains(slotId) else {
            throw MJGateCoreError.outOfRange("slotId 越界: \(slotId)")
        }
        var hdr = Data(capacity: headerLength)
        hdr.append(protoVersion)
        hdr.append(dirFlags)
        hdr.append(UInt8(slotId))
        hdr.append(0x00)
        hdr.append(UInt8(counter & 0xFF))
        hdr.append(UInt8((counter >> 8) & 0xFF))
        hdr.append(UInt8((counter >> 16) & 0xFF))
        hdr.append(UInt8((counter >> 24) & 0xFF))
        hdr.append(nonce)
        return hdr
    }

    public static func parseHeader(_ frame: Data, maxFrameLen: Int = maxResponseFrameLength) -> EnvelopeHeader? {
        guard frame.count >= minFrameLength, frame.count <= maxFrameLen else {
            return nil
        }
        let bytes = Array(frame)
        let ver = bytes[0]
        let res = bytes[3]
        guard ver == protoVersion, res == 0x00 else {
            return nil
        }
        let counter = UInt32(bytes[4])
            | (UInt32(bytes[5]) << 8)
            | (UInt32(bytes[6]) << 16)
            | (UInt32(bytes[7]) << 24)
        let nonce = Data(bytes[8..<20])
        return EnvelopeHeader(
            version: ver,
            dirFlags: bytes[1],
            slotId: Int(bytes[2]),
            reserved: res,
            counter: counter,
            nonce: nonce
        )
    }

    public static func derivePairKey(setupPin: String, nonce: Data) throws -> Data {
        guard nonce.count == nonceLength else {
            throw MJGateCoreError.invalidFormat("Nonce 长度必须为 \(nonceLength) 字节")
        }
        var hasher = SHA256()
        hasher.update(data: pairPrefix)
        hasher.update(data: Data(setupPin.utf8))
        hasher.update(data: nonce)
        let digest = Data(hasher.finalize())
        return digest.prefix(keyLength)
    }

    public static func makeResponseNonce(from reqNonce: Data) throws -> Data {
        guard reqNonce.count == nonceLength else {
            throw MJGateCoreError.invalidFormat("Nonce 长度必须为 \(nonceLength) 字节")
        }
        var bytes = Array(reqNonce)
        bytes[11] ^= 0xFF
        return Data(bytes)
    }

    public static func sealFrame(
        key: Data,
        dirFlags: UInt8,
        slotId: Int,
        counter: UInt32,
        nonce: Data,
        plaintext: Data,
        maxFrameLen: Int = maxFrameLength
    ) throws -> Data {
        guard key.count == keyLength else {
            throw MJGateCoreError.invalidFormat("AES 密钥长度必须为 \(keyLength) 字节")
        }
        let header = try buildHeader(dirFlags: dirFlags, slotId: slotId, counter: counter, nonce: nonce)
        let total = headerLength + plaintext.count + tagLength
        guard total <= maxFrameLen else {
            throw MJGateCoreError.outOfRange("加密帧长度超出上限 (\(total) > \(maxFrameLen))")
        }
        let symKey = SymmetricKey(data: key)
        let gcmNonce = try AES.GCM.Nonce(data: nonce)
        let sealed = try AES.GCM.seal(plaintext, using: symKey, nonce: gcmNonce, authenticating: header)
        var frame = Data(capacity: total)
        frame.append(header)
        frame.append(sealed.ciphertext)
        frame.append(sealed.tag)
        return frame
    }

    public static func openFrame(
        key: Data,
        frame: Data,
        maxFrameLen: Int = maxResponseFrameLength
    ) throws -> (EnvelopeHeader, Data) {
        guard key.count == keyLength else {
            throw MJGateCoreError.invalidFormat("AES 密钥长度必须为 \(keyLength) 字节")
        }
        guard let hdr = parseHeader(frame, maxFrameLen: maxFrameLen) else {
            throw MJGateCoreError.security("无效的 MJGate 帧头 (len=\(frame.count))")
        }
        let bytes = Array(frame)
        let header = Data(bytes[0..<headerLength])
        let ctStart = headerLength
        let ctEnd = bytes.count - tagLength
        let ciphertext = Data(bytes[ctStart..<ctEnd])
        let tag = Data(bytes[ctEnd..<bytes.count])

        let symKey = SymmetricKey(data: key)
        let gcmNonce = try AES.GCM.Nonce(data: hdr.nonce)
        let box = try AES.GCM.SealedBox(nonce: gcmNonce, ciphertext: ciphertext, tag: tag)
        do {
            let plaintext = try AES.GCM.open(box, using: symKey, authenticating: header)
            return (hdr, plaintext)
        } catch {
            throw MJGateCoreError.security("AES-GCM 验签失败")
        }
    }

    public static func openVerifiedResponse(
        key: Data,
        frame: Data,
        expectedDirFlags: UInt8,
        expectedSlotId: Int,
        expectedCounter: UInt32,
        requestNonce: Data,
        maxFrameLen: Int = maxResponseFrameLength
    ) throws -> String {
        let (hdr, pt) = try openFrame(key: key, frame: frame, maxFrameLen: maxFrameLen)
        guard hdr.dirFlags == expectedDirFlags else {
            throw MJGateCoreError.security("响应方向标志异常: \(hdr.dirFlags)")
        }
        guard hdr.slotId == expectedSlotId else {
            throw MJGateCoreError.security("响应槽位异常: \(hdr.slotId)")
        }
        guard hdr.counter == expectedCounter else {
            throw MJGateCoreError.security("响应计数器不匹配: \(hdr.counter) != \(expectedCounter)")
        }
        let expectedNonce = try makeResponseNonce(from: requestNonce)
        guard constantTimeEquals(hdr.nonce, expectedNonce) else {
            throw MJGateCoreError.security("响应 Nonce 翻转校验失败")
        }
        guard let str = String(data: pt, encoding: .utf8) else {
            throw MJGateCoreError.invalidFormat("响应明文非合法 UTF-8")
        }
        return str
    }

    public static func constantTimeEquals(_ a: Data, _ b: Data) -> Bool {
        guard a.count == b.count else { return false }
        let ab = Array(a)
        let bb = Array(b)
        var diff: UInt8 = 0
        for i in 0..<ab.count {
            diff |= (ab[i] ^ bb[i])
        }
        return diff == 0
    }

    public static func bytesToHex(_ data: Data) -> String {
        data.map { String(format: "%02x", $0) }.joined()
    }

    public static func hexToBytes(_ hex: String) throws -> Data {
        let clean = hex.trimmingCharacters(in: .whitespacesAndNewlines)
        guard clean.count % 2 == 0 else {
            throw MJGateCoreError.invalidFormat("十六进制字符串长度必须为偶数")
        }
        var out = Data(capacity: clean.count / 2)
        var idx = clean.startIndex
        while idx < clean.endIndex {
            let next = clean.index(idx, offsetBy: 2)
            let byteStr = clean[idx..<next]
            guard let byte = UInt8(byteStr, radix: 16) else {
                throw MJGateCoreError.invalidFormat("非法十六进制字符: \(byteStr)")
            }
            out.append(byte)
            idx = next
        }
        return out
    }

    public static func sha256Hex(_ data: Data) -> String {
        bytesToHex(Data(SHA256.hash(data: data)))
    }

    /// Monotonic counter allocation matching Android DeviceRepository.allocateNextCounter.
    public static func computeNextCounter(lastSentCounter: UInt64, nowEpochSec: Int64) -> UInt32 {
        let epoch = UInt64(max(Int64(1), min(nowEpochSec, Int64(0xFFFFFFFE))))
        let (inc, overflow) = lastSentCounter.addingReportingOverflow(1)
        let next = overflow ? UInt64(0xFFFFFFFF) : min(max(inc, epoch), UInt64(0xFFFFFFFF))
        return UInt32(next)
    }

    public static func randomBytes(count: Int) -> Data {
        guard count > 0 else { return Data() }
        var bytes = [UInt8](repeating: 0, count: count)
        let status = SecRandomCopyBytes(kSecRandomDefault, count, &bytes)
        if status == errSecSuccess {
            return Data(bytes)
        }
        // Fallback using Swift SystemRandomNumberGenerator if SecRandomCopyBytes ever fails.
        var rng = SystemRandomNumberGenerator()
        for i in 0..<count {
            bytes[i] = UInt8.random(in: 0...255, using: &rng)
        }
        return Data(bytes)
    }
}
