import Foundation

public struct GateIconItem: Equatable, Identifiable, Sendable {
    public let id: String
    public let label: String
    /// When non-nil, use native SF Symbol; when nil, render the custom vector asset with matching name.
    public let sfSymbol: String?

    public init(id: String, label: String, sfSymbol: String?) {
        self.id = id
        self.label = label
        self.sfSymbol = sfSymbol
    }
}

/// Preserves all 12 Android icon IDs (4x3 grid) for MJG1: / .mjgbak interoperability.
/// Prefers native SF Symbols wherever Apple provides an exact semantic glyph; keeps
/// custom vector glyphs only for unique gate types (double/single/iron/courtyard gate & barrier).
public enum GateIconCatalog {
    public static let defaultCh1Icon = "gate_double"
    public static let defaultCh2Icon = "gate_single"

    public static let items: [GateIconItem] = [
        GateIconItem(id: "gate_double", label: "双开门", sfSymbol: nil),
        GateIconItem(id: "gate_single", label: "单扇门", sfSymbol: nil),
        GateIconItem(id: "gate_iron", label: "铁门", sfSymbol: nil),
        GateIconItem(id: "gate_courtyard", label: "庭院大门", sfSymbol: nil),
        GateIconItem(id: "garage", label: "车库门", sfSymbol: "door.garage.closed"),
        GateIconItem(id: "barrier", label: "道闸", sfSymbol: nil),
        GateIconItem(id: "lock", label: "门锁", sfSymbol: "lock.fill"),
        GateIconItem(id: "light", label: "庭院灯", sfSymbol: "lightbulb.fill"),
        GateIconItem(id: "power", label: "电源", sfSymbol: "power"),
        GateIconItem(id: "car", label: "车辆", sfSymbol: "car.fill"),
        GateIconItem(id: "stop", label: "停止", sfSymbol: "stop.fill"),
        GateIconItem(id: "bell", label: "铃铛", sfSymbol: "bell.fill")
    ]

    private static let byId: [String: GateIconItem] = Dictionary(uniqueKeysWithValues: items.map { ($0.id, $0) })

    public static func normalize(_ iconId: String?, defaultChannel: Int = 1) -> String {
        let clean = iconId?.trimmingCharacters(in: .whitespacesAndNewlines).lowercased() ?? ""
        if !clean.isEmpty, byId[clean] != nil {
            return clean
        }
        return defaultChannel == 2 ? defaultCh2Icon : defaultCh1Icon
    }

    public static func item(for iconId: String?, defaultChannel: Int = 1) -> GateIconItem {
        let norm = normalize(iconId, defaultChannel: defaultChannel)
        return byId[norm] ?? items[defaultChannel == 2 ? 1 : 0]
    }

    public static func labelOf(_ iconId: String?, defaultChannel: Int = 1) -> String {
        item(for: iconId, defaultChannel: defaultChannel).label
    }
}
