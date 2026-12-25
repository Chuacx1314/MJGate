package com.mjgate.util

import com.mjgate.model.GateApiException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException

data class FormattedError(
    val shortLine: String,
    val detailLine: String,
    val code: String
)

/**
 * Pure-Kotlin unified error translator mapping protocol codes, HTTP statuses, and network
 * exceptions to readable Chinese cause + actionable hint while retaining the original code.
 */
object ErrorMessageFormatter {
    fun format(error: Throwable?): FormattedError = when (error) {
        null -> FormattedError(
            shortLine = "连接失败，请稍后重试",
            detailLine = "未知异常，请检查网络或查看诊断日志",
            code = "UNKNOWN"
        )
        is GateApiException -> formatCode(error.code, error.detail)
        is UnknownHostException -> FormattedError(
            shortLine = "域名无法解析，请检查网络/DNS (DNS)",
            detailLine = "域名无法解析，请检查网络或远程地址 (${error.message.orEmpty().take(60)})",
            code = "ERR_DNS"
        )
        is SocketTimeoutException -> FormattedError(
            shortLine = "连接超时，设备无响应 (TIMEOUT)",
            detailLine = "请求超时，请检查门控在线状态与网络质量 (${error.message.orEmpty().take(60)})",
            code = "ERR_TIMEOUT"
        )
        is ConnectException -> FormattedError(
            shortLine = "无法连接到目标地址 (CONN)",
            detailLine = "目标拒绝连接或不可达，请检查 IP/端口/热点 (${error.message.orEmpty().take(60)})",
            code = "ERR_CONN"
        )
        is SSLHandshakeException -> FormattedError(
            shortLine = "TLS 握手失败，证书或时间异常 (TLS)",
            detailLine = "HTTPS 证书校验失败，请检查车机/手机系统时间与隧道证书 (${error.message.orEmpty().take(60)})",
            code = "ERR_TLS"
        )
        is SSLException -> FormattedError(
            shortLine = "安全连接中断，请重试 (SSL)",
            detailLine = "TLS 连接异常中断，请检查网络或隧道状态 (${error.message.orEmpty().take(60)})",
            code = "ERR_SSL"
        )
        else -> {
            val raw = error.message?.trim().orEmpty()
            formatRawMessage(raw)
        }
    }

    fun formatCode(code: String, detail: String = ""): FormattedError {
        val cleanCode = code.trim().ifEmpty { "ERR_UNKNOWN" }
        val cleanDetail = detail.trim()
        val combined = "$cleanCode $cleanDetail"

        return when {
            cleanCode == "ERR_AUTH_FAILED" || cleanCode == "ERR_CAM_AUTH" ||
                combined.contains("HTTP 401") || combined.contains("(401)") -> FormattedError(
                shortLine = "无权限，钥匙可能已被吊销或重置 ($cleanCode)",
                detailLine = "无权限，钥匙可能已被吊销或重置，请核对或重新下发钥匙 ($cleanCode${suffix(cleanDetail)})",
                code = cleanCode
            )
            cleanCode == "ERR_FORBIDDEN" || cleanCode == "ERR_REMOTE_FORBIDDEN" ||
                cleanCode == "ERR_CAM_FORBIDDEN" || combined.contains("HTTP 403") -> FormattedError(
                shortLine = "被拒绝访问，请检查权限或边缘密钥 ($cleanCode)",
                detailLine = "访问被拒，请确认管理员权限、X-Gate-Key 或 WAF 规则 ($cleanCode${suffix(cleanDetail)})",
                code = cleanCode
            )
            cleanCode == "ERR_REMOTE_ACCESS" -> FormattedError(
                shortLine = "被 Cloudflare Access 拦截 ($cleanCode)",
                detailLine = "被 Cloudflare Access 拦截，请检查 Service Auth 策略与 Token ($cleanCode)",
                code = cleanCode
            )
            cleanCode == "ERR_LOCKED_OUT" -> FormattedError(
                shortLine = "连续失败，设备安全退避中 ($cleanCode)",
                detailLine = "连续校验失败触发安全退避保护，请稍候或重启门控解除 ($cleanCode)",
                code = cleanCode
            )
            cleanCode == "ERR_COOLDOWN" -> FormattedError(
                shortLine = "触发过于频繁，冷却中 ($cleanCode)",
                detailLine = "设备处于防误触冷却窗口，请稍后再试 ($cleanCode)",
                code = cleanCode
            )
            cleanCode == "ERR_REPLAY" || cleanCode == "ERR_NONCE_INVALID" -> FormattedError(
                shortLine = "安全校验失败，请重试 ($cleanCode)",
                detailLine = "Nonce/计数器异常（可能多端重装或时钟跳变），重试通常可恢复 ($cleanCode${suffix(cleanDetail)})",
                code = cleanCode
            )
            cleanCode == "ERR_DELIVERY_UNKNOWN" -> FormattedError(
                shortLine = "指令已发出但无回执，已防双触发停试 ($cleanCode)",
                detailLine = "指令已发出但未收到回执，请先确认门状态再手动操作 ($cleanCode)",
                code = cleanCode
            )
            cleanCode == "ERR_BLE_OFF" -> FormattedError(
                shortLine = "蓝牙未开启，请先打开系统蓝牙 ($cleanCode)",
                detailLine = "系统蓝牙已关闭，开启后可恢复近场直连 ($cleanCode)",
                code = cleanCode
            )
            cleanCode == "ERR_BLE_PERM" -> FormattedError(
                shortLine = "缺少蓝牙权限，请在设置中授权 ($cleanCode)",
                detailLine = "缺少蓝牙扫描/连接权限，请前往系统应用权限页开启 ($cleanCode)",
                code = cleanCode
            )
            cleanCode == "ERR_BLE_UNAVAILABLE" -> FormattedError(
                shortLine = "设备不支持或蓝牙不可用 ($cleanCode)",
                detailLine = "${cleanDetail.ifBlank { "当前设备无可用 BLE 适配器" }} ($cleanCode)",
                code = cleanCode
            )
            cleanCode == "ERR_BLE_SCAN" -> {
                val isThrottle = cleanDetail.contains("code=6")
                if (isThrottle) {
                    FormattedError(
                        shortLine = "蓝牙扫描过于频繁被系统限流 (code=6)",
                        detailLine = "Android 12 限制 30 秒内扫描次数，请稍候几秒再试 ($cleanCode: $cleanDetail)",
                        code = cleanCode
                    )
                } else {
                    FormattedError(
                        shortLine = "蓝牙扫描失败 (${shortDetail(cleanDetail, cleanCode)})",
                        detailLine = "BLE 扫描启动失败，请确认蓝牙开启并重试 ($cleanCode${suffix(cleanDetail)})",
                        code = cleanCode
                    )
                }
            }
            cleanCode == "ERR_BLE_NOT_FOUND" -> FormattedError(
                shortLine = "未扫到门控蓝牙，请靠近或断开其他手机 ($cleanCode)",
                detailLine = cleanDetail.ifBlank { "附近未发现门控广播，若其他手机正连着蓝牙请先断开 ($cleanCode)" },
                code = cleanCode
            )
            cleanCode == "ERR_BLE_SERVICE" || cleanCode == "ERR_BLE_DISCOVER" -> FormattedError(
                shortLine = "未找到蓝牙服务，建议重试或切经典蓝牙 ($cleanCode)",
                detailLine = "${cleanDetail.ifBlank { "GATT 服务发现异常" }} ($cleanCode)",
                code = cleanCode
            )
            cleanCode == "ERR_BLE_TIMEOUT" -> FormattedError(
                shortLine = "蓝牙通信超时，信号弱或忙 ($cleanCode)",
                detailLine = "${cleanDetail.ifBlank { "BLE 握手或回执超时" }}，请靠近门控或检查天线 ($cleanCode)",
                code = cleanCode
            )
            cleanCode == "ERR_BLE_DISCONNECTED" || cleanCode == "ERR_BLE_CONNECT" -> FormattedError(
                shortLine = "蓝牙连接中断，请靠近重试 ($cleanCode)",
                detailLine = "${cleanDetail.ifBlank { "BLE 连接断开" }} ($cleanCode)",
                code = cleanCode
            )
            cleanCode == "ERR_REMOTE_ORIGIN_OFFLINE" || cleanCode == "ERR_CAM_OFFLINE" ||
                combined.contains("HTTP 502") || combined.contains("HTTP 522") ||
                combined.contains("HTTP 524") || combined.contains("HTTP 530") -> FormattedError(
                shortLine = "隧道在线，但内网门控离线或超时 ($cleanCode)",
                detailLine = "远程隧道可达，但门控未响应，请检查家庭网络或电源 ($cleanCode${suffix(cleanDetail)})",
                code = cleanCode
            )
            cleanCode == "ERR_REMOTE_HDR_TOO_LARGE" -> FormattedError(
                shortLine = "请求头超限 (HTTP 431)，请升固件",
                detailLine = "门控固件请求头缓冲区过小，请升级至 v1.0.3+ ($cleanCode)",
                code = cleanCode
            )
            cleanCode == "ERR_REMOTE_CHUNKED" -> FormattedError(
                shortLine = "隧道分块编码被拒 (HTTP 501)",
                detailLine = "请在 Cloudflare PAR 开启 Disable Chunked Encoding ($cleanCode)",
                code = cleanCode
            )
            cleanCode == "ERR_REMOTE_UNCONFIGURED" -> FormattedError(
                shortLine = "未配置远程通道 ($cleanCode)",
                detailLine = "请先在「网络与远程通道」填写远程地址 ($cleanCode)",
                code = cleanCode
            )
            cleanCode == "ERR_REMOTE_UNREACHABLE" -> FormattedError(
                shortLine = "远程通道不可达，请检查网络 ($cleanCode)",
                detailLine = "${cleanDetail.ifBlank { "远程 HTTPS 无法连接" }} ($cleanCode)",
                code = cleanCode
            )
            cleanCode == "ERR_OFFLINE" || cleanCode == "ERR_UNREACHABLE" -> FormattedError(
                shortLine = "所有通道均不可达，请点此看诊断 ($cleanCode)",
                detailLine = cleanDetail.ifBlank { "LAN / BLE / 远程均未响应，请检查网络或打开诊断日志" },
                code = cleanCode
            )
            else -> {
                val msg = cleanDetail.ifBlank { cleanCode }
                FormattedError(
                    shortLine = "${msg.take(40)}${if (msg.length > 40) "…" else ""}",
                    detailLine = "$msg ($cleanCode)",
                    code = cleanCode
                )
            }
        }
    }

    private fun formatRawMessage(raw: String): FormattedError {
        if (raw.isBlank()) {
            return FormattedError(
                shortLine = "触发失败，请检查连接或点此看日志",
                detailLine = "未返回具体原因，请检查网络与诊断日志",
                code = "ERR_UNKNOWN"
            )
        }
        val lower = raw.lowercase()
        return when {
            lower.contains("401") || lower.contains("unauthorized") ->
                formatCode("HTTP_401", raw)
            lower.contains("403") || lower.contains("forbidden") ->
                formatCode("HTTP_403", raw)
            lower.contains("502") || lower.contains("522") || lower.contains("524") || lower.contains("530") ->
                formatCode("ERR_REMOTE_ORIGIN_OFFLINE", raw)
            lower.contains("timeout") || lower.contains("timed out") -> FormattedError(
                shortLine = "请求超时，设备无响应 (TIMEOUT)",
                detailLine = "请求超时，请检查门控在线状态与信号 ($raw)",
                code = "ERR_TIMEOUT"
            )
            lower.contains("ssl") || lower.contains("certificate") || lower.contains("handshake") -> FormattedError(
                shortLine = "HTTPS 证书或时间异常 (TLS)",
                detailLine = "TLS 安全连接失败，请检查系统时间与证书 ($raw)",
                code = "ERR_TLS"
            )
            lower.contains("refused") || lower.contains("unreachable") || lower.contains("failed to connect") -> FormattedError(
                shortLine = "无法连接门控，请检查网络/热点",
                detailLine = "网络不可达或连接被拒 ($raw)",
                code = "ERR_CONN"
            )
            lower.contains("unable to resolve host") || lower.contains("unknown host") -> FormattedError(
                shortLine = "域名解析失败，请检查网络/DNS",
                detailLine = "无法解析服务器域名 ($raw)",
                code = "ERR_DNS"
            )
            else -> FormattedError(
                shortLine = raw.take(44) + if (raw.length > 44) "…" else "",
                detailLine = raw,
                code = "ERR_RAW"
            )
        }
    }

    private fun suffix(detail: String): String =
        if (detail.isBlank()) "" else " · ${detail.take(64)}"

    private fun shortDetail(detail: String, fallback: String): String =
        detail.take(24).ifBlank { fallback }
}
