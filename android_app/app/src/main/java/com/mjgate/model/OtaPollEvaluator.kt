package com.mjgate.model

enum class OtaPollAction {
    CONTINUE,
    SUCCESS_REBOOTING,
    FAILED
}

data class OtaPollDecision(
    val action: OtaPollAction,
    val displayStage: String,
    val progress: Int
)

/**
 * Pure-Kotlin state evaluator for URL OTA polling loop (unit-testable).
 */
object OtaPollEvaluator {
    fun evaluate(status: OtaStatusModel): OtaPollDecision {
        val stateUp = status.state.trim().uppercase()
        val pct = status.progress.coerceIn(0, 100)
        if (status.err.isNotBlank() ||
            stateUp.contains("FAIL") ||
            stateUp.contains("ERROR") ||
            stateUp.contains("ERR")
        ) {
            val errMsg = status.err.ifBlank { status.state.ifBlank { "升级失败" } }
            return OtaPollDecision(OtaPollAction.FAILED, "升级失败：$errMsg", pct)
        }
        if (stateUp == "DONE" || stateUp == "SUCCESS" || stateUp == "REBOOTING" ||
            stateUp == "OK" || pct >= 100
        ) {
            return OtaPollDecision(OtaPollAction.SUCCESS_REBOOTING, "下载校验完成，设备重启中...", 100)
        }
        val stageText = when {
            stateUp.contains("DOWNLOAD") || stateUp.contains("FETCH") -> "设备正在拉取固件... $pct%"
            stateUp.contains("FLASH") || stateUp.contains("WRITE") -> "正在写入新分区... $pct%"
            stateUp.contains("VERIFY") -> "正在校验固件完整性... $pct%"
            stateUp.isBlank() || stateUp == "IDLE" -> "等待设备开始拉取..."
            else -> "状态：${status.state} ($pct%)"
        }
        return OtaPollDecision(OtaPollAction.CONTINUE, stageText, pct)
    }

    /**
     * When firmware reboots to switch partitions right after finishing flash,
     * a transient disconnect above 80% progress should be treated as probable reboot completion.
     */
    fun shouldTreatDisconnectAsReboot(lastProgress: Int): Boolean = lastProgress >= 80
}
