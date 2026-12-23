package com.mjgate.crypto

/**
 * Pure Kotlin RFC 4648 Base64 & Base64URL (no-padding) codec.
 * Safe across Android API 23+ (avoids java.util.Base64 API 26+) and pure JVM unit tests.
 */
object Base64Codec {
    private val STD_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".toCharArray()
    private val URL_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_".toCharArray()

    fun encode(data: ByteArray): String = encodeInternal(data, STD_ALPHABET, pad = true)

    fun encodeUrlNoPad(data: ByteArray): String = encodeInternal(data, URL_ALPHABET, pad = false)

    fun decode(input: String): ByteArray = decodeInternal(input, urlSafe = false)

    fun decodeUrl(input: String): ByteArray = decodeInternal(input, urlSafe = true)

    private fun encodeInternal(data: ByteArray, alphabet: CharArray, pad: Boolean): String {
        if (data.isEmpty()) return ""
        val sb = StringBuilder(((data.size + 2) / 3) * 4)
        var i = 0
        while (i < data.size) {
            val b0 = data[i].toInt() and 0xFF
            val hasB1 = i + 1 < data.size
            val hasB2 = i + 2 < data.size
            val b1 = if (hasB1) data[i + 1].toInt() and 0xFF else 0
            val b2 = if (hasB2) data[i + 2].toInt() and 0xFF else 0

            val triple = (b0 shl 16) or (b1 shl 8) or b2
            sb.append(alphabet[(triple ushr 18) and 0x3F])
            sb.append(alphabet[(triple ushr 12) and 0x3F])
            if (hasB1) {
                sb.append(alphabet[(triple ushr 6) and 0x3F])
            } else if (pad) {
                sb.append('=')
            }
            if (hasB2) {
                sb.append(alphabet[triple and 0x3F])
            } else if (pad) {
                sb.append('=')
            }
            i += 3
        }
        return sb.toString()
    }

    private fun decodeInternal(raw: String, urlSafe: Boolean): ByteArray {
        val cleaned = buildString(raw.length) {
            for (c in raw) {
                if (c != ' ' && c != '\n' && c != '\r' && c != '\t') append(c)
            }
        }
        if (cleaned.isEmpty()) return ByteArray(0)

        var padCount = 0
        var end = cleaned.length
        while (end > 0 && cleaned[end - 1] == '=') {
            padCount++
            end--
        }
        if (padCount > 2) throw IllegalArgumentException("Invalid base64 padding")

        val rem = end % 4
        if (rem == 1) throw IllegalArgumentException("Invalid base64 length")

        val outLen = (end / 4) * 3 + when (rem) {
            2 -> 1
            3 -> 2
            else -> 0
        }
        val out = ByteArray(outLen)
        var i = 0
        var o = 0
        while (i < end) {
            val v0 = charValue(cleaned[i], urlSafe)
            val v1 = charValue(cleaned[i + 1], urlSafe)
            val v2 = if (i + 2 < end) charValue(cleaned[i + 2], urlSafe) else 0
            val v3 = if (i + 3 < end) charValue(cleaned[i + 3], urlSafe) else 0

            val triple = (v0 shl 18) or (v1 shl 12) or (v2 shl 6) or v3
            out[o++] = ((triple ushr 16) and 0xFF).toByte()
            if (o < outLen) out[o++] = ((triple ushr 8) and 0xFF).toByte()
            if (o < outLen) out[o++] = (triple and 0xFF).toByte()
            i += 4
        }
        return out
    }

    private fun charValue(c: Char, urlSafe: Boolean): Int = when (c) {
        in 'A'..'Z' -> c - 'A'
        in 'a'..'z' -> c - 'a' + 26
        in '0'..'9' -> c - '0' + 52
        '+' -> if (urlSafe) throw IllegalArgumentException("Unexpected '+' in base64url") else 62
        '/' -> if (urlSafe) throw IllegalArgumentException("Unexpected '/' in base64url") else 63
        '-' -> if (urlSafe) 62 else throw IllegalArgumentException("Unexpected '-' in base64")
        '_' -> if (urlSafe) 63 else throw IllegalArgumentException("Unexpected '_' in base64")
        else -> throw IllegalArgumentException("Invalid base64 char: $c")
    }
}
