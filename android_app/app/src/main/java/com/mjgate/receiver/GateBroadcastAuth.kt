package com.mjgate.receiver

import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Pure-Kotlin fail-closed token validator & generator for external broadcasts
 * (com.mjgate.action.TRIGGER).
 */
object GateBroadcastAuth {
    private const val TOKEN_CHARS = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789"
    private const val DEFAULT_TOKEN_LEN = 24
    private val rng = SecureRandom()

    /**
     * Strictly fail-closed:
     * - Blank expected token ALWAYS rejects (external broadcast disabled until configured).
     * - Blank given token ALWAYS rejects.
     * - Comparison uses constant-time MessageDigest.isEqual.
     */
    fun verifyExternalToken(expected: String?, given: String?): Boolean {
        val exp = expected?.trim().orEmpty()
        val got = given?.trim().orEmpty()
        if (exp.isEmpty() || got.isEmpty()) return false
        return MessageDigest.isEqual(
            exp.toByteArray(Charsets.UTF_8),
            got.toByteArray(Charsets.UTF_8)
        )
    }

    fun generateRandomToken(length: Int = DEFAULT_TOKEN_LEN): String {
        val sb = StringBuilder(length)
        for (i in 0 until length) {
            sb.append(TOKEN_CHARS[rng.nextInt(TOKEN_CHARS.length)])
        }
        return sb.toString()
    }
}
