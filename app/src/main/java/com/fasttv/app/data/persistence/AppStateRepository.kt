package com.fasttv.app.data.persistence

import com.fasttv.app.data.model.AppSettings
import com.fasttv.app.data.model.DownloadStatus
import com.fasttv.app.data.model.DownloadTaskRecord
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

    private val _settings = MutableStateFlow(sanitizeSettings(settingsStore.readBlocking()))
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    private val _downloads = MutableStateFlow(recoverDownloads(downloadsStore.readBlocking()))
    val downloads: StateFlow<List<DownloadTaskRecord>> = _downloads.asStateFlow()

    private val _transfers = MutableStateFlow(recoverTransfers(transfersStore.readBlocking()))
    val transfers: StateFlow<List<TransferRecord>> = _transfers.asStateFlow()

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
        val current = _transfers.value.toMutableList()
        val idx = current.indexOfFirst { it.id == record.id }
        if (idx >= 0) {
            current[idx] = record
        } else {
            current.add(0, record)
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

    fun getDownload(id: String): DownloadTaskRecord? =
        _downloads.value.firstOrNull { it.id == id }

    companion object {
        private const val MAX_HISTORY_ITEMS = 100
    }
}
