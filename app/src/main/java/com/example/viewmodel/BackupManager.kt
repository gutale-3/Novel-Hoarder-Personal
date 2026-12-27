package com.example.viewmodel

import android.content.Context
import android.net.Uri
import com.example.data.repository.NovelRepository
import com.example.util.BackupRestoreManager
import com.example.util.StorageMaintenanceManager
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.File

/** Backups, restores and storage clean-up for Settings. Backups and restores always run to the end once started. */
class BackupManager(
    private val context: Context,
    private val repository: NovelRepository,
    private val settings: SettingsManager
) {
    suspend fun exportMetadata(): String = settings.exportLibraryMetadataJson(repository)
    suspend fun importMetadata(json: String): Int = withContext(NonCancellable) {
        BackupRestoreManager.withUndo(context, repository, { true }) { settings.importLibraryMetadataJson(repository, json) }
    }

    suspend fun saveFullBackup(to: Uri): Result<Int> =
        withContext(NonCancellable) { BackupRestoreManager.createFullBackupZip(context, repository, to) }

    suspend fun restoreFullBackup(from: Uri): Result<Int> =
        undoable { BackupRestoreManager.restoreFullBackupZip(context, repository, from) }

    suspend fun saveSnapshot(): Result<File> =
        withContext(NonCancellable) { BackupRestoreManager.createLocalAutoBackup(context, repository) }

    suspend fun restoreSnapshot(file: File): Result<Int> =
        undoable { BackupRestoreManager.restoreLocalBackup(context, repository, file) }

    private suspend fun undoable(restore: suspend () -> Result<Int>): Result<Int> =
        withContext(NonCancellable) { BackupRestoreManager.withUndo(context, repository, { it.isSuccess }, restore) }

    fun undoableRestoreAt(): Long? = BackupRestoreManager.undoableRestoreAt(context)
    suspend fun undoLastRestore(): Result<Int> =
        withContext(NonCancellable) { BackupRestoreManager.undoLastRestore(context, repository) }

    suspend fun pruneReadChapters(): Int = repository.pruneOldReadChapters(settings.keepLastReadChaptersCount)
    suspend fun storageBreakdown() = StorageMaintenanceManager.computeStorageBreakdown(context, repository)
    suspend fun cleanOrphanedCovers(): Int = StorageMaintenanceManager.cleanOrphanedCovers(context, repository)
}
