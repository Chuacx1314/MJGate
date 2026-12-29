import Foundation
import MJGateCore

/// Shared no-redirect delegate so HTTP 301..308 responses are never silently followed with custom auth headers.
final class NoRedirectDelegate: NSObject, URLSessionTaskDelegate, @unchecked Sendable {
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

private final class OtaUploadDelegate: NSObject, URLSessionTaskDelegate {
    let onProgress: @Sendable (Int) -> Void

    init(onProgress: @escaping @Sendable (Int) -> Void) {
        self.onProgress = onProgress
    }

    func urlSession(
        _ session: URLSession,
        task: URLSessionTask,
        willPerformHTTPRedirection response: HTTPURLResponse,
        newRequest request: URLRequest,
        completionHandler: @escaping (URLRequest?) -> Void
    ) {
        completionHandler(nil)
    }

    func urlSession(
        _ session: URLSession,
        task: URLSessionTask,
        didSendBodyData bytesSent: Int64,
        totalBytesSent: Int64,
        totalBytesExpectedToSend: Int64
    ) {
        guard totalBytesExpectedToSend > 0 else { return }
        let pct = Int(min(100, max(0, (totalBytesSent * 100) / totalBytesExpectedToSend)))
        onProgress(pct)
    }
}

/// Shared LAN/SoftAP & Remote HTTPS transport honoring ESP-IDF non-chunked Content-Length
/// and Cloudflare edge error mapping.
final class HttpTransport: @unchecked Sendable {
    private let redirectDelegate = NoRedirectDelegate()
    private lazy var softApFastProbeSession = makeSession(timeout: 0.6)
    private lazy var lanProbeSession = makeSession(timeout: 2.5)
    private lazy var lanCmdSession = makeSession(timeout: 5.0)
    private lazy var remoteProbeSession = makeSession(timeout: 6.0)
    private lazy var remoteCmdSession = makeSession(timeout: 8.0)

    deinit {
        softApFastProbeSession.invalidateAndCancel()
        lanProbeSession.invalidateAndCancel()
        lanCmdSession.invalidateAndCancel()
        remoteProbeSession.invalidateAndCancel()
        remoteCmdSession.invalidateAndCancel()
    }

    private func makeSession(timeout: TimeInterval) -> URLSession {
        let cfg = URLSessionConfiguration.ephemeral
        cfg.timeoutIntervalForRequest = timeout
        cfg.timeoutIntervalForResource = timeout + 2.0
        cfg.requestCachePolicy = .reloadIgnoringLocalCacheData
        cfg.urlCache = nil
        cfg.httpShouldSetCookies = false
        cfg.waitsForConnectivity = false
        return URLSession(configuration: cfg, delegate: redirectDelegate, delegateQueue: nil)
    }

    // MARK: - LAN / SoftAP

    func getLanInfo(host: String, probe: Bool = false, fastSoftApCheck: Bool = false) async throws -> DeviceInfo {
        let url = try makeLanURL(host: host, path: "/api/info")
        var req = URLRequest(url: url)
        req.httpMethod = "GET"
        let session = fastSoftApCheck ? softApFastProbeSession : (probe ? lanProbeSession : lanCmdSession)
        let (data, http) = try await perform(req, session: session)
        guard (200...299).contains(http.statusCode) else {
            throw GateApiError(code: "ERR_HTTP", detail: "HTTP \(http.statusCode)")
        }
        let obj = try parseJsonDict(data)
        return GateCommandCodec.parseDeviceInfo(obj, fallbackLink: host == "192.168.4.1" ? "AP" : "LAN")
    }

    func getLanChallenge(host: String) async throws -> Data {
        let url = try makeLanURL(host: host, path: "/api/challenge")
        var req = URLRequest(url: url)
        req.httpMethod = "GET" // Must always be GET!
        let (data, http) = try await perform(req, session: lanCmdSession)
        if http.statusCode == 429 {
            let j = try? parseJsonDict(data)
            let retryMs = (j?["retry_ms"] as? NSNumber)?.int64Value ?? 10_000
            throw GateApiError(code: (j?["err"] as? String) ?? "ERR_LOCKED_OUT", detail: formatLockout(retryMs), retryMs: retryMs)
        }
        guard (200...299).contains(http.statusCode) else {
            throw GateApiError(code: "ERR_HTTP", detail: "GET /api/challenge HTTP \(http.statusCode)")
        }
        let j = try parseJsonDict(data)
        guard let nonceB64 = j["nonce"] as? String else {
            throw GateApiError(code: "ERR_HTTP", detail: "challenge 缺少 nonce")
        }
        return try Base64Codec.decode(nonceB64)
    }

    func postLanFrame(host: String, path: String, frame: Data, onBeforeSend: (() -> Void)? = nil) async throws -> Data {
        let url = try makeLanURL(host: host, path: path)
        var req = URLRequest(url: url)
        req.httpMethod = "POST"
        req.setValue("application/octet-stream", forHTTPHeaderField: "Content-Type")
        // Explicit fixed Content-Length prevents HTTP 501 from ESP-IDF esp_http_server.
        req.setValue("\(frame.count)", forHTTPHeaderField: "Content-Length")
        req.httpBody = frame
        onBeforeSend?()
        let (data, http) = try await perform(req, session: lanCmdSession)
        let ctype = http.value(forHTTPHeaderField: "Content-Type") ?? ""
        if [400, 401, 403, 429].contains(http.statusCode) || ctype.localizedCaseInsensitiveContains("json") {
            let j = try? parseJsonDict(data)
            let errCode = (j?["err"] as? String) ?? "ERR_HTTP_\(http.statusCode)"
            let retryMs = (j?["retry_ms"] as? NSNumber)?.int64Value ?? 0
            let detail = errCode == "ERR_LOCKED_OUT"
                ? formatLockout(retryMs > 0 ? retryMs : 10_000)
                : ((j?["msg"] as? String) ?? "HTTP \(http.statusCode)")
            throw GateApiError(code: errCode, detail: detail, retryMs: retryMs)
        }
        guard (200...299).contains(http.statusCode) else {
            throw GateApiError(code: "ERR_HTTP", detail: "POST \(path) HTTP \(http.statusCode)")
        }
        if ctype.localizedCaseInsensitiveContains("html") || ctype.localizedCaseInsensitiveContains("text/plain") {
            throw GateApiError(code: "ERR_HTTP", detail: "HTTP \(http.statusCode) 返回非协议内容")
        }
        guard data.count >= GateCrypto.minFrameLength else {
            throw GateApiError(code: "ERR_HTTP", detail: "设备返回不完整响应 (\(data.count)B)")
        }
        return data
    }

    // MARK: - Remote HTTPS Tunnel

    func probeRemote(profile: GateDeviceProfile) async -> (ok: Bool, info: DeviceInfo?, latencyMs: Int64, detail: String) {
        guard let base = Self.cleanBaseURL(profile.remoteUrl),
              let url = URL(string: base + "/api/info") else {
            return (false, nil, 0, "未配置远程通道地址")
        }
        let t0 = nowMs()
        var req = URLRequest(url: url)
        req.httpMethod = "GET"
        applyRemoteHeaders(to: &req, profile: profile)
        do {
            let (data, http) = try await perform(req, session: remoteProbeSession)
            let dt = nowMs() - t0
            let ctype = http.value(forHTTPHeaderField: "Content-Type") ?? ""
            let bodyStr = String(data: data, encoding: .utf8) ?? ""
            if (301...308).contains(http.statusCode) || isHtmlLoginPage(contentType: ctype, body: bodyStr) {
                return (false, nil, dt, "被 Access 登录页拦截")
            }
            guard (200...299).contains(http.statusCode) else {
                let err = mapEdgeError(code: http.statusCode, body: bodyStr)
                return (false, nil, dt, err.detail)
            }
            guard let obj = try? parseJsonDict(data) else {
                return (false, nil, dt, "远程返回非 JSON 响应")
            }
            let info = GateCommandCodec.parseDeviceInfo(obj, fallbackLink: "REM")
            if !profile.deviceId.isEmpty && !info.deviceId.isEmpty &&
                info.deviceId.caseInsensitiveCompare(profile.deviceId) != .orderedSame {
                return (false, nil, dt, "设备 ID 不匹配 (\(info.deviceId))")
            }
            return (true, info, dt, "连通正常 (\(dt)ms · v\(info.fw))")
        } catch {
            return (false, nil, nowMs() - t0, error.localizedDescription)
        }
    }

    func getRemoteChallenge(profile: GateDeviceProfile) async throws -> Data {
        guard let base = Self.cleanBaseURL(profile.remoteUrl),
              let url = URL(string: base + "/api/challenge") else {
            throw GateApiError(code: "ERR_REMOTE_UNCONFIGURED", detail: "未配置远程加密通道地址")
        }
        var req = URLRequest(url: url)
        req.httpMethod = "GET"
        applyRemoteHeaders(to: &req, profile: profile)
        let (data, http) = try await perform(req, session: remoteCmdSession)
        let ctype = http.value(forHTTPHeaderField: "Content-Type") ?? ""
        let bodyStr = String(data: data, encoding: .utf8) ?? ""
        if http.statusCode == 429 {
            if let j = try? parseJsonDict(data), j["err"] != nil {
                let retryMs = (j["retry_ms"] as? NSNumber)?.int64Value ?? 10_000
                throw GateApiError(code: (j["err"] as? String) ?? "ERR_LOCKED_OUT", detail: formatLockout(retryMs), retryMs: retryMs)
            }
            throw GateApiError(code: "ERR_REMOTE_RATE_LIMIT", detail: "请求过于频繁，被边缘限流 (HTTP 429)")
        }
        if (301...308).contains(http.statusCode) || isHtmlLoginPage(contentType: ctype, body: bodyStr) {
            throw GateApiError(code: "ERR_REMOTE_ACCESS", detail: "被 Cloudflare Access 拦截，请检查 Service Auth 策略与 Token")
        }
        if [403, 431, 501, 502, 522, 524, 530].contains(http.statusCode) {
            if http.statusCode == 403, let j = try? parseJsonDict(data), let err = j["err"] as? String {
                throw GateApiError(code: err, detail: (j["msg"] as? String) ?? "被设备拒绝")
            }
            throw mapEdgeError(code: http.statusCode, body: bodyStr)
        }
        guard (200...299).contains(http.statusCode) else {
            throw GateApiError(code: "ERR_REMOTE_HTTP", detail: "远程 challenge 失败: HTTP \(http.statusCode)")
        }
        let j = try parseJsonDict(data)
        guard let nonceB64 = j["nonce"] as? String else {
            throw GateApiError(code: "ERR_REMOTE_HTTP", detail: "challenge 缺少 nonce")
        }
        return try Base64Codec.decode(nonceB64)
    }

    func postRemoteFrame(profile: GateDeviceProfile, path: String, frame: Data, onBeforeSend: (() -> Void)? = nil) async throws -> Data {
        guard let base = Self.cleanBaseURL(profile.remoteUrl),
              let url = URL(string: base + path) else {
            throw GateApiError(code: "ERR_REMOTE_UNCONFIGURED", detail: "未配置远程加密通道地址")
        }
        var req = URLRequest(url: url)
        req.httpMethod = "POST"
        req.setValue("application/octet-stream", forHTTPHeaderField: "Content-Type")
        req.setValue("\(frame.count)", forHTTPHeaderField: "Content-Length")
        req.httpBody = frame
        applyRemoteHeaders(to: &req, profile: profile)
        onBeforeSend?()
        let (data, http) = try await perform(req, session: remoteCmdSession)
        let ctype = http.value(forHTTPHeaderField: "Content-Type") ?? ""
        let bodyStr = ctype.localizedCaseInsensitiveContains("octet-stream") ? "" : (String(data: data, encoding: .utf8) ?? "")

        if (301...308).contains(http.statusCode) || isHtmlLoginPage(contentType: ctype, body: bodyStr) {
            throw GateApiError(code: "ERR_REMOTE_ACCESS", detail: "被 Cloudflare Access 拦截，请检查 Service Auth 策略与 Token")
        }
        if [431, 501, 502, 522, 524, 530].contains(http.statusCode) {
            throw mapEdgeError(code: http.statusCode, body: bodyStr)
        }
        if [400, 401, 403, 429].contains(http.statusCode) || ctype.localizedCaseInsensitiveContains("json") {
            if let j = try? parseJsonDict(data), let err = j["err"] as? String {
                let retryMs = (j["retry_ms"] as? NSNumber)?.int64Value ?? 0
                let detail = err == "ERR_LOCKED_OUT" ? formatLockout(retryMs > 0 ? retryMs : 10_000) : ((j["msg"] as? String) ?? "HTTP \(http.statusCode)")
                throw GateApiError(code: err, detail: detail, retryMs: retryMs)
            }
            if http.statusCode == 403 {
                throw mapEdgeError(code: 403, body: bodyStr)
            }
            if http.statusCode == 429 {
                throw GateApiError(code: "ERR_REMOTE_RATE_LIMIT", detail: "请求过于频繁，被边缘限流 (HTTP 429)")
            }
            throw GateApiError(code: "ERR_REMOTE_HTTP", detail: "远程调用失败: HTTP \(http.statusCode)")
        }
        guard (200...299).contains(http.statusCode) else {
            throw GateApiError(code: "ERR_REMOTE_HTTP", detail: "POST \(path) HTTP \(http.statusCode)")
        }
        if ctype.localizedCaseInsensitiveContains("text/plain") {
            throw GateApiError(code: "ERR_REMOTE_HTTP", detail: "HTTP \(http.statusCode) 返回非协议内容")
        }
        guard data.count >= GateCrypto.minFrameLength else {
            throw GateApiError(code: "ERR_REMOTE_HTTP", detail: "设备返回不完整响应 (\(data.count)B)")
        }
        return data
    }

    // MARK: - OTA Binary Upload (strict fixed Content-Length)

    func uploadLanOta(
        host: String,
        authFrame: Data,
        firmwareData: Data,
        onProgress: @escaping @Sendable (Int) -> Void
    ) async throws -> Data {
        let url = try makeLanURL(host: host, path: "/api/ota/upload")
        var req = URLRequest(url: url)
        req.httpMethod = "POST"
        req.setValue("application/octet-stream", forHTTPHeaderField: "Content-Type")
        req.setValue("\(firmwareData.count)", forHTTPHeaderField: "Content-Length")
        req.setValue(Base64Codec.encode(authFrame), forHTTPHeaderField: "X-MJGate-Auth")
        return try await performOtaUpload(req: req, firmwareData: firmwareData, remote: false, onProgress: onProgress)
    }

    func uploadRemoteOta(
        profile: GateDeviceProfile,
        authFrame: Data,
        firmwareData: Data,
        onProgress: @escaping @Sendable (Int) -> Void
    ) async throws -> Data {
        guard let base = Self.cleanBaseURL(profile.remoteUrl),
              let url = URL(string: base + "/api/ota/upload") else {
            throw GateApiError(code: "ERR_REMOTE_UNCONFIGURED", detail: "未配置远程加密通道地址")
        }
        var req = URLRequest(url: url)
        req.httpMethod = "POST"
        req.setValue("application/octet-stream", forHTTPHeaderField: "Content-Type")
        req.setValue("\(firmwareData.count)", forHTTPHeaderField: "Content-Length")
        req.setValue(Base64Codec.encode(authFrame), forHTTPHeaderField: "X-MJGate-Auth")
        applyRemoteHeaders(to: &req, profile: profile)
        return try await performOtaUpload(req: req, firmwareData: firmwareData, remote: true, onProgress: onProgress)
    }

    private func performOtaUpload(
        req: URLRequest,
        firmwareData: Data,
        remote: Bool,
        onProgress: @escaping @Sendable (Int) -> Void
    ) async throws -> Data {
        let cfg = URLSessionConfiguration.ephemeral
        cfg.timeoutIntervalForRequest = 120
        cfg.timeoutIntervalForResource = 180
        cfg.requestCachePolicy = .reloadIgnoringLocalCacheData
        cfg.urlCache = nil
        cfg.httpShouldSetCookies = false
        let delegate = OtaUploadDelegate(onProgress: onProgress)
        let session = URLSession(configuration: cfg, delegate: delegate, delegateQueue: nil)
        defer { session.finishTasksAndInvalidate() }

        let (data, resp) = try await session.upload(for: req, from: firmwareData)
        guard let http = resp as? HTTPURLResponse else {
            throw GateApiError(code: "ERR_OTA_FAILED", detail: "无效 OTA HTTP 响应")
        }
        let ctype = http.value(forHTTPHeaderField: "Content-Type") ?? ""
        if ctype.localizedCaseInsensitiveContains("octet-stream") {
            guard data.count >= GateCrypto.minFrameLength else {
                throw GateApiError(code: "ERR_OTA_FAILED", detail: "OTA 响应帧不完整 (\(data.count)B)")
            }
            return data
        }
        let bodyStr = String(data: data, encoding: .utf8) ?? ""
        if remote && ((301...308).contains(http.statusCode) || isHtmlLoginPage(contentType: ctype, body: bodyStr)) {
            throw GateApiError(code: "ERR_REMOTE_ACCESS", detail: "被 Cloudflare Access 拦截，请检查 Service Auth 策略")
        }
        if remote && [431, 501, 502, 522, 524, 530].contains(http.statusCode) {
            throw mapEdgeError(code: http.statusCode, body: bodyStr)
        }
        if !(200...299).contains(http.statusCode) {
            let j = try? parseJsonDict(data)
            let code = (j?["err"] as? String) ?? (http.statusCode == 403 && remote ? "ERR_REMOTE_FORBIDDEN" : "ERR_OTA_FAILED")
            let msg = (j?["msg"] as? String) ?? "HTTP \(http.statusCode)"
            let retryMs = (j?["retry_ms"] as? NSNumber)?.int64Value ?? 0
            throw GateApiError(code: code, detail: msg, retryMs: retryMs)
        }
        return data
    }

    // MARK: - Helpers

    static func cleanBaseURL(_ raw: String) -> String? {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines).trimmingCharacters(in: CharacterSet(charactersIn: "/"))
        guard !trimmed.isEmpty else { return nil }
        let lower = trimmed.lowercased()
        if lower.hasPrefix("https://") {
            return trimmed
        }
        if lower.hasPrefix("http://") {
            return nil // Refuse cleartext remote transport carrying X-Gate-Key / CF-Access-*
        }
        return "https://\(trimmed)"
    }

    static func extractHostDisplay(_ raw: String) -> String {
        guard let clean = cleanBaseURL(raw) else { return "" }
        return clean
            .replacingOccurrences(of: "https://", with: "", options: .caseInsensitive)
            .replacingOccurrences(of: "http://", with: "", options: .caseInsensitive)
            .components(separatedBy: "/").first ?? clean
    }

    private func applyRemoteHeaders(to req: inout URLRequest, profile: GateDeviceProfile) {
        let val = profile.remoteHeaderValue.trimmingCharacters(in: .whitespacesAndNewlines)
        if !val.isEmpty {
            let name = profile.remoteHeaderName.trimmingCharacters(in: .whitespacesAndNewlines)
            req.setValue(val, forHTTPHeaderField: name.isEmpty ? GateDeviceProfile.defaultRemoteHeader : name)
        }
        let cfId = profile.cfAccessClientId.trimmingCharacters(in: .whitespacesAndNewlines)
        let cfSec = profile.cfAccessClientSecret.trimmingCharacters(in: .whitespacesAndNewlines)
        if !cfId.isEmpty && !cfSec.isEmpty {
            req.setValue(cfId, forHTTPHeaderField: "CF-Access-Client-Id")
            req.setValue(cfSec, forHTTPHeaderField: "CF-Access-Client-Secret")
        }
    }

    private func makeLanURL(host: String, path: String) throws -> URL {
        var clean = host
            .trimmingCharacters(in: .whitespacesAndNewlines)
            .replacingOccurrences(of: "http://", with: "", options: .caseInsensitive)
            .replacingOccurrences(of: "https://", with: "", options: .caseInsensitive)
        if let slash = clean.firstIndex(of: "/") {
            clean = String(clean[..<slash])
        }
        clean = clean.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
        // Bracket bare IPv6 literals if pasted without brackets.
        if clean.contains(":") && !clean.hasPrefix("[") && clean.filter({ $0 == ":" }).count >= 2 {
            clean = "[\(clean)]"
        }
        guard !clean.isEmpty, let url = URL(string: "http://\(clean)\(path)") else {
            throw GateApiError(code: "ERR_BAD_PARAM", detail: "无效局域网地址: \(host)")
        }
        return url
    }

    private func perform(_ req: URLRequest, session: URLSession) async throws -> (Data, HTTPURLResponse) {
        let (data, resp) = try await session.data(for: req)
        guard let http = resp as? HTTPURLResponse else {
            throw GateApiError(code: "ERR_HTTP", detail: "无效 HTTP 响应")
        }
        return (data, http)
    }

    private func parseJsonDict(_ data: Data) throws -> [String: Any] {
        guard let obj = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] else {
            throw GateApiError(code: "ERR_HTTP", detail: "非 JSON 响应")
        }
        return obj
    }

    private func mapEdgeError(code: Int, body: String) -> GateApiError {
        switch code {
        case 403:
            return GateApiError(code: "ERR_REMOTE_FORBIDDEN", detail: "远程边缘校验未通过 (HTTP 403)，请检查 X-Gate-Key 或 WAF")
        case 431:
            return GateApiError(code: "ERR_REMOTE_HDR_TOO_LARGE", detail: "请求头超限 (HTTP 431)，请升级固件至 v1.0.3+")
        case 501:
            return GateApiError(code: "ERR_REMOTE_CHUNKED", detail: "分块编码被拒 (HTTP 501)，请在 Cloudflare PAR 开启 Disable Chunked Encoding")
        case 502, 522, 524, 530:
            return GateApiError(code: "ERR_REMOTE_ORIGIN_OFFLINE", detail: "远程隧道在线，但门控离线或超时 (HTTP \(code))")
        default:
            return GateApiError(code: "ERR_REMOTE_HTTP", detail: "远程服务异常 (HTTP \(code))")
        }
    }

    private func isHtmlLoginPage(contentType: String, body: String) -> Bool {
        if contentType.localizedCaseInsensitiveContains("text/html") { return true }
        let trimmed = body.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        return trimmed.hasPrefix("<!doctype html") || trimmed.hasPrefix("<html") || trimmed.contains("cloudflareaccess")
    }

    private func formatLockout(_ retryMs: Int64) -> String {
        let sec = max(1, (retryMs + 999) / 1000)
        return "连续验证失败，退避保护中（约 \(sec)s 后恢复）"
    }

    private func nowMs() -> Int64 {
        Int64(Date().timeIntervalSince1970 * 1000)
    }
}
