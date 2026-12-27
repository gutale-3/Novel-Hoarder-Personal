package com.example.viewmodel

import android.app.Application
import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.runtime.*
import com.example.util.EpubImporter
import kotlinx.coroutines.*

/** Held by the activity view model, so rotating the library does not cancel the import. */
class BatchImport(private val app: Application) {
    var progress by mutableStateOf<String?>(null)
        private set
    var report by mutableStateOf<String?>(null)
        private set
    var failed by mutableStateOf<List<Uri>>(emptyList())
        private set

    fun dismiss() {
        report = null
        failed = emptyList()
    }

    private fun label(uri: Uri): String = runCatching {
        app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
    }.getOrNull() ?: uri.lastPathSegment ?: "Unknown file"

    fun run(scope: CoroutineScope, novels: NovelDataManager, uris: List<Uri>) {
        if (progress != null || uris.isEmpty()) return
        dismiss()
        progress = "Starting import…"
        scope.launch {
            val errors = mutableListOf<Uri>()
            val details = mutableListOf<String>()
            try {
                uris.forEachIndexed { i, uri ->
                    progress = "Importing file ${i + 1} of ${uris.size}"
                    try {
                        withContext(Dispatchers.IO) {
                            val result = requireNotNull(EpubImporter.import(app, uri)) { "Unreadable book" }
                            val book = EpubImporter.saveCoverAndBuildBook(app, result.book, result.coverBytes)
                            novels.addNovel(book, result.chapters)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        errors.add(uri)
                        val name = withContext(Dispatchers.IO) { label(uri) }
                        details.add("$name — ${e.message}")
                    }
                }
                failed = errors
                report = (listOf("${uris.size - errors.size} imported, ${errors.size} failed") + details).joinToString("\n")
            } finally { progress = null }
        }
    }
}
