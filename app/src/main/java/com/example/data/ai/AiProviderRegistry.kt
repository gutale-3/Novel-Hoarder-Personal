package com.example.data.ai

import android.content.Context

/**
 * Optional lightweight cloud AI through Google Gemini (using the user's own free API key).
 * Used strictly for Novel Summaries and Chapter Recaps; zero on-device model downloads.
 */
class AiProviderRegistry(context: Context) {

    val geminiProvider = GeminiProvider(context)

    val providers: List<AiProvider> = listOf(geminiProvider)

    suspend fun best(): AiProvider = geminiProvider

    fun getProvider(id: String): AiProvider = geminiProvider

    /** Kept for compatibility with existing callers; returns Gemini. */
    suspend fun getActiveProviderForTask(preferredId: String, requiresJson: Boolean): AiProvider = geminiProvider
}
