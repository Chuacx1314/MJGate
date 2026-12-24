import Foundation

/// ESP32 MJGate GATT identifiers & advertising helpers.
/// iOS hides BLE MAC addresses, so matching MUST use Service UUID + Manufacturer Data (0xFFFF + 6B MAC)
/// or INFO_CHALLENGE[2..7], NEVER name prefix "MJGate-".
public enum GateBleConstants {
    public static let serviceUUIDString = "7b9a0001-4d4a-4741-9445-503247415445"
    public static let infoChallengeUUIDString = "7b9a0002-4d4a-4741-9445-503247415445"
    public static let cmdTxUUIDString = "7b9a0003-4d4a-4741-9445-503247415445"
    public static let cmdRxUUIDString = "7b9a0004-4d4a-4741-9445-503247415445"

    public static let flagWifiSta: UInt8 = 0x01
    public static let flagApOn: UInt8 = 0x02
    public static let flagPairOpen: UInt8 = 0x04
    public static let flagCh1On: UInt8 = 0x08
    public static let flagCh2On: UInt8 = 0x10
    public static let flagLockedOut: UInt8 = 0x20
    public static let flagSlot0Bound: UInt8 = 0x40

    public struct InfoChallengePacket: Equatable, Sendable {
        public let protoVer: UInt8
        public let statusFlags: UInt8
        public let deviceId: String
        public let nonce: Data

        public var isPairOpen: Bool { (statusFlags & flagPairOpen) != 0 }
        public var isLockedOut: Bool { (statusFlags & flagLockedOut) != 0 }
        public var isSlot0Bound: Bool { (statusFlags & flagSlot0Bound) != 0 }
        public var ch1On: Bool { (statusFlags & flagCh1On) != 0 }
        public var ch2On: Bool { (statusFlags & flagCh2On) != 0 }
    }

    /// Parses Manufacturer Specific Data from CoreBluetooth (first 2 bytes are LE Company ID 0xFFFF).
    public static func parseManufacturerMacHex(_ data: Data?) -> String? {
        guard let data, data.count >= 8 else { return nil }
        let bytes = Array(data)
        let cid = UInt16(bytes[0]) | (UInt16(bytes[1]) << 8)
        guard cid == 0xFFFF else { return nil }
        return GateCrypto.bytesToHex(Data(bytes[2..<8])).uppercased()
    }

    /// Parses 20-byte INFO_CHALLENGE characteristic.
    public static func parseInfoChallenge(_ data: Data) throws -> InfoChallengePacket {
        guard data.count >= 20 else {
            throw MJGateCoreError.invalidFormat("INFO_CHALLENGE 长度不足 (\(data.count)B)")
        }
        let bytes = Array(data)
        let mac = GateCrypto.bytesToHex(Data(bytes[2..<8])).uppercased()
        let nonce = Data(bytes[8..<20])
        return InfoChallengePacket(
            protoVer: bytes[0],
            statusFlags: bytes[1],
            deviceId: mac,
            nonce: nonce
        )
    }

    /// Parses 16-bit Service Data (UUID 0x4D4A) -> [proto_ver, status_flags].
    public static func parseServiceDataStatusFlags(_ data: Data?) -> UInt8? {
        guard let data, data.count >= 2 else { return nil }
        return Array(data)[1]
    }
}
