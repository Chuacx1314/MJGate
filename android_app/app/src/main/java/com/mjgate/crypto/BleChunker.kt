package com.mjgate.crypto

/**
 * 3-byte BLE chunking & reassembly protocol compatible with Android 6.0.1 MTU=23.
 * Header: [0] flags (0x01 START, 0x02 END), [1] seq (0..), [2] chunk_len, [3..] payload slice.
 */
object BleChunker {
    const val FLAG_START: Byte = 0x01
    const val FLAG_END: Byte = 0x02

    fun maxChunkPayload(mtu: Int): Int {
        val attMax = minOf(maxOf(mtu - 3, 20), 240)
        return maxOf(attMax - 3, 17)
    }

    fun chunk(payload: ByteArray, mtu: Int = 23): List<ByteArray> {
        if (payload.isEmpty()) return emptyList()
        val maxPart = maxChunkPayload(mtu)
        val packets = ArrayList<ByteArray>((payload.size + maxPart - 1) / maxPart)
        var off = 0
        var seq = 0
        while (off < payload.size) {
            val part = minOf(maxPart, payload.size - off)
            var flags = 0
            if (off == 0) flags = flags or FLAG_START.toInt()
            if (off + part >= payload.size) flags = flags or FLAG_END.toInt()
            val pkt = ByteArray(3 + part)
            pkt[0] = flags.toByte()
            pkt[1] = (seq and 0xFF).toByte()
            pkt[2] = part.toByte()
            System.arraycopy(payload, off, pkt, 3, part)
            packets.add(pkt)
            off += part
            seq++
        }
        return packets
    }

    class BleReassembler(private val maxFrameLen: Int = GateCrypto.MAX_RESP_FRAME_LEN) {
        private var buf = ByteArray(maxFrameLen)
        private var len = 0
        private var expectedSeq = 0
        private var inFrame = false

        fun reset() {
            len = 0
            expectedSeq = 0
            inFrame = false
        }

        fun feed(packet: ByteArray): ByteArray? {
            if (packet.size < 3) {
                reset()
                return null
            }
            val flags = packet[0].toInt() and 0xFF
            val seq = packet[1].toInt() and 0xFF
            val chunkLen = packet[2].toInt() and 0xFF
            if (chunkLen > packet.size - 3) {
                reset()
                return null
            }
            if ((flags and FLAG_START.toInt()) != 0) {
                len = 0
                expectedSeq = 0
                inFrame = true
            }
            if (!inFrame || seq != expectedSeq) {
                reset()
                return null
            }
            if (len + chunkLen > maxFrameLen) {
                reset()
                return null
            }
            System.arraycopy(packet, 3, buf, len, chunkLen)
            len += chunkLen
            expectedSeq = (expectedSeq + 1) and 0xFF

            if ((flags and FLAG_END.toInt()) != 0) {
                val complete = buf.copyOfRange(0, len)
                reset()
                return complete
            }
            return null
        }
    }
}
