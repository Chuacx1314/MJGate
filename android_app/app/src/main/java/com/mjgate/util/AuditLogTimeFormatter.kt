package com.mjgate.util

import com.mjgate.model.AuditLogEntry
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

data class ResolvedAuditTime(
    val eventTimeMs: Long?,
    val beforeReboot: Boolean
)

/**
 * Pure-Kotlin helper that converts ESP32 relative uptime_s audit entries into
 * approximate wall-clock timestamps using a synchronized (nowMs, currentUptimeS) pair.
 *
 * Detects board reboots whenever walking newest->oldest sees uptimeS jump upward
 * (or exceed currentUptimeS), safely marking older boot-cycle entries as beforeReboot=true
 * instead of showing incorrect wall-clock times.
 */
object AuditLogTimeFormatter {
    fun resolveEntries(
        logsNewestFirst: List<AuditLogEntry>,
        currentUptimeS: Long?,
        nowMs: Long
    ): List<ResolvedAuditTime> {
        val curUp = currentUptimeS ?: return List(logsNewestFirst.size) { ResolvedAuditTime(null, beforeReboot = false) }
        if (curUp <= 0L) {
            return List(logsNewestFirst.size) { ResolvedAuditTime(null, beforeReboot = false) }
        }
        val out = ArrayList<ResolvedAuditTime>(logsNewestFirst.size)
        var prevUptimeS: Long = curUp
        var crossedReboot = false
        for (entry in logsNewestFirst) {
            if (!crossedReboot && (entry.uptimeS > curUp || entry.uptimeS > prevUptimeS)) {
                crossedReboot = true
            }
            if (crossedReboot) {
                out.add(ResolvedAuditTime(null, beforeReboot = true))
            } else {
                val deltaS = (curUp - entry.uptimeS).coerceAtLeast(0L)
                out.add(ResolvedAuditTime(nowMs - deltaS * 1000L, beforeReboot = false))
                prevUptimeS = entry.uptimeS
            }
        }
        return out
    }

    fun formatLabel(
        resolved: ResolvedAuditTime,
        uptimeText: String,
        is24Hour: Boolean,
        locale: Locale = Locale.getDefault(),
        timeZone: TimeZone = TimeZone.getDefault()
    ): String {
        val ms = resolved.eventTimeMs
        if (ms != null) {
            val pattern = if (is24Hour) "MM-dd HH:mm" else "MM-dd a h:mm"
            val fmt = SimpleDateFormat(pattern, locale).apply {
                this.timeZone = timeZone
            }
            return "约 ${fmt.format(Date(ms))}（运行 $uptimeText）"
        }
        return if (resolved.beforeReboot) {
            "上次重启前 · 运行 $uptimeText"
        } else {
            "运行 $uptimeText"
        }
    }
}
