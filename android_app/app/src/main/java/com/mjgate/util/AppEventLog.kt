package com.mjgate.util

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Pure-local private ring log (filesDir/app_event_log.jsonl).
 * - Strictly capped at MAX_ENTRIES (250) and MAX_BYTES (128 KB).
 * - Automatic pure-Kotlin redaction: never writes secrets, keys, ShareTokens, passwords, or PINs.
 * - Zero network upload; viewable/copyable/clearable from DiagnosticsActivity.
 */
object AppEventLog {
    const val MAX_ENTRIES = 250
    const val MAX_BYTES = 128 * 1024
    private const val FILE_NAME = "app_event_log.jsonl"

    data class Entry(
        val tsMs: Long,
        val tag: String,
        val message: String
    ) {
        fun formatLine(): String {
            val fmt = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
            return "${fmt.format(Date(tsMs))} [$tag] $message"
        }
    }

    private val lock = Any()
    private val entries = ArrayDeque<Entry>(MAX_ENTRIES + 4)
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private var logFile: File? = null
    private var initialized = false

    private val SHARE_TOKEN_RE = Regex("MJG1:[A-Za-z0-9+/=_-]{6,}")
    private val SECRET_KV_RE = Regex(
        "(?i)(password|passphrase|psk|token|secret|x-gate-key|apikey|api_key|pin|key_hex|privkey)\\s*[:=]\\s*(\"[^\"]*\"|'[^']*'|[^\\s,;})]+)"
    )
    private val BEARER_RE = Regex("(?i)Bearer\\s+[A-Za-z0-9._\\-~+/=]+")
    private val LONG_HEX_RE = Regex("\\b[0-9A-Fa-f]{32,}\\b")
    private val LONG_B64_RE = Regex("\\b[A-Za-z0-9+/=_-]{44,}\\b")

    /**
     * Pure-Kotlin redaction helper (JVM unit-testable). Preserves error codes & diagnostic fields
     * while stripping keys, tokens, passwords, and raw credentials.
     */
    fun redact(raw: String): String {
        if (raw.isEmpty()) return raw
        return raw
            .replace("\r", " ")
            .replace("\n", " | ")
            .replace(SHARE_TOKEN_RE, "MJG1:[REDACTED]")
            .replace(BEARER_RE, "Bearer [REDACTED]")
            .replace(SECRET_KV_RE) { m -> "${m.groupValues[1]}=[REDACTED]" }
            .replace(LONG_HEX_RE, "[HEX_REDACTED]")
            .replace(LONG_B64_RE) { m ->
                val v = m.value
                if (v.startsWith("com.") || v.startsWith("android.") || v.startsWith("http")) v else "[REDACTED]"
            }
            .take(512)
    }

    fun init(context: Context) {
        val file = File(context.applicationContext.filesDir, FILE_NAME)
        synchronized(lock) {
            if (initialized && logFile == file) return
            logFile = file
            initialized = true
            entries.clear()
        }
        ioExecutor.execute {
            val loaded = loadFromFile(file)
            synchronized(lock) {
                val live = entries.toList()
                entries.clear()
                for (e in loaded) entries.addLast(e)
                for (e in live) entries.addLast(e)
                trimLocked()
            }
        }
    }

    fun record(tag: String, message: String) {
        val cleanTag = tag.trim().uppercase(Locale.US).take(12).ifEmpty { "APP" }
        val cleanMsg = redact(message)
        val entry = Entry(System.currentTimeMillis(), cleanTag, cleanMsg)
        val targetFile: File?
        val snapshot: List<Entry>
        synchronized(lock) {
            entries.addLast(entry)
            trimLocked()
            targetFile = logFile
            snapshot = entries.toList()
        }
        if (targetFile != null) {
            ioExecutor.execute { persistLocked(targetFile, snapshot) }
        }
    }

    fun recentEntries(): List<Entry> = synchronized(lock) { entries.toList() }

    fun entryCount(): Int = synchronized(lock) { entries.size }

    fun byteSize(): Int = synchronized(lock) {
        logFile?.takeIf { it.exists() }?.length()?.toInt() ?: 0
    }

    fun snapshotText(): String {
        val list = recentEntries().asReversed()
        if (list.isEmpty()) return "（暂无运行日志）"
        return list.joinToString("\n") { it.formatLine() }
    }

    fun clear() {
        val targetFile: File?
        synchronized(lock) {
            entries.clear()
            targetFile = logFile
        }
        if (targetFile != null) {
            ioExecutor.execute {
                try {
                    if (targetFile.exists()) targetFile.delete()
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun trimLocked() {
        while (entries.size > MAX_ENTRIES) {
            entries.removeFirst()
        }
        var approxBytes = entries.sumOf { it.message.length + it.tag.length + 40 }
        while (approxBytes > MAX_BYTES && entries.isNotEmpty()) {
            val dropped = entries.removeFirst()
            approxBytes -= (dropped.message.length + dropped.tag.length + 40)
        }
    }

    private fun loadFromFile(file: File): List<Entry> {
        if (!file.exists()) return emptyList()
        return try {
            val out = ArrayList<Entry>()
            file.useLines(Charsets.UTF_8) { lines ->
                lines.forEach { line ->
                    if (line.isBlank()) return@forEach
                    try {
                        val j = JSONObject(line)
                        out.add(
                            Entry(
                                tsMs = j.optLong("t", 0L),
                                tag = j.optString("g", "APP"),
                                message = j.optString("m", "")
                            )
                        )
                    } catch (_: Exception) {
                    }
                }
            }
            if (out.size > MAX_ENTRIES) out.takeLast(MAX_ENTRIES) else out
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun persistLocked(file: File, snapshot: List<Entry>) {
        try {
            val sb = StringBuilder(snapshot.size * 96)
            for (e in snapshot) {
                val j = JSONObject()
                    .put("t", e.tsMs)
                    .put("g", e.tag)
                    .put("m", e.message)
                sb.append(j.toString()).append('\n')
            }
            val bytes = sb.toString().toByteArray(Charsets.UTF_8)
            val finalBytes = if (bytes.size <= MAX_BYTES) {
                bytes
            } else {
                // Trim oldest lines to enforce hard 128 KB ceiling
                val cut = sb.indexOf('\n', sb.length - MAX_BYTES + 128)
                if (cut >= 0) sb.substring(cut + 1).toByteArray(Charsets.UTF_8) else bytes
            }
            val tmp = File(file.parentFile, "$FILE_NAME.tmp")
            tmp.writeBytes(finalBytes)
            if (file.exists()) file.delete()
            tmp.renameTo(file)
        } catch (_: Exception) {
        }
    }
}
