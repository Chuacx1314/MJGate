import Foundation

/// 3-byte BLE chunking & reassembly protocol matching firmware & Android BleChunker.kt.
/// Header: [0] flags (0x01 START, 0x02 END), [1] seq (0..255), [2] chunk_len, [3..] slice.
public enum BleChunker {
    public static let flagStart: UInt8 = 0x01
    public static let flagEnd: UInt8 = 0x02

    public static func maxChunkPayload(mtu: Int) -> Int {
        let attMax = min(max(mtu - 3, 20), 240)
        return max(attMax - 3, 17)
    }

    public static func chunk(_ payload: Data, mtu: Int = 23) -> [Data] {
        guard !payload.isEmpty else { return [] }
        let maxPart = maxChunkPayload(mtu: mtu)
        let bytes = Array(payload)
        var packets: [Data] = []
        packets.reserveCapacity((bytes.count + maxPart - 1) / maxPart)
        var off = 0
        var seq = 0
        while off < bytes.count {
            let part = min(maxPart, bytes.count - off)
            var flags: UInt8 = 0
            if off == 0 { flags |= flagStart }
            if off + part >= bytes.count { flags |= flagEnd }
            var pkt = Data(capacity: 3 + part)
            pkt.append(flags)
            pkt.append(UInt8(seq & 0xFF))
            pkt.append(UInt8(part))
            pkt.append(contentsOf: bytes[off..<(off + part)])
            packets.append(pkt)
            off += part
            seq += 1
        }
        return packets
    }

    public final class Reassembler {
        private let maxFrameLen: Int
        private var buffer = Data()
        private var expectedSeq: Int = 0
        private var inFrame = false

        public init(maxFrameLen: Int = GateCrypto.maxResponseFrameLength) {
            self.maxFrameLen = maxFrameLen
        }

        public func reset() {
            buffer.removeAll(keepingCapacity: true)
            expectedSeq = 0
            inFrame = false
        }

        public func feed(_ packet: Data) -> Data? {
            guard packet.count >= 3 else {
                reset()
                return nil
            }
            let bytes = Array(packet)
            let flags = bytes[0]
            let seq = Int(bytes[1])
            let chunkLen = Int(bytes[2])
            guard chunkLen <= bytes.count - 3 else {
                reset()
                return nil
            }
            if (flags & flagStart) != 0 {
                buffer.removeAll(keepingCapacity: true)
                expectedSeq = 0
                inFrame = true
            }
            guard inFrame, seq == expectedSeq else {
                reset()
                return nil
            }
            guard buffer.count + chunkLen <= maxFrameLen else {
                reset()
                return nil
            }
            buffer.append(contentsOf: bytes[3..<(3 + chunkLen)])
            expectedSeq = (expectedSeq + 1) & 0xFF
            if (flags & flagEnd) != 0 {
                let complete = buffer
                reset()
                return complete
            }
            return nil
        }
    }
}
