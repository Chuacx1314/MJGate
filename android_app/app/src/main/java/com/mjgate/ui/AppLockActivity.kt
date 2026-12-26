package com.mjgate.ui

import android.os.Bundle
import android.os.SystemClock
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import com.mjgate.MJGateApp
import com.mjgate.databinding.ActivityAppLockBinding
import com.mjgate.util.SensitiveAuthHelper
import com.mjgate.util.UiHelpers

/**
 * Full-screen UI lock gate shown when optional appLockEnabled is turned on.
 * Never blocks background ProximityService floating gate controls or home widgets.
 */
class AppLockActivity : AppCompatActivity() {
    private lateinit var binding: ActivityAppLockBinding
    private val app by lazy { application as MJGateApp }
    private var promptInFlight = false
    private var autoPromptedOnce = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityAppLockBinding.inflate(layoutInflater)
        setContentView(binding.root)
        UiHelpers.applySystemBarInsets(this, binding.root)

        binding.btnUnlockApp.setOnClickListener {
            UiHelpers.hapticTap(it)
            requestUnlock()
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                // Prevent bypassing app lock via Back; send task to background instead
                moveTaskToBack(true)
            }
        })
    }

    override fun onResume() {
        super.onResume()
        if (!app.prefs.appLockEnabled || app.authPolicy.isAppUnlocked()) {
            finish()
            overridePendingTransition(0, 0)
            return
        }
        if (!autoPromptedOnce && !promptInFlight) {
            autoPromptedOnce = true
            binding.root.post { requestUnlock() }
        }
    }

    private fun requestUnlock() {
        if (promptInFlight || isFinishing || isDestroyed) return
        promptInFlight = true
        SensitiveAuthHelper.requireAuth(
            activity = this,
            title = "解锁 MJGate",
            reason = "验证身份以访问门控与设置",
            forceFresh = true,
            onDenied = {
                promptInFlight = false
                binding.tvAppLockSub.text = "验证未完成，点击下方按钮重试"
            },
            onSuccess = {
                promptInFlight = false
                app.authPolicy.unlockApp(SystemClock.elapsedRealtime())
                finish()
                overridePendingTransition(0, 0)
            }
        )
    }
}
