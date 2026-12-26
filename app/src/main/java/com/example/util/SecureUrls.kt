package com.example.util

import java.net.URL

/**
 * Non-destructive URL security helper.
 *
 * Because Android cleartext HTTP traffic is disabled app-wide for security, legacy `http://` links
 * stored in existing libraries are upgraded to `https://` at request time instead of permanently
 * mutating the stored URLs in the database.
 */
object SecureUrls {
    fun isLegacyRemoteHttp(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val trimmed = url.trim()
        if (!trimmed.startsWith("http://", ignoreCase = true)) return false
        val host = runCatching { URL(trimmed).host.lowercase() }.getOrDefault("")
        return host != "127.0.0.1" && host != "localhost"
    }

    /** Returns `https://...` for remote `http://` links while leaving loopback/https/local URLs unchanged. */
    fun toFetchUrl(url: String): String {
        val trimmed = url.trim()
        if (!isLegacyRemoteHttp(trimmed)) return trimmed
        return "https://" + trimmed.substring(7)
    }

    const val HTTPS_ONLY_EXPLANATION =
        "This site only supports unencrypted http://, which Inkvault blocks to protect your logins and reading data. Sites without HTTPS cannot be loaded."

    const val LEGACY_HTTP_FAILURE_HINT =
        "Could not connect over https://. Check your internet connection — or, if this site only works over unencrypted http://, Inkvault blocks it for your security."

    const val SSL_ERROR_EXPLANATION =
        "Blocked an untrusted or expired HTTPS certificate to protect your privacy."

    /** Nullable convenience for cover URLs passed to Coil AsyncImage. */
    fun toCoverModel(coverUrl: String?): String? =
        coverUrl?.takeIf { it.isNotBlank() }?.let { toFetchUrl(it) }
}
