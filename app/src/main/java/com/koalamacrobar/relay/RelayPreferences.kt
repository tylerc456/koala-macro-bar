package com.koalamacrobar.relay

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Relay settings. Toggle + URL are plain preferences; the phone token is
 * AES-GCM encrypted with an AndroidKeyStore key that never leaves the
 * device, so the stored preference value is ciphertext only.
 */
class RelayPreferences(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** Relay-first pad upload. Default OFF: Drive flow unchanged until Tyler opts in. */
    var enabled: Boolean
        get() = prefs.getBoolean(KEY_ENABLED, false)
        set(value) {
            prefs.edit().putBoolean(KEY_ENABLED, value).apply()
        }

    var baseUrl: String
        get() = prefs.getString(KEY_BASE_URL, RelayConfig.DEFAULT_URL) ?: RelayConfig.DEFAULT_URL
        set(value) {
            prefs.edit().putString(KEY_BASE_URL, value.trim().trimEnd('/')).apply()
        }

    val hasToken: Boolean
        get() = !prefs.getString(KEY_TOKEN_CIPHERTEXT, null).isNullOrBlank()

    fun saveToken(token: String) {
        val trimmed = token.trim()
        if (trimmed.isEmpty()) {
            clearToken()
            return
        }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val ciphertext = cipher.doFinal(trimmed.toByteArray(Charsets.UTF_8))
        prefs.edit()
            .putString(KEY_TOKEN_CIPHERTEXT, Base64.encodeToString(ciphertext, Base64.NO_WRAP))
            .putString(KEY_TOKEN_IV, Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
            .apply()
    }

    fun loadToken(): String? {
        val ciphertextB64 = prefs.getString(KEY_TOKEN_CIPHERTEXT, null) ?: return null
        val ivB64 = prefs.getString(KEY_TOKEN_IV, null) ?: return null
        return runCatching {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(
                Cipher.DECRYPT_MODE,
                getOrCreateKey(),
                GCMParameterSpec(GCM_TAG_BITS, Base64.decode(ivB64, Base64.NO_WRAP))
            )
            String(
                cipher.doFinal(Base64.decode(ciphertextB64, Base64.NO_WRAP)),
                Charsets.UTF_8
            )
        }.getOrNull()
    }

    fun clearToken() {
        prefs.edit().remove(KEY_TOKEN_CIPHERTEXT).remove(KEY_TOKEN_IV).apply()
    }

    /** Config only when enabled and fully usable; null means use Drive. */
    fun activeConfig(): RelayConfig? {
        if (!enabled) return null
        val token = loadToken() ?: return null
        val config = RelayConfig(baseUrl = baseUrl, phoneToken = token)
        return config.takeIf { it.isUsable }
    }

    private fun getOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let {
            return it.secretKey
        }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return generator.generateKey()
    }

    companion object {
        private const val PREFS_NAME = "koala_relay_prefs"
        private const val KEY_ENABLED = "relay_enabled"
        private const val KEY_BASE_URL = "relay_base_url"
        private const val KEY_TOKEN_CIPHERTEXT = "relay_token_ciphertext"
        private const val KEY_TOKEN_IV = "relay_token_iv"
        private const val KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "koala_relay_phone_token"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_BITS = 128
    }
}
