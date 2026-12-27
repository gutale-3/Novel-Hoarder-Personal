package com.example.data.sync

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** The Inkvault sync service: encrypted named blobs in the account's mailbox. */
class CloudStore(private val baseUrl: String, private val crypto: SyncCrypto) {

    class WrongPasswordException : Exception("Wrong password")
    class SpaceLockedException(val spaceId: String) : Exception(
        "This sync server is locked and doesn't know this account (ID $spaceId). Sign in with a username, or create an account."
    )
    class RateLimitException(val retryAfterSeconds: Int) : java.io.IOException(
        "Sync server rate limit reached (429) — will resume automatically in ${retryAfterSeconds}s"
    )

    private fun forbiddenException(c: HttpURLConnection): Exception {
        val body = runCatching { c.errorStream?.bufferedReader()?.use { it.readText() } }.getOrNull().orEmpty().trim()
        return if (body.equals("forbidden", ignoreCase = true) || body.contains("not allowed", ignoreCase = true)) {
            SpaceLockedException(crypto.space)
        } else {
            WrongPasswordException()
        }
    }

    private fun rateLimitException(c: HttpURLConnection): RateLimitException {
        val retryAfter = c.getHeaderField("Retry-After")?.trim()?.toIntOrNull()?.coerceIn(1, 300) ?: 60
        return RateLimitException(retryAfter)
    }

    private fun open(name: String, method: String): HttpURLConnection =
        (URL("${baseUrl.trimEnd('/')}/v1/${crypto.space}/$name").openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 15_000
            readTimeout = 30_000
            setRequestProperty("X-Sync-Token", crypto.token)
        }

    /** Checks the username and password, or with [create] registers them. Throws with a message for the person. */
    fun signIn(create: Boolean) {
        val c = (URL("${baseUrl.trimEnd('/')}/v1/${crypto.space}").openConnection() as HttpURLConnection).apply {
            requestMethod = if (create) "PUT" else "GET"
            connectTimeout = 15_000
            readTimeout = 30_000
            setRequestProperty("X-Sync-Token", crypto.token)
            if (create) { doOutput = true; setFixedLengthStreamingMode(0) }
        }
        try {
            if (create) c.outputStream.close()
            when (c.responseCode) {
                201, 204 -> {}
                403 -> throw WrongPasswordException()
                404 -> throw java.io.IOException("There is no account with that username. Check the spelling. If you just created it, wait a minute and try again.")
                409 -> throw java.io.IOException("That username is taken. If it is yours, sign in instead.")
                429 -> throw java.io.IOException("The server is busy with this phone's uploads, or there were too many tries. Wait a minute, then try again.")
                507 -> throw java.io.IOException("This sync server has no room for more accounts.")
                405 -> throw java.io.IOException("This sync server is too old for usernames and needs updating.")
                else -> throw java.io.IOException("Sync service answered ${c.responseCode}")
            }
        } finally { c.disconnect() }
    }

    /** The decrypted text, or null when nothing is stored under [name] yet. */
    fun read(name: String): String? {
        val c = open(name, "GET")
        try {
            return when (c.responseCode) {
                200 -> crypto.decrypt(c.inputStream.bufferedReader().use { it.readText() })
                404 -> null
                403 -> throw forbiddenException(c)
                429 -> throw rateLimitException(c)
                else -> throw java.io.IOException("Sync service answered ${c.responseCode}")
            }
        } finally { c.disconnect() }
    }

    fun write(name: String, text: String) {
        val c = open(name, "PUT")
        try {
            c.doOutput = true
            c.setRequestProperty("Content-Type", "text/plain; charset=utf-8")
            c.outputStream.use { it.write(crypto.encrypt(text).toByteArray(Charsets.UTF_8)) }
            when (c.responseCode) {
                in 200..299 -> {}
                403 -> throw forbiddenException(c)
                429 -> throw rateLimitException(c)
                413 -> {
                    val detail = runCatching { c.errorStream?.bufferedReader()?.use { it.readText() } }.getOrNull().orEmpty()
                    throw java.io.IOException(detail.ifBlank { "Cloud storage limit reached (413)" })
                }
                else -> throw java.io.IOException("Sync service answered ${c.responseCode}")
            }
        } finally { c.disconnect() }
    }

    /**
     * Deletes a single blob from this cloud space.
     * Returns true if deleted (HTTP 204), false if the server is older than Build 119 (HTTP 404/405).
     */
    fun deleteFile(name: String): Boolean {
        val c = open(name, "DELETE")
        return try {
            when (c.responseCode) {
                204 -> true
                403 -> throw forbiddenException(c)
                429 -> throw rateLimitException(c)
                404, 405 -> false
                else -> false
            }
        } finally { c.disconnect() }
    }

    /**
     * Deleting one (non-existent) file is answered with 204 by servers that also know the legacy-only
     * cleanup, and with 405 by every older one. Harmless on both.
     */
    private fun supportsSingleFileDelete(): Boolean = deleteFile("text_capability_check.json")

    /**
     * Deletes orphaned pre-118 chapter bundles (`text_<hash16>_<n>_<i>.json`) from the cloud space
     * so they don't consume the 250 MB / 2,500-key quota after migrating to v2 indexed bundles.
     * Returns the number of legacy files removed, or -1 if the server doesn't support cleanup yet.
     */
    fun deleteLegacyTextFiles(): Int {
        // A server older than Build 119 ignores "?legacyText=1" and deletes the WHOLE space, so ask first.
        if (!supportsSingleFileDelete()) return -1
        var totalDeleted = 0
        for (batch in 1..200) {
            val c = (URL("${baseUrl.trimEnd('/')}/v1/${crypto.space}?legacyText=1").openConnection() as HttpURLConnection).apply {
                requestMethod = "DELETE"
                connectTimeout = 15_000
                readTimeout = 30_000
                setRequestProperty("X-Sync-Token", crypto.token)
            }
            try {
                when (val code = c.responseCode) {
                    204 -> return totalDeleted
                    in 200..299 -> {
                        val body = runCatching { c.inputStream.bufferedReader().use { it.readText() } }.getOrDefault("")
                        if (body.isBlank()) return totalDeleted
                        val json = runCatching { JSONObject(body) }.getOrNull() ?: return totalDeleted
                        totalDeleted += json.optInt("deleted", 0)
                        if (json.optBoolean("complete", true)) return totalDeleted
                    }
                    403 -> throw forbiddenException(c)
                    404, 405 -> return -1
                    429 -> throw rateLimitException(c)
                    else -> throw java.io.IOException("Sync service answered $code during legacy cleanup")
                }
            } finally { c.disconnect() }
        }
        return totalDeleted
    }

    /**
     * Deletes all synced blobs in this password's cloud space.
     * Supports paginated deletion (HTTP 200 {"complete":false}) so large libraries (2,800+ files)
     * finish cleanly within Cloudflare Workers' per-request subrequest limits.
     */
    fun deleteSpace() {
        var totalDeleted = 0
        for (batch in 1..500) {
            val c = (URL("${baseUrl.trimEnd('/')}/v1/${crypto.space}").openConnection() as HttpURLConnection).apply {
                requestMethod = "DELETE"
                connectTimeout = 15_000
                readTimeout = 30_000
                setRequestProperty("X-Sync-Token", crypto.token)
            }
            try {
                when (val code = c.responseCode) {
                    204 -> return
                    in 200..299 -> {
                        val body = runCatching { c.inputStream.bufferedReader().use { it.readText() } }.getOrDefault("")
                        if (body.isBlank()) return
                        val json = runCatching { JSONObject(body) }.getOrNull() ?: return
                        totalDeleted += json.optInt("deleted", 0)
                        if (json.optBoolean("complete", true)) return
                    }
                    403 -> throw forbiddenException(c)
                    404, 405 -> throw java.io.IOException("Sync server does not support cloud deletion yet — update and deploy sync-server first")
                    429 -> throw java.io.IOException(
                        if (totalDeleted > 0) "Deleted $totalDeleted files so far; server rate or daily limit reached — tap Delete cloud data again later to finish."
                        else "Server rate or daily limit reached — try again later."
                    )
                    else -> throw java.io.IOException(
                        if (totalDeleted > 0) "Deleted $totalDeleted files, then sync service answered $code — tap again to finish."
                        else "Sync service answered $code"
                    )
                }
            } finally { c.disconnect() }
        }
        throw java.io.IOException("Deleted $totalDeleted files, more remain — tap Delete cloud data again later to finish.")
    }
}
