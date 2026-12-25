import Foundation
import MJGateCore

private final class CamProxyNoRedirectDelegate: NSObject, URLSessionTaskDelegate {
    func urlSession(
        _ session: URLSession,
        task: URLSessionTask,
        willPerformHTTPRedirection response: HTTPURLResponse,
        newRequest request: URLRequest,
        completionHandler: @escaping (URLRequest?) -> Void
    ) {
        completionHandler(nil)
    }
}

/// Pure-LAN client for MJCamProxy (:1986) Admin API (docs/GO2RTC_CAMERA_BACKEND_SPEC.md §7).
/// - Requires direct LAN connection (192.168.0.0/24 or 127.0.0.1; rejected behind Cloudflare proxy).
/// - Requires role=admin cam_token (stored strictly in Keychain; NEVER exported in ShareToken/logs).
final class CamProxyAdminClient: @unchecked Sendable {
    static let shared = CamProxyAdminClient()

    private let redirectDelegate = CamProxyNoRedirectDelegate()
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
        let id = tokenId.trimmingCharacters(in: .whitespacesAndNewlines)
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
        let id = tokenId.trimmingCharacters(in: .whitespacesAndNewlines)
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
        let base = Go2RtcUrlBuilder.cleanBaseUrl(lanBaseUrl, defaultScheme: "http")
        let tok = adminToken.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !base.isEmpty else {
            throw GateApiError(code: "ERR_CAM_UNCONFIGURED", detail: "请先填写内网代理地址（如 http://192.168.0.250:1986）")
        }
        guard !tok.isEmpty else {
            throw GateApiError(code: "ERR_CAM_AUTH", detail: "请先填写本机 Admin cam_token（role=admin）")
        }
        return (base, tok)
    }

    private func mapAdminError(code: Int, body: String) -> GateApiError {
        let safeBody = CameraErrorFormatter.sanitize(String(body.prefix(80)))
        switch code {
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
