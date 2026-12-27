package com.example.data.sync

import android.util.Base64
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Everything the cloud sync needs is derived from the username and password, on the phone:
 *  - [space]: which mailbox on the server (a fingerprint of the username)
 *  - [token]: proves to the server that this phone knows the password
 *  - [key]: encrypts everything before it leaves the phone (AES-256-GCM)
 * The password itself is never stored or sent.
 */
class SyncCrypto private constructor(val space: String, val token: String, private val key: ByteArray) {

    /**
     * Compressed first, which makes lists and chapter text several times smaller. App versions before
     * 132 can't decrypt a file that starts with [COMPRESSED]: they stop with an error and overwrite nothing.
     */
    fun encrypt(plain: String): String {
        val packed = java.io.ByteArrayOutputStream().also { out ->
            java.util.zip.GZIPOutputStream(out).use { it.write(plain.toByteArray(Charsets.UTF_8)) }
        }.toByteArray()
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        return COMPRESSED + Base64.encodeToString(iv + cipher.doFinal(packed), Base64.NO_WRAP)
    }

    fun decrypt(encoded: String): String {
        val all = Base64.decode(encoded.removePrefix(COMPRESSED), Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, all, 0, 12))
        val plain = cipher.doFinal(all, 12, all.size - 12)
        if (!encoded.startsWith(COMPRESSED)) return String(plain, Charsets.UTF_8)
        return java.util.zip.GZIPInputStream(plain.inputStream()).use { String(it.readBytes(), Charsets.UTF_8) }
    }

    /** Saved in app-private storage so the password needn't be typed again. */
    fun export(): String = listOf(space, token, Base64.encodeToString(key, Base64.NO_WRAP)).joinToString("|")

    companion object {
        private const val COMPRESSED = "z1."
        private const val ITERATIONS = 120_000

        private const val ACCOUNT_ITERATIONS = 300_000
        private const val ACCOUNT_SALT = "inkvault-account-v1|"
        private val USERNAME = Regex("[a-z0-9._-]{3,30}")

        private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
        private fun derive(password: String, salt: String, iterations: Int, bits: Int): ByteArray =
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                .generateSecret(PBEKeySpec(password.trim().toCharArray(), salt.toByteArray(), iterations, bits)).encoded

        /** "Admin " and "admin" are the same person. */
        fun cleanUsername(username: String): String = username.trim().lowercase(java.util.Locale.ROOT)

        /** What is wrong with [username], or null when it can be used. */
        fun usernameProblem(username: String): String? =
            if (USERNAME.matches(cleanUsername(username))) null
            else "Usernames are 3 to 30 letters, numbers, dots, dashes or underscores"

        fun passwordProblem(password: String): String? =
            if (password.trim().length >= 8) null else "The password needs at least 8 characters"

        /**
         * The mailbox depends on the username only, so the server can tell a wrong password from a new
         * account. The password never leaves the phone and the server can't read what it stores.
         */
        fun fromAccount(username: String, password: String): SyncCrypto {
            val name = cleanUsername(username)
            val bytes = derive(password, ACCOUNT_SALT + name, ACCOUNT_ITERATIONS, 384)
            val mailbox = java.security.MessageDigest.getInstance("SHA-256").digest((ACCOUNT_SALT + name).toByteArray())
            return SyncCrypto(
                space = hex(mailbox.copyOf(16)),
                token = hex(bytes.copyOfRange(32, 48)),
                key = bytes.copyOfRange(0, 32)
            )
        }

        /** Phones set up before usernames: everything, the mailbox too, comes from the password. */
        fun fromPassword(password: String): SyncCrypto {
            val bytes = derive(password, "inkvault-sync-v1", ITERATIONS, 512)
            return SyncCrypto(
                space = hex(bytes.copyOfRange(32, 48)),
                token = hex(bytes.copyOfRange(48, 64)),
                key = bytes.copyOfRange(0, 32)
            )
        }

        fun import(saved: String?): SyncCrypto? = runCatching {
            val (s, t, k) = saved!!.split("|")
            SyncCrypto(s, t, Base64.decode(k, Base64.NO_WRAP))
        }.getOrNull()
    }
}
