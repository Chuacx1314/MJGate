import Foundation
import MJGateCore

/// Same-origin isolated update checker supporting GitHub Releases (ios-v* .ipa) and self-hosted version.json.
/// Never forwards gate headers (`X-Gate-Key`, `CF-Access-*`) to GitHub or any cross-origin host.
final class AppUpdateService: @unchecked Sendable {
    static let defaultRepoUrl = "https://github.com/Chuacx1314/MJGate"

    func checkLatest(
        rawSourceUrl: String,
        useRemoteAuth: Bool,
        activeProfile: GateDeviceProfile?
    ) async throws -> AppReleaseInfo {
        let baseInput = rawSourceUrl.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
            ? Self.defaultRepoUrl
            : rawSourceUrl
        let apiUrlStr = AppUpdateParser.normalizeReleasesListUrl(baseInput)
        guard let url = URL(string: apiUrlStr),
              let scheme = url.scheme?.lowercased(),
              scheme == "https" || scheme == "http" else {
            throw GateApiError(code: "ERR_BAD_PARAM", detail: "更新源地址必须以 http:// 或 https:// 开头")
        }

        let cfg = URLSessionConfiguration.ephemeral
        cfg.timeoutIntervalForRequest = 12
        cfg.timeoutIntervalForResource = 15
        cfg.requestCachePolicy = .reloadIgnoringLocalCacheData
        cfg.urlCache = nil
        cfg.httpShouldSetCookies = false
        let redirectDelegate = NoRedirectDelegate()
        let session = URLSession(configuration: cfg, delegate: redirectDelegate, delegateQueue: nil)
        defer { session.invalidateAndCancel() }

        var req = URLRequest(url: url)
        let ver = Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String ?? "1.0.0"
        req.setValue("MJGate-iOS/\(ver)", forHTTPHeaderField: "User-Agent")
        if apiUrlStr.localizedCaseInsensitiveContains("api.github.com") {
            req.setValue("application/vnd.github+json", forHTTPHeaderField: "Accept")
        }

        // Strict Same-Origin guard: never send gate secrets to GitHub or unrelated hosts.
        if useRemoteAuth,
           let profile = activeProfile,
           profile.hasRemoteConfig,
           AppUpdateParser.isSameOrigin(apiUrlStr, profile.remoteUrl) {
            let hdrVal = profile.remoteHeaderValue.trimmingCharacters(in: .whitespacesAndNewlines)
            if !hdrVal.isEmpty {
                let hdrName = profile.remoteHeaderName.trimmingCharacters(in: .whitespacesAndNewlines)
                req.setValue(hdrVal, forHTTPHeaderField: hdrName.isEmpty ? GateDeviceProfile.defaultRemoteHeader : hdrName)
            }
            let cfId = profile.cfAccessClientId.trimmingCharacters(in: .whitespacesAndNewlines)
            let cfSec = profile.cfAccessClientSecret.trimmingCharacters(in: .whitespacesAndNewlines)
            if !cfId.isEmpty && !cfSec.isEmpty {
                req.setValue(cfId, forHTTPHeaderField: "CF-Access-Client-Id")
                req.setValue(cfSec, forHTTPHeaderField: "CF-Access-Client-Secret")
            }
        }

        let (data, resp) = try await session.data(for: req)
        guard let http = resp as? HTTPURLResponse else {
            throw GateApiError(code: "ERR_UPDATE_HTTP", detail: "无效更新响应")
        }
        if http.statusCode == 404 && apiUrlStr.localizedCaseInsensitiveContains("api.github.com") {
            throw GateApiError(code: "ERR_UPDATE_EMPTY", detail: "该仓库暂无已发布的 iOS Release")
        }
        if (301...308).contains(http.statusCode) {
            throw GateApiError(code: "ERR_UPDATE_REDIRECT", detail: "更新源发生重定向 (HTTP \(http.statusCode))，已拒绝跟随以防泄露鉴权头")
        }
        guard (200...299).contains(http.statusCode) else {
            throw GateApiError(code: "ERR_UPDATE_HTTP", detail: "检查更新失败（HTTP \(http.statusCode)）")
        }
        guard let body = String(data: data, encoding: .utf8) else {
            throw GateApiError(code: "ERR_UPDATE_PARSE", detail: "更新内容编码无效")
        }
        return try AppUpdateParser.parseReleasesArray(sourceUrl: apiUrlStr, body: body)
    }
}
