import Darwin
import Foundation
import MJGateCore
import Network
import Observation

/// Temporary LAN HTTP server on a random ephemeral port for receiving `MJGR1:` reverse QR pushes.
@Observable
final class LanShareServer: @unchecked Sendable {
    var qrPayloadString: String = ""
    var statusText: String = "未启动"
    var isRunning: Bool = false

    private let queue = DispatchQueue(label: "com.mjgate.lanshare.server")
    private var listener: NWListener?
    private var session: ReverseSharePayload?
    private var onTokenReceived: ((String) -> Void)?

    func start(onTokenReceived: @escaping (String) -> Void) {
        stop()
        self.onTokenReceived = onTokenReceived
        let ips = Self.collectLocalIPv4s()
        guard !ips.isEmpty else {
            statusText = "未检测到局域网 IPv4 地址（请连接同一 Wi-Fi）"
            return
        }
        do {
            let params = NWParameters.tcp
            params.allowLocalEndpointReuse = true
            let l = try NWListener(using: params, on: .any)
            self.listener = l
            l.stateUpdateHandler = { [weak self] state in
                guard let self else { return }
                switch state {
                case .ready:
                    if let port = l.port?.rawValue {
                        let s = ReverseSharePayload.createSession(port: Int(port), candidateIps: ips)
                        self.session = s
                        let qr = (try? s.encode()) ?? ""
                        DispatchQueue.main.async {
                            self.qrPayloadString = qr
                            self.isRunning = true
                            self.statusText = "等待发送端扫码推送（\(ips.first ?? ""):\(port)）"
                        }
                    }
                case .failed(let err):
                    DispatchQueue.main.async {
                        self.isRunning = false
                        self.statusText = "启动监听失败：\(err.localizedDescription)"
                    }
                default:
                    break
                }
            }
            l.newConnectionHandler = { [weak self] conn in
                self?.handleConnection(conn)
            }
            l.start(queue: queue)
        } catch {
            statusText = "无法打开本地端口：\(error.localizedDescription)"
        }
    }

    func stop() {
        listener?.cancel()
        listener = nil
        session = nil
        onTokenReceived = nil
        DispatchQueue.main.async {
            self.isRunning = false
            self.qrPayloadString = ""
        }
    }

    private func handleConnection(_ conn: NWConnection) {
        conn.start(queue: queue)
        var accumulated = Data()
        func readMore() {
            conn.receive(minimumIncompleteLength: 1, maximumLength: 16384) { [weak self] chunk, _, isComplete, error in
                guard let self else { conn.cancel(); return }
                if let chunk { accumulated.append(chunk) }
                if let parsed = Self.tryParseHttpPost(accumulated) {
                    self.processRequest(path: parsed.path, body: parsed.body, on: conn)
                    return
                }
                if isComplete || error != nil || accumulated.count > 32_768 {
                    conn.cancel()
                    return
                }
                readMore()
            }
        }
        readMore()
    }

    private func processRequest(path: String, body: Data, on conn: NWConnection) {
        guard path == ReverseSharePayload.pushPath, let session else {
            sendHttpResponse(conn, status: "404 Not Found", contentType: "text/plain", body: Data("not found".utf8))
            return
        }
        do {
            let (token, reqNonce) = try ReverseSharePayload.openPushFrame(session: session, frame: body)
            let ack = try ReverseSharePayload.sealAckFrame(session: session, reqNonce: reqNonce)
            sendHttpResponse(conn, status: "200 OK", contentType: "application/octet-stream", body: ack)
            let cb = onTokenReceived
            DispatchQueue.main.async {
                self.statusText = "✓ 已收到并校验钥匙"
                cb?(token)
            }
        } catch {
            sendHttpResponse(conn, status: "400 Bad Request", contentType: "text/plain", body: Data("invalid".utf8))
        }
    }

    private func sendHttpResponse(_ conn: NWConnection, status: String, contentType: String, body: Data) {
        let header = "HTTP/1.1 \(status)\r\nContent-Type: \(contentType)\r\nContent-Length: \(body.count)\r\nConnection: close\r\n\r\n"
        var packet = Data(header.utf8)
        packet.append(body)
        conn.send(content: packet, completion: .contentProcessed { _ in
            conn.cancel()
        })
    }

    private static func tryParseHttpPost(_ data: Data) -> (path: String, body: Data)? {
        let separator = Data("\r\n\r\n".utf8)
        guard let range = data.range(of: separator) else { return nil }
        let headerData = data.subdata(in: 0..<range.lowerBound)
        guard let headerStr = String(data: headerData, encoding: .utf8) else { return nil }
        let lines = headerStr.components(separatedBy: "\r\n")
        guard let requestLine = lines.first else { return nil }
        let parts = requestLine.split(separator: " ")
        guard parts.count >= 2, parts[0] == "POST" else { return nil }
        let path = String(parts[1]).components(separatedBy: "?").first ?? String(parts[1])
        var contentLength = 0
        for line in lines.dropFirst() {
            if line.lowercased().hasPrefix("content-length:") {
                let val = line.dropFirst("content-length:".count).trimmingCharacters(in: .whitespaces)
                contentLength = Int(val) ?? 0
            }
        }
        let bodyStart = range.upperBound
        let available = data.count - bodyStart
        guard available >= contentLength else { return nil }
        let body = data.subdata(in: bodyStart..<(bodyStart + contentLength))
        return (path, body)
    }

    static func collectLocalIPv4s() -> [String] {
        var ips: [String] = []
        var ifaddr: UnsafeMutablePointer<ifaddrs>?
        guard getifaddrs(&ifaddr) == 0, let first = ifaddr else { return [] }
        defer { freeifaddrs(ifaddr) }
        var ptr: UnsafeMutablePointer<ifaddrs>? = first
        while let current = ptr {
            let flags = Int32(current.pointee.ifa_flags)
            let isUp = (flags & IFF_UP) != 0
            let isLoopback = (flags & IFF_LOOPBACK) != 0
            if isUp && !isLoopback, let addr = current.pointee.ifa_addr, addr.pointee.sa_family == UInt8(AF_INET) {
                var hostname = [CChar](repeating: 0, count: Int(NI_MAXHOST))
                if getnameinfo(addr, socklen_t(addr.pointee.sa_len), &hostname, socklen_t(hostname.count), nil, 0, NI_NUMERICHOST) == 0 {
                    ips.append(String(cString: hostname))
                }
            }
            ptr = current.pointee.ifa_next
        }
        return ReverseSharePayload.sortCandidateIPv4s(ips)
    }
}

/// Sender helper that pushes an `MJG1:` token to a peer displaying `MJGR1:`.
enum LanShareClient {
    static func pushToken(qrString: String, shareToken: String) async throws {
        let session = try ReverseSharePayload.decode(qrString)
        let nonce = GateCrypto.randomBytes(count: GateCrypto.nonceLength)
        let frame = try ReverseSharePayload.sealPushFrame(session: session, shareToken: shareToken, nonce: nonce)

        let cfg = URLSessionConfiguration.ephemeral
        cfg.timeoutIntervalForRequest = 4.0
        cfg.timeoutIntervalForResource = 5.0
        cfg.urlCache = nil
        let urlSession = URLSession(configuration: cfg)
        defer { urlSession.invalidateAndCancel() }

        var lastErr: Error?
        for ip in session.ips {
            guard let url = URL(string: "http://\(ip):\(session.port)\(ReverseSharePayload.pushPath)") else { continue }
            var req = URLRequest(url: url)
            req.httpMethod = "POST"
            req.setValue("application/octet-stream", forHTTPHeaderField: "Content-Type")
            req.setValue("\(frame.count)", forHTTPHeaderField: "Content-Length")
            req.httpBody = frame
            do {
                let (data, resp) = try await urlSession.data(for: req)
                guard let http = resp as? HTTPURLResponse, (200...299).contains(http.statusCode) else {
                    lastErr = GateApiError(code: "ERR_SHARE_HTTP", detail: "接收端拒绝推送")
                    continue
                }
                if try ReverseSharePayload.verifyAckFrame(session: session, ackFrame: data, reqNonce: nonce) {
                    return
                }
                lastErr = GateApiError(code: "ERR_SHARE_ACK", detail: "接收端回执校验失败")
            } catch {
                lastErr = error
            }
        }
        throw lastErr ?? GateApiError(code: "ERR_UNREACHABLE", detail: "无法连接接收端，请确认两台设备在同一局域网")
    }
}
