package com.mjgate.transport

import com.mjgate.model.ReverseSharePayload
import com.mjgate.model.ShareToken
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Ephemeral LAN/Hotspot Reverse-QR key transfer:
 * - Receiver (car head unit): opens a one-shot ServerSocket(0), displays MJGR1: QR,
 *   accepts a single AES-128-GCM encrypted MJG1: payload, verifies & ACKs, then closes immediately.
 * - Sender (admin phone): scans MJGR1:, connects directly (no proxy) to candidate IPs,
 *   pushes encrypted MJG1:, verifies encrypted ACK.
 */
object KeyShareLanTransport {

    class ReceiverSession internal constructor(
        val payload: ReverseSharePayload,
        private val serverSocket: ServerSocket
    ) {
        private val closed = AtomicBoolean(false)
        private val consumed = AtomicBoolean(false)

        fun close() {
            if (closed.compareAndSet(false, true)) {
                try {
                    serverSocket.close()
                } catch (_: Exception) {
                }
            }
        }

        suspend fun awaitToken(timeoutMs: Long = 180_000L): String = withContext(Dispatchers.IO) {
            val deadline = System.currentTimeMillis() + timeoutMs
            try {
                while (!closed.get() && !consumed.get()) {
                    val left = deadline - System.currentTimeMillis()
                    if (left <= 0L) throw IOException("接收等待已超时，请刷新二维码重试")
                    val client = try {
                        serverSocket.accept()
                    } catch (_: SocketTimeoutException) {
                        continue
                    } catch (e: Exception) {
                        if (closed.get()) throw CancellationException("已取消接收")
                        throw e
                    }
                    val token = handleClient(client)
                    if (token != null) {
                        consumed.set(true)
                        return@withContext token
                    }
                }
                throw CancellationException("已取消接收")
            } finally {
                close()
            }
        }

        private fun handleClient(socket: Socket): String? {
            socket.use { sock ->
                sock.soTimeout = 5000
                val input = BufferedInputStream(sock.getInputStream())
                val out = sock.getOutputStream()

                val headerText = readHttpHeader(input) ?: run {
                    writeHttpReply(out, 400, "Bad Request", "text/plain", "bad request".toByteArray())
                    return null
                }
                val lines = headerText.split("\r\n")
                val reqLine = lines.firstOrNull().orEmpty()
                val reqParts = reqLine.split(' ')
                if (reqParts.size < 2 || reqParts[0] != "POST" || !reqParts[1].startsWith(ReverseSharePayload.PUSH_PATH)) {
                    writeHttpReply(out, 404, "Not Found", "text/plain", "not found".toByteArray())
                    return null
                }

                var contentLen = -1
                for (i in 1 until lines.size) {
                    val colon = lines[i].indexOf(':')
                    if (colon > 0) {
                        val name = lines[i].substring(0, colon).trim()
                        if (name.equals("Content-Length", ignoreCase = true)) {
                            contentLen = lines[i].substring(colon + 1).trim().toIntOrNull() ?: -1
                        }
                    }
                }
                if (contentLen <= 0 || contentLen > ReverseSharePayload.MAX_SHARE_FRAME_LEN) {
                    writeHttpReply(out, 413, "Payload Too Large", "text/plain", "invalid length".toByteArray())
                    return null
                }

                val body = readExactBytes(input, contentLen) ?: run {
                    writeHttpReply(out, 400, "Bad Request", "text/plain", "truncated body".toByteArray())
                    return null
                }

                return try {
                    val (token, reqNonce) = ReverseSharePayload.openPushFrame(payload, body)
                    // Validate ShareToken structure strictly BEFORE acknowledging or burning session
                    ShareToken.decode(token)
                    val ackFrame = ReverseSharePayload.sealAckFrame(payload, reqNonce)
                    writeHttpReply(out, 200, "OK", "application/octet-stream", ackFrame)
                    token
                } catch (_: Exception) {
                    writeHttpReply(out, 403, "Forbidden", "text/plain", "verify failed".toByteArray())
                    null
                }
            }
        }
    }

    fun startReceiver(): ReceiverSession {
        val ips = ReverseSharePayload.collectLocalIpv4s()
        if (ips.isEmpty()) {
            throw IOException("未检测到局域网或热点 IP，请先让车机连接 Wi-Fi 或手机热点")
        }
        val ss = ServerSocket(0).apply {
            soTimeout = 1000
        }
        val payload = ReverseSharePayload.createSession(ss.localPort, ips)
        return ReceiverSession(payload, ss)
    }

    /**
     * Pushes encrypted MJG1: directly to the first reachable candidate IP in MJGR1:.
     * Returns the IP address that succeeded.
     */
    suspend fun pushToken(session: ReverseSharePayload, shareToken: String): String = withContext(Dispatchers.IO) {
        // Validate token locally before transmitting
        ShareToken.decode(shareToken)
        var lastErr: Exception? = null
        for (ip in session.ips) {
            try {
                pushToHost(session, ip, shareToken)
                return@withContext ip
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastErr = e
            }
        }
        throw (lastErr ?: IOException("无法连接车机，请确认手机与车机处于同一局域网或热点"))
    }

    private fun pushToHost(session: ReverseSharePayload, ip: String, shareToken: String) {
        val reqNonce = ByteArray(12).also { java.security.SecureRandom().nextBytes(it) }
        val frame = ReverseSharePayload.sealPushFrame(session, shareToken, reqNonce)

        val socket = Socket(Proxy.NO_PROXY)
        socket.use { sock ->
            sock.connect(InetSocketAddress(ip, session.port), 2200)
            sock.soTimeout = 5000

            val reqHdr = buildString {
                append("POST ${ReverseSharePayload.PUSH_PATH} HTTP/1.1\r\n")
                append("Host: $ip:${session.port}\r\n")
                append("Content-Type: application/octet-stream\r\n")
                append("Content-Length: ${frame.size}\r\n")
                append("Connection: close\r\n\r\n")
            }.toByteArray(Charsets.US_ASCII)

            val out = sock.getOutputStream()
            out.write(reqHdr)
            out.write(frame)
            out.flush()

            val input = BufferedInputStream(sock.getInputStream())
            val respHdr = readHttpHeader(input) ?: throw IOException("车机响应为空")
            val lines = respHdr.split("\r\n")
            val statusLine = lines.firstOrNull().orEmpty()
            if (!statusLine.contains(" 200 ")) {
                throw IOException("车机拒绝了请求 ($statusLine)")
            }

            var contentLen = -1
            for (i in 1 until lines.size) {
                val colon = lines[i].indexOf(':')
                if (colon > 0) {
                    val name = lines[i].substring(0, colon).trim()
                    if (name.equals("Content-Length", ignoreCase = true)) {
                        contentLen = lines[i].substring(colon + 1).trim().toIntOrNull() ?: -1
                    }
                }
            }
            val respBody = if (contentLen in 1..ReverseSharePayload.MAX_SHARE_FRAME_LEN) {
                readExactBytes(input, contentLen) ?: throw IOException("确认回执不完整")
            } else {
                val bos = ByteArrayOutputStream()
                val buf = ByteArray(1024)
                while (bos.size() < ReverseSharePayload.MAX_SHARE_FRAME_LEN) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    bos.write(buf, 0, n)
                }
                bos.toByteArray()
            }

            val ok = ReverseSharePayload.verifyAckFrame(session, respBody, reqNonce)
            if (!ok) throw SecurityException("车机加密回执校验失败")
        }
    }

    private fun readHttpHeader(input: BufferedInputStream): String? {
        val bos = ByteArrayOutputStream(256)
        var state = 0
        while (bos.size() < 4096) {
            val b = input.read()
            if (b < 0) return null
            bos.write(b)
            state = when (state) {
                0 -> if (b == '\r'.code) 1 else 0
                1 -> if (b == '\n'.code) 2 else if (b == '\r'.code) 1 else 0
                2 -> if (b == '\r'.code) 3 else 0
                3 -> if (b == '\n'.code) 4 else 0
                else -> 0
            }
            if (state == 4) return String(bos.toByteArray(), Charsets.US_ASCII)
        }
        return null
    }

    private fun readExactBytes(input: BufferedInputStream, total: Int): ByteArray? {
        val out = ByteArray(total)
        var read = 0
        while (read < total) {
            val n = input.read(out, read, total - read)
            if (n <= 0) return null
            read += n
        }
        return out
    }

    private fun writeHttpReply(
        out: java.io.OutputStream,
        code: Int,
        reason: String,
        contentType: String,
        body: ByteArray
    ) {
        val hdr = buildString {
            append("HTTP/1.1 $code $reason\r\n")
            append("Content-Type: $contentType\r\n")
            append("Content-Length: ${body.size}\r\n")
            append("Connection: close\r\n\r\n")
        }.toByteArray(Charsets.US_ASCII)
        out.write(hdr)
        out.write(body)
        out.flush()
    }
}
