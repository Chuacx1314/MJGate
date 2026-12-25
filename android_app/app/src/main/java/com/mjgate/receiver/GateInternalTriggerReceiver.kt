package com.mjgate.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.mjgate.MJGateApp
import com.mjgate.widget.GateWidgetProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * Non-exported internal trigger receiver used exclusively by PendingIntents created
 * inside this app (4x1 home widget buttons and proximity fallback notification actions).
 * Third-party apps cannot invoke this component directly.
 */
class GateInternalTriggerReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == ACTION_WIDGET_PINNED) {
            lastPinnedAtMs = System.currentTimeMillis()
            GateWidgetProvider.refreshAll(context)
            onWidgetPinnedListener?.invoke()
            return
        }
        if (intent.action != ACTION_INTERNAL_TRIGGER) return
        val app = context.applicationContext as MJGateApp
        val ch = intent.getIntExtra(EXTRA_CHANNEL, 1).coerceIn(1, 2)
        val devId = intent.getStringExtra(EXTRA_DEVICE_ID)
        val source = intent.getStringExtra(EXTRA_SOURCE).orEmpty().ifBlank { "快捷入口" }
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
                app.repo.setLastEventText("最近：$source · $label · ${res.link.shortCode} · 刚刚")
                com.mjgate.util.AppEventLog.record("CMD", "$source CH$ch 成功 link=${res.link.shortCode} rtt=${res.latencyMs}ms")
            } catch (e: Exception) {
                com.mjgate.util.AppEventLog.record("CMD", "$source CH$ch 失败 raw=${e.javaClass.simpleName}: ${e.message.orEmpty()}")
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        const val ACTION_INTERNAL_TRIGGER = "com.mjgate.internal.ACTION_TRIGGER"
        const val ACTION_WIDGET_PINNED = "com.mjgate.internal.ACTION_WIDGET_PINNED"
        const val EXTRA_CHANNEL = "channel"
        const val EXTRA_DEVICE_ID = "device_id"
        const val EXTRA_SOURCE = "source"

        @Volatile
        var lastPinnedAtMs: Long = 0L

        @Volatile
        var onWidgetPinnedListener: (() -> Unit)? = null
    }
}
