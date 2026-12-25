package com.mjgate.transport

import com.mjgate.model.ReverseSharePayload
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.BufferedInputStream
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Ephemeral LAN/Hotspot HTTP server for zero-app browser log export via QR code.
 * - Uses ServerSocket(0) + random 12-char one-time URL token (/log/<token>).
 * - Serves ONLY already-redacted AppEventLog text (HTML view + .txt attachment download).
 * - Stops immediately when the dialog closes or after IDLE_TIMEOUT_MS (5 min).
 */
class LogShareLanServer private constructor(
    private val serverSocket: ServerSocket,
    val port: Int,
    val token: String,
    val candidateIps: List<String>,
    private val logText: String,
    private val fileName: String
) {
    private val closed = AtomicBoolean(false)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun buildUrl(ip: String): String = "http://$ip:$port/log/$token"

    fun start() {
        val deadline = System.currentTimeMillis() + IDLE_TIMEOUT_MS
        scope.launch {
            try {
                while (!closed.get() && System.currentTimeMillis() < deadline) {
                    val sock = try {
                        serverSocket.accept()
                    } catch (_: SocketTimeoutException) {
                        continue
                    } catch (_: Exception) {
                        break
                    }
                    launch { handleClient(sock) }
                }
            } finally {
                close()
            }
        }
    }

    fun close() {
        if (closed.compareAndSet(false, true)) {
            try {
                serverSocket.close()
            } catch (_: Exception) {
            }
            scope.cancel()
        }
    }

    private fun handleClient(socket: Socket) {
        socket.use { sock ->
            try {
                sock.soTimeout = 4000
                val input = BufferedInputStream(sock.getInputStream())
                val out = sock.getOutputStream()
                val header = readRequestHeader(input) ?: return
                val reqLine = header.lineSequence().firstOrNull().orEmpty()
                val parts = reqLine.split(' ')
                if (parts.size < 2 || parts[0] != "GET") {
                    writeResponse(out, 405, "Method Not Allowed", "text/plain; charset=utf-8", "GET only".toByteArray())
                    return
                }
                val rawPath = parts[1].substringBefore('?')
                when (rawPath) {
                    "/log/$token" -> {
                        val html = buildHtmlPage(logText, "/log/$token/download", fileName)
                        writeResponse(out, 200, "OK", "text/html; charset=utf-8", html.toByteArray(Charsets.UTF_8))
                    }
                    "/log/$token/download" -> {
                        writeResponse(
                            out,
                            200,
                            "OK",
                            "text/plain; charset=utf-8",
                            logText.toByteArray(Charsets.UTF_8),
                            extraHeaders = mapOf(
                                "Content-Disposition" to "attachment; filename=\"$fileName\""
                            )
                        )
                    }
                    else -> {
                        writeResponse(out, 404, "Not Found", "text/plain; charset=utf-8", "not found".toByteArray())
                    }
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun readRequestHeader(input: BufferedInputStream): String? {
        val sb = StringBuilder(256)
        var state = 0
        while (sb.length < 4096) {
            val b = input.read()
            if (b < 0) return null
            val ch = b.toChar()
            sb.append(ch)
            state = when {
                state == 0 && ch == '\r' -> 1
                state == 1 && ch == '\n' -> 2
                state == 2 && ch == '\r' -> 3
                state == 3 && ch == '\n' -> return sb.toString()
                ch == '\r' -> 1
                else -> 0
            }
        }
        return null
    }

    private fun writeResponse(
        out: java.io.OutputStream,
        code: Int,
        reason: String,
        contentType: String,
        body: ByteArray,
        extraHeaders: Map<String, String> = emptyMap()
    ) {
        val sb = StringBuilder()
        sb.append("HTTP/1.1 $code $reason\r\n")
        sb.append("Content-Type: $contentType\r\n")
        sb.append("Content-Length: ${body.size}\r\n")
        sb.append("Cache-Control: no-store\r\n")
        sb.append("X-Content-Type-Options: nosniff\r\n")
        sb.append("Connection: close\r\n")
        for ((k, v) in extraHeaders) sb.append("$k: $v\r\n")
        sb.append("\r\n")
        out.write(sb.toString().toByteArray(Charsets.US_ASCII))
        out.write(body)
        out.flush()
    }

    companion object {
        private const val IDLE_TIMEOUT_MS = 5 * 60_000L
        private const val ALPHABET = "abcdefghijkmnopqrstuvwxyz23456789"
        private val rng = SecureRandom()

        fun startNew(logText: String): LogShareLanServer {
            val ips = ReverseSharePayload.collectLocalIpv4s()
            val token = buildString(12) {
                repeat(12) { append(ALPHABET[rng.nextInt(ALPHABET.length)]) }
            }
            val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
            val ss = ServerSocket(0).apply {
                soTimeout = 1000
                reuseAddress = true
            }
            return LogShareLanServer(
                serverSocket = ss,
                port = ss.localPort,
                token = token,
                candidateIps = ips,
                logText = logText,
                fileName = "mjgate-log-$stamp.txt"
            ).also { it.start() }
        }

        private fun escapeHtml(raw: String): String =
            raw.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")

        private fun buildHtmlPage(logText: String, downloadUrl: String, fileName: String): String {
            val escaped = escapeHtml(logText)
            return """<!doctype html>
<html lang="zh-CN"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>MJGate 运行日志</title>
<style>
body{margin:0;padding:16px;background:#131314;color:#e3e3e3;font-family:-apple-system,BlinkMacSystemFont,sans-serif}
.bar{display:flex;gap:8px;align-items:center;flex-wrap:wrap;margin-bottom:12px}
h1{font-size:16px;margin:0 auto 0 0;font-weight:600}
button,a.btn{border:0;border-radius:999px;padding:9px 14px;font-size:13px;font-weight:600;text-decoration:none;cursor:pointer}
.pri{background:#e3e3e3;color:#131314}
.sec{background:#282a2c;color:#e3e3e3}
pre{background:#1e1f20;border-radius:14px;padding:14px;font-size:11px;line-height:1.45;overflow-x:auto;white-space:pre-wrap;word-break:break-word;font-family:ui-monospace,Menlo,monospace}
.tip{font-size:12px;color:#9aa0a6;margin-bottom:10px}
</style></head><body>
<div class="bar"><h1>MJGate 本地运行日志</h1>
<button class="pri" onclick="copyLog()">复制全部</button>
<a class="btn sec" href="$downloadUrl">下载 .txt</a></div>
<div class="tip" id="tip">已自动脱敏 · 文件名：$fileName · 手机关闭弹窗后服务立即停止</div>
<pre id="log">$escaped</pre>
<script>
function copyLog(){
  var t=document.getElementById('log').innerText;
  var tip=document.getElementById('tip');
  function fallback(){
    var ta=document.createElement('textarea');ta.value=t;ta.style.position='fixed';ta.style.opacity='0';
    document.body.appendChild(ta);ta.select();
    try{document.execCommand('copy');tip.textContent='已复制到剪贴板';}catch(e){tip.textContent='请长按文本全选复制';}
    document.body.removeChild(ta);
  }
  if(navigator.clipboard&&window.isSecureContext){navigator.clipboard.writeText(t).then(function(){tip.textContent='已复制到剪贴板';}).catch(fallback);}else{fallback();}
}
</script></body></html>"""
        }
    }
}
