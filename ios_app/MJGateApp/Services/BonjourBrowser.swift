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
            final class State: @unchecked Sendable {
                let lock = NSLock()
                var finished = false
                var browser: NWBrowser?
                var resolver: NWConnection?
                var timeoutWork: DispatchWorkItem?
            }
            let st = State()

            @Sendable func finish(_ ip: String?) {
                st.lock.lock()
                guard !st.finished else {
                    st.lock.unlock()
                    return
                }
                st.finished = true
                let b = st.browser
                let r = st.resolver
                let t = st.timeoutWork
                st.browser = nil
                st.resolver = nil
                st.timeoutWork = nil
                st.lock.unlock()

                t?.cancel()
                r?.cancel()
                b?.cancel()
                cont.resume(returning: ip)
            }

            let params = NWParameters.tcp
            params.includePeerToPeer = false
            let descriptor = NWBrowser.Descriptor.bonjourWithTXTRecord(type: "_mjgate._tcp", domain: nil)
            let b = NWBrowser(for: descriptor, using: params)
            st.lock.lock()
            st.browser = b
            st.lock.unlock()

            b.browseResultsChangedHandler = { [weak self] results, _ in
                for result in results {
                    var foundId: String?
                    if case let .bonjour(txt) = result.metadata, let idVal = txt["id"] {
                        foundId = idVal.uppercased()
                    }
                    if let targetUpper, !targetUpper.isEmpty {
                        // Strictly match TXT id when targetDeviceId is specified.
                        guard foundId == targetUpper else { continue }
                    }

                    // Resolve endpoint via a short-lived TCP connection to obtain IPv4 literal.
                    let conn = NWConnection(to: result.endpoint, using: .tcp)
                    st.lock.lock()
                    if st.resolver != nil || st.finished {
                        st.lock.unlock()
                        conn.cancel()
                        continue
                    }
                    st.resolver = conn
                    st.lock.unlock()

                    let matchedId = foundId ?? targetUpper
                    conn.stateUpdateHandler = { [weak self] state in
                        if case .ready = state,
                           let remote = conn.currentPath?.remoteEndpoint,
                           case let .hostPort(host, _) = remote {
                            let hostStr = Self.extractIPv4(from: host)
                            if let hostStr {
                                if let id = matchedId, !id.isEmpty {
                                    self?.lock.lock()
                                    self?.cachedIps[id] = hostStr
                                    self?.lock.unlock()
                                }
                                finish(hostStr)
                                return
                            }
                            // Ready on IPv6-only endpoint — release resolver so discovery can continue.
                            st.lock.lock()
                            st.resolver = nil
                            st.lock.unlock()
                            conn.cancel()
                            return
                        }
                        if case .failed = state {
                            st.lock.lock()
                            st.resolver = nil
                            st.lock.unlock()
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
            let tw = DispatchWorkItem { finish(nil) }
            st.lock.lock()
            st.timeoutWork = tw
            st.lock.unlock()
            b.start(queue: queue)
            queue.asyncAfter(deadline: .now() + .milliseconds(timeoutMs), execute: tw)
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
