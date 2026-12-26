package com.mjgate.util

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.mjgate.MJGateApp
import com.mjgate.ui.DeviceCredentialConfirmActivity
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Unified biometric / device-credential gate for sensitive actions and optional app lock.
 * - API 30+: BiometricPrompt with BIOMETRIC_WEAK | DEVICE_CREDENTIAL.
 * - API 23-29: BiometricPrompt (when biometric available) or KeyguardManager credential fallback.
 * - Unsecured devices (e.g. car head units without PIN): clear risk warning + explicit confirm.
 */
object SensitiveAuthHelper {
    private val nextRequestId = AtomicInteger(1)
    private val pendingCallbacks = ConcurrentHashMap<Int, Pair<() -> Unit, () -> Unit>>()

    fun isDeviceProtected(context: Context): Boolean {
        val mode = inspectMode(context)
        return mode != AuthPromptMode.NO_LOCK_WARNING_CONFIRM
    }

    fun inspectMode(context: Context): AuthPromptMode {
        val bm = BiometricManager.from(context)
        val km = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        val isSecure = km?.isDeviceSecure == true
        val canModern = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            bm.canAuthenticate(
                BiometricManager.Authenticators.BIOMETRIC_WEAK or
                    BiometricManager.Authenticators.DEVICE_CREDENTIAL
            ) == BiometricManager.BIOMETRIC_SUCCESS
        } else {
            false
        }
        val canLegacyBio = bm.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_WEAK) ==
            BiometricManager.BIOMETRIC_SUCCESS
        return SensitiveAuthGatePolicy.resolveAuthMode(
            sdkInt = Build.VERSION.SDK_INT,
            canBiometricOrCredentialApi30 = canModern,
            canBiometricLegacy = canLegacyBio,
            isDeviceSecure = isSecure
        )
    }

    fun requireAuth(
        activity: FragmentActivity,
        title: String = "身份验证",
        reason: String,
        forceFresh: Boolean = false,
        onDenied: (() -> Unit)? = null,
        onSuccess: () -> Unit
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        val app = activity.application as? MJGateApp
        val now = SystemClock.elapsedRealtime()
        if (!forceFresh && app != null && app.authPolicy.isWithinGrace(now)) {
            onSuccess()
            return
        }

        val denyAndNotify: (String?) -> Unit = { msg ->
            if (!msg.isNullOrBlank() && !activity.isFinishing && !activity.isDestroyed) {
                UiHelpers.showFeedback(activity, msg, FeedbackKind.WARN)
            }
            onDenied?.invoke()
        }

        val succeed: () -> Unit = {
            app?.authPolicy?.markVerified(SystemClock.elapsedRealtime())
            if (!activity.isFinishing && !activity.isDestroyed) {
                onSuccess()
            }
        }

        when (inspectMode(activity)) {
            AuthPromptMode.BIOMETRIC_PROMPT -> {
                showBiometricPrompt(activity, title, reason, succeed, denyAndNotify)
            }
            AuthPromptMode.DEVICE_CREDENTIAL_INTENT -> {
                launchCredentialConfirm(activity, app, title, reason, succeed) {
                    denyAndNotify("已取消身份验证")
                }
            }
            AuthPromptMode.NO_LOCK_WARNING_CONFIRM -> {
                MaterialAlertDialogBuilder(activity)
                    .setTitle("当前设备未设置锁屏")
                    .setMessage("检测到本机未设置生物识别或系统锁屏密码，直接执行「$reason」存在密钥泄露风险。\n\n若这是个人车机，请确认周边环境安全后再继续。")
                    .setNegativeButton("取消") { _, _ -> denyAndNotify(null) }
                    .setOnCancelListener { denyAndNotify(null) }
                    .setPositiveButton("已知晓风险，继续") { _, _ -> succeed() }
                    .show()
            }
        }
    }

    private fun showBiometricPrompt(
        activity: FragmentActivity,
        title: String,
        reason: String,
        onSuccess: () -> Unit,
        onDenied: (String?) -> Unit
    ) {
        val executor = ContextCompat.getMainExecutor(activity)
        val callback = object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                onSuccess()
            }

            override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                val cancelled = errorCode == BiometricPrompt.ERROR_USER_CANCELED ||
                    errorCode == BiometricPrompt.ERROR_NEGATIVE_BUTTON ||
                    errorCode == BiometricPrompt.ERROR_CANCELED
                onDenied(if (cancelled) null else "验证未通过：$errString")
            }

            override fun onAuthenticationFailed() {
                // System prompt stays open and allows retry
            }
        }

        val prompt = BiometricPrompt(activity, executor, callback)
        val km = activity.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        val isSecure = km?.isDeviceSecure == true

        val infoBuilder = BiometricPrompt.PromptInfo.Builder()
            .setTitle(title)
            .setSubtitle(reason)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            infoBuilder.setAllowedAuthenticators(
                BiometricManager.Authenticators.BIOMETRIC_WEAK or
                    BiometricManager.Authenticators.DEVICE_CREDENTIAL
            )
        } else if (isSecure) {
            @Suppress("DEPRECATION")
            infoBuilder.setDeviceCredentialAllowed(true)
        } else {
            infoBuilder.setNegativeButtonText("取消")
        }

        try {
            prompt.authenticate(infoBuilder.build())
        } catch (e: Exception) {
            // Fallback for quirky OEM ROMs where BiometricPrompt throws on API 23-29
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R && isSecure) {
                val app = activity.application as? MJGateApp
                launchCredentialConfirm(activity, app, title, reason, onSuccess) {
                    onDenied("已取消身份验证")
                }
            } else {
                onDenied("无法拉起验证：${e.message}")
            }
        }
    }

    private fun launchCredentialConfirm(
        activity: FragmentActivity,
        app: MJGateApp?,
        title: String,
        reason: String,
        onSuccess: () -> Unit,
        onDenied: () -> Unit
    ) {
        val reqId = nextRequestId.getAndIncrement()
        pendingCallbacks[reqId] = onSuccess to onDenied
        app?.suppressNextBackgroundLock()
        val intent = Intent(activity, DeviceCredentialConfirmActivity::class.java).apply {
            putExtra(DeviceCredentialConfirmActivity.EXTRA_REQ_ID, reqId)
            putExtra(DeviceCredentialConfirmActivity.EXTRA_TITLE, title)
            putExtra(DeviceCredentialConfirmActivity.EXTRA_REASON, reason)
        }
        try {
            activity.startActivity(intent)
        } catch (_: Exception) {
            pendingCallbacks.remove(reqId)
            onDenied()
        }
    }

    internal fun dispatchCredentialResult(reqId: Int, granted: Boolean) {
        val pair = pendingCallbacks.remove(reqId) ?: return
        if (granted) pair.first() else pair.second()
    }
}
