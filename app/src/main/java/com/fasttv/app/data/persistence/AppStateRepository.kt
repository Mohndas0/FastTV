package com.fasttv.app.data.persistence

import com.fasttv.app.data.model.AppSettings
import com.fasttv.app.data.model.DownloadStatus
import com.fasttv.app.data.model.DownloadTaskRecord
import com.fasttv.app.data.model.MediaItem
import com.fasttv.app.data.model.TransferRecord
import com.fasttv.app.data.model.TransferStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.builtins.ListSerializer
import java.io.File

class AppStateRepository(
    stateDir: File,
    defaultDeviceName: String = "Fast TV"
) {
    private val settingsStore = AtomicJsonStore(
        file = File(stateDir, "settings.json"),
        serializer = AppSettings.serializer(),
        defaultValue = AppSettings(deviceName = defaultDeviceName)
    )
    private val downloadsStore = AtomicJsonStore(
        file = File(stateDir, "downloads.json"),
        serializer = ListSerializer(DownloadTaskRecord.serializer()),
        defaultValue = emptyList()
    )
    private val transfersStore = AtomicJsonStore(
        file = File(stateDir, "transfers.json"),
        serializer = ListSerializer(TransferRecord.serializer()),
        defaultValue = emptyList()
    )
    private val libraryStore = AtomicJsonStore(
        file = File(stateDir, "library.json"),
        serializer = ListSerializer(MediaItem.serializer()),
        defaultValue = emptyList()
    )

    private val _settings = MutableStateFlow(sanitizeSettings(settingsStore.readBlocking()))
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    private val _downloads = MutableStateFlow(recoverDownloads(downloadsStore.readBlocking()))
    val downloads: StateFlow<List<DownloadTaskRecord>> = _downloads.asStateFlow()

    private val _transfers = MutableStateFlow(recoverTransfers(transfersStore.readBlocking()))
    val transfers: StateFlow<List<TransferRecord>> = _transfers.asStateFlow()

    private val _libraryEntries = MutableStateFlow(libraryStore.readBlocking())
    val libraryEntries: StateFlow<List<MediaItem>> = _libraryEntries.asStateFlow()

    private fun recoverDownloads(items: List<DownloadTaskRecord>): List<DownloadTaskRecord> {
        return items.map { task ->
            when (task.status) {
                DownloadStatus.DOWNLOADING, DownloadStatus.MERGING, DownloadStatus.QUEUED ->
                    task.copy(status = DownloadStatus.PAUSED, speedBytesPerSec = 0L)
                else -> task
            }
        }
    }

    private fun recoverTransfers(items: List<TransferRecord>): List<TransferRecord> {
        return items.map { transfer ->
            if (transfer.status == TransferStatus.RECEIVING) {
                transfer.copy(
                    status = TransferStatus.FAILED,
                    speedBytesPerSec = 0L,
                    savedPath = null,
                    savedContentUri = null,
                    error = "انقطع الاتصال أثناء النقل"
                )
            } else {
                transfer
            }
        }
    }

    private fun sanitizeSettings(s: AppSettings): AppSettings = s.copy(
        subdlApiKey = s.subdlApiKey.trim(),
        openSubtitlesApiKey = s.openSubtitlesApiKey.trim(),
        openSubtitlesBridgeUrl = AppSettings.normalizeBridgeUrl(s.openSubtitlesBridgeUrl),
        geminiApiKey = s.geminiApiKey.trim(),
        geminiModel = s.geminiModel.trim().ifBlank { "gemini-2.5-flash" },
        githubToken = s.githubToken.trim(),
        preferredStreamPlayerPackage = s.preferredStreamPlayerPackage?.trim()?.takeIf { it.isNotEmpty() }
    )

    suspend fun updateSettings(transform: (AppSettings) -> AppSettings): AppSettings {
        val updated = sanitizeSettings(transform(_settings.value))
        _settings.value = updated
        settingsStore.write(updated)
        return updated
    }

    suspend fun upsertDownload(record: DownloadTaskRecord, persist: Boolean = true) {
        val current = _downloads.value.toMutableList()
        val idx = current.indexOfFirst { it.id == record.id }
        if (idx >= 0) {
            current[idx] = record
        } else {
            current.add(0, record)
        }
        val trimmed = current.take(MAX_HISTORY_ITEMS)
        _downloads.value = trimmed
        if (persist) {
            downloadsStore.write(trimmed)
        }
    }

    suspend fun removeDownload(id: String) {
        val updated = _downloads.value.filterNot { it.id == id }
        _downloads.value = updated
        downloadsStore.write(updated)
    }

    suspend fun upsertTransfer(record: TransferRecord, persist: Boolean = true) {
        val sanitized = if (record.status != TransferStatus.COMPLETED) {
            record.copy(savedPath = null, savedContentUri = null)
        } else {
            record
        }
        val current = _transfers.value.toMutableList()
        val idx = current.indexOfFirst { it.id == sanitized.id }
        if (idx >= 0) {
            current[idx] = sanitized
        } else {
            current.add(0, sanitized)
        }
        val trimmed = current.take(MAX_HISTORY_ITEMS)
        _transfers.value = trimmed
        if (persist) {
            transfersStore.write(trimmed)
        }
    }

    suspend fun clearCompletedTransfers() {
        val updated = _transfers.value.filter { it.status == TransferStatus.RECEIVING }
        _transfers.value = updated
        transfersStore.write(updated)
    }

    /**
     * Upserts a finalized library item, replacing any older entry with the same contentUri,
     * path, or display name (when replacing a previously uploaded file) so there is never
     * a dead or duplicate entry.
     */
    suspend fun upsertLibraryItem(item: MediaItem, replacedName: String? = null) {
        val normalizedPath = item.path.replace('\\', '/')
        val replacedLower = replacedName?.trim()?.lowercase()
        val itemNameLower = item.name.trim().lowercase()
        val filtered = _libraryEntries.value.filterNot { existing ->
            val sameUri = !item.contentUri.isNullOrBlank() && existing.contentUri == item.contentUri
            val samePath = normalizedPath.isNotBlank() && existing.path.replace('\\', '/') == normalizedPath
            val sameName = existing.name.trim().lowercase() == itemNameLower &&
                sameParentDir(existing.path, item.path)
            val matchesReplaced = replacedLower != null &&
                existing.name.trim().lowercase() == replacedLower &&
                sameParentDir(existing.path, item.path)
            sameUri || samePath || sameName || matchesReplaced
        }
        val updated = (listOf(item) + filtered).take(MAX_LIBRARY_ITEMS)
        _libraryEntries.value = updated
        libraryStore.write(updated)
    }

    suspend fun attachSubtitleToLibraryItem(
        videoNameOrPath: String,
        subtitlePath: String?,
        subtitleContentUri: String?
    ) {
        val needleLower = videoNameOrPath.trim().lowercase()
        val needleFileName = File(videoNameOrPath).name.trim().lowercase()
        var changed = false
        val updated = _libraryEntries.value.map { entry ->
            val matches = entry.path.equals(videoNameOrPath, ignoreCase = true) ||
                entry.contentUri == videoNameOrPath ||
                entry.name.trim().lowercase() == needleLower ||
                entry.name.trim().lowercase() == needleFileName
            if (matches) {
                changed = true
                entry.copy(
                    subtitlePath = subtitlePath ?: entry.subtitlePath,
                    subtitleContentUri = subtitleContentUri ?: entry.subtitleContentUri
                )
            } else {
                entry
            }
        }
        if (changed) {
            _libraryEntries.value = updated
            libraryStore.write(updated)
        }
    }

    suspend fun removeLibraryItem(pathOrContentUri: String) {
        val norm = pathOrContentUri.replace('\\', '/')
        val updated = _libraryEntries.value.filterNot { entry ->
            entry.contentUri == pathOrContentUri || entry.path.replace('\\', '/') == norm
        }
        if (updated.size != _libraryEntries.value.size) {
            _libraryEntries.value = updated
            libraryStore.write(updated)
        }
    }

    suspend fun pruneMissingLibraryItems(existsCheck: (MediaItem) -> Boolean) {
        val current = _libraryEntries.value
        val kept = current.filter(existsCheck)
        if (kept.size != current.size) {
            _libraryEntries.value = kept
            libraryStore.write(kept)
        }
    }

    fun findLibraryItemByName(name: String): MediaItem? {
        val target = name.trim().lowercase()
        return _libraryEntries.value.firstOrNull { it.name.trim().lowercase() == target }
    }

    fun getDownload(id: String): DownloadTaskRecord? =
        _downloads.value.firstOrNull { it.id == id }

    private fun sameParentDir(pathA: String, pathB: String): Boolean {
        val parentA = File(pathA).parent?.replace('\\', '/')?.trimEnd('/')?.lowercase().orEmpty()
        val parentB = File(pathB).parent?.replace('\\', '/')?.trimEnd('/')?.lowercase().orEmpty()
        return parentA == parentB
    }

    companion object {
        private const val MAX_HISTORY_ITEMS = 100
        private const val MAX_LIBRARY_ITEMS = 500
    }
}
