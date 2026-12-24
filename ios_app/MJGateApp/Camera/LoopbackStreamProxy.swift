import Foundation
import MJGateCore
import Network

/// In-process strictly loopback (`127.0.0.1`) HTTP proxy forwarding go2rtc Chunked fMP4 streams
/// to AVPlayer while injecting custom headers (`X-Gate-Key`, `CF-Access-*`, `Basic`).
/// Never binds to `0.0.0.0` and protects each session with a random ephemeral URL path token.
final class LoopbackStreamProxy: @unchecked Sendable {
    private let queue = DispatchQueue(label: "com.mjgate.cam.loopback")
    private var listener: NWListener?
    private var tokenPath: String = ""
    private var upstreamUrl: URL?
    private var upstreamHeaders: [String: String] = [:]
    private var activeRelays: [ObjectIdentifier: StreamRelay] = [:]
    private let lock = NSLock()

    func start(upstreamUrl: URL, headers: [String: String]) async throws -> URL {
        stop()
        let token = GateCrypto.bytesToHex(GateCrypto.randomBytes(count: 16))
        self.tokenPath = "/s/\(token).mp4"
        self.upstreamUrl = upstreamUrl
        self.upstreamHeaders = headers

        return try await withCheckedThrowingContinuation { cont in
            let stateLock = NSLock()
            var resumed = false
            func resumeOnce(_ result: Result<URL, Error>) {
                stateLock.lock()
                guard !resumed else { stateLock.unlock(); return }
                resumed = true
                stateLock.unlock()
                cont.resume(with: result)
            }

            do {
                let params = NWParameters.tcp
                params.requiredLocalEndpoint = NWEndpoint.hostPort(host: .ipv4(.loopback), port: .any)
                params.allowLocalEndpointReuse = true
                let l = try NWListener(using: params)
                self.listener = l
                l.stateUpdateHandler = { [weak self] state in
                    guard let self else { return }
                    switch state {
                    case .ready:
                        if let port = l.port?.rawValue,
                           let localUrl = URL(string: "http://127.0.0.1:\(port)\(self.tokenPath)") {
                            resumeOnce(.success(localUrl))
                        } else {
                            resumeOnce(.failure(GateApiError(code: "ERR_PROXY_PORT", detail: "本地代理端口不可用")))
                        }
                    case .failed(let err):
                        resumeOnce(.failure(err))
                    default:
                        break
                    }
                }
                l.newConnectionHandler = { [weak self] conn in
                    self?.handleClient(conn)
                }
                l.start(queue: queue)
            } catch {
                resumeOnce(.failure(error))
            }
        }
    }

    func stop() {
        lock.lock()
        let relays = Array(activeRelays.values)
        activeRelays.removeAll()
        let l = listener
        listener = nil
        upstreamUrl = nil
        upstreamHeaders = [:]
        tokenPath = ""
        lock.unlock()

        relays.forEach { $0.cancel() }
        l?.cancel()
    }

    private func handleClient(_ conn: NWConnection) {
        conn.start(queue: queue)
        var reqBuf = Data()
        func readHeaders() {
            conn.receive(minimumIncompleteLength: 1, maximumLength: 8192) { [weak self] data, _, isComplete, err in
                guard let self else { conn.cancel(); return }
                if let data { reqBuf.append(data) }
                if let sep = reqBuf.range(of: Data("\r\n\r\n".utf8)) {
                    let head = String(data: reqBuf.subdata(in: 0..<sep.lowerBound), encoding: .utf8) ?? ""
                    self.dispatchRequest(head: head, on: conn)
                    return
                }
                if isComplete || err != nil || reqBuf.count > 16384 {
                    conn.cancel()
                    return
                }
                readHeaders()
            }
        }
        readHeaders()
    }

    private func dispatchRequest(head: String, on conn: NWConnection) {
        let firstLine = head.components(separatedBy: "\r\n").first ?? ""
        let parts = firstLine.split(separator: " ")
        guard parts.count >= 2 else {
            sendSimple(conn, status: "400 Bad Request")
            return
        }
        let method = String(parts[0]).uppercased()
        let path = String(parts[1]).components(separatedBy: "?").first ?? String(parts[1])

        lock.lock()
        let expectedPath = tokenPath
        let targetUrl = upstreamUrl
        let headers = upstreamHeaders
        lock.unlock()

        guard path == expectedPath, let targetUrl else {
            sendSimple(conn, status: "404 Not Found")
            return
        }
        if method == "HEAD" {
            let reply = "HTTP/1.1 200 OK\r\nContent-Type: video/mp4\r\nAccept-Ranges: none\r\nConnection: close\r\n\r\n"
            conn.send(content: Data(reply.utf8), completion: .contentProcessed { _ in conn.cancel() })
            return
        }
        guard method == "GET" else {
            sendSimple(conn, status: "405 Method Not Allowed")
            return
        }

        let relay = StreamRelay(clientConn: conn, upstreamUrl: targetUrl, headers: headers) { [weak self] id in
            self?.lock.lock()
            self?.activeRelays.removeValue(forKey: id)
            self?.lock.unlock()
        }
        lock.lock()
        activeRelays[ObjectIdentifier(relay)] = relay
        lock.unlock()
        relay.start()
    }

    private func sendSimple(_ conn: NWConnection, status: String) {
        let reply = "HTTP/1.1 \(status)\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
        conn.send(content: Data(reply.utf8), completion: .contentProcessed { _ in conn.cancel() })
    }
}

private final class StreamRelay: NSObject, URLSessionDataDelegate, @unchecked Sendable {
    private let clientConn: NWConnection
    private let upstreamUrl: URL
    private let headers: [String: String]
    private let onFinished: (ObjectIdentifier) -> Void

    private var session: URLSession?
    private var task: URLSessionDataTask?
    private var sentHeaders = false
    private var cancelled = false
    private let lock = NSLock()

    init(clientConn: NWConnection, upstreamUrl: URL, headers: [String: String], onFinished: @escaping (ObjectIdentifier) -> Void) {
        self.clientConn = clientConn
        self.upstreamUrl = upstreamUrl
        self.headers = headers
        self.onFinished = onFinished
    }

    func start() {
        clientConn.stateUpdateHandler = { [weak self] state in
            if case .cancelled = state { self?.cancel() }
            if case .failed = state { self?.cancel() }
        }
        let cfg = URLSessionConfiguration.ephemeral
        cfg.timeoutIntervalForRequest = 20
        cfg.timeoutIntervalForResource = 0 // Unbounded live stream
        cfg.requestCachePolicy = .reloadIgnoringLocalCacheData
        cfg.urlCache = nil
        cfg.httpShouldSetCookies = false
        let s = URLSession(configuration: cfg, delegate: self, delegateQueue: nil)
        self.session = s

        var req = URLRequest(url: upstreamUrl)
        req.httpMethod = "GET"
        headers.forEach { req.setValue($1, forHTTPHeaderField: $0) }
        let t = s.dataTask(with: req)
        self.task = t
        t.resume()
    }

    func cancel() {
        lock.lock()
        guard !cancelled else { lock.unlock(); return }
        cancelled = true
        let t = task
        let s = session
        task = nil
        session = nil
        lock.unlock()

        t?.cancel()
        s?.invalidateAndCancel()
        clientConn.cancel()
        onFinished(ObjectIdentifier(self))
    }

    func urlSession(
        _ session: URLSession,
        dataTask: URLSessionDataTask,
        didReceive response: URLResponse,
        completionHandler: @escaping (URLSession.ResponseDisposition) -> Void
    ) {
        guard let http = response as? HTTPURLResponse else {
            completionHandler(.cancel)
            cancel()
            return
        }
        guard (200...299).contains(http.statusCode) else {
            let reply = "HTTP/1.1 \(http.statusCode) Upstream Error\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
            clientConn.send(content: Data(reply.utf8), completion: .contentProcessed { [weak self] _ in
                self?.cancel()
            })
            completionHandler(.cancel)
            return
        }
        let ctype = http.value(forHTTPHeaderField: "Content-Type") ?? "video/mp4"
        let header = "HTTP/1.1 200 OK\r\nContent-Type: \(ctype)\r\nCache-Control: no-store\r\nAccept-Ranges: none\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n"
        lock.lock()
        sentHeaders = true
        lock.unlock()
        clientConn.send(content: Data(header.utf8), completion: .contentProcessed { _ in })
        completionHandler(.allow)
    }

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
        guard !data.isEmpty else { return }
        lock.lock()
        let ok = sentHeaders && !cancelled
        lock.unlock()
        guard ok else { return }

        var chunk = Data("\(String(data.count, radix: 16))\r\n".utf8)
        chunk.append(data)
        chunk.append(Data("\r\n".utf8))
        clientConn.send(content: chunk, completion: .contentProcessed { [weak self] err in
            if err != nil { self?.cancel() }
        })
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        lock.lock()
        let hadHeaders = sentHeaders
        let isCancelled = cancelled
        lock.unlock()
        if hadHeaders && !isCancelled {
            clientConn.send(content: Data("0\r\n\r\n".utf8), completion: .contentProcessed { [weak self] _ in
                self?.cancel()
            })
        } else {
            cancel()
        }
    }
}
