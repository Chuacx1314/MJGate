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

// MARK: - FloatingDockMath (pure geometry, designed for 1:1 Android parity)

public struct DockSafeInsets: Equatable, Sendable {
    public let leading: Double
    public let trailing: Double
    public let top: Double
    public let bottom: Double

    public init(leading: Double = 0, trailing: Double = 0, top: Double = 0, bottom: Double = 0) {
        self.leading = leading
        self.trailing = trailing
        self.top = top
        self.bottom = bottom
    }
}

public struct DockPlacement: Equatable, Sendable {
    public var isExpanded: Bool
    public var dockedRight: Bool
    public var isSnappedToEdge: Bool
    /// Normalized within `[minX, maxX]` safe range (0 = left edge, 1 = right edge).
    public var xFraction: Double
    /// Normalized within `[minY, maxY]` safe range (0 = top clearance, 1 = bottom clearance).
    public var yFraction: Double

    public init(
        isExpanded: Bool = true,
        dockedRight: Bool = true,
        isSnappedToEdge: Bool = true,
        xFraction: Double = 1.0,
        yFraction: Double = 0.56
    ) {
        self.isExpanded = isExpanded
        self.dockedRight = dockedRight
        self.isSnappedToEdge = isSnappedToEdge
        self.xFraction = min(max(xFraction, 0), 1)
        self.yFraction = min(max(yFraction, 0), 1)
    }
}

public enum FloatingDockMath {
    public static let expandedWidth: Double = 64
    public static let expandedHeight: Double = 176
    public static let tabWidth: Double = 28
    public static let tabHeight: Double = 56
    public static let defaultEdgeMargin: Double = 10
    public static let defaultMagneticThreshold: Double = 44
    public static let defaultTopClearance: Double = 60
    public static let defaultBottomClearance: Double = 68

    public static func nearestEdgeIsRight(centerX: Double, canvasWidth: Double) -> Bool {
        centerX >= (canvasWidth / 2.0)
    }

    public static func expandedBounds(
        itemWidth: Double = expandedWidth,
        itemHeight: Double = expandedHeight,
        canvasWidth: Double,
        canvasHeight: Double,
        safeInsets: DockSafeInsets,
        edgeMargin: Double = defaultEdgeMargin,
        topClearance: Double = defaultTopClearance,
        bottomClearance: Double = defaultBottomClearance
    ) -> (minX: Double, maxX: Double, minY: Double, maxY: Double) {
        let halfW = itemWidth / 2.0
        let halfH = itemHeight / 2.0
        let rawMinX = safeInsets.leading + edgeMargin + halfW
        let rawMaxX = canvasWidth - safeInsets.trailing - edgeMargin - halfW
        let minX = min(rawMinX, canvasWidth / 2.0)
        let maxX = max(rawMaxX, minX)

        let rawMinY = safeInsets.top + topClearance + halfH
        let rawMaxY = canvasHeight - safeInsets.bottom - bottomClearance - halfH
        let minY = min(rawMinY, canvasHeight / 2.0)
        let maxY = max(rawMaxY, minY)
        return (minX, maxX, minY, maxY)
    }

    public static func clampCenter(
        x: Double,
        y: Double,
        itemWidth: Double,
        itemHeight: Double,
        canvasWidth: Double,
        canvasHeight: Double,
        safeInsets: DockSafeInsets,
        edgeMargin: Double = defaultEdgeMargin,
        topClearance: Double = defaultTopClearance,
        bottomClearance: Double = defaultBottomClearance
    ) -> (x: Double, y: Double) {
        let b = expandedBounds(
            itemWidth: itemWidth,
            itemHeight: itemHeight,
            canvasWidth: canvasWidth,
            canvasHeight: canvasHeight,
            safeInsets: safeInsets,
            edgeMargin: edgeMargin,
            topClearance: topClearance,
            bottomClearance: bottomClearance
        )
        return (min(max(x, b.minX), b.maxX), min(max(y, b.minY), b.maxY))
    }

    public static func expandedCenter(
        placement: DockPlacement,
        itemWidth: Double = expandedWidth,
        itemHeight: Double = expandedHeight,
        canvasWidth: Double,
        canvasHeight: Double,
        safeInsets: DockSafeInsets,
        edgeMargin: Double = defaultEdgeMargin,
        topClearance: Double = defaultTopClearance,
        bottomClearance: Double = defaultBottomClearance
    ) -> (x: Double, y: Double) {
        let b = expandedBounds(
            itemWidth: itemWidth,
            itemHeight: itemHeight,
            canvasWidth: canvasWidth,
            canvasHeight: canvasHeight,
            safeInsets: safeInsets,
            edgeMargin: edgeMargin,
            topClearance: topClearance,
            bottomClearance: bottomClearance
        )
        let x: Double
        if placement.isSnappedToEdge {
            x = placement.dockedRight ? b.maxX : b.minX
        } else {
            x = b.minX + placement.xFraction * (b.maxX - b.minX)
        }
        let y = b.minY + placement.yFraction * (b.maxY - b.minY)
        return (x, y)
    }

    public static func collapsedTabCenter(
        dockedRight: Bool,
        yFraction: Double,
        tabWidth: Double = tabWidth,
        tabHeight: Double = tabHeight,
        canvasWidth: Double,
        canvasHeight: Double,
        safeInsets: DockSafeInsets,
        topClearance: Double = defaultTopClearance,
        bottomClearance: Double = defaultBottomClearance
    ) -> (x: Double, y: Double) {
        let b = expandedBounds(
            itemWidth: tabWidth,
            itemHeight: tabHeight,
            canvasWidth: canvasWidth,
            canvasHeight: canvasHeight,
            safeInsets: safeInsets,
            edgeMargin: 0, // flush against safe edge
            topClearance: topClearance,
            bottomClearance: bottomClearance
        )
        let x = dockedRight ? (canvasWidth - safeInsets.trailing - tabWidth / 2.0) : (safeInsets.leading + tabWidth / 2.0)
        let yf = min(max(yFraction, 0), 1)
        let y = b.minY + yf * (b.maxY - b.minY)
        return (x, y)
    }

    /// Smart magnetic drop: snaps flush when within `magneticThreshold` of left/right edge,
    /// otherwise rests freely at `(xFraction, yFraction)` with chevron aimed at nearest edge.
    public static func resolveDropPlacement(
        isExpanded: Bool,
        predictedX: Double,
        finalY: Double,
        itemWidth: Double = expandedWidth,
        itemHeight: Double = expandedHeight,
        canvasWidth: Double,
        canvasHeight: Double,
        safeInsets: DockSafeInsets,
        edgeMargin: Double = defaultEdgeMargin,
        magneticThreshold: Double = defaultMagneticThreshold,
        topClearance: Double = defaultTopClearance,
        bottomClearance: Double = defaultBottomClearance
    ) -> DockPlacement {
        let b = expandedBounds(
            itemWidth: itemWidth,
            itemHeight: itemHeight,
            canvasWidth: canvasWidth,
            canvasHeight: canvasHeight,
            safeInsets: safeInsets,
            edgeMargin: isExpanded ? edgeMargin : 0,
            topClearance: topClearance,
            bottomClearance: bottomClearance
        )
        let clampedX = min(max(predictedX, b.minX), b.maxX)
        let clampedY = min(max(finalY, b.minY), b.maxY)
        let yFrac = (b.maxY > b.minY) ? (clampedY - b.minY) / (b.maxY - b.minY) : 0.5
        let nearestRight = nearestEdgeIsRight(centerX: clampedX, canvasWidth: canvasWidth)

        if !isExpanded {
            return DockPlacement(
                isExpanded: false,
                dockedRight: nearestRight,
                isSnappedToEdge: true,
                xFraction: nearestRight ? 1.0 : 0.0,
                yFraction: yFrac
            )
        }

        let distLeft = clampedX - b.minX
        let distRight = b.maxX - clampedX
        if distLeft <= magneticThreshold && distLeft <= distRight {
            return DockPlacement(isExpanded: true, dockedRight: false, isSnappedToEdge: true, xFraction: 0.0, yFraction: yFrac)
        }
        if distRight <= magneticThreshold {
            return DockPlacement(isExpanded: true, dockedRight: true, isSnappedToEdge: true, xFraction: 1.0, yFraction: yFrac)
        }
        let xFrac = (b.maxX > b.minX) ? (clampedX - b.minX) / (b.maxX - b.minX) : (nearestRight ? 1.0 : 0.0)
        return DockPlacement(isExpanded: true, dockedRight: nearestRight, isSnappedToEdge: false, xFraction: xFrac, yFraction: yFrac)
    }
}
