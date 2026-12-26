package com.mjgate.ui

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.os.Bundle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.mjgate.util.SensitiveAuthHelper

/**
 * Lightweight invisible helper Activity used strictly on API 23-29 when no biometric is enrolled
 * and we fall back to KeyguardManager.createConfirmDeviceCredentialIntent().
 */
class DeviceCredentialConfirmActivity : AppCompatActivity() {
    private var reqId: Int = -1
    private var dispatched: Boolean = false

    private val confirmLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        finishWithResult(result.resultCode == Activity.RESULT_OK)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        reqId = intent.getIntExtra(EXTRA_REQ_ID, -1)
        if (savedInstanceState != null) {
            return
        }
        val title = intent.getStringExtra(EXTRA_TITLE).orEmpty().ifBlank { "身份验证" }
        val reason = intent.getStringExtra(EXTRA_REASON).orEmpty().ifBlank { "请验证锁屏密码以继续" }
        val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        @Suppress("DEPRECATION")
        val confirmIntent = try {
            km?.createConfirmDeviceCredentialIntent(title, reason)
        } catch (_: Exception) {
            null
        }
        if (confirmIntent == null) {
            finishWithResult(false)
            return
        }
        try {
            confirmLauncher.launch(confirmIntent)
        } catch (_: Exception) {
            finishWithResult(false)
        }
    }

    override fun onDestroy() {
        if (!dispatched && !isChangingConfigurations && reqId >= 0) {
            dispatched = true
            SensitiveAuthHelper.dispatchCredentialResult(reqId, false)
        }
        super.onDestroy()
    }

    private fun finishWithResult(granted: Boolean) {
        if (!dispatched && reqId >= 0) {
            dispatched = true
            SensitiveAuthHelper.dispatchCredentialResult(reqId, granted)
        }
        finish()
        overridePendingTransition(0, 0)
    }

    companion object {
        const val EXTRA_REQ_ID = "req_id"
        const val EXTRA_TITLE = "title"
        const val EXTRA_REASON = "reason"
    }
}
