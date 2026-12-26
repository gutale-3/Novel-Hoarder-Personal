package com.example.util

import android.content.Context
import android.net.Uri
import com.example.data.local.BookEntity
import com.example.data.local.ChapterEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction


internal object TxtBookImporter {
    // =========================================================================
    // TXT IMPORTER
    // =========================================================================

    suspend fun importTxtInternal(
        context: Context,
        uri: Uri,
        onProgress: (ImportProgress) -> Unit
    ): ImportResult? = withContext(Dispatchers.IO) {
        val warnings = mutableListOf<String>()
        val contentResolver = context.contentResolver

        var filenameTitle = "Imported Book"
        context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val nameIdx = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
            if (nameIdx != -1 && cursor.moveToFirst()) {
                val name = cursor.getString(nameIdx)
                filenameTitle = name.replace(Regex("(?i)\\.txt$"), "")
            }
        }

        val rawBytes = try {
            contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return@withContext null
        } catch (e: Exception) {
            return@withContext null
        }

        if (rawBytes.size < 50) return@withContext null

        // Encoding Detection: BOM check -> Strict UTF-8 -> windows-1252
        val textContent = decodeTextBytes(rawBytes)

        // Chapter Patterns (anchored at START OF LINE, multiline, case-insensitive)
        val patterns = listOf(
            Regex("(?m)^\\s*chapter\\s+\\d+", RegexOption.IGNORE_CASE),
            Regex("(?m)^\\s*chapter\\s+[ivxlcdm]+\\b", RegexOption.IGNORE_CASE),
            Regex("(?m)^\\s*第\\s*[0-9一二三四五六七八九十百千]+\\s*[章回节]"),
            Regex("(?m)^\\s*\\d+\\s*[.、]\\s*\\S"),
            Regex("(?m)^\\s*(part|book|volume)\\s+\\d+", RegexOption.IGNORE_CASE)
        )

        var bestPattern: Regex? = null
        var bestMatches: List<MatchResult> = emptyList()

        for (pattern in patterns) {
            val matches = pattern.findAll(textContent).toList()
            if (matches.size >= 3) {
                // Check match spacing (no two matches closer than 500 characters)
                var wellSpaced = true
                for (i in 0 until matches.size - 1) {
                    if (matches[i + 1].range.first - matches[i].range.first < 500) {
                        wellSpaced = false
                        break
                    }
                }
                if (wellSpaced && matches.size > bestMatches.size) {
                    bestMatches = matches
                    bestPattern = pattern
                }
            }
        }

        val bookId = "txt_${System.currentTimeMillis()}"
        val chapters = mutableListOf<ChapterEntity>()

        if (bestPattern != null && bestMatches.isNotEmpty()) {
            for (i in bestMatches.indices) {
                val currentMatch = bestMatches[i]
                val start = currentMatch.range.first
                val end = if (i + 1 < bestMatches.size) bestMatches[i + 1].range.first else textContent.length

                val lineEnd = textContent.indexOf('\n', start)
                val fullHeadingLine = if (lineEnd != -1 && lineEnd < end) {
                    textContent.substring(start, lineEnd).trim()
                } else {
                    currentMatch.value.trim()
                }

                val rawBlock = textContent.substring(start, end).trim()
                val cleanBlock = formatTxtParagraphs(rawBlock)
                val chNum = i + 1

                if (cleanBlock.length > 30) {
                    chapters.add(
                        ChapterEntity(
                            id = "${bookId}_ch_$chNum",
                            bookId = bookId,
                            chapterId = "ch_$chNum",
                            chapterNumber = chNum,
                            title = fullHeadingLine,
                            url = "local://$bookId/ch/$chNum",
                            content = cleanBlock,
                            hash = EpubImporter.md5(cleanBlock)
                        )
                    )
                }
            }
        } else {
            // Fallback: splitIntoParts
            warnings.add("No chapter markers found. Split into parts.")
            val parts = splitIntoParts(textContent, targetChars = 12000)

            for ((idx, part) in parts.withIndex()) {
                val chNum = idx + 1
                val cleanBlock = formatTxtParagraphs(part)
                chapters.add(
                    ChapterEntity(
                        id = "${bookId}_ch_$chNum",
                        bookId = bookId,
                        chapterId = "ch_$chNum",
                        chapterNumber = chNum,
                        title = "Part $chNum",
                        url = "local://$bookId/ch/$chNum",
                        content = cleanBlock,
                        hash = EpubImporter.md5(cleanBlock)
                    )
                )
            }
        }

        if (chapters.isEmpty()) return@withContext null

        val book = BookEntity(
            id = bookId,
            title = filenameTitle,
            author = "Unknown Author",
            synopsis = "Imported offline from local text file.",
            coverUrl = null,
            coverLocalPath = null,
            totalChapters = chapters.size,
            url = "local://$bookId",
            lastReadChapterId = chapters.first().id
        )

        ImportResult(
            book = book,
            chapters = chapters,
            coverBytes = null,
            warnings = warnings
        )
    }

    /**
     * Splits text into readable parts when no chapter markers exist. Cuts on a blank line near the
     * target size, never mid-sentence — the previous chunked() call split words in half.
     */
    fun splitIntoParts(text: String, targetChars: Int = 12000): List<String> {
        val result = mutableListOf<String>()
        var cursor = 0
        val len = text.length

        while (cursor < len) {
            if (len - cursor <= targetChars + 2000) {
                result.add(text.substring(cursor).trim())
                break
            }

            val target = cursor + targetChars
            val windowStart = (target - 2000).coerceAtLeast(cursor)
            val windowEnd = (target + 2000).coerceAtMost(len)
            val windowText = text.substring(windowStart, windowEnd)

            var cutOffset = -1

            // Look for blank line in window
            val blankLineIdx = windowText.indexOf("\n\n")
            if (blankLineIdx != -1) {
                cutOffset = windowStart + blankLineIdx
            } else {
                // Sentence end
                val sentenceRegex = Regex("[.!?。！？]\\s+")
                val matches = sentenceRegex.findAll(windowText).toList()
                if (matches.isNotEmpty()) {
                    cutOffset = windowStart + matches.last().range.last + 1
                }
            }

            if (cutOffset <= cursor) {
                cutOffset = target.coerceAtMost(len)
            }

            val part = text.substring(cursor, cutOffset).trim()
            if (part.isNotEmpty()) {
                result.add(part)
            }
            cursor = cutOffset
        }

        return result
    }


    private fun decodeTextBytes(bytes: ByteArray): String {
        // Check BOM
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) {
            return String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
            return String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
            return String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
        }

        // Try strict UTF-8
        try {
            val decoder = java.nio.charset.StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            val byteBuffer = java.nio.ByteBuffer.wrap(bytes)
            val charBuffer = java.nio.CharBuffer.allocate(bytes.size * 2 + 10)
            val result = decoder.decode(byteBuffer, charBuffer, true)
            if (result.isError) {
                throw java.nio.charset.CharacterCodingException()
            }
            val flushResult = decoder.flush(charBuffer)
            if (flushResult.isError) {
                throw java.nio.charset.CharacterCodingException()
            }
            charBuffer.flip()
            return charBuffer.toString()
        } catch (e: Exception) {
            // Fall back to windows-1252
            return String(bytes, Charset.forName("windows-1252"))
        }
    }

    private fun formatTxtParagraphs(raw: String): String {
        val blocks = raw.split(Regex("\n\\s*\n"))
        return blocks.map { block ->
            // Rejoin soft-wrapped single newlines inside paragraph
            block.split("\n")
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .joinToString(" ")
        }.filter { it.isNotEmpty() }
            .joinToString("\n\n")
    }

}
