import Foundation
import Network

/// Non-blocking Bonjour discovery for `_mjgate._tcp` (avoids blocking system `.local` DNS).
final class BonjourBrowser: @unchecked Sendable {
    private let queue = DispatchQueue(label: "com.mjgate.bonjour")
    private var cachedIps: [String: String] = [:] // deviceId(upper) -> ipv4
    private let lock = NSLock()

    func cachedIp(for deviceId: String) -> String? {
        lock.lock()
        defer { lock.unlock() }
        return cachedIps[deviceId.uppercased()]
    }

    func invalidate() {
        lock.lock()
        cachedIps.removeAll()
        lock.unlock()
    }

    func discoverIPv4(targetDeviceId: String?, timeoutMs: Int = 1200) async -> String? {
        let targetUpper = targetDeviceId?.uppercased()
        return await withCheckedContinuation { cont in
            let stateLock = NSLock()
            var finished = false
            var browser: NWBrowser?
            var resolver: NWConnection?

            func finish(_ ip: String?) {
                stateLock.lock()
                guard !finished else {
                    stateLock.unlock()
                    return
                }
                finished = true
                let b = browser
                let r = resolver
                browser = nil
                resolver = nil
                stateLock.unlock()

                r?.cancel()
                b?.cancel()
                cont.resume(returning: ip)
            }

            let params = NWParameters.tcp
            params.includePeerToPeer = false
            let descriptor = NWBrowser.Descriptor.bonjourWithTXTRecord(type: "_mjgate._tcp", domain: nil)
            let b = NWBrowser(for: descriptor, using: params)
            stateLock.lock()
            browser = b
            stateLock.unlock()

            b.browseResultsChangedHandler = { [weak self] results, _ in
                for result in results {
                    var matches = true
                    var foundId: String?
                    if case let .bonjour(txt) = result.metadata, let idVal = txt["id"] {
                        foundId = idVal.uppercased()
                        if let targetUpper, !targetUpper.isEmpty, foundId != targetUpper {
                            matches = false
                        }
                    }
                    guard matches else { continue }

                    // Resolve endpoint via a short-lived TCP connection to obtain IPv4 literal.
                    let conn = NWConnection(to: result.endpoint, using: .tcp)
                    stateLock.lock()
                    if resolver != nil || finished {
                        stateLock.unlock()
                        conn.cancel()
                        continue
                    }
                    resolver = conn
                    stateLock.unlock()

                    conn.stateUpdateHandler = { state in
                        if case .ready = state,
                           let remote = conn.currentPath?.remoteEndpoint,
                           case let .hostPort(host, _) = remote {
                            let hostStr = Self.extractIPv4(from: host)
                            if let hostStr {
                                if let id = foundId ?? targetUpper, !id.isEmpty {
                                    self?.lock.lock()
                                    self?.cachedIps[id] = hostStr
                                    self?.lock.unlock()
                                }
                                finish(hostStr)
                                return
                            }
                        }
                        if case .failed = state {
                            stateLock.lock()
                            resolver = nil
                            stateLock.unlock()
                            conn.cancel()
                        }
                    }
                    conn.start(queue: self?.queue ?? .global())
                    return
                }
            }

            b.stateUpdateHandler = { state in
                if case .failed = state {
                    finish(nil)
                }
            }
            b.start(queue: queue)
            queue.asyncAfter(deadline: .now() + .milliseconds(timeoutMs)) {
                finish(nil)
            }
        }
    }

    private static func extractIPv4(from host: NWEndpoint.Host) -> String? {
        switch host {
        case .ipv4(let addr):
            let s = "\(addr)"
            return s.components(separatedBy: "%").first
        default:
            return nil
        }
    }
}
