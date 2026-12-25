package com.mjgate.crypto

import com.mjgate.model.GateDeviceProfile
import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Local-only secrets persisted in AppPreferences (excluded from ShareToken / logs),
 * included inside the AES-256-GCM encrypted .mjgbak backup payload (v2+).
 */
data class BackupLocalSecrets(
    val camAdminTokens: Map<String, String> = emptyMap(),
    val homeWifiPasswords: Map<String, String> = emptyMap(),
    val intentBroadcastToken: String = ""
) {
    val nonEmptyCount: Int
        get() = camAdminTokens.size + homeWifiPasswords.size + if (intentBroadcastToken.isNotBlank()) 1 else 0

    fun toSummaryText(): String {
        val parts = ArrayList<String>(3)
        if (camAdminTokens.isNotEmpty()) parts.add("Admin 令牌 ${camAdminTokens.size} 项")
        if (homeWifiPasswords.isNotEmpty()) parts.add("Wi-Fi 密码 ${homeWifiPasswords.size} 项")
        if (intentBroadcastToken.isNotBlank()) parts.add("广播口令 1 项")
        return parts.joinToString(" / ")
    }
}

data class ParsedBackupPayload(
    val activeDeviceId: String?,
    val devices: List<GateDeviceProfile>,
    /** null for legacy v1 backups without a localSecrets block (never wipes existing local secrets). */
    val localSecrets: BackupLocalSecrets?
)

/**
 * Pure-Kotlin codec for the plaintext JSON inside .mjgbak encrypted backups.
 * Keeps v1 backwards compatibility while backing up v2 localSecrets inside AES-GCM.
 */
object BackupPayloadCodec {
    const val PAYLOAD_TYPE = "mjgate_devices_only"
    const val PAYLOAD_VERSION = 2

    fun encode(
        devices: List<GateDeviceProfile>,
        activeDeviceId: String?,
        localSecrets: BackupLocalSecrets,
        exportedAtMs: Long = System.currentTimeMillis()
    ): String {
        val arr = JSONArray()
        for (p in devices) arr.put(p.toJson())

        val camTokObj = JSONObject()
        localSecrets.camAdminTokens.forEach { (k, v) ->
            val ck = k.trim().uppercase()
            val cv = v.trim()
            if (ck.isNotEmpty() && cv.isNotEmpty()) camTokObj.put(ck, cv)
        }
        val wifiPassObj = JSONObject()
        localSecrets.homeWifiPasswords.forEach { (k, v) ->
            val ck = k.trim()
            val cv = v.trim()
            if (ck.isNotEmpty() && cv.isNotEmpty()) wifiPassObj.put(ck, cv)
        }
        val secretsObj = JSONObject().apply {
            put("camAdminTokens", camTokObj)
            put("homeWifiPasswords", wifiPassObj)
            put("intentBroadcastToken", localSecrets.intentBroadcastToken.trim())
        }

        return JSONObject().apply {
            put("type", PAYLOAD_TYPE)
            put("v", PAYLOAD_VERSION)
            put("exportedAtMs", exportedAtMs)
            put("activeDeviceId", activeDeviceId.orEmpty())
            put("devices", arr)
            put("localSecrets", secretsObj)
        }.toString()
    }

    fun decode(plaintextJson: String): ParsedBackupPayload {
        val j = JSONObject(plaintextJson)
        val arr = j.optJSONArray("devices") ?: throw IllegalArgumentException("备份内容缺少设备列表")
        val parsed = ArrayList<GateDeviceProfile>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            parsed.add(GateDeviceProfile.fromJson(obj))
        }
        if (parsed.isEmpty()) throw IllegalArgumentException("备份文件中没有可恢复的门控设备")
        val activeId = j.optString("activeDeviceId", "").ifBlank { null }

        val secretsObj = j.optJSONObject("localSecrets")
        val localSecrets = secretsObj?.let { s ->
            val camMap = LinkedHashMap<String, String>()
            s.optJSONObject("camAdminTokens")?.let { m ->
                val it = m.keys()
                while (it.hasNext()) {
                    val rawKey = it.next()
                    val key = rawKey.trim().uppercase()
                    val value = m.optString(rawKey, "").trim()
                    if (key.isNotEmpty() && value.isNotEmpty()) camMap[key] = value
                }
            }
            val wifiMap = LinkedHashMap<String, String>()
            s.optJSONObject("homeWifiPasswords")?.let { m ->
                val it = m.keys()
                while (it.hasNext()) {
                    val rawKey = it.next()
                    val key = rawKey.trim()
                    val value = m.optString(rawKey, "").trim()
                    if (key.isNotEmpty() && value.isNotEmpty()) wifiMap[key] = value
                }
            }
            BackupLocalSecrets(
                camAdminTokens = camMap,
                homeWifiPasswords = wifiMap,
                intentBroadcastToken = s.optString("intentBroadcastToken", "").trim()
            )
        }
        return ParsedBackupPayload(activeId, parsed, localSecrets)
    }
}

/**
 * Pure-Kotlin local encrypted backup envelope (.mjgbak):
 * - KDF: RFC 2898 PBKDF2-HMAC-SHA256 implemented via javax.crypto.Mac("HmacSHA256")
 *   so Android 6.0.1 (API 23) car head units through Android 15 (API 35) are 100% compatible.
 * - Cipher: AES-256-GCM (128-bit auth tag, AAD bound to magic+version).
 * - Zero cloud, zero plaintext secrets, password never persisted.
 */
object BackupCrypto {
    const val MAGIC = "MJGATE_BACKUP"
    const val VERSION = 1
    const val KDF_NAME = "PBKDF2-HMAC-SHA256"
    const val DEFAULT_ITERATIONS = 120_000
    const val MIN_PASSWORD_LEN = 6

    private const val SALT_LEN = 16
    private const val IV_LEN = 12
    private const val KEY_LEN = 32
    private const val GCM_TAG_BITS = 128
    private const val CIPHER_NAME = "AES/GCM/NoPadding"
    private const val HMAC_ALGO = "HmacSHA256"
    private val AAD_BYTES = "$MAGIC:v$VERSION".toByteArray(Charsets.UTF_8)
    private val rng = SecureRandom()

    /**
     * Standard RFC 2898 PBKDF2-HMAC-SHA256 (works on API 1+).
     */
    fun pbkdf2HmacSha256(
        password: CharArray,
        salt: ByteArray,
        iterations: Int,
        dkLen: Int
    ): ByteArray {
        require(iterations >= 1) { "Invalid iteration count" }
        require(dkLen >= 1) { "Invalid key length" }

        val pwBytes = String(password).toByteArray(Charsets.UTF_8)
        try {
            val mac = Mac.getInstance(HMAC_ALGO)
            mac.init(SecretKeySpec(pwBytes, HMAC_ALGO))
            val hLen = mac.macLength
            val l = (dkLen + hLen - 1) / hLen
            val out = ByteArray(l * hLen)
            val blockIndex = ByteArray(4)

            for (i in 1..l) {
                blockIndex[0] = ((i ushr 24) and 0xFF).toByte()
                blockIndex[1] = ((i ushr 16) and 0xFF).toByte()
                blockIndex[2] = ((i ushr 8) and 0xFF).toByte()
                blockIndex[3] = (i and 0xFF).toByte()

                mac.reset()
                mac.update(salt)
                mac.update(blockIndex)
                var u = mac.doFinal()
                val t = u.copyOf()

                for (j in 2..iterations) {
                    mac.reset()
                    u = mac.doFinal(u)
                    for (k in t.indices) {
                        t[k] = (t[k].toInt() xor u[k].toInt()).toByte()
                    }
                }
                System.arraycopy(t, 0, out, (i - 1) * hLen, hLen)
            }
            return out.copyOf(dkLen)
        } finally {
            pwBytes.fill(0)
        }
    }

    fun encryptBackup(
        plaintextJson: String,
        password: String,
        iterations: Int = DEFAULT_ITERATIONS
    ): String {
        val cleanPw = password
        require(cleanPw.length >= MIN_PASSWORD_LEN) { "备份密码至少 $MIN_PASSWORD_LEN 位" }
        val salt = ByteArray(SALT_LEN).also { rng.nextBytes(it) }
        val iv = ByteArray(IV_LEN).also { rng.nextBytes(it) }
        val pwChars = cleanPw.toCharArray()
        val keyBytes = try {
            pbkdf2HmacSha256(pwChars, salt, iterations, KEY_LEN)
        } finally {
            pwChars.fill('\u0000')
        }
        return try {
            val cipher = Cipher.getInstance(CIPHER_NAME)
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.updateAAD(AAD_BYTES)
            val ct = cipher.doFinal(plaintextJson.toByteArray(Charsets.UTF_8))
            JSONObject().apply {
                put("magic", MAGIC)
                put("v", VERSION)
                put("kdf", KDF_NAME)
                put("iter", iterations)
                put("salt", Base64Codec.encode(salt))
                put("iv", Base64Codec.encode(iv))
                put("ct", Base64Codec.encode(ct))
            }.toString(2)
        } finally {
            keyBytes.fill(0)
        }
    }

    fun decryptBackup(envelopeJson: String, password: String): String {
        require(password.isNotEmpty()) { "请输入备份密码" }
        val j = try {
            JSONObject(envelopeJson.trim())
        } catch (_: Exception) {
            throw IllegalArgumentException("备份文件格式无效（非有效 .mjgbak 文件）")
        }
        val magic = j.optString("magic", "")
        val version = j.optInt("v", 0)
        val kdf = j.optString("kdf", "")
        val iter = j.optInt("iter", 0)
        if (magic != MAGIC || version != VERSION || kdf != KDF_NAME) {
            throw IllegalArgumentException("不支持的备份文件格式或版本")
        }
        if (iter !in 1_000..1_000_000) {
            throw IllegalArgumentException("备份文件参数异常（迭代次数越界）")
        }
        val salt = Base64Codec.decode(j.getString("salt"))
        val iv = Base64Codec.decode(j.getString("iv"))
        val ct = Base64Codec.decode(j.getString("ct"))
        if (salt.size < 8 || iv.size != IV_LEN || ct.size < 16) {
            throw IllegalArgumentException("备份文件已损坏")
        }

        val pwChars = password.toCharArray()
        val keyBytes = try {
            pbkdf2HmacSha256(pwChars, salt, iter, KEY_LEN)
        } finally {
            pwChars.fill('\u0000')
        }
        return try {
            val cipher = Cipher.getInstance(CIPHER_NAME)
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.updateAAD(AAD_BYTES)
            val plain = cipher.doFinal(ct)
            String(plain, Charsets.UTF_8)
        } catch (_: AEADBadTagException) {
            throw SecurityException("密码错误或备份文件已被篡改")
        } catch (_: Exception) {
            throw SecurityException("密码错误或备份文件已损坏")
        } finally {
            keyBytes.fill(0)
        }
    }
}
