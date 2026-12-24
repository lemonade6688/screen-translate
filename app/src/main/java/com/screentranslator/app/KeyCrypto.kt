package com.screentranslator.app

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * API Key encryption using AndroidKeyStore AES/GCM (no extra dependencies).
 * - SharedPreferences only stores ciphertext: Base64(IV 12 bytes || ciphertext+16 bytes GCM tag).
 * - Empty string means "not configured" and is stored as-is; any crypto failure returns ""
 *   without crashing or leaking plaintext. Keys and ciphertext are never logged.
 * - Uninstalling/reinstalling invalidates the Keystore entry; user re-enters Key afterwards.
 */
object KeyCrypto {
    private const val KEYSTORE = "AndroidKeyStore"
    private const val DEFAULT_ALIAS = "screentranslator_api_key"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val IV_LEN = 12
    private const val TAG_LEN_BITS = 128

    private fun getOrCreateKey(alias: String): SecretKey {
        val ks = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        if (ks.containsAlias(alias)) {
            return ks.getKey(alias, null) as SecretKey
        }
        val kg = KeyGenerator.getInstance("AES", KEYSTORE)
        kg.init(
            KeyGenParameterSpec.Builder(
                alias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build(),
        )
        return kg.generateKey()
    }

    @Synchronized
    fun encrypt(plain: String?, alias: String = DEFAULT_ALIAS): String {
        if (plain.isNullOrEmpty()) return ""
        return runCatching {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey(alias))
            val iv = cipher.iv
            val ct = cipher.doFinal(plain.toByteArray(StandardCharsets.UTF_8))
            Base64.encodeToString(iv + ct, Base64.NO_WRAP)
        }.getOrDefault("")
    }

    @Synchronized
    fun decrypt(stored: String?, alias: String = DEFAULT_ALIAS): String {
        if (stored.isNullOrEmpty()) return ""
        return runCatching {
            val raw = Base64.decode(stored, Base64.DEFAULT)
            if (raw.size <= IV_LEN) return ""
            val iv = raw.copyOfRange(0, IV_LEN)
            val ct = raw.copyOfRange(IV_LEN, raw.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(alias), GCMParameterSpec(TAG_LEN_BITS, iv))
            String(cipher.doFinal(ct), StandardCharsets.UTF_8)
        }.getOrDefault("")
    }
}
