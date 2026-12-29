import CryptoKit
import Foundation

// MARK: - ZoomMath (matches Android ZoomMath.kt)

public enum ZoomMath {
    public static func clampScale(_ scale: Double, minScale: Double = 1.0, maxScale: Double = 4.0) -> Double {
        guard scale.isFinite else { return minScale }
        return min(max(scale, minScale), maxScale)
    }

    public static func clampTranslation(offset: Double, contentSize: Double, viewSize: Double) -> Double {
        guard offset.isFinite, contentSize.isFinite, viewSize.isFinite, contentSize > viewSize else { return 0.0 }
        let maxOffset = (contentSize - viewSize) / 2.0
        return min(max(offset, -maxOffset), maxOffset)
    }

    public static func computeFitDimensions(videoW: Double, videoH: Double, viewW: Double, viewH: Double) -> (width: Double, height: Double) {
        guard viewW.isFinite, viewH.isFinite, viewW > 0, viewH > 0 else { return (0, 0) }
        let validVideo = videoW.isFinite && videoH.isFinite && videoW > 0 && videoH > 0
        let vw = validVideo ? videoW : 16.0
        let vh = validVideo ? videoH : 9.0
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

    public static func buildHeaders(
        profile: GateDeviceProfile,
        isRemote: Bool,
        fallbackCamToken: String = ""
    ) -> [String: String] {
        var out: [String: String] = [:]

        func putHeaderIgnoreCase(_ rawName: String, _ rawValue: String) {
            let cleanName = rawName.trimmingCharacters(in: .whitespacesAndNewlines)
            let cleanVal = rawValue.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !cleanName.isEmpty, !cleanVal.isEmpty else { return }
            if let existing = out.keys.first(where: { $0.caseInsensitiveCompare(cleanName) == .orderedSame }) {
                out.removeValue(forKey: existing)
            }
            out[cleanName] = cleanVal
        }

        if isRemote {
            // Always preserve Cloudflare WAF edge key + Access Service Auth headers on remote HTTPS
            // so MJCamProxy (:1986) X-Cam-Token works seamlessly behind WAF.
            let gateVal = profile.remoteHeaderValue.trimmingCharacters(in: .whitespacesAndNewlines)
            if !gateVal.isEmpty {
                let gateName = profile.remoteHeaderName.trimmingCharacters(in: .whitespacesAndNewlines)
                putHeaderIgnoreCase(gateName.isEmpty ? GateDeviceProfile.defaultRemoteHeader : gateName, gateVal)
            }
            let cfId = profile.cfAccessClientId.trimmingCharacters(in: .whitespacesAndNewlines)
            let cfSec = profile.cfAccessClientSecret.trimmingCharacters(in: .whitespacesAndNewlines)
            if !cfId.isEmpty && !cfSec.isEmpty {
                putHeaderIgnoreCase("CF-Access-Client-Id", cfId)
                putHeaderIgnoreCase("CF-Access-Client-Secret", cfSec)
            }
        }

        // Attach independent MJCamProxy / custom camera header (e.g. X-Cam-Token) on BOTH LAN & remote.
        // Runtime-only fallback to local Admin cam_token keeps the admin's own device working without
        // ever copying the admin token into GateDeviceProfile or exported ShareTokens.
        if !profile.camReuseGateAuth {
            let camVal = profile.camHeaderValue.trimmingCharacters(in: .whitespacesAndNewlines)
            let effectiveCamVal = camVal.isEmpty ? fallbackCamToken.trimmingCharacters(in: .whitespacesAndNewlines) : camVal
            if !effectiveCamVal.isEmpty {
                let rawCamName = profile.camHeaderName.trimmingCharacters(in: .whitespacesAndNewlines)
                // Legacy profiles defaulted camHeaderName to "X-Gate-Key"; migrate safely so it never
                // overwrites Cloudflare WAF's X-Gate-Key header on remote HTTPS.
                let resolvedCamName: String
                if rawCamName.isEmpty || rawCamName.caseInsensitiveCompare(GateDeviceProfile.defaultRemoteHeader) == .orderedSame {
                    resolvedCamName = CamProxyDefaults.headerName
                } else {
                    resolvedCamName = rawCamName
                }
                putHeaderIgnoreCase(resolvedCamName, effectiveCamVal)
            }
        }

        let user = profile.camBasicUser.trimmingCharacters(in: .whitespacesAndNewlines)
        if !user.isEmpty,
           !out.keys.contains(where: { $0.caseInsensitiveCompare("Authorization") == .orderedSame }) {
            let cred = Data("\(user):\(profile.camBasicPass)".utf8)
            putHeaderIgnoreCase("Authorization", "Basic \(Base64Codec.encode(cred))")
        }
        return out
    }

    private static func encodeQuery(_ raw: String) -> String {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        var allowed = CharacterSet.urlQueryAllowed
        allowed.remove(charactersIn: "&+=?#/%")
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

// MARK: - MJCamProxy (:1986) Token Models & Pure Helpers

public struct CamTokenInfo: Equatable, Identifiable, Sendable {
    public let id: String
    public let name: String
    public let role: String
    public let slotHint: Int?
    public let revoked: Bool
    public let createdAt: String

    public init(id: String, name: String, role: String, slotHint: Int?, revoked: Bool, createdAt: String = "") {
        self.id = id
        self.name = name
        self.role = role
        self.slotHint = slotHint
        self.revoked = revoked
        self.createdAt = createdAt
    }

    public var isAdmin: Bool {
        role.caseInsensitiveCompare("admin") == .orderedSame
    }
}

public struct IssuedCamToken: Equatable, Sendable {
    public let id: String
    public let token: String
    public let name: String
    public let role: String
    public let slotHint: Int?

    public init(id: String, token: String, name: String, role: String, slotHint: Int?) {
        self.id = id
        self.token = token
        self.name = name
        self.role = role
        self.slotHint = slotHint
    }
}

public enum CamProxyTokenParser {
    /// Safely rewrites an existing go2rtc URL (e.g. `http://192.168.0.250:1984`) to `:1986`.
    public static func replacePortWith1986(_ rawUrl: String) -> String {
        let cleaned = Go2RtcUrlBuilder.cleanBaseUrl(rawUrl, defaultScheme: "http")
        guard !cleaned.isEmpty else { return "http://192.168.0.250:\(CamProxyDefaults.proxyPort)" }
        guard var comps = URLComponents(string: cleaned),
              let host = comps.host, !host.isEmpty else {
            return cleaned
        }
        if comps.scheme == nil || comps.scheme!.isEmpty { comps.scheme = "http" }
        comps.port = CamProxyDefaults.proxyPort
        return (comps.string ?? cleaned).trimmingCharacters(in: CharacterSet(charactersIn: "/"))
    }

    /// Selects non-admin `cam_token` records linked to the revoked gate `slotId`.
    /// Strictly excludes `Slot 0` and `role == "admin"` so revoking a key never locks out Admin.
    public static func findLinkedViewerTokens(tokens: [CamTokenInfo], slotId: Int) -> [CamTokenInfo] {
        guard (1...15).contains(slotId) else { return [] }
        return tokens.filter { $0.slotHint == slotId && !$0.isAdmin }
    }

    public static func parseTokenList(jsonData: Data) throws -> [CamTokenInfo] {
        let trimmed = String(data: jsonData, encoding: .utf8)?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        guard !trimmed.isEmpty, let cleanData = trimmed.data(using: .utf8) else { return [] }
        let parsed = try JSONSerialization.jsonObject(with: cleanData)
        let arr: [[String: Any]]
        if let list = parsed as? [[String: Any]] {
            arr = list
        } else if let obj = parsed as? [String: Any], let list = obj["tokens"] as? [[String: Any]] {
            arr = list
        } else {
            return []
        }
        return arr.compactMap { o in
            let id = (o["id"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
            guard !id.isEmpty else { return nil }
            let rawSlot = (o["slot_hint"] as? NSNumber)?.intValue
            let slotHint = rawSlot.flatMap { (0...15).contains($0) ? $0 : nil }
            return CamTokenInfo(
                id: id,
                name: (o["name"] as? String) ?? "未命名",
                role: (o["role"] as? String) ?? "viewer",
                slotHint: slotHint,
                revoked: (o["revoked"] as? Bool) ?? false,
                createdAt: (o["created_at"] as? String) ?? ""
            )
        }
    }

    public static func parseIssuedToken(jsonData: Data) throws -> IssuedCamToken {
        guard let j = (try? JSONSerialization.jsonObject(with: jsonData)) as? [String: Any] else {
            throw MJGateCoreError.invalidFormat("签发响应非有效 JSON")
        }
        let token = (j["token"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        guard !token.isEmpty else {
            throw MJGateCoreError.invalidFormat("签发响应缺少 token 字段")
        }
        let rawSlot = (j["slot_hint"] as? NSNumber)?.intValue
        let slotHint = rawSlot.flatMap { (0...15).contains($0) ? $0 : nil }
        return IssuedCamToken(
            id: (j["id"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines) ?? "",
            token: token,
            name: (j["name"] as? String) ?? "viewer",
            role: (j["role"] as? String) ?? "viewer",
            slotHint: slotHint
        )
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
        self.xFraction = xFraction.isFinite ? min(max(xFraction, 0), 1) : 1.0
        self.yFraction = yFraction.isFinite ? min(max(yFraction, 0), 1) : 0.56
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
        let x = dockedRight ? b.maxX : b.minX
        let yf = yFraction.isFinite ? min(max(yFraction, 0), 1) : 0.56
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
