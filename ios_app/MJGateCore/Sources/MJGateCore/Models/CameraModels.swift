import CryptoKit
import Foundation

// MARK: - ZoomMath (matches Android ZoomMath.kt)

public enum ZoomMath {
    public static func clampScale(_ scale: Double, minScale: Double = 1.0, maxScale: Double = 4.0) -> Double {
        min(max(scale, minScale), maxScale)
    }

    public static func clampTranslation(offset: Double, contentSize: Double, viewSize: Double) -> Double {
        guard contentSize > viewSize else { return 0.0 }
        let maxOffset = (contentSize - viewSize) / 2.0
        return min(max(offset, -maxOffset), maxOffset)
    }

    public static func computeFitDimensions(videoW: Double, videoH: Double, viewW: Double, viewH: Double) -> (width: Double, height: Double) {
        guard viewW > 0, viewH > 0 else { return (0, 0) }
        let vw = (videoW > 0 && videoH > 0) ? videoW : 16.0
        let vh = (videoW > 0 && videoH > 0) ? videoH : 9.0
        let videoAspect = vw / vh
        let viewAspect = viewW / viewH
        if videoAspect > viewAspect {
            return (viewW, viewW / videoAspect)
        } else {
            return (viewH * videoAspect, viewH)
        }
    }
}

// MARK: - SnapshotCacheKey (SHA-256 hashed, never exposes deviceId or streamName)

public enum SnapshotCacheKey {
    public static func key(deviceId: String, streamName: String) -> String {
        let input = "\(deviceId.trimmingCharacters(in: .whitespacesAndNewlines).uppercased())|\(streamName.trimmingCharacters(in: .whitespacesAndNewlines))"
        let hex = GateCrypto.bytesToHex(Data(SHA256.hash(data: Data(input.utf8))))
        return String(hex.prefix(24))
    }
}

// MARK: - go2rtc URL Builder & Auth Header Resolution

public enum Go2RtcUrlBuilder {
    public static func cleanBaseUrl(_ raw: String, defaultScheme: String = "http") -> String {
        var trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        while trimmed.hasSuffix("/") { trimmed.removeLast() }
        guard !trimmed.isEmpty else { return "" }
        let lower = trimmed.lowercased()
        if lower.hasPrefix("http://") || lower.hasPrefix("https://") {
            return trimmed
        }
        return "\(defaultScheme)://\(trimmed)"
    }

    public static func buildFrameUrl(baseUrl: String, streamName: String) -> String {
        "\(cleanBaseUrl(baseUrl))/api/frame.jpeg?src=\(encodeQuery(streamName))"
    }

    public static func buildMp4StreamUrl(baseUrl: String, streamName: String) -> String {
        "\(cleanBaseUrl(baseUrl))/api/stream.mp4?src=\(encodeQuery(streamName))"
    }

    public static func buildStreamsListUrl(baseUrl: String) -> String {
        "\(cleanBaseUrl(baseUrl))/api/streams"
    }

    public static func buildHeaders(profile: GateDeviceProfile, isRemote: Bool) -> [String: String] {
        var out: [String: String] = [:]
        if isRemote {
            if profile.camReuseGateAuth {
                let val = profile.remoteHeaderValue.trimmingCharacters(in: .whitespacesAndNewlines)
                if !val.isEmpty {
                    let name = profile.remoteHeaderName.trimmingCharacters(in: .whitespacesAndNewlines)
                    out[name.isEmpty ? GateDeviceProfile.defaultRemoteHeader : name] = val
                }
                let cfId = profile.cfAccessClientId.trimmingCharacters(in: .whitespacesAndNewlines)
                let cfSec = profile.cfAccessClientSecret.trimmingCharacters(in: .whitespacesAndNewlines)
                if !cfId.isEmpty && !cfSec.isEmpty {
                    out["CF-Access-Client-Id"] = cfId
                    out["CF-Access-Client-Secret"] = cfSec
                }
            } else {
                let val = profile.camHeaderValue.trimmingCharacters(in: .whitespacesAndNewlines)
                if !val.isEmpty {
                    let name = profile.camHeaderName.trimmingCharacters(in: .whitespacesAndNewlines)
                    out[name.isEmpty ? GateDeviceProfile.defaultRemoteHeader : name] = val
                }
            }
        } else if !profile.camReuseGateAuth {
            let val = profile.camHeaderValue.trimmingCharacters(in: .whitespacesAndNewlines)
            if !val.isEmpty {
                let name = profile.camHeaderName.trimmingCharacters(in: .whitespacesAndNewlines)
                out[name.isEmpty ? GateDeviceProfile.defaultRemoteHeader : name] = val
            }
        }

        let user = profile.camBasicUser.trimmingCharacters(in: .whitespacesAndNewlines)
        if !user.isEmpty {
            let cred = Data("\(user):\(profile.camBasicPass)".utf8)
            out["Authorization"] = "Basic \(Base64Codec.encode(cred))"
        }
        return out
    }

    private static func encodeQuery(_ raw: String) -> String {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        var allowed = CharacterSet.urlQueryAllowed
        allowed.remove(charactersIn: "&+=?#/")
        return trimmed.addingPercentEncoding(withAllowedCharacters: allowed) ?? trimmed
    }
}

// MARK: - go2rtc /api/streams Safe Parser (top-level keys ONLY, discards producers[].url)

public enum Go2RtcStreamsParser {
    public static func parseTopLevelStreamNames(jsonData: Data) throws -> [String] {
        guard let obj = (try? JSONSerialization.jsonObject(with: jsonData)) as? [String: Any] else {
            throw MJGateCoreError.invalidFormat("go2rtc 返回非有效 JSON 对象")
        }
        return obj.keys
            .map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }
            .filter { !$0.isEmpty }
            .sorted()
    }
}
