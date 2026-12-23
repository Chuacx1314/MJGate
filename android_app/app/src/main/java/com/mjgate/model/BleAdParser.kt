package com.mjgate.model

import com.mjgate.crypto.GateCrypto
import java.util.UUID

data class ParsedBleAd(
    val serviceUuids128: List<UUID>,
    val mfrMacHex: String?,
    val localName: String?,
    val statusFlags: Int?
)

/**
 * Pure-Kotlin raw BLE Advertising Data parser used as fallback for legacy API 23 startLeScan
 * on Android 6.0.1 car head units where BluetoothLeScanner may be unavailable.
 */
object BleAdParser {
    fun parse(scanRecord: ByteArray?): ParsedBleAd {
        if (scanRecord == null || scanRecord.isEmpty()) {
            return ParsedBleAd(emptyList(), null, null, null)
        }
        val uuids = ArrayList<UUID>()
        var mfrMac: String? = null
        var name: String? = null
        var statusFlags: Int? = null

        var i = 0
        while (i < scanRecord.size) {
            val len = scanRecord[i].toInt() and 0xFF
            if (len == 0) break
            val next = i + 1 + len
            if (next > scanRecord.size) break
            val type = scanRecord[i + 1].toInt() and 0xFF
            val dataStart = i + 2
            val dataLen = len - 1

            when (type) {
                0x06, 0x07 -> {
                    var off = 0
                    while (off + 16 <= dataLen) {
                        uuids.add(uuidFromLittleEndian(scanRecord, dataStart + off))
                        off += 16
                    }
                }
                0x08, 0x09 -> {
                    if (dataLen > 0) {
                        val decoded = String(scanRecord, dataStart, dataLen, Charsets.UTF_8).trimEnd('\u0000')
                        if (type == 0x09 || name == null) name = decoded
                    }
                }
                0x16 -> {
                    // 16-bit Service Data UUID 0x4D4A -> [lo, hi, proto_ver, status_flags]
                    if (dataLen >= 4) {
                        val u16 = (scanRecord[dataStart].toInt() and 0xFF) or
                            ((scanRecord[dataStart + 1].toInt() and 0xFF) shl 8)
                        if (u16 == 0x4D4A) {
                            statusFlags = scanRecord[dataStart + 3].toInt() and 0xFF
                        }
                    }
                }
                0xFF -> {
                    // Manufacturer Specific Data: 0xFFFF + 6B MAC
                    if (dataLen >= 8) {
                        val cid = (scanRecord[dataStart].toInt() and 0xFF) or
                            ((scanRecord[dataStart + 1].toInt() and 0xFF) shl 8)
                        if (cid == 0xFFFF) {
                            val macBytes = scanRecord.copyOfRange(dataStart + 2, dataStart + 8)
                            mfrMac = GateCrypto.bytesToHex(macBytes).uppercase()
                        }
                    }
                }
            }
            i = next
        }
        return ParsedBleAd(uuids, mfrMac, name, statusFlags)
    }

    private fun uuidFromLittleEndian(buf: ByteArray, offset: Int): UUID {
        var msb = 0L
        var lsb = 0L
        for (j in 15 downTo 8) {
            msb = (msb shl 8) or (buf[offset + j].toLong() and 0xFFL)
        }
        for (j in 7 downTo 0) {
            lsb = (lsb shl 8) or (buf[offset + j].toLong() and 0xFFL)
        }
        return UUID(msb, lsb)
    }
}
