package com.mjgate.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import androidx.core.content.ContextCompat
import com.mjgate.MJGateApp
import com.mjgate.R
import com.mjgate.model.ButtonCircleStyle
import com.mjgate.receiver.GateInternalTriggerReceiver
import com.mjgate.ui.MainActivity

class GateWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        val app = context.applicationContext as MJGateApp
        val dev = app.repo.getActiveDevice()
        val ch1Style = dev?.ch1Style ?: ButtonCircleStyle.WHITE
        val ch2Style = dev?.ch2Style ?: ButtonCircleStyle.WHITE
        val darkText = ContextCompat.getColor(context, R.color.mj_on_white)
        val lightText = ContextCompat.getColor(context, R.color.mj_text_primary)

        for (id in appWidgetIds) {
            val rv = RemoteViews(context.packageName, R.layout.widget_gate)
            rv.setTextViewText(R.id.tvWidgetTitle, dev?.displayName ?: "MJGate")
            val linkText = app.repo.getLastLinkLabel().substringBefore(" ·").ifBlank { "BLE" }
            rv.setTextViewText(R.id.tvWidgetStatus, "● $linkText")
            rv.setTextViewText(R.id.tvWidgetCh1, (dev?.ch1Label ?: "大门").take(3))
            rv.setTextViewText(R.id.tvWidgetCh2, (dev?.ch2Label ?: "单扇").take(3))

            rv.setInt(
                R.id.btnWidgetCh1,
                "setBackgroundResource",
                if (ch1Style == ButtonCircleStyle.WHITE) R.drawable.bg_circle_white else R.drawable.bg_circle_tonal
            )
            rv.setTextColor(R.id.tvWidgetCh1, if (ch1Style == ButtonCircleStyle.WHITE) darkText else lightText)

            rv.setInt(
                R.id.btnWidgetCh2,
                "setBackgroundResource",
                if (ch2Style == ButtonCircleStyle.WHITE) R.drawable.bg_circle_white else R.drawable.bg_circle_tonal
            )
            rv.setTextColor(R.id.tvWidgetCh2, if (ch2Style == ButtonCircleStyle.WHITE) darkText else lightText)

            val openPi = PendingIntent.getActivity(
                context, id,
                Intent(context, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            rv.setOnClickPendingIntent(R.id.widgetOpenApp, openPi)

            rv.setOnClickPendingIntent(R.id.btnWidgetCh1, triggerPi(context, id * 10 + 1, 1))
            rv.setOnClickPendingIntent(R.id.btnWidgetCh2, triggerPi(context, id * 10 + 2, 2))
            appWidgetManager.updateAppWidget(id, rv)
        }
    }

    private fun triggerPi(context: Context, reqCode: Int, ch: Int): PendingIntent {
        val intent = Intent(context, GateInternalTriggerReceiver::class.java).apply {
            action = GateInternalTriggerReceiver.ACTION_INTERNAL_TRIGGER
            putExtra(GateInternalTriggerReceiver.EXTRA_CHANNEL, ch)
            putExtra(GateInternalTriggerReceiver.EXTRA_SOURCE, "小组件")
        }
        return PendingIntent.getBroadcast(
            context, reqCode, intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    companion object {
        fun refreshAll(context: Context) {
            val mgr = AppWidgetManager.getInstance(context)
            val ids = mgr.getAppWidgetIds(ComponentName(context, GateWidgetProvider::class.java))
            if (ids.isEmpty()) return
            val intent = Intent(context, GateWidgetProvider::class.java).apply {
                action = AppWidgetManager.ACTION_APPWIDGET_UPDATE
                putExtra(AppWidgetManager.EXTRA_APPWIDGET_IDS, ids)
            }
            context.sendBroadcast(intent)
        }
    }
}
