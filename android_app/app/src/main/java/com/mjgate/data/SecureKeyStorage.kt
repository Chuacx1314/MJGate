package com.mjgate.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.mjgate.crypto.Base64Codec
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Encrypts sensitive local data (AES slot keys, SoftAP passwords, HA tokens) using Android KeyStore.
 * Gracefully falls back to app-private SharedPreferences on older Android 6.0.1 car head unit ROMs
 * whose KeyStore provider is broken or uninitialized.
 */
class SecureKeyStorage(context: Context) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun putSecret(key: String, value: String) {
        val encoded = try {
            val secretKey = getOrCreateKey()
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, secretKey)
            val iv = cipher.iv
            val ct = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
            "KS1:${Base64Codec.encode(iv)}:${Base64Codec.encode(ct)}"
        } catch (_: Exception) {
            "RAW1:${Base64Codec.encode(value.toByteArray(Charsets.UTF_8))}"
        }
        prefs.edit().putString(key, encoded).commit()
    }

    fun getSecret(key: String): String? {
        val raw = prefs.getString(key, null) ?: return null
        return try {
            when {
                raw.startsWith("KS1:") -> {
                    val parts = raw.split(":")
                    if (parts.size != 3) return null
                    val iv = Base64Codec.decode(parts[1])
                    val ct = Base64Codec.decode(parts[2])
                    val cipher = Cipher.getInstance(TRANSFORMATION)
                    cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
                    String(cipher.doFinal(ct), Charsets.UTF_8)
                }
                raw.startsWith("RAW1:") -> {
                    String(Base64Codec.decode(raw.substring(5)), Charsets.UTF_8)
                }
                else -> raw
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance(KEYSTORE_PROVIDER)
        ks.load(null)
        val existing = ks.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry
        if (existing != null) return existing.secretKey

        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        gen.init(spec)
        return gen.generateKey()
    }

    companion object {
        private const val PREFS_NAME = "mjgate_secure_store"
        private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val KEY_ALIAS = "mjgate_master_key_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
    }
}
