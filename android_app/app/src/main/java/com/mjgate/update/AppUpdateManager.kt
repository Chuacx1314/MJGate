package com.mjgate.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.mjgate.BuildConfig
import com.mjgate.crypto.GateCrypto
import com.mjgate.model.GateDeviceProfile
import com.mjgate.transport.TlsCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.URI
import java.net.URL

data class AppReleaseInfo(
    val versionCode: Int?,
    val versionName: String,
    val apkUrl: String,
    val sha256: String?,
    val changelog: String,
    val sourceKind: String
)

/**
 * Pure-Kotlin update URL normalizer, dual-format parser (GitHub Releases API + version.json),
 * version comparator, and same-origin auth guard (unit-testable).
 */
object AppUpdateParser {
    private val GITHUB_REPO_REGEX = Regex("^https?://github\\.com/([^/\\s]+)/([^/\\s#?]+)(?:/.*)?$", RegexOption.IGNORE_CASE)
    private val SHA256_REGEX = Regex("(?:sha-?256[:\\s=]+)([0-9a-fA-F]{64})", RegexOption.IGNORE_CASE)
    private val HEX64_REGEX = Regex("^[0-9a-fA-F]{64}$")

    fun normalizeCheckUrl(raw: String): String {
        val clean = raw.trim()
        if (clean.isEmpty()) return ""
        val ghMatch = GITHUB_REPO_REGEX.matchEntire(clean)
        if (ghMatch != null) {
            val owner = ghMatch.groupValues[1]
            val repo = ghMatch.groupValues[2].removeSuffix(".git")
            return "https://api.github.com/repos/$owner/$repo/releases/latest"
        }
        return clean
    }

    fun isSameOrigin(urlA: String, urlB: String): Boolean {
        return try {
            val a = URL(urlA.trim())
            val b = URL(urlB.trim())
            a.protocol.equals(b.protocol, ignoreCase = true) &&
                a.host.equals(b.host, ignoreCase = true) &&
                effectivePort(a) == effectivePort(b)
        } catch (_: Exception) {
            false
        }
    }

    private fun effectivePort(url: URL): Int = if (url.port != -1) url.port else url.defaultPort

    fun parseReleaseJson(sourceUrl: String, body: String): AppReleaseInfo {
        val j = JSONObject(body.trim())
        // GitHub Releases API format
        if (j.has("tag_name") && j.has("assets")) {
            val tag = j.optString("tag_name", "").trim()
            val cleanVer = tag.removePrefix("v").removePrefix("V").trim()
            require(cleanVer.isNotEmpty()) { "GitHub Release 缺少版本号 tag_name" }
            val assets = j.optJSONArray("assets") ?: throw IllegalArgumentException("Release 中没有可下载附件")
            var chosen: JSONObject? = null
            for (i in 0 until assets.length()) {
                val a = assets.optJSONObject(i) ?: continue
                val name = a.optString("name", "").lowercase()
                if (!name.endsWith(".apk")) continue
                if (name.contains("release")) {
                    chosen = a
                    break
                }
                if (chosen == null) chosen = a
            }
            val asset = chosen ?: throw IllegalArgumentException("最新 Release 中未找到 .apk 安装包")
            val dlUrl = asset.optString("browser_download_url", "").trim()
            require(dlUrl.startsWith("http://") || dlUrl.startsWith("https://")) { "无效的 APK 下载地址" }
            val digestRaw = asset.optString("digest", "").trim()
            val fromDigest = digestRaw.removePrefix("sha256:").takeIf { HEX64_REGEX.matches(it) }?.lowercase()
            val releaseBody = j.optString("body", "").trim()
            val fromBody = SHA256_REGEX.find(releaseBody)?.groupValues?.getOrNull(1)?.lowercase()
            return AppReleaseInfo(
                versionCode = null,
                versionName = cleanVer,
                apkUrl = dlUrl,
                sha256 = fromDigest ?: fromBody,
                changelog = releaseBody.take(1500),
                sourceKind = "GitHub Releases"
            )
        }

        // Self-hosted version.json format
        val vCode = if (j.has("versionCode") && !j.isNull("versionCode")) j.optInt("versionCode", -1).takeIf { it > 0 } else null
        val vName = j.optString("versionName", "").removePrefix("v").removePrefix("V").trim()
        val rawApkUrl = j.optString("apkUrl", "").trim()
        require(vName.isNotEmpty() || vCode != null) { "version.json 缺少 versionCode 或 versionName" }
        require(rawApkUrl.isNotEmpty()) { "version.json 缺少 apkUrl" }
        val resolvedUrl = resolveUrl(sourceUrl, rawApkUrl)
        val rawSha = j.optString("sha256", "").trim().removePrefix("sha256:").lowercase()
        val sha = rawSha.takeIf { HEX64_REGEX.matches(it) }
        return AppReleaseInfo(
            versionCode = vCode,
            versionName = vName.ifBlank { "v$vCode" },
            apkUrl = resolvedUrl,
            sha256 = sha,
            changelog = j.optString("changelog", "").trim().take(1500),
            sourceKind = "自建更新源"
        )
    }

    fun resolveUrl(baseUrl: String, ref: String): String {
        val clean = ref.trim()
        return if (clean.startsWith("http://", true) || clean.startsWith("https://", true)) {
            clean
        } else {
            URI(baseUrl.trim()).resolve(clean).toString()
        }
    }

    fun isNewerThan(candidate: AppReleaseInfo, currentCode: Int, currentName: String): Boolean {
        if (candidate.versionCode != null) {
            return candidate.versionCode > currentCode
        }
        return compareSemVer(candidate.versionName, currentName) > 0
    }

    fun compareSemVer(a: String, b: String): Int {
        val pa = parseSemVerParts(a)
        val pb = parseSemVerParts(b)
        val maxLen = maxOf(pa.size, pb.size)
        for (i in 0 until maxLen) {
            val va = pa.getOrElse(i) { 0 }
            val vb = pb.getOrElse(i) { 0 }
            if (va != vb) return va.compareTo(vb)
        }
        return 0
    }

    private fun parseSemVerParts(raw: String): List<Int> {
        val clean = raw.trim().removePrefix("v").removePrefix("V").substringBefore('-').substringBefore('+')
        return clean.split('.').map { seg ->
            seg.takeWhile { it in '0'..'9' }.toIntOrNull() ?: 0
        }
    }
}

class AppUpdateManager(private val context: Context) {
    private val appContext = context.applicationContext

    private val client by lazy {
        TlsCompat.createClient(appContext, ota = true).newBuilder()
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    fun cleanupOldDownloads() {
        listOfNotNull(
            File(appContext.cacheDir, "updates"),
            appContext.externalCacheDir?.let { File(it, "updates") }
        ).forEach { dir ->
            try {
                if (dir.exists()) dir.listFiles()?.forEach { it.delete() }
            } catch (_: Exception) {
            }
        }
    }

    suspend fun checkLatest(
        rawUrl: String,
        useRemoteAuth: Boolean,
        activeProfile: GateDeviceProfile?
    ): AppReleaseInfo = withContext(Dispatchers.IO) {
        cleanupOldDownloads()
        val apiUrl = AppUpdateParser.normalizeCheckUrl(rawUrl)
        require(apiUrl.startsWith("http://") || apiUrl.startsWith("https://")) {
            "更新源地址必须以 http:// 或 https:// 开头"
        }

        val reqBuilder = Request.Builder()
            .url(apiUrl)
            .header("User-Agent", "MJGate-Android/${BuildConfig.VERSION_NAME}")
        if (apiUrl.contains("api.github.com", ignoreCase = true)) {
            reqBuilder.header("Accept", "application/vnd.github+json")
        }
        attachSameOriginAuth(reqBuilder, apiUrl, useRemoteAuth, activeProfile)

        client.newCall(reqBuilder.build()).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (resp.code == 404 && apiUrl.contains("api.github.com", ignoreCase = true)) {
                throw IllegalStateException("该 GitHub 仓库暂无已发布的 Release")
            }
            if (!resp.isSuccessful) {
                throw IllegalStateException("检查更新失败（HTTP ${resp.code}）")
            }
            AppUpdateParser.parseReleaseJson(apiUrl, body)
        }
    }

    suspend fun downloadAndVerifyApk(
        info: AppReleaseInfo,
        useRemoteAuth: Boolean,
        activeProfile: GateDeviceProfile?,
        onProgress: (percent: Int, downloadedBytes: Long, totalBytes: Long) -> Unit
    ): File = withContext(Dispatchers.IO) {
        val dir = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            appContext.externalCacheDir?.let { File(it, "updates") } ?: File(appContext.cacheDir, "updates")
        } else {
            File(appContext.cacheDir, "updates")
        }
        if (!dir.exists()) dir.mkdirs()
        val target = File(dir, "mjgate-update.apk")
        if (target.exists()) target.delete()

        val reqBuilder = Request.Builder()
            .url(info.apkUrl)
            .header("User-Agent", "MJGate-Android/${BuildConfig.VERSION_NAME}")
        attachSameOriginAuth(reqBuilder, info.apkUrl, useRemoteAuth, activeProfile)

        client.newCall(reqBuilder.build()).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IllegalStateException("下载失败（HTTP ${resp.code}）")
            }
            val body = resp.body ?: throw IllegalStateException("下载内容为空")
            val total = body.contentLength()
            var written = 0L
            var lastPct = -1
            body.byteStream().use { input ->
                FileOutputStream(target).use { out ->
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        written += n
                        if (total > 0L) {
                            val pct = ((written * 100L) / total).toInt().coerceIn(0, 100)
                            if (pct != lastPct) {
                                lastPct = pct
                                onProgress(pct, written, total)
                            }
                        } else {
                            onProgress(-1, written, -1L)
                        }
                    }
                    out.flush()
                }
            }
        }

        if (!info.sha256.isNullOrBlank()) {
            val actual = target.inputStream().use { GateCrypto.sha256Hex(it) }.lowercase()
            if (actual != info.sha256.lowercase()) {
                target.delete()
                throw SecurityException("APK SHA-256 校验失败，已自动删除损坏文件")
            }
        }
        target
    }

    fun needsInstallPermission(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !appContext.packageManager.canRequestPackageInstalls()

    fun openInstallPermissionSettings(activityContext: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val intent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${appContext.packageName}")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            activityContext.startActivity(intent)
        }
    }

    fun launchInstaller(activityContext: Context, apkFile: File) {
        val intent = Intent(Intent.ACTION_VIEW).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                val uri = FileProvider.getUriForFile(
                    appContext,
                    "${appContext.packageName}.fileprovider",
                    apkFile
                )
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } else {
                // Android 6.0.1 native PackageInstaller requires file:// URI
                @Suppress("DEPRECATION")
                apkFile.setReadable(true, false)
                setDataAndType(Uri.fromFile(apkFile), "application/vnd.android.package-archive")
            }
        }
        activityContext.startActivity(intent)
    }

    private fun attachSameOriginAuth(
        builder: Request.Builder,
        targetUrl: String,
        useRemoteAuth: Boolean,
        profile: GateDeviceProfile?
    ) {
        if (!useRemoteAuth || profile == null || profile.remoteUrl.isBlank()) return
        if (!AppUpdateParser.isSameOrigin(targetUrl, profile.remoteUrl)) return
        val hdrName = profile.remoteHeaderName.ifBlank { GateDeviceProfile.DEFAULT_REMOTE_HEADER }
        if (profile.remoteHeaderValue.isNotBlank()) {
            builder.header(hdrName, profile.remoteHeaderValue)
        }
        if (profile.cfAccessClientId.isNotBlank() && profile.cfAccessClientSecret.isNotBlank()) {
            builder.header("CF-Access-Client-Id", profile.cfAccessClientId)
            builder.header("CF-Access-Client-Secret", profile.cfAccessClientSecret)
        }
    }
}
