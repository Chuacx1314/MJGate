package com.mjgate.util

/**
 * Pure-Kotlin state machine for sensitive-operation authentication grace caching
 * and optional app-lock transitions. Zero Android framework dependencies.
 */
enum class AuthPromptMode {
    /** Use androidx.biometric.BiometricPrompt (API 30+: BIOMETRIC_WEAK | DEVICE_CREDENTIAL; API 23-29: biometric). */
    BIOMETRIC_PROMPT,
    /** API 23-29 fallback to KeyguardManager.createConfirmDeviceCredentialIntent when no biometric is enrolled. */
    DEVICE_CREDENTIAL_INTENT,
    /** Neither biometric nor screen lock is configured (e.g. car head unit): warn clearly & require explicit confirmation. */
    NO_LOCK_WARNING_CONFIRM
}

class SensitiveAuthGatePolicy(
    private val graceMs: Long = DEFAULT_GRACE_MS
) {
    @Volatile
    private var lastVerifiedAtMs: Long = NEVER

    @Volatile
    private var appUnlocked: Boolean = true

    fun initForAppLock(appLockEnabled: Boolean) {
        appUnlocked = !appLockEnabled
        if (appLockEnabled) {
            lastVerifiedAtMs = NEVER
        }
    }

    @Synchronized
    fun markVerified(nowMs: Long) {
        lastVerifiedAtMs = nowMs
        appUnlocked = true
    }

    @Synchronized
    fun isWithinGrace(nowMs: Long): Boolean {
        val last = lastVerifiedAtMs
        if (last == NEVER) return false
        val elapsed = nowMs - last
        return elapsed in 0L until graceMs
    }

    @Synchronized
    fun isAppUnlocked(): Boolean = appUnlocked

    @Synchronized
    fun unlockApp(nowMs: Long) {
        markVerified(nowMs)
    }

    @Synchronized
    fun lockApp() {
        appUnlocked = false
        lastVerifiedAtMs = NEVER
    }

    @Synchronized
    fun invalidateOnBackground(appLockEnabled: Boolean) {
        lastVerifiedAtMs = NEVER
        if (appLockEnabled) {
            appUnlocked = false
        }
    }

    fun shouldRequireAppLock(appLockEnabled: Boolean): Boolean {
        return appLockEnabled && !isAppUnlocked()
    }

    companion object {
        const val DEFAULT_GRACE_MS: Long = 30_000L
        private const val NEVER: Long = Long.MIN_VALUE

        /**
         * Determines the safest cross-API prompt mode from API 23 (Android 6.0.1) through API 35.
         */
        fun resolveAuthMode(
            sdkInt: Int,
            canBiometricOrCredentialApi30: Boolean,
            canBiometricLegacy: Boolean,
            isDeviceSecure: Boolean
        ): AuthPromptMode {
            return if (sdkInt >= 30) {
                if (canBiometricOrCredentialApi30) {
                    AuthPromptMode.BIOMETRIC_PROMPT
                } else {
                    AuthPromptMode.NO_LOCK_WARNING_CONFIRM
                }
            } else {
                when {
                    canBiometricLegacy -> AuthPromptMode.BIOMETRIC_PROMPT
                    isDeviceSecure -> AuthPromptMode.DEVICE_CREDENTIAL_INTENT
                    else -> AuthPromptMode.NO_LOCK_WARNING_CONFIRM
                }
            }
        }
    }
}
