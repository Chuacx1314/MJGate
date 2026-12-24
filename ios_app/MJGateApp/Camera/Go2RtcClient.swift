import Foundation
import MJGateCore
import UIKit

struct ResolvedCamEndpoint: Sendable {
    let baseUrl: String
    let isRemote: Bool
    let headers: [String: String]
}

struct SnapshotFetchResult: Sendable {
    let image: UIImage
    let jpegData: Data
    let isRemote: Bool
    let latencyMs: Int64
}

struct CachedSnapshot {
    let image: UIImage
    let savedAt: Date
}

/// Encrypted-hash disk & memory snapshot cache (SHA-256 first 24 hex chars).
/// Never stores plaintext deviceId or streamName on disk; clears RAM on memory warnings.
final class SnapshotCache: @unchecked Sendable {
    static let shared = SnapshotCache()

    private let folderURL: URL
    private let memCache = NSCache<NSString, UIImage>()
    private let queue = DispatchQueue(label: "com.mjgate.snapcache")

    private init() {
        let caches = FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask).first!
        self.folderURL = caches.appendingPathComponent("mjgate_snapshots", isDirectory: true)
        try? FileManager.default.createDirectory(at: folderURL, withIntermediateDirectories: true)
        memCache.countLimit = 8
        NotificationCenter.default.addObserver(
            forName: UIApplication.didReceiveMemoryWarningNotification,
            object: nil,
            queue: nil
        ) { [weak self] _ in
            self?.memCache.removeAllObjects()
        }
    }

    func load(deviceId: String, streamName: String) -> CachedSnapshot? {
        let key = SnapshotCacheKey.key(deviceId: deviceId, streamName: streamName)
        let fileURL = folderURL.appendingPathComponent("\(key).jpg")
        let attrs = try? FileManager.default.attributesOfItem(atPath: fileURL.path)
        let savedAt = (attrs?[.modificationDate] as? Date) ?? Date()
        if let mem = memCache.object(forKey: key as NSString) {
            return CachedSnapshot(image: mem, savedAt: savedAt)
        }
        guard let data = try? Data(contentsOf: fileURL),
              let img = UIImage(data: data) else {
            return nil
        }
        memCache.setObject(img, forKey: key as NSString)
        return CachedSnapshot(image: img, savedAt: savedAt)
    }

    func save(deviceId: String, streamName: String, jpegData: Data, image: UIImage) {
        let key = SnapshotCacheKey.key(deviceId: deviceId, streamName: streamName)
        memCache.setObject(image, forKey: key as NSString)
        let fileURL = folderURL.appendingPathComponent("\(key).jpg")
        queue.async {
            try? jpegData.write(to: fileURL, options: .atomic)
        }
    }
}

/// go2rtc client aligned with GO2RTC_CAMERA_BACKEND_SPEC.md:
/// - LAN probe hits lightweight GET /api/streams (<20ms, never wakes sleeping camera).
/// - Snapshot GET /api/frame.jpeg uses 6s/16s/20s timeouts for CW500 cold wake-up.
/// - fetchLanStreamNames returns ONLY top-level keys (never caches or logs RTSP URLs).
final class Go2RtcClient: @unchecked Sendable {
    private let location: LocationManager
    private let isWifiActiveProvider: () -> Bool

    private lazy var lanProbeSession: URLSession = makeSession(reqTimeout: 0.9, resTimeout: 1.2)
    private lazy var snapshotSession: URLSession = makeSession(reqTimeout: 16.0, resTimeout: 20.0)
    private lazy var streamsListSession: URLSession = makeSession(reqTimeout: 3.5, resTimeout: 4.5)

    init(location: LocationManager, isWifiActiveProvider: @escaping () -> Bool) {
        self.location = location
        self.isWifiActiveProvider = isWifiActiveProvider
    }

    private func makeSession(reqTimeout: TimeInterval, resTimeout: TimeInterval) -> URLSession {
        let cfg = URLSessionConfiguration.ephemeral
        cfg.timeoutIntervalForRequest = reqTimeout
        cfg.timeoutIntervalForResource = resTimeout
        cfg.requestCachePolicy = .reloadIgnoringLocalCacheData
        cfg.urlCache = nil
        cfg.httpShouldSetCookies = false
        return URLSession(configuration: cfg)
    }

    func resolveEndpoint(for profile: GateDeviceProfile) async throws -> ResolvedCamEndpoint {
        let lanBase = Go2RtcUrlBuilder.cleanBaseUrl(profile.camLanUrl, defaultScheme: "http")
        let remBase = Go2RtcUrlBuilder.cleanBaseUrl(profile.camRemoteUrl, defaultScheme: "https")

        if lanBase.isEmpty && remBase.isEmpty {
            throw GateApiError(code: "ERR_CAM_UNCONFIGURED", detail: "尚未配置摄像头地址")
        }
        if lanBase.isEmpty {
            return ResolvedCamEndpoint(baseUrl: remBase, isRemote: true, headers: Go2RtcUrlBuilder.buildHeaders(profile: profile, isRemote: true))
        }
        if remBase.isEmpty {
            return ResolvedCamEndpoint(baseUrl: lanBase, isRemote: false, headers: Go2RtcUrlBuilder.buildHeaders(profile: profile, isRemote: false))
        }

        let isFar = location.evaluateZone(for: profile).zone == .far
        if isFar || !isWifiActiveProvider() {
            return ResolvedCamEndpoint(baseUrl: remBase, isRemote: true, headers: Go2RtcUrlBuilder.buildHeaders(profile: profile, isRemote: true))
        }

        let lanHeaders = Go2RtcUrlBuilder.buildHeaders(profile: profile, isRemote: false)
        if let url = URL(string: Go2RtcUrlBuilder.buildStreamsListUrl(baseUrl: lanBase)) {
            var req = URLRequest(url: url)
            req.httpMethod = "GET"
            lanHeaders.forEach { req.setValue($1, forHTTPHeaderField: $0) }
            if let (_, resp) = try? await lanProbeSession.data(for: req),
               let http = resp as? HTTPURLResponse,
               http.statusCode == 200 || http.statusCode == 401 {
                return ResolvedCamEndpoint(baseUrl: lanBase, isRemote: false, headers: lanHeaders)
            }
        }
        return ResolvedCamEndpoint(baseUrl: remBase, isRemote: true, headers: Go2RtcUrlBuilder.buildHeaders(profile: profile, isRemote: true))
    }

    func fetchSnapshot(
        profile: GateDeviceProfile,
        streamName: String,
        endpointOverride: ResolvedCamEndpoint? = nil
    ) async throws -> SnapshotFetchResult {
        let cleanStream = streamName.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !cleanStream.isEmpty else {
            throw GateApiError(code: "ERR_CAM_BAD_STREAM", detail: "未配置流名")
        }
        let ep = if let override = endpointOverride { override } else { try await resolveEndpoint(for: profile) }
        guard let url = URL(string: Go2RtcUrlBuilder.buildFrameUrl(baseUrl: ep.baseUrl, streamName: cleanStream)) else {
            throw GateApiError(code: "ERR_CAM_BAD_URL", detail: "摄像头快照地址无效")
        }
        var req = URLRequest(url: url)
        req.httpMethod = "GET"
        ep.headers.forEach { req.setValue($1, forHTTPHeaderField: $0) }

        let t0 = Int64(Date().timeIntervalSince1970 * 1000)
        let (data, resp) = try await snapshotSession.data(for: req)
        let dt = Int64(Date().timeIntervalSince1970 * 1000) - t0
        guard let http = resp as? HTTPURLResponse else {
            throw GateApiError(code: "ERR_CAM_BAD_RESP", detail: "无效快照响应")
        }
        let ctype = http.value(forHTTPHeaderField: "Content-Type") ?? ""
        if (301...308).contains(http.statusCode) || ctype.localizedCaseInsensitiveContains("text/html") {
            throw GateApiError(code: "ERR_CAM_ACCESS", detail: "被 Cloudflare Access 登录页拦截，请检查 Service Auth 策略")
        }
        guard (200...299).contains(http.statusCode) else {
            throw mapHttpStatus(http.statusCode, streamName: cleanStream)
        }
        guard let image = UIImage(data: data) else {
            throw GateApiError(code: "ERR_CAM_BAD_IMAGE", detail: "抓拍返回非有效图片")
        }
        SnapshotCache.shared.save(deviceId: profile.deviceId, streamName: cleanStream, jpegData: data, image: image)
        return SnapshotFetchResult(image: image, jpegData: data, isRemote: ep.isRemote, latencyMs: dt)
    }

    func fetchLanStreamNames(lanUrl: String, basicUser: String, basicPass: String) async throws -> [String] {
        let base = Go2RtcUrlBuilder.cleanBaseUrl(lanUrl, defaultScheme: "http")
        guard !base.isEmpty,
              let url = URL(string: Go2RtcUrlBuilder.buildStreamsListUrl(baseUrl: base)) else {
            throw GateApiError(code: "ERR_CAM_UNCONFIGURED", detail: "请先填写内网 go2rtc 地址")
        }
        var req = URLRequest(url: url)
        req.httpMethod = "GET"
        let user = basicUser.trimmingCharacters(in: .whitespacesAndNewlines)
        if !user.isEmpty {
            req.setValue("Basic \(Base64Codec.encode(Data("\(user):\(basicPass)".utf8)))", forHTTPHeaderField: "Authorization")
        }
        let (data, resp) = try await streamsListSession.data(for: req)
        guard let http = resp as? HTTPURLResponse else {
            throw GateApiError(code: "ERR_CAM_BAD_RESP", detail: "无效响应")
        }
        guard (200...299).contains(http.statusCode) else {
            throw mapHttpStatus(http.statusCode, streamName: "")
        }
        // Security: extract top-level stream names ONLY; producers[].url RTSP credentials are discarded immediately.
        return try Go2RtcStreamsParser.parseTopLevelStreamNames(jsonData: data)
    }

    private func mapHttpStatus(_ code: Int, streamName: String) -> GateApiError {
        switch code {
        case 401: return GateApiError(code: "ERR_CAM_AUTH", detail: "go2rtc 账号或密码错误 (401)")
        case 403: return GateApiError(code: "ERR_CAM_FORBIDDEN", detail: "被 WAF 拦截 (403)；远程流列表默认关闭，请在家庭 Wi-Fi 下读取或手动填写")
        case 404: return GateApiError(code: "ERR_CAM_NOT_FOUND", detail: streamName.isEmpty ? "接口不存在 (404)" : "流名「\(streamName)」不存在 (404)")
        case 502, 522, 524, 530: return GateApiError(code: "ERR_CAM_OFFLINE", detail: "远程隧道在线，但 go2rtc 离线或超时 (\(code))")
        default: return GateApiError(code: "ERR_CAM_HTTP", detail: "HTTP \(code)")
        }
    }
}
