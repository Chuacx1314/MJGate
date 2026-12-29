import Foundation
import MJGateCore

/// Pure-LAN client for MJCamProxy (:1986) Admin API (docs/GO2RTC_CAMERA_BACKEND_SPEC.md §7).
/// - Requires direct LAN connection (192.168.0.0/24 or 127.0.0.1; rejected behind Cloudflare proxy).
/// - Requires role=admin cam_token (stored strictly in Keychain; NEVER exported in ShareToken/logs).
final class CamProxyAdminClient: @unchecked Sendable {
    static let shared = CamProxyAdminClient()

    private let redirectDelegate = NoRedirectDelegate()
    private lazy var session: URLSession = {
        let cfg = URLSessionConfiguration.ephemeral
        cfg.timeoutIntervalForRequest = 5.0
        cfg.timeoutIntervalForResource = 7.0
        cfg.requestCachePolicy = .reloadIgnoringLocalCacheData
        cfg.urlCache = nil
        cfg.httpShouldSetCookies = false
        cfg.waitsForConnectivity = false
        return URLSession(configuration: cfg, delegate: redirectDelegate, delegateQueue: nil)
    }()

    private init() {}

    func listTokens(lanBaseUrl: String, adminToken: String) async throws -> [CamTokenInfo] {
        let (base, tok) = try requireConfig(lanBaseUrl: lanBaseUrl, adminToken: adminToken)
        guard let url = URL(string: "\(base)/admin/tokens") else {
            throw GateApiError(code: "ERR_CAM_BAD_URL", detail: "代理地址无效")
        }
        var req = URLRequest(url: url)
        req.httpMethod = "GET"
        req.setValue(tok, forHTTPHeaderField: CamProxyDefaults.headerName)
        let (data, resp) = try await session.data(for: req)
        guard let http = resp as? HTTPURLResponse else {
            throw GateApiError(code: "ERR_CAM_HTTP", detail: "无效响应")
        }
        guard (200...299).contains(http.statusCode) else {
            throw mapAdminError(code: http.statusCode, body: String(data: data, encoding: .utf8) ?? "")
        }
        return try CamProxyTokenParser.parseTokenList(jsonData: data)
    }

    func issueToken(
        lanBaseUrl: String,
        adminToken: String,
        name: String,
        role: String = "viewer",
        slotHint: Int? = nil
    ) async throws -> IssuedCamToken {
        let (base, tok) = try requireConfig(lanBaseUrl: lanBaseUrl, adminToken: adminToken)
        guard let url = URL(string: "\(base)/admin/tokens") else {
            throw GateApiError(code: "ERR_CAM_BAD_URL", detail: "代理地址无效")
        }
        var payload: [String: Any] = [
            "name": name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ? "MJGate Viewer" : name.trimmingCharacters(in: .whitespacesAndNewlines),
            "role": (role.caseInsensitiveCompare("admin") == .orderedSame) ? "admin" : "viewer"
        ]
        if let slotHint, (0...15).contains(slotHint) {
            payload["slot_hint"] = slotHint
        }
        let body = try JSONSerialization.data(withJSONObject: payload)

        var req = URLRequest(url: url)
        req.httpMethod = "POST"
        req.setValue(tok, forHTTPHeaderField: CamProxyDefaults.headerName)
        req.setValue("application/json; charset=utf-8", forHTTPHeaderField: "Content-Type")
        req.setValue("\(body.count)", forHTTPHeaderField: "Content-Length")
        req.httpBody = body

        let (data, resp) = try await session.data(for: req)
        guard let http = resp as? HTTPURLResponse else {
            throw GateApiError(code: "ERR_CAM_HTTP", detail: "无效响应")
        }
        guard (200...299).contains(http.statusCode) else {
            throw mapAdminError(code: http.statusCode, body: String(data: data, encoding: .utf8) ?? "")
        }
        return try CamProxyTokenParser.parseIssuedToken(jsonData: data)
    }

    func revokeToken(lanBaseUrl: String, adminToken: String, tokenId: String) async throws {
        let (base, tok) = try requireConfig(lanBaseUrl: lanBaseUrl, adminToken: adminToken)
        let id = try validateTokenId(tokenId)
        guard let url = URL(string: "\(base)/admin/tokens/\(id)/revoke") else {
            throw GateApiError(code: "ERR_CAM_BAD_URL", detail: "令牌地址无效")
        }
        let empty = Data("{}".utf8)
        var req = URLRequest(url: url)
        req.httpMethod = "POST"
        req.setValue(tok, forHTTPHeaderField: CamProxyDefaults.headerName)
        req.setValue("application/json; charset=utf-8", forHTTPHeaderField: "Content-Type")
        req.setValue("\(empty.count)", forHTTPHeaderField: "Content-Length")
        req.httpBody = empty

        let (data, resp) = try await session.data(for: req)
        guard let http = resp as? HTTPURLResponse else {
            throw GateApiError(code: "ERR_CAM_HTTP", detail: "无效响应")
        }
        guard (200...299).contains(http.statusCode) else {
            throw mapAdminError(code: http.statusCode, body: String(data: data, encoding: .utf8) ?? "")
        }
    }

    func deleteToken(lanBaseUrl: String, adminToken: String, tokenId: String) async throws {
        let (base, tok) = try requireConfig(lanBaseUrl: lanBaseUrl, adminToken: adminToken)
        let id = try validateTokenId(tokenId)
        guard let url = URL(string: "\(base)/admin/tokens/\(id)") else {
            throw GateApiError(code: "ERR_CAM_BAD_URL", detail: "令牌地址无效")
        }
        var req = URLRequest(url: url)
        req.httpMethod = "DELETE"
        req.setValue(tok, forHTTPHeaderField: CamProxyDefaults.headerName)

        let (data, resp) = try await session.data(for: req)
        guard let http = resp as? HTTPURLResponse else {
            throw GateApiError(code: "ERR_CAM_HTTP", detail: "无效响应")
        }
        guard (200...299).contains(http.statusCode) else {
            throw mapAdminError(code: http.statusCode, body: String(data: data, encoding: .utf8) ?? "")
        }
    }

    private func requireConfig(lanBaseUrl: String, adminToken: String) throws -> (String, String) {
        let rewritten = CamProxyTokenParser.replacePortWith1986(lanBaseUrl)
        let base = Go2RtcUrlBuilder.cleanBaseUrl(rewritten, defaultScheme: "http")
        let tok = adminToken.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !base.isEmpty,
              let comps = URLComponents(string: base),
              let host = comps.host?.lowercased(),
              Self.isPrivateOrLocalHost(host) else {
            throw GateApiError(code: "ERR_CAM_BAD_URL", detail: "管理接口仅限家庭内网地址（RFC1918 / .local / 127.0.0.1），拒绝向公网发送 Admin 令牌")
        }
        guard !tok.isEmpty else {
            throw GateApiError(code: "ERR_CAM_AUTH", detail: "请先填写本机 Admin cam_token（role=admin）")
        }
        return (base, tok)
    }

    private func validateTokenId(_ raw: String) throws -> String {
        let id = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !id.isEmpty,
              id.count <= 128,
              id.allSatisfy({ ("a"..."z").contains($0) || ("A"..."Z").contains($0) || ("0"..."9").contains($0) || $0 == "_" || $0 == "-" }) else {
            throw GateApiError(code: "ERR_CAM_BAD_ID", detail: "令牌 ID 格式无效")
        }
        return id
    }

    private static func isPrivateOrLocalHost(_ host: String) -> Bool {
        if host == "localhost" || host == "127.0.0.1" || host == "::1" || host.hasSuffix(".local") {
            return true
        }
        let parts = host.split(separator: ".").compactMap { Int($0) }
        guard parts.count == 4, parts.allSatisfy({ (0...255).contains($0) }) else { return false }
        if parts[0] == 10 { return true }
        if parts[0] == 172 && (16...31).contains(parts[1]) { return true }
        if parts[0] == 192 && parts[1] == 168 { return true }
        return false
    }

    private func mapAdminError(code: Int, body: String) -> GateApiError {
        let safeBody = CameraErrorFormatter.sanitize(String(body.prefix(80)))
        switch code {
        case 301...308:
            return GateApiError(code: "ERR_CAM_REDIRECT", detail: "代理管理接口发生重定向 (HTTP \(code))，已拒绝跟随")
        case 401:
            return GateApiError(code: "ERR_CAM_AUTH", detail: "Admin cam_token 无效或已吊销 (HTTP 401)")
        case 403:
            return GateApiError(code: "ERR_FORBIDDEN", detail: "被拒绝访问 (HTTP 403)：需家庭内网直连 :1986 且使用 role=admin 令牌")
        case 404:
            return GateApiError(code: "ERR_CAM_NOT_FOUND", detail: "接口或令牌不存在 (HTTP 404)，请确认内网地址已切至 :1986")
        default:
            return GateApiError(code: "ERR_CAM_HTTP", detail: "代理管理接口异常 (HTTP \(code)): \(safeBody)")
        }
    }
}
