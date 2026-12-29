import Foundation

public enum LinkProbeState: Equatable, Sendable {
    case ready
    case failed
    case skipped
}

public struct ProbedLink: Equatable, Sendable {
    public let link: TransportLink
    public let state: LinkProbeState
    public let latencyMs: Int64
    public let timestampMs: Int64
    public let endpoint: String
    public let rssi: Int?
    public let detail: String

    public init(
        link: TransportLink,
        state: LinkProbeState,
        latencyMs: Int64,
        timestampMs: Int64,
        endpoint: String = "",
        rssi: Int? = nil,
        detail: String = ""
    ) {
        self.link = link
        self.state = state
        self.latencyMs = latencyMs
        self.timestampMs = timestampMs
        self.endpoint = endpoint
        self.rssi = rssi
        self.detail = detail
    }
}

/// Unified AUTO dispatch planner (LAN > REMOTE > BLE > AP + 900ms HTTP grace).
public enum LinkDispatchPlanner {
    public static let httpGraceMs: Int64 = 900
    public static let netCacheTtlMs: Int64 = 25_000
    public static let bleCacheTtlMs: Int64 = 12_000
    public static let bleHandshakeEstimateMs: Int64 = 1_800

    public static func priorityOf(_ link: TransportLink, preferHttp: Bool = true) -> Int {
        guard preferHttp else { return 0 }
        switch link {
        case .lan: return 0
        case .remote: return 1
        case .ble: return 2
        case .ap: return 3
        case .offline: return 4
        }
    }

    public static func sortReadyLinks(_ links: [ProbedLink], preferHttp: Bool = true) -> [ProbedLink] {
        guard preferHttp else {
            return links.sorted { $0.latencyMs < $1.latencyMs }
        }
        return links.sorted { a, b in
            let pa = priorityOf(a.link, preferHttp: true)
            let pb = priorityOf(b.link, preferHttp: true)
            if pa != pb { return pa < pb }
            return a.latencyMs < b.latencyMs
        }
    }

    public static func shouldWaitForHttpGrace(
        winner: ProbedLink,
        preferHttp: Bool = true,
        pendingLinks: Set<TransportLink>
    ) -> Bool {
        preferHttp &&
            winner.link == .ble &&
            (pendingLinks.contains(.lan) || pendingLinks.contains(.remote))
    }

    public static func ttlMs(for link: TransportLink) -> Int64 {
        link == .ble ? bleCacheTtlMs : netCacheTtlMs
    }

    public static func isTerminalDeviceError(_ code: String) -> Bool {
        switch code {
        case "ERR_LOCKED_OUT",
             "ERR_FORBIDDEN",
             "ERR_COOLDOWN",
             "ERR_REPLAY",
             "ERR_AUTH_FAILED",
             "ERR_NONCE_INVALID",
             "ERR_BAD_PARAM",
             "ERR_PAIR_CLOSED",
             "ERR_SLOT_FULL",
             "ERR_OTA_FAILED",
             "ERR_REMOTE_ACCESS",
             "ERR_REMOTE_FORBIDDEN",
             "ERR_REMOTE_HDR_TOO_LARGE",
             "ERR_REMOTE_CHUNKED":
            return true
        default:
            return false
        }
    }

    public static func isMutatingCommand(_ cmd: String) -> Bool {
        switch cmd {
        case "relay_trigger",
             "relay_set",
             "relay_countdown",
             "relay_hold_start",
             "relay_hold_stop",
             "relay_config_set",
             "net_set",
             "mqtt_set",
             "periph_set",
             "key_add",
             "key_del",
             "key_rename",
             "key_reset_counts",
             "setup_pin",
             "ota_url",
             "ota_confirm",
             "ota_upload",
             "led_demo",
             "factory_reset",
             "reboot":
            return true
        default:
            return false
        }
    }
}

/// Fail-Closed token authorization for external URL Scheme triggers (mjgate://trigger?ch=1&t=...).
public enum ShortcutAuth {
    public struct TriggerRequest: Equatable, Sendable {
        public let channel: Int
        public let deviceHint: String?
        public let token: String
    }

    public static func generateToken() -> String {
        GateCrypto.bytesToHex(GateCrypto.randomBytes(count: 16))
    }

    public static func isAuthorized(configuredToken: String, providedToken: String) -> Bool {
        let cfg = configuredToken.trimmingCharacters(in: .whitespacesAndNewlines)
        let prov = providedToken.trimmingCharacters(in: .whitespacesAndNewlines)
        // Fail-Closed: empty configured token always rejects silent external trigger.
        guard cfg.count >= 8, prov.count >= 8 else { return false }
        return GateCrypto.constantTimeEquals(Data(cfg.utf8), Data(prov.utf8))
    }

    public static func parseTriggerURL(_ url: URL) -> TriggerRequest? {
        guard url.scheme?.lowercased() == "mjgate",
              url.host?.lowercased() == "trigger",
              let comps = URLComponents(url: url, resolvingAgainstBaseURL: false) else {
            return nil
        }
        let items = comps.queryItems ?? []
        let chRaw = items.first(where: { $0.name == "ch" })?.value ?? ""
        guard let ch = Int(chRaw), (1...2).contains(ch) else { return nil }
        let dev = items.first(where: { $0.name == "dev" })?.value?.trimmingCharacters(in: .whitespacesAndNewlines)
        let token = items.first(where: { ($0.name == "t" || $0.name == "token") && !($0.value ?? "").isEmpty })?.value ?? ""
        return TriggerRequest(channel: ch, deviceHint: dev?.isEmpty == true ? nil : dev, token: token)
    }
}
