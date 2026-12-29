import Foundation

public enum Base64Codec {
    public static func encode(_ data: Data) -> String {
        data.base64EncodedString()
    }

    public static func decode(_ raw: String) throws -> Data {
        let cleaned = raw.trimmingCharacters(in: .whitespacesAndNewlines)
            .replacingOccurrences(of: "\r", with: "")
            .replacingOccurrences(of: "\n", with: "")
            .replacingOccurrences(of: "\t", with: "")
            .replacingOccurrences(of: " ", with: "")
        guard let data = Data(base64Encoded: cleaned) else {
            throw MJGateCoreError.invalidFormat("无效的 Base64 数据")
        }
        return data
    }

    public static func encodeURLNoPad(_ data: Data) -> String {
        data.base64EncodedString()
            .replacingOccurrences(of: "+", with: "-")
            .replacingOccurrences(of: "/", with: "_")
            .replacingOccurrences(of: "=", with: "")
    }

    public static func decodeURL(_ raw: String) throws -> Data {
        var s = raw.trimmingCharacters(in: .whitespacesAndNewlines)
            .replacingOccurrences(of: "\r", with: "")
            .replacingOccurrences(of: "\n", with: "")
            .replacingOccurrences(of: " ", with: "")
            .replacingOccurrences(of: "-", with: "+")
            .replacingOccurrences(of: "_", with: "/")
        let rem = s.count % 4
        if rem == 2 {
            s += "=="
        } else if rem == 3 {
            s += "="
        } else if rem == 1 {
            throw MJGateCoreError.invalidFormat("无效的 Base64URL 数据长度")
        }
        guard let data = Data(base64Encoded: s) else {
            throw MJGateCoreError.invalidFormat("无效的 Base64URL 数据")
        }
        return data
    }
}

public enum MJGateCoreError: Error, LocalizedError, Equatable, Sendable {
    case invalidFormat(String)
    case security(String)
    case forbidden(String)
    case outOfRange(String)

    public var errorDescription: String? {
        switch self {
        case .invalidFormat(let msg),
             .security(let msg),
             .forbidden(let msg),
             .outOfRange(let msg):
            return msg
        }
    }
}
