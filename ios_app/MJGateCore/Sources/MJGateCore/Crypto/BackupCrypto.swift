import CryptoKit
import Foundation
#if canImport(CommonCrypto)
import CommonCrypto
#endif

/// Byte-for-byte compatible encrypted backup envelope (.mjgbak) matching Android BackupCrypto.kt:
/// - KDF: PBKDF2-HMAC-SHA256 (default 120,000 iterations)
/// - Cipher: AES-256-GCM (128-bit tag, AAD = "MJGATE_BACKUP:v1")
public enum BackupCrypto {
    public static let magic = "MJGATE_BACKUP"
    public static let version = 1
    public static let kdfName = "PBKDF2-HMAC-SHA256"
    public static let defaultIterations = 120_000
    public static let minPasswordLength = 6
    public static let maxFileBytes = 2 * 1024 * 1024

    private static let saltLength = 16
    private static let ivLength = 12
    public static let keyLength = 32
    private static let tagLength = 16
    private static let aadData = Data("\(magic):v\(version)".utf8)

    public static func pbkdf2HmacSha256(
        password: String,
        salt: Data,
        iterations: Int,
        dkLen: Int = keyLength
    ) throws -> Data {
        guard (1...Int(UInt32.max)).contains(iterations) else {
            throw MJGateCoreError.outOfRange("PBKDF2 迭代次数无效")
        }
        guard dkLen >= 1 else {
            throw MJGateCoreError.outOfRange("派生密钥长度无效")
        }
        var pwBytes = Array(password.utf8)
        defer {
            for i in pwBytes.indices { pwBytes[i] = 0 }
        }
        let saltBytes = Array(salt)

        #if canImport(CommonCrypto)
        var derived = [UInt8](repeating: 0, count: dkLen)
        defer {
            for i in derived.indices { derived[i] = 0 }
        }
        let status = pwBytes.withUnsafeBufferPointer { pwBuf in
            saltBytes.withUnsafeBufferPointer { saltBuf in
                let rawPwBase = UnsafeRawPointer(pwBuf.baseAddress)?.assumingMemoryBound(to: Int8.self)
                return CCKeyDerivationPBKDF(
                    CCPBKDFAlgorithm(kCCPBKDF2),
                    rawPwBase,
                    pwBuf.count,
                    saltBuf.baseAddress,
                    saltBuf.count,
                    CCPseudoRandomAlgorithm(kCCPRFHmacAlgSHA256),
                    UInt32(iterations),
                    &derived,
                    dkLen
                )
            }
        }
        guard status == kCCSuccess else {
            throw MJGateCoreError.security("PBKDF2 派生失败 (\(status))")
        }
        return Data(derived)
        #else
        let key = SymmetricKey(data: pwBytes)
        let hLen = 32
        let blocks = (dkLen + hLen - 1) / hLen
        var output = Data(capacity: blocks * hLen)
        for blockIdx in 1...blocks {
            var blockData = Data(saltBytes)
            blockData.append(UInt8((blockIdx >> 24) & 0xFF))
            blockData.append(UInt8((blockIdx >> 16) & 0xFF))
            blockData.append(UInt8((blockIdx >> 8) & 0xFF))
            blockData.append(UInt8(blockIdx & 0xFF))
            var u = Data(HMAC<SHA256>.authenticationCode(for: blockData, using: key))
            var t = Array(u)
            if iterations >= 2 {
                for _ in 2...iterations {
                    u = Data(HMAC<SHA256>.authenticationCode(for: u, using: key))
                    let ub = Array(u)
                    for k in 0..<t.count {
                        t[k] ^= ub[k]
                    }
                }
            }
            output.append(contentsOf: t)
        }
        return output.prefix(dkLen)
        #endif
    }

    public static func encryptBackup(
        plaintextJson: String,
        password: String,
        iterations: Int = defaultIterations
    ) throws -> String {
        guard password.count >= minPasswordLength else {
            throw MJGateCoreError.invalidFormat("备份密码至少 \(minPasswordLength) 位")
        }
        guard (1_000...1_000_000).contains(iterations) else {
            throw MJGateCoreError.outOfRange("备份迭代次数必须在 1000~1000000 之间")
        }
        let salt = GateCrypto.randomBytes(count: saltLength)
        let iv = GateCrypto.randomBytes(count: ivLength)
        var keyData = try pbkdf2HmacSha256(password: password, salt: salt, iterations: iterations, dkLen: keyLength)
        defer { keyData.resetBytes(in: 0..<keyData.count) }

        let symKey = SymmetricKey(data: keyData)
        let nonce = try AES.GCM.Nonce(data: iv)
        let sealed = try AES.GCM.seal(Data(plaintextJson.utf8), using: symKey, nonce: nonce, authenticating: aadData)
        var ctAndTag = Data(capacity: sealed.ciphertext.count + sealed.tag.count)
        ctAndTag.append(sealed.ciphertext)
        ctAndTag.append(sealed.tag)

        let envelope: [String: Any] = [
            "magic": magic,
            "v": version,
            "kdf": kdfName,
            "iter": iterations,
            "salt": Base64Codec.encode(salt),
            "iv": Base64Codec.encode(iv),
            "ct": Base64Codec.encode(ctAndTag)
        ]
        let encoded = try JSONSerialization.data(withJSONObject: envelope, options: [.prettyPrinted, .sortedKeys])
        guard let str = String(data: encoded, encoding: .utf8) else {
            throw MJGateCoreError.invalidFormat("无法编码备份 JSON")
        }
        return str
    }

    public static func decryptBackup(envelopeJson: String, password: String) throws -> String {
        guard !password.isEmpty else {
            throw MJGateCoreError.invalidFormat("请输入备份密码")
        }
        let trimmed = envelopeJson.trimmingCharacters(in: .whitespacesAndNewlines)
        guard let data = trimmed.data(using: .utf8),
              let obj = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] else {
            throw MJGateCoreError.invalidFormat("备份文件格式无效（非有效 .mjgbak 文件）")
        }
        let m = obj["magic"] as? String ?? ""
        let vNum = obj["v"] as? NSNumber
        let v = (vNum != nil && CFGetTypeID(vNum!) != CFBooleanGetTypeID()) ? vNum!.intValue : 0
        let kdf = obj["kdf"] as? String ?? ""
        let iterNum = obj["iter"] as? NSNumber
        let iter = (iterNum != nil && CFGetTypeID(iterNum!) != CFBooleanGetTypeID()) ? iterNum!.intValue : 0

        guard m == magic, v == version, kdf == kdfName else {
            throw MJGateCoreError.invalidFormat("不支持的备份文件格式或版本")
        }
        guard (1_000...1_000_000).contains(iter) else {
            throw MJGateCoreError.invalidFormat("备份文件参数异常（迭代次数越界）")
        }
        guard let saltStr = obj["salt"] as? String,
              let ivStr = obj["iv"] as? String,
              let ctStr = obj["ct"] as? String else {
            throw MJGateCoreError.invalidFormat("备份文件缺少必要字段")
        }
        let salt = try Base64Codec.decode(saltStr)
        let iv = try Base64Codec.decode(ivStr)
        let ctAndTag = try Base64Codec.decode(ctStr)
        guard salt.count >= 8, iv.count == ivLength, ctAndTag.count >= tagLength else {
            throw MJGateCoreError.invalidFormat("备份文件已损坏")
        }

        var keyData = try pbkdf2HmacSha256(password: password, salt: salt, iterations: iter, dkLen: keyLength)
        defer { keyData.resetBytes(in: 0..<keyData.count) }

        let symKey = SymmetricKey(data: keyData)
        let nonce = try AES.GCM.Nonce(data: iv)
        let split = ctAndTag.count - tagLength
        let ciphertext = ctAndTag.prefix(split)
        let tag = ctAndTag.suffix(tagLength)
        let box = try AES.GCM.SealedBox(nonce: nonce, ciphertext: ciphertext, tag: tag)
        do {
            let plain = try AES.GCM.open(box, using: symKey, authenticating: aadData)
            guard let str = String(data: plain, encoding: .utf8) else {
                throw MJGateCoreError.security("解密内容非有效 UTF-8")
            }
            return str
        } catch {
            throw MJGateCoreError.security("密码错误或备份文件已被篡改")
        }
    }
}
