package com.fasttv.app.ui

import android.app.Application
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.fasttv.app.FastTvApplication
import com.fasttv.app.data.model.AppSettings
import com.fasttv.app.data.model.CleanerFileItem
import com.fasttv.app.data.model.DownloadTaskRecord
import com.fasttv.app.data.model.FolderEntry
import com.fasttv.app.data.model.IncomingVideoBanner
import com.fasttv.app.data.model.MediaItem
import com.fasttv.app.data.model.PendingSubtitlePairRequest
import com.fasttv.app.data.model.StorageVolumeInfo
import com.fasttv.app.data.model.TransferRecord
import com.fasttv.app.di.ServerRuntimeState
import com.fasttv.app.fastlink.FastLinkService
import com.fasttv.app.storage.StorageCleaner
import com.fasttv.app.subtitles.SubtitleProcessor
import com.fasttv.app.util.Formatters
import com.fasttv.app.util.MediaPlayerLauncher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

data class MainUiState(
    val settings: AppSettings = AppSettings(),
    val serverState: ServerRuntimeState = ServerRuntimeState(),
    val volumes: List<StorageVolumeInfo> = emptyList(),
    val library: List<MediaItem> = emptyList(),
    val downloads: List<DownloadTaskRecord> = emptyList(),
    val transfers: List<TransferRecord> = emptyList(),
    val largestFiles: List<CleanerFileItem> = emptyList(),
    val junkFiles: List<CleanerFileItem> = emptyList(),
    val isScanningCleaner: Boolean = false,
    val currentBrowserPath: String = "",
    val browserEntries: List<FolderEntry> = emptyList(),
    val browserCanGoUp: Boolean = false,
    val hasAllFilesAccess: Boolean = false,
    val incomingBanner: IncomingVideoBanner? = null,
    val pendingSubtitlePair: PendingSubtitlePairRequest? = null,
    val availableLocalSubtitles: List<File> = emptyList(),
    val toastMessage: String? = null
)

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application as FastTvApplication
    private val container = app.container
    private val repository = container.repository
    private val storageManager = container.storageManager

    private val _uiState = MutableStateFlow(MainUiState())
    val uiState: StateFlow<MainUiState> = _uiState.asStateFlow()

    init {
        viewModelScope.launch {
            repository.settings.collect { settings ->
                _uiState.update { it.copy(settings = settings) }
                refreshStorageAndLibrary()
            }
        }
        viewModelScope.launch {
            container.serverState.collect { srv ->
                _uiState.update { it.copy(serverState = srv) }
            }
        }
        viewModelScope.launch {
            repository.downloads.collect { dls ->
                _uiState.update { it.copy(downloads = dls) }
            }
        }
        viewModelScope.launch {
            repository.transfers.collect { trs ->
                _uiState.update { it.copy(transfers = trs) }
            }
        }
        viewModelScope.launch {
            container.libraryRefreshSignal.collect {
                refreshStorageAndLibrary()
            }
        }
        viewModelScope.launch {
            container.incomingVideoEvents.collect { banner ->
                _uiState.update { it.copy(incomingBanner = banner) }
                refreshStorageAndLibrary()
            }
        }
        viewModelScope.launch {
            container.subtitlePairEvents.collect { req ->
                refreshStorageAndLibrary()
                _uiState.update { it.copy(pendingSubtitlePair = req) }
            }
        }
        viewModelScope.launch {
            container.toastMessages.collect { msg ->
                showToast(msg)
            }
        }
        refreshStorageAndLibrary()
    }

    fun refreshStorageAndLibrary() {
        viewModelScope.launch(Dispatchers.IO) {
            val configuredPath = repository.settings.value.storagePath
            val volumes = storageManager.getAvailableVolumes()
            val library = storageManager.scanLibrary(configuredPath)
            val allFiles = storageManager.hasAllFilesAccess()
            val activeDir = storageManager.getActiveSaveDir(configuredPath)
            val currentPath = _uiState.value.currentBrowserPath.ifBlank { activeDir.absolutePath }
            _uiState.update {
                it.copy(
                    volumes = volumes,
                    library = library,
                    hasAllFilesAccess = allFiles,
                    currentBrowserPath = currentPath
                )
            }
        }
    }

    fun refreshCleaner() {
        viewModelScope.launch(Dispatchers.IO) {
            _uiState.update { it.copy(isScanningCleaner = true) }
            val activeDir = storageManager.getActiveSaveDir(repository.settings.value.storagePath)
            val roots = storageManager.getCleanerRoots(activeDir)
            val largest = StorageCleaner.scanLargestFiles(roots)
            val junk = StorageCleaner.scanJunkAndArchives(roots)
            val currentPath = _uiState.value.currentBrowserPath.ifBlank { activeDir.absolutePath }
            val browserDir = File(currentPath).takeIf { it.exists() && it.isDirectory } ?: activeDir
            val entries = StorageCleaner.listFolder(browserDir)
            _uiState.update {
                it.copy(
                    largestFiles = largest,
                    junkFiles = junk,
                    currentBrowserPath = browserDir.absolutePath,
                    browserEntries = entries,
                    browserCanGoUp = browserDir.parentFile?.canRead() == true,
                    isScanningCleaner = false
                )
            }
        }
    }

    fun openFolder(path: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val dir = File(path)
            if (!dir.exists() || !dir.isDirectory) return@launch
            val entries = StorageCleaner.listFolder(dir)
            _uiState.update {
                it.copy(
                    currentBrowserPath = dir.absolutePath,
                    browserEntries = entries,
                    browserCanGoUp = dir.parentFile?.canRead() == true
                )
            }
        }
    }

    fun navigateFolderUp() {
        val current = File(_uiState.value.currentBrowserPath)
        val parent = current.parentFile ?: return
        if (parent.canRead()) {
            openFolder(parent.absolutePath)
        }
    }

    fun playVideo(filePath: String) {
        val result = MediaPlayerLauncher.launchVideo(app, File(filePath))
        showToast(result.message)
    }

    fun dismissIncomingBanner() {
        _uiState.update { it.copy(incomingBanner = null) }
    }

    fun loadLocalSubtitlesForPairing() {
        viewModelScope.launch(Dispatchers.IO) {
            val subs = storageManager.findLocalSubtitleFiles(repository.settings.value.storagePath)
            _uiState.update { it.copy(availableLocalSubtitles = subs) }
        }
    }

    fun attachLocalSubtitle(video: MediaItem, subtitleFile: File) {
        viewModelScope.launch(Dispatchers.IO) {
            val res = container.subtitleHook.attachLocalSubtitle(File(video.path), subtitleFile)
            showToast(res.message)
            refreshStorageAndLibrary()
        }
    }

    fun pairPendingSubtitle(video: MediaItem) {
        val pending = _uiState.value.pendingSubtitlePair ?: return
        viewModelScope.launch(Dispatchers.IO) {
            val result = SubtitleProcessor.pairExistingSubtitleToVideo(
                subtitleFile = File(pending.subtitlePath),
                videoFile = File(video.path)
            )
            _uiState.update { it.copy(pendingSubtitlePair = null) }
            if (result != null) {
                showToast("تم ربط الترجمة مع ${video.name}")
            } else {
                showToast("تعذّر ربط ملف الترجمة")
            }
            refreshStorageAndLibrary()
        }
    }

    fun dismissPendingSubtitlePair() {
        _uiState.update { it.copy(pendingSubtitlePair = null) }
    }

    fun deleteFileWithPairedSubtitles(path: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val result = StorageCleaner.deleteFileWithPairedSubtitles(File(path))
            if (result.success) {
                val count = result.deletedFiles.size
                val msg = if (count > 1) {
                    "تم حذف الفيديو والترجمات المرفقة (${Formatters.formatBytes(result.freedBytes)})"
                } else {
                    "تم الحذف وتحرير ${Formatters.formatBytes(result.freedBytes)}"
                }
                showToast(msg)
            } else {
                showToast(result.error ?: "تعذّر الحذف")
            }
            refreshStorageAndLibrary()
            refreshCleaner()
        }
    }

    fun deleteAllJunk() {
        viewModelScope.launch(Dispatchers.IO) {
            val junk = _uiState.value.junkFiles
            val result = StorageCleaner.deleteAll(junk)
            showToast("تم تنظيف ${result.deletedFiles.size} عنصر وتحرير ${Formatters.formatBytes(result.freedBytes)}")
            refreshStorageAndLibrary()
            refreshCleaner()
        }
    }

    fun enqueueManualDownload(url: String, fileName: String?, subtitleUrl: String?) {
        val cleanUrl = url.trim()
        if (!cleanUrl.startsWith("http://", ignoreCase = true) &&
            !cleanUrl.startsWith("https://", ignoreCase = true)
        ) {
            showToast("الرجاء إدخال رابط يبدأ بـ http:// أو https://")
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            val dir = storageManager.getActiveSaveDir(repository.settings.value.storagePath)
            container.downloadEngine.enqueue(
                url = cleanUrl,
                targetDir = dir,
                fileName = fileName?.trim()?.takeIf { it.isNotBlank() },
                subtitleUrl = subtitleUrl?.trim()?.takeIf { it.isNotBlank() }
            )
            showToast("تمت إضافة التحميل إلى القائمة")
        }
    }

    fun pauseDownload(id: String) {
        viewModelScope.launch { container.downloadEngine.pause(id) }
    }

    fun resumeDownload(id: String) {
        viewModelScope.launch { container.downloadEngine.resume(id) }
    }

    fun retryDownload(id: String) {
        viewModelScope.launch { container.downloadEngine.retry(id) }
    }

    fun cancelDownload(id: String) {
        viewModelScope.launch { container.downloadEngine.cancel(id) }
    }

    fun removeDownload(id: String) {
        viewModelScope.launch { container.downloadEngine.remove(id) }
    }

    fun cancelTransfer(id: String) {
        container.cancelTransfer(id)
    }

    fun clearCompletedTransfers() {
        viewModelScope.launch { repository.clearCompletedTransfers() }
    }

    fun updateDeviceName(name: String) {
        val clean = name.trim().ifBlank { "Fast TV" }.take(32)
        viewModelScope.launch {
            repository.updateSettings { it.copy(deviceName = clean) }
            FastLinkService.refreshAdvertise(app)
            showToast("تم حفظ اسم الجهاز: $clean")
        }
    }

    fun selectStorageVolume(volume: StorageVolumeInfo) {
        viewModelScope.launch {
            repository.updateSettings { it.copy(storagePath = volume.path) }
            FastLinkService.refreshAdvertise(app)
            showToast("تم تغيير مجلد الحفظ إلى: ${volume.label}")
        }
    }

    fun updateServerPort(portText: String) {
        val port = portText.trim().toIntOrNull()
        if (port == null || port !in 1024..65535) {
            showToast("اختر منفذاً بين 1024 و 65535")
            return
        }
        viewModelScope.launch {
            repository.updateSettings { it.copy(serverPort = port) }
            showToast("تم حفظ المنفذ $port (سيُطبَّق عند إعادة التشغيل)")
        }
    }

    fun requestAllFilesAccess() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            showToast("هذه الميزة غير مطلوبة على هذا الإصدار من أندرويد")
            return
        }
        val launched = try {
            val intent = Intent(
                Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                Uri.parse("package:${app.packageName}")
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            app.startActivity(intent)
            true
        } catch (_: ActivityNotFoundException) {
            try {
                val fallback = Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                app.startActivity(fallback)
                true
            } catch (_: ActivityNotFoundException) {
                false
            }
        }
        if (!launched) {
            showToast("نظام هذا التلفاز لا يدعم شاشة صلاحية الذاكرة الشاملة؛ التطبيق يعمل بشكل طبيعي داخل مجلد FastTV")
        }
    }

    fun clearToast() {
        _uiState.update { it.copy(toastMessage = null) }
    }

    fun showToast(message: String) {
        _uiState.update { it.copy(toastMessage = message) }
        viewModelScope.launch {
            withContext(Dispatchers.Default) {
                kotlinx.coroutines.delay(3500L)
            }
            _uiState.update { current ->
                if (current.toastMessage == message) current.copy(toastMessage = null) else current
            }
        }
    }
}
