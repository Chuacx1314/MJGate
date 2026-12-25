package com.mjgate.util

import android.net.Uri
import android.text.InputType
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.mjgate.MJGateApp
import com.mjgate.R
import com.mjgate.crypto.BackupCrypto
import com.mjgate.crypto.ParsedBackupPayload
import com.mjgate.model.GateDeviceProfile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Shared SAF export/restore dialog flows for minimal device-only .mjgbak encrypted backups.
 * Zero plaintext password persistence; PBKDF2-HMAC-SHA256 runs off the main thread.
 */
object BackupUiHelper {
    fun suggestBackupFileName(): String {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date())
        return "MJGate-backup-$stamp.mjgbak"
    }

    fun promptExportPassword(
        activity: AppCompatActivity,
        onPasswordReady: (String) -> Unit
    ) {
        val padH = UiHelpers.dp(activity, 20)
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padH, UiHelpers.dp(activity, 10), padH, 0)
        }
        val tip = TextView(activity).apply {
            text = "导出门控设备、钥匙与本机密钥（含 MJCamProxy Admin 令牌、已存家庭 Wi-Fi 密码、外部广播口令；不含本机界面开关）。密码无法找回，请妥善保存。"
            setTextColor(ContextCompat.getColor(activity, R.color.mj_text_secondary))
            textSize = 12f
        }
        val et1 = makePasswordInput(activity, "设置备份密码（至少 6 位）")
        val et2 = makePasswordInput(activity, "再次输入确认密码").apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = UiHelpers.dp(activity, 10) }
        }
        root.addView(tip)
        root.addView(et1)
        root.addView(et2)

        MaterialAlertDialogBuilder(activity)
            .setTitle("导出加密备份 (.mjgbak)")
            .setView(root)
            .setNegativeButton("取消", null)
            .setPositiveButton("下一步") { _, _ ->
                val p1 = et1.text.toString()
                val p2 = et2.text.toString()
                when {
                    p1.length < BackupCrypto.MIN_PASSWORD_LEN -> {
                        UiHelpers.showFeedback(activity, "备份密码至少 ${BackupCrypto.MIN_PASSWORD_LEN} 位", FeedbackKind.WARN)
                    }
                    p1 != p2 -> {
                        UiHelpers.showFeedback(activity, "两次输入的密码不一致", FeedbackKind.WARN)
                    }
                    else -> onPasswordReady(p1)
                }
            }
            .show()
    }

    fun writeEncryptedBackup(
        activity: AppCompatActivity,
        app: MJGateApp,
        uri: Uri,
        password: String
    ) {
        UiHelpers.showFeedback(activity, "正在加密生成备份...", FeedbackKind.INFO)
        activity.lifecycleScope.launch {
            try {
                val count = app.repo.getDevices().size
                val localSecrets = app.prefs.exportLocalSecrets()
                withContext(Dispatchers.IO) {
                    val plain = app.repo.exportDevicesPayloadJson(localSecrets)
                    val envelope = BackupCrypto.encryptBackup(plain, password)
                    activity.contentResolver.openOutputStream(uri)?.use { out ->
                        out.write(envelope.toByteArray(Charsets.UTF_8))
                    } ?: throw IllegalStateException("无法写入所选文件位置")
                }
                val secSuffix = if (localSecrets.nonEmptyCount > 0) "，含 ${localSecrets.toSummaryText()}" else ""
                UiHelpers.showFeedback(activity, "已导出加密备份（共 $count 台设备$secSuffix）", FeedbackKind.SUCCESS)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                UiHelpers.showFeedback(activity, "导出失败：${e.message}", FeedbackKind.ERROR)
            }
        }
    }

    fun promptRestorePasswordAndApply(
        activity: AppCompatActivity,
        app: MJGateApp,
        uri: Uri,
        onRestored: (count: Int) -> Unit
    ) {
        UiHelpers.showTextInputDialog(
            context = activity,
            title = "输入备份密码",
            initial = "",
            hint = "请输入导出时设置的密码",
            password = true
        ) { password ->
            if (password.isEmpty()) {
                UiHelpers.showFeedback(activity, "请输入备份密码", FeedbackKind.WARN)
                return@showTextInputDialog
            }
            UiHelpers.showFeedback(activity, "正在解密校验备份...", FeedbackKind.INFO)
            activity.lifecycleScope.launch {
                try {
                    val payload = withContext(Dispatchers.IO) {
                        val bytes = activity.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                            ?: throw IllegalStateException("无法读取所选备份文件")
                        if (bytes.size > 2 * 1024 * 1024) {
                            throw IllegalArgumentException("备份文件过大（超过 2MB）")
                        }
                        val plain = BackupCrypto.decryptBackup(String(bytes, Charsets.UTF_8), password)
                        app.repo.parseBackupPayload(plain)
                    }
                    showRestoreModeDialog(activity, app, payload, onRestored)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    UiHelpers.showFeedback(activity, "恢复失败：${e.message}", FeedbackKind.ERROR)
                }
            }
        }
    }

    private fun showRestoreModeDialog(
        activity: AppCompatActivity,
        app: MJGateApp,
        payload: ParsedBackupPayload,
        onRestored: (Int) -> Unit
    ) {
        val devices = payload.devices
        val activeId = payload.activeDeviceId
        val secrets = payload.localSecrets
        val secretsSummary = secrets?.takeIf { it.nonEmptyCount > 0 }?.let {
            "\n另含本机密钥：${it.toSummaryText()}"
        }.orEmpty()
        val summaryLines = devices.take(5).joinToString("\n") {
            "• ${it.displayName}（${it.role.displayName()} · Slot ${it.slotId}）"
        } + (if (devices.size > 5) "\n…等共 ${devices.size} 台设备" else "") + secretsSummary

        fun applyRestore(replaceAll: Boolean) {
            app.repo.restoreDevices(devices, activeId, replaceAll = replaceAll)
            if (secrets != null) {
                app.prefs.importLocalSecrets(secrets, replaceAll = replaceAll)
            }
            onRestored(devices.size)
        }

        val hasExisting = app.repo.getDevices().isNotEmpty()
        if (!hasExisting) {
            MaterialAlertDialogBuilder(activity)
                .setTitle("确认恢复（${devices.size} 台设备）")
                .setMessage("$summaryLines\n\n仅恢复门控设备与钥匙配置（含本机密钥），不影响本机界面开关。")
                .setNegativeButton("取消", null)
                .setPositiveButton("立即恢复") { _, _ -> applyRestore(replaceAll = true) }
                .show()
            return
        }

        MaterialAlertDialogBuilder(activity)
            .setTitle("检测到备份含 ${devices.size} 台设备")
            .setMessage("$summaryLines\n\n请选择恢复方式：")
            .setNegativeButton("取消", null)
            .setNeutralButton("覆盖还原") { _, _ -> applyRestore(replaceAll = true) }
            .setPositiveButton("合并导入") { _, _ -> applyRestore(replaceAll = false) }
            .show()
    }

    private fun makePasswordInput(activity: AppCompatActivity, hintText: String): EditText =
        EditText(activity).apply {
            hint = hintText
            setTextColor(ContextCompat.getColor(activity, R.color.mj_text_primary))
            setHintTextColor(ContextCompat.getColor(activity, R.color.mj_text_muted))
            setBackgroundResource(R.drawable.bg_pill_tonal)
            val hp = UiHelpers.dp(activity, 16)
            setPadding(hp, UiHelpers.dp(activity, 12), hp, UiHelpers.dp(activity, 12))
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = UiHelpers.dp(activity, 12) }
        }
}
