package com.mjgate

import com.mjgate.util.AuthPromptMode
import com.mjgate.util.SensitiveAuthGatePolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SensitiveAuthGatePolicyTest {

    @Test
    fun graceCache_validWithin30sAndExpiresAt30s() {
        val policy = SensitiveAuthGatePolicy(graceMs = 30_000L)
        assertFalse(policy.isWithinGrace(1_000L))

        policy.markVerified(10_000L)
        assertTrue(policy.isWithinGrace(10_000L))
        assertTrue(policy.isWithinGrace(39_999L))
        assertFalse(policy.isWithinGrace(40_000L))
        assertFalse(policy.isWithinGrace(9_999L))
    }

    @Test
    fun backgroundInvalidation_clearsGraceAndRespectsAppLockFlag() {
        val policy = SensitiveAuthGatePolicy(graceMs = 30_000L)
        policy.initForAppLock(appLockEnabled = false)
        assertTrue(policy.isAppUnlocked())
        assertFalse(policy.shouldRequireAppLock(appLockEnabled = false))

        policy.markVerified(5_000L)
        policy.invalidateOnBackground(appLockEnabled = false)
        assertFalse(policy.isWithinGrace(6_000L))
        assertTrue(policy.isAppUnlocked())
        assertFalse(policy.shouldRequireAppLock(appLockEnabled = false))

        policy.initForAppLock(appLockEnabled = true)
        assertFalse(policy.isAppUnlocked())
        assertTrue(policy.shouldRequireAppLock(appLockEnabled = true))

        policy.unlockApp(10_000L)
        assertTrue(policy.isAppUnlocked())
        assertTrue(policy.isWithinGrace(15_000L))
        assertFalse(policy.shouldRequireAppLock(appLockEnabled = true))

        policy.invalidateOnBackground(appLockEnabled = true)
        assertFalse(policy.isWithinGrace(16_000L))
        assertFalse(policy.isAppUnlocked())
        assertTrue(policy.shouldRequireAppLock(appLockEnabled = true))
    }

    @Test
    fun resolveAuthMode_coversApi23To35AndUnsecuredHeadUnit() {
        // API 30+ uses BiometricPrompt when BIOMETRIC_WEAK|DEVICE_CREDENTIAL available
        assertEquals(
            AuthPromptMode.BIOMETRIC_PROMPT,
            SensitiveAuthGatePolicy.resolveAuthMode(
                sdkInt = 34,
                canBiometricOrCredentialApi30 = true,
                canBiometricLegacy = false,
                isDeviceSecure = true
            )
        )
        // API 30+ without biometric or lock screen -> warning confirmation
        assertEquals(
            AuthPromptMode.NO_LOCK_WARNING_CONFIRM,
            SensitiveAuthGatePolicy.resolveAuthMode(
                sdkInt = 31,
                canBiometricOrCredentialApi30 = false,
                canBiometricLegacy = false,
                isDeviceSecure = false
            )
        )
        // API 23-29 with biometric -> BiometricPrompt
        assertEquals(
            AuthPromptMode.BIOMETRIC_PROMPT,
            SensitiveAuthGatePolicy.resolveAuthMode(
                sdkInt = 28,
                canBiometricOrCredentialApi30 = false,
                canBiometricLegacy = true,
                isDeviceSecure = true
            )
        )
        // API 23-29 without biometric but with PIN/pattern -> KeyguardManager intent
        assertEquals(
            AuthPromptMode.DEVICE_CREDENTIAL_INTENT,
            SensitiveAuthGatePolicy.resolveAuthMode(
                sdkInt = 23,
                canBiometricOrCredentialApi30 = false,
                canBiometricLegacy = false,
                isDeviceSecure = true
            )
        )
        // API 23 car head unit with neither biometric nor PIN -> warning confirmation
        assertEquals(
            AuthPromptMode.NO_LOCK_WARNING_CONFIRM,
            SensitiveAuthGatePolicy.resolveAuthMode(
                sdkInt = 23,
                canBiometricOrCredentialApi30 = false,
                canBiometricLegacy = false,
                isDeviceSecure = false
            )
        )
    }
}
