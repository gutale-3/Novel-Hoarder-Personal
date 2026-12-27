package com.example.data.ai

import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal object LocalApiKey {
    private const val ALIAS = "inkvault.gemini"
    private const val SLOT = "gemini_key_protected"
    private const val LEGACY = "gemini_api_key"

    @Synchronized private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        return generator.generateKey()
    }

    fun save(prefs: SharedPreferences, text: String) {
        val editor = prefs.edit().remove(LEGACY).remove(SLOT)
        if (text.isNotBlank()) {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key())
            editor.putString(SLOT, Base64.encodeToString(cipher.iv + cipher.doFinal(text.trim().toByteArray()), Base64.NO_WRAP))
        }
        editor.apply()
    }

    fun read(prefs: SharedPreferences): String = runCatching {
        if (prefs.contains(LEGACY)) save(prefs, prefs.getString(LEGACY, "").orEmpty())
        val data = Base64.decode(prefs.getString(SLOT, null) ?: return "", Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, data, 0, 12))
        String(cipher.doFinal(data, 12, data.size - 12), Charsets.UTF_8)
    }.getOrDefault("")
}
