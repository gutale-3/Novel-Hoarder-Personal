package com.example.util

/** Finds the web link in text shared from a browser, which often puts the page's title before it. */
object SharedLink {
    private val LINK = Regex("https?://[^\\s<>\"]+", RegexOption.IGNORE_CASE)

    fun find(text: String?): String? = text?.let { LINK.find(it) }?.value?.trimEnd('.', ',', ')', ']', '!', ';', '\'')
}
