package com.mjgate.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.mjgate.MJGateApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * Open Broadcast Intent interface for car steering-wheel keys, voice assistants, and Tasker:
 * Action: com.mjgate.action.TRIGGER
 * Extras:
 *   - channel (Int): 1 or 2 (default 1)
 *   - device_id (String, optional): profile id or 12-hex hardware MAC
 *   - token (String, REQUIRED): validated fail-closed against AppPreferences.intentBroadcastToken
 *
 * Security rule: when intentBroadcastToken is blank, ALL external broadcasts are rejected.
 */
class GateIntentReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_TRIGGER) return
        val app = context.applicationContext as MJGateApp

        val expectedToken = app.prefs.intentBroadcastToken
        val givenToken = intent.getStringExtra("token")
        if (!GateBroadcastAuth.verifyExternalToken(expectedToken, givenToken)) return

        val ch = intent.getIntExtra("channel", 1).coerceIn(1, 2)
        val devId = intent.getStringExtra("device_id")
        val pending = goAsync()

        CoroutineScope(Dispatchers.IO).launch {
            try {
                val dev = app.repo.getDeviceByIdOrHardwareId(devId) ?: return@launch
                val res = app.router.executeCommand(
                    profile = dev,
                    cmd = "relay_trigger",
                    args = JSONObject().put("ch", ch),
                    allowSoftAp = true,
                    allowRemote = true
                )
                val label = if (ch == 1) dev.ch1Label else dev.ch2Label
                app.repo.setLastEventText("最近：广播触发 · $label · ${res.link.shortCode} · 刚刚")
                com.mjgate.util.AppEventLog.record("CMD", "外部广播 CH$ch 成功 link=${res.link.shortCode} rtt=${res.latencyMs}ms")
            } catch (e: Exception) {
                com.mjgate.util.AppEventLog.record("CMD", "外部广播 CH$ch 失败 raw=${e.javaClass.simpleName}: ${e.message.orEmpty()}")
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        const val ACTION_TRIGGER = "com.mjgate.action.TRIGGER"
    }
}
