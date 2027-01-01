package com.fasttv.app.ui

import android.app.Application
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.fasttv.app.BuildConfig
import com.fasttv.app.FastTvApplication
import com.fasttv.app.data.model.AppSettings
import com.fasttv.app.data.model.AppThemeId
import com.fasttv.app.data.model.CleanerFileItem
import com.fasttv.app.data.model.DownloadTaskRecord
import com.fasttv.app.data.model.FolderEntry
import com.fasttv.app.data.model.IncomingVideoBanner
import com.fasttv.app.data.model.MediaItem
import com.fasttv.app.data.model.PendingSubtitlePairRequest
import com.fasttv.app.data.model.StorageVolumeInfo
import com.fasttv.app.data.model.TransferRecord
import com.fasttv.app.di.ServerRuntimeState
import com.fasttv.app.fastlink.ActiveConfigPin
import com.fasttv.app.fastlink.FastLinkService
import com.fasttv.app.storage.StorageCleaner
import com.fasttv.app.subtitles.ArchiveExtractionResult
import com.fasttv.app.subtitles.ArchiveSubtitleEntry
import com.fasttv.app.subtitles.SrtCue
import com.fasttv.app.subtitles.SrtParser
import com.fasttv.app.subtitles.SubtitleCandidate
import com.fasttv.app.subtitles.SubtitleProcessor
import com.fasttv.app.subtitles.SubtitleProviderException
import com.fasttv.app.subtitles.SubtitleSearchReport
import com.fasttv.app.subtitles.SubtitleSyncTool
import com.fasttv.app.subtitles.TranslationProgress
import com.fasttv.app.updater.InstallLaunchResult
import com.fasttv.app.updater.UpdateCheckResult
import com.fasttv.app.util.ExternalVideoPlayerInfo
import com.fasttv.app.util.Formatters
import com.fasttv.app.util.MediaPlayerLauncher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

data class FastSubUiState(
    val video: MediaItem,
    val isSearching: Boolean = false,
    val report: SubtitleSearchReport? = null,
    val searchError: String? = null,
    val activeJobLabel: String? = null,
    val translationProgress: TranslationProgress? = null,
    val archivePickerEntries: List<ArchiveSubtitleEntry>? = null,
    val archivePickerMessage: String? = null,
    val completedSubtitlePath: String? = null,
    val completedPreviewLines: List<String> = emptyList(),
    val completedTitle: String? = null,
    val showLocalSubtitlePicker: Boolean = false
)

data class SubtitleSyncUiState(
    val video: MediaItem,
    val subtitleFilePath: String,
    val baseCues: List<SrtCue> = emptyList(),
    val totalDeltaMs: Long = 0L,
    val firstCueTimestamp: String? = null,
    val previewLines: List<String> = emptyList(),
    val isBusy: Boolean = false,
    val errorMessage: String? = null
)

data class UpdaterUiState(
    val isChecking: Boolean = false,
    val isDownloading: Boolean = false,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val checkResult: UpdateCheckResult? = null,
    val downloadedApkPath: String? = null,
    val errorMessage: String? = null
)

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
    val hasMediaReadPermission: Boolean = false,
    val canOfferAllFilesAccess: Boolean = false,
    val incomingBanner: IncomingVideoBanner? = null,
    val pendingSubtitlePair: PendingSubtitlePairRequest? = null,
    val availableLocalSubtitles: List<File> = emptyList(),
    val fastSubState: FastSubUiState? = null,
    val syncDialogState: SubtitleSyncUiState? = null,
    val activeConfigPin: ActiveConfigPin? = null,
    val updaterState: UpdaterUiState = UpdaterUiState(),
    val installedVideoPlayers: List<ExternalVideoPlayerInfo> = emptyList(),
    val toastMessage: String? = null
)

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application as FastTvApplication
    private val container = app.container
    private val repository = container.repository
    private val storageManager = container.storageManager
    private val fastSubEngine = container.fastSubEngine

    private val _uiState = MutableStateFlow(MainUiState())
    val uiState: StateFlow<MainUiState> = _uiState.asStateFlow()

    private var activeFastSubJob: Job? = null
    private var activeUpdateJob: Job? = null
    private val syncWriteInProgress = AtomicBoolean(false)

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
        viewModelScope.launch {
            container.configKeysPushedEvents.collect {
                _uiState.update { state -> state.copy(activeConfigPin = null) }
            }
        }
        refreshStorageAndLibrary()
        refreshInstalledVideoPlayers()
    }

    fun refreshInstalledVideoPlayers() {
        viewModelScope.launch(Dispatchers.IO) {
            val players = MediaPlayerLauncher.discoverExternalVideoPlayers(app)
            _uiState.update { it.copy(installedVideoPlayers = players) }
        }
    }

    fun refreshStorageAndLibrary() {
        viewModelScope.launch(Dispatchers.IO) {
            val configuredPath = repository.settings.value.storagePath
            val volumes = storageManager.getAvailableVolumes()
            repository.pruneMissingLibraryItems { item ->
                if (!item.contentUri.isNullOrBlank()) {
                    storageManager.publicDownloadsStore.contentUriExists(item.contentUri)
                } else {
                    File(item.path).exists()
                }
            }
            val library = storageManager.scanLibrary(
                configuredPath = configuredPath,
                persistedLibraryEntries = repository.libraryEntries.value
            )
            val allFiles = storageManager.hasAllFilesAccess()
            val mediaPerm = storageManager.hasMediaReadPermission()
            val canOfferAllFiles = storageManager.canResolveAllFilesAccessSettings()
            val activeDir = storageManager.getActiveSaveDir(configuredPath)
            val currentPath = _uiState.value.currentBrowserPath.ifBlank { activeDir.absolutePath }
            val players = MediaPlayerLauncher.discoverExternalVideoPlayers(app)
            _uiState.update {
                it.copy(
                    volumes = volumes,
                    library = library,
                    hasAllFilesAccess = allFiles,
                    hasMediaReadPermission = mediaPerm,
                    canOfferAllFilesAccess = canOfferAllFiles,
                    currentBrowserPath = currentPath,
                    installedVideoPlayers = players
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
            val candidateDir = File(currentPath).takeIf { it.exists() && it.isDirectory }
            val browserDir = if (candidateDir != null && isInsideCleanerRoots(candidateDir, roots)) {
                candidateDir
            } else {
                activeDir
            }
            val entries = StorageCleaner.listFolder(browserDir)
            _uiState.update {
                it.copy(
                    largestFiles = largest,
                    junkFiles = junk,
                    currentBrowserPath = browserDir.absolutePath,
                    browserEntries = entries,
                    browserCanGoUp = canNavigateUpWithinRoots(browserDir, roots),
                    isScanningCleaner = false
                )
            }
        }
    }

    fun openFolder(path: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val activeDir = storageManager.getActiveSaveDir(repository.settings.value.storagePath)
            val roots = storageManager.getCleanerRoots(activeDir)
            val dir = File(path)
            if (!dir.exists() || !dir.isDirectory || !isInsideCleanerRoots(dir, roots)) return@launch
            val entries = StorageCleaner.listFolder(dir)
            _uiState.update {
                it.copy(
                    currentBrowserPath = dir.absolutePath,
                    browserEntries = entries,
                    browserCanGoUp = canNavigateUpWithinRoots(dir, roots)
                )
            }
        }
    }

    fun navigateFolderUp() {
        val activeDir = storageManager.getActiveSaveDir(repository.settings.value.storagePath)
        val roots = storageManager.getCleanerRoots(activeDir)
        val current = File(_uiState.value.currentBrowserPath)
        val parent = current.parentFile ?: return
        if (parent.canRead() && isInsideCleanerRoots(parent, roots)) {
            openFolder(parent.absolutePath)
        }
    }

    private fun isInsideCleanerRoots(dir: File, roots: List<File>): Boolean {
        val target = safeCanonical(dir).replace('\\', '/').trimEnd('/')
        return roots.any { root ->
            val rootNorm = safeCanonical(root).replace('\\', '/').trimEnd('/')
            target == rootNorm || target.startsWith("$rootNorm/")
        }
    }

    private fun canNavigateUpWithinRoots(dir: File, roots: List<File>): Boolean {
        val parent = dir.parentFile ?: return false
        return parent.canRead() && isInsideCleanerRoots(parent, roots)
    }

    private fun safeCanonical(file: File): String =
        try {
            file.canonicalPath
        } catch (_: Exception) {
            file.absolutePath
        }

    fun onMediaPermissionResult(granted: Boolean) {
        refreshStorageAndLibrary()
        if (granted) {
            showToast("تم تفعيل صلاحية عرض جميع فيديوهات التلفاز")
        } else {
            showToast("لم تُمنح صلاحية عرض جميع الفيديوهات — سيستمر عرض مجلد FastTV فقط")
        }
    }

    fun playVideo(
        filePath: String,
        contentUri: String? = null,
        subtitlePath: String? = null,
        subtitleContentUri: String? = null
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            // Ensure FastLinkService foreground server is active for reliable loopback subtitle/video delivery
            if (!container.isServerRunning()) {
                try {
                    FastLinkService.start(app)
                } catch (_: Exception) {
                }
                val deadline = System.currentTimeMillis() + 1_500L
                while (!container.isServerRunning() && System.currentTimeMillis() < deadline) {
                    kotlinx.coroutines.delay(50L)
                }
            }

            val videoFile = File(filePath)
            val matchedItem = _uiState.value.library.firstOrNull {
                (!contentUri.isNullOrBlank() && it.contentUri == contentUri) || it.path == filePath
            } ?: repository.libraryEntries.value.firstOrNull {
                (!contentUri.isNullOrBlank() && it.contentUri == contentUri) || it.path == filePath
            }

            val effectiveVideoUri = contentUri ?: matchedItem?.contentUri
            var effectiveSubPath = subtitlePath ?: matchedItem?.subtitlePath
            var effectiveSubUri = subtitleContentUri ?: matchedItem?.subtitleContentUri

            if (effectiveSubUri.isNullOrBlank() &&
                storageManager.isInPublicDownloadFastTv(filePath, effectiveVideoUri)
            ) {
                val publicSub = storageManager.publicDownloadsStore.findMatchingSubtitleEntry(videoFile.name)
                if (publicSub != null) {
                    effectiveSubUri = publicSub.contentUri
                    effectiveSubPath = publicSub.path
                }
            }

            val serverRunning = container.isServerRunning()
            val parsedVideoUri = effectiveVideoUri?.let { Uri.parse(it) }
            val parsedSubUri = effectiveSubUri?.let { Uri.parse(it) }

            val loopbackVideoUrl = if (serverRunning) {
                container.registerLoopbackVideoUrl(videoFile, parsedVideoUri)
            } else {
                null
            }
            val loopbackSubtitleUrl = if (serverRunning) {
                container.registerLoopbackSubtitleUrl(videoFile, effectiveSubPath, parsedSubUri)
            } else {
                null
            }

            val result = withContext(Dispatchers.Main) {
                MediaPlayerLauncher.launchVideo(
                    context = app,
                    videoFile = videoFile,
                    fallbackSubtitlesDir = storageManager.getManagedSubtitlesDir(),
                    videoContentUri = parsedVideoUri,
                    subtitlePath = effectiveSubPath,
                    subtitleContentUri = parsedSubUri,
                    preferredPackage = repository.settings.value.preferredStreamPlayerPackage,
                    loopbackServerRunning = serverRunning,
                    loopbackVideoUrl = loopbackVideoUrl,
                    loopbackSubtitleUrl = loopbackSubtitleUrl
                )
            }
            showToast(result.message)
        }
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

    // ==================== FastSub Engine v1 ====================

    fun openFastSub(video: MediaItem) {
        cancelFastSubJob()
        loadLocalSubtitlesForPairing()
        _uiState.update {
            it.copy(
                fastSubState = FastSubUiState(video = video, isSearching = true)
            )
        }
        runFastSubSearch(video, manualTitle = null, manualSeason = null, manualEpisode = null)
    }

    fun closeFastSub() {
        cancelFastSubJob()
        _uiState.update { it.copy(fastSubState = null) }
    }

    fun manualFastSubSearch(title: String, season: Int?, episode: Int?) {
        val current = _uiState.value.fastSubState ?: return
        runFastSubSearch(current.video, manualTitle = title, manualSeason = season, manualEpisode = episode)
    }

    private fun runFastSubSearch(
        video: MediaItem,
        manualTitle: String?,
        manualSeason: Int?,
        manualEpisode: Int?
    ) {
        cancelFastSubJob()
        _uiState.update { state ->
            state.copy(
                fastSubState = state.fastSubState?.copy(
                    isSearching = true,
                    searchError = null,
                    completedSubtitlePath = null,
                    archivePickerEntries = null,
                    showLocalSubtitlePicker = false
                )
            )
        }
        activeFastSubJob = viewModelScope.launch {
            try {
                val report = fastSubEngine.searchForVideo(
                    videoFile = File(video.path),
                    manualTitleOverride = manualTitle,
                    manualSeasonOverride = manualSeason,
                    manualEpisodeOverride = manualEpisode
                )
                _uiState.update { state ->
                    state.copy(
                        fastSubState = state.fastSubState?.copy(
                            isSearching = false,
                            report = report,
                            searchError = null
                        )
                    )
                }
            } catch (_: CancellationException) {
                // Cancelled cleanly
            } catch (e: Exception) {
                _uiState.update { state ->
                    state.copy(
                        fastSubState = state.fastSubState?.copy(
                            isSearching = false,
                            searchError = e.message ?: "تعذّر البحث عن الترجمات"
                        )
                    )
                }
            }
        }
    }

    fun downloadAndAttachCandidate(candidate: SubtitleCandidate) {
        val fs = _uiState.value.fastSubState ?: return
        cancelFastSubJob()
        _uiState.update { state ->
            state.copy(
                fastSubState = state.fastSubState?.copy(
                    activeJobLabel = "جارٍ تحميل الترجمة من ${candidate.provider.displayNameAr}...",
                    translationProgress = null,
                    searchError = null
                )
            )
        }
        activeFastSubJob = viewModelScope.launch {
            try {
                val payload = fastSubEngine.downloadCandidatePayload(candidate)
                val query = fs.report?.query ?: com.fasttv.app.subtitles.MediaFilenameParser.parse(fs.video.name)
                val outcome = fastSubEngine.saveCandidateToVideo(payload, File(fs.video.path), query)
                when (outcome) {
                    is ArchiveExtractionResult.SingleExtracted -> {
                        val preview = withContext(Dispatchers.IO) {
                            SubtitleSyncTool.extractPreviewLines(outcome.file, 5)
                        }
                        refreshStorageAndLibrary()
                        _uiState.update { state ->
                            state.copy(
                                fastSubState = state.fastSubState?.copy(
                                    activeJobLabel = null,
                                    completedSubtitlePath = outcome.file.absolutePath,
                                    completedPreviewLines = preview,
                                    completedTitle = "تم تحميل وربط الترجمة بنجاح"
                                )
                            )
                        }
                        showToast("تم ربط الترجمة بنجاح مع ${fs.video.name}")
                    }
                    is ArchiveExtractionResult.NeedsArchiveSelection -> {
                        _uiState.update { state ->
                            state.copy(
                                fastSubState = state.fastSubState?.copy(
                                    activeJobLabel = null,
                                    archivePickerEntries = outcome.entries,
                                    archivePickerMessage = outcome.messageAr
                                )
                            )
                        }
                    }
                    is ArchiveExtractionResult.Failed -> {
                        _uiState.update { state ->
                            state.copy(
                                fastSubState = state.fastSubState?.copy(
                                    activeJobLabel = null,
                                    searchError = outcome.messageAr
                                )
                            )
                        }
                    }
                }
            } catch (_: CancellationException) {
                _uiState.update { state ->
                    state.copy(fastSubState = state.fastSubState?.copy(activeJobLabel = null))
                }
            } catch (e: SubtitleProviderException) {
                _uiState.update { state ->
                    state.copy(
                        fastSubState = state.fastSubState?.copy(
                            activeJobLabel = null,
                            searchError = e.messageAr
                        )
                    )
                }
            } catch (e: Exception) {
                _uiState.update { state ->
                    state.copy(
                        fastSubState = state.fastSubState?.copy(
                            activeJobLabel = null,
                            searchError = e.message ?: "فشل تحميل الترجمة"
                        )
                    )
                }
            }
        }
    }

    fun selectArchiveSubtitleEntry(entry: ArchiveSubtitleEntry) {
        val fs = _uiState.value.fastSubState ?: return
        viewModelScope.launch {
            try {
                val saved = fastSubEngine.saveArchiveEntryToVideo(entry, File(fs.video.path))
                val preview = withContext(Dispatchers.IO) {
                    SubtitleSyncTool.extractPreviewLines(saved, 5)
                }
                refreshStorageAndLibrary()
                _uiState.update { state ->
                    state.copy(
                        fastSubState = state.fastSubState?.copy(
                            archivePickerEntries = null,
                            archivePickerMessage = null,
                            completedSubtitlePath = saved.absolutePath,
                            completedPreviewLines = preview,
                            completedTitle = "تم استخراج وربط الحلقة بنجاح"
                        )
                    )
                }
                showToast("تم ربط الترجمة بنجاح")
            } catch (e: Exception) {
                _uiState.update { state ->
                    state.copy(
                        fastSubState = state.fastSubState?.copy(
                            archivePickerEntries = null,
                            searchError = e.message ?: "تعذّر حفظ الترجمة"
                        )
                    )
                }
            }
        }
    }

    fun dismissArchivePicker() {
        _uiState.update { state ->
            state.copy(
                fastSubState = state.fastSubState?.copy(
                    archivePickerEntries = null,
                    archivePickerMessage = null
                )
            )
        }
    }

    fun translateCandidateWithAi(candidate: SubtitleCandidate) {
        val fs = _uiState.value.fastSubState ?: return
        if (repository.settings.value.geminiApiKey.isBlank()) {
            _uiState.update { state ->
                state.copy(
                    fastSubState = state.fastSubState?.copy(
                        searchError = "أضف مفتاح Gemini API أولاً من الإعدادات (أو عبر PIN من الهاتف)"
                    )
                )
            }
            return
        }
        cancelFastSubJob()
        _uiState.update { state ->
            state.copy(
                fastSubState = state.fastSubState?.copy(
                    activeJobLabel = "جارٍ تحميل الترجمة الإنكليزية لبدء الترجمة الذكية...",
                    translationProgress = null,
                    searchError = null
                )
            )
        }
        activeFastSubJob = viewModelScope.launch {
            try {
                val payload = fastSubEngine.downloadCandidatePayload(candidate)
                val result = fastSubEngine.translateEnglishPayloadForVideo(
                    payload = payload,
                    videoFile = File(fs.video.path),
                    onProgress = { progress ->
                        _uiState.update { state ->
                            state.copy(
                                fastSubState = state.fastSubState?.copy(
                                    activeJobLabel = progress.statusMessage,
                                    translationProgress = progress
                                )
                            )
                        }
                    }
                )
                refreshStorageAndLibrary()
                _uiState.update { state ->
                    state.copy(
                        fastSubState = state.fastSubState?.copy(
                            activeJobLabel = null,
                            translationProgress = null,
                            completedSubtitlePath = result.outputFile.absolutePath,
                            completedPreviewLines = result.previewLines,
                            completedTitle = "اكتملت الترجمة السينمائية بالذكاء الاصطناعي (${result.totalCues} سطر)"
                        )
                    )
                }
                showToast("اكتملت ترجمة ${fs.video.name} وربطها تلقائياً")
            } catch (_: CancellationException) {
                _uiState.update { state ->
                    state.copy(
                        fastSubState = state.fastSubState?.copy(
                            activeJobLabel = null,
                            translationProgress = null
                        )
                    )
                }
                showToast("تم إلغاء الترجمة")
            } catch (e: SubtitleProviderException) {
                _uiState.update { state ->
                    state.copy(
                        fastSubState = state.fastSubState?.copy(
                            activeJobLabel = null,
                            translationProgress = null,
                            searchError = e.messageAr
                        )
                    )
                }
            } catch (e: Exception) {
                _uiState.update { state ->
                    state.copy(
                        fastSubState = state.fastSubState?.copy(
                            activeJobLabel = null,
                            translationProgress = null,
                            searchError = e.message ?: "فشلت الترجمة بالذكاء الاصطناعي"
                        )
                    )
                }
            }
        }
    }

    fun toggleLocalSubtitlePicker(show: Boolean) {
        if (show) loadLocalSubtitlesForPairing()
        _uiState.update { state ->
            state.copy(fastSubState = state.fastSubState?.copy(showLocalSubtitlePicker = show))
        }
    }

    fun translateLocalSubtitleWithAi(localSubFile: File) {
        val fs = _uiState.value.fastSubState ?: return
        if (repository.settings.value.geminiApiKey.isBlank()) {
            _uiState.update { state ->
                state.copy(
                    fastSubState = state.fastSubState?.copy(
                        showLocalSubtitlePicker = false,
                        searchError = "أضف مفتاح Gemini API أولاً من الإعدادات"
                    )
                )
            }
            return
        }
        cancelFastSubJob()
        _uiState.update { state ->
            state.copy(
                fastSubState = state.fastSubState?.copy(
                    showLocalSubtitlePicker = false,
                    activeJobLabel = "جارٍ بدء ترجمة الملف المحلي...",
                    translationProgress = null,
                    searchError = null
                )
            )
        }
        activeFastSubJob = viewModelScope.launch {
            try {
                val result = fastSubEngine.translateLocalSubtitleForVideo(
                    localSubFile = localSubFile,
                    videoFile = File(fs.video.path),
                    onProgress = { progress ->
                        _uiState.update { state ->
                            state.copy(
                                fastSubState = state.fastSubState?.copy(
                                    activeJobLabel = progress.statusMessage,
                                    translationProgress = progress
                                )
                            )
                        }
                    }
                )
                refreshStorageAndLibrary()
                _uiState.update { state ->
                    state.copy(
                        fastSubState = state.fastSubState?.copy(
                            activeJobLabel = null,
                            translationProgress = null,
                            completedSubtitlePath = result.outputFile.absolutePath,
                            completedPreviewLines = result.previewLines,
                            completedTitle = "اكتملت ترجمة الملف المحلي (${result.totalCues} سطر)"
                        )
                    )
                }
            } catch (_: CancellationException) {
                _uiState.update { state ->
                    state.copy(fastSubState = state.fastSubState?.copy(activeJobLabel = null, translationProgress = null))
                }
            } catch (e: Exception) {
                _uiState.update { state ->
                    state.copy(
                        fastSubState = state.fastSubState?.copy(
                            activeJobLabel = null,
                            translationProgress = null,
                            searchError = e.message ?: "فشلت ترجمة الملف المحلي"
                        )
                    )
                }
            }
        }
    }

    fun attachLocalSubtitleFromFastSub(localSubFile: File) {
        val fs = _uiState.value.fastSubState ?: return
        viewModelScope.launch(Dispatchers.IO) {
            val res = fastSubEngine.attachLocalSubtitle(File(fs.video.path), localSubFile)
            if (res.success && res.subtitleFile != null) {
                val preview = SubtitleSyncTool.extractPreviewLines(res.subtitleFile, 5)
                refreshStorageAndLibrary()
                _uiState.update { state ->
                    state.copy(
                        fastSubState = state.fastSubState?.copy(
                            showLocalSubtitlePicker = false,
                            completedSubtitlePath = res.subtitleFile.absolutePath,
                            completedPreviewLines = preview,
                            completedTitle = "تم ربط الملف المحلي بنجاح"
                        )
                    )
                }
            } else {
                _uiState.update { state ->
                    state.copy(
                        fastSubState = state.fastSubState?.copy(
                            showLocalSubtitlePicker = false,
                            searchError = res.message
                        )
                    )
                }
            }
        }
    }

    fun cancelFastSubJob() {
        activeFastSubJob?.cancel()
        activeFastSubJob = null
        _uiState.update { state ->
            state.copy(
                fastSubState = state.fastSubState?.copy(
                    activeJobLabel = null,
                    translationProgress = null
                )
            )
        }
    }

    // ==================== Timing Sync & Preview ====================

    fun openSyncDialog(video: MediaItem) {
        val subPath = video.subtitlePath
        val subUri = video.subtitleContentUri
        if (subPath.isNullOrBlank() && subUri.isNullOrBlank()) return
        viewModelScope.launch(Dispatchers.IO) {
            val rawBytes: ByteArray? = try {
                when {
                    !subUri.isNullOrBlank() ->
                        app.contentResolver.openInputStream(Uri.parse(subUri))?.use { it.readBytes() }
                    !subPath.isNullOrBlank() && File(subPath).exists() ->
                        File(subPath).readBytes()
                    else -> null
                }
            } catch (_: Exception) {
                if (!subPath.isNullOrBlank() && File(subPath).exists()) {
                    try {
                        File(subPath).readBytes()
                    } catch (_: Exception) {
                        null
                    }
                } else {
                    null
                }
            }
            if (rawBytes == null) {
                showToast("ملف الترجمة غير موجود")
                return@launch
            }
            val effectiveName = subPath?.let { File(it).name } ?: "${video.name}.srt"
            val baseCues = try {
                val decoded = SubtitleProcessor.decodeSubtitleBytes(rawBytes)
                SubtitleSyncTool.parseToCues(decoded, effectiveName)
            } catch (e: Exception) {
                showToast("تعذّر قراءة ملف الترجمة: ${e.message}")
                return@launch
            }
            if (baseCues.isEmpty()) {
                showToast("ملف الترجمة لا يحتوي على أسطر صالحة للتعديل")
                return@launch
            }
            val preview = SubtitleSyncTool.extractPreviewLinesFromCues(baseCues, 5)
            val firstCueTs = formatFirstCueTimestamp(baseCues)
            _uiState.update {
                it.copy(
                    syncDialogState = SubtitleSyncUiState(
                        video = video,
                        subtitleFilePath = subPath ?: effectiveName,
                        baseCues = baseCues,
                        totalDeltaMs = 0L,
                        firstCueTimestamp = firstCueTs,
                        previewLines = preview
                    )
                )
            }
        }
    }

    fun shiftActiveSubtitle(deltaMs: Long) {
        applySubtitleShift(resetToZero = false, deltaMs = deltaMs)
    }

    fun resetActiveSubtitleShift() {
        applySubtitleShift(resetToZero = true, deltaMs = 0L)
    }

    private fun applySubtitleShift(resetToZero: Boolean, deltaMs: Long) {
        val sync = _uiState.value.syncDialogState ?: return
        if (sync.baseCues.isEmpty()) return
        // Serialize presses cleanly and ignore concurrent taps without disabling TV D-Pad buttons
        if (!syncWriteInProgress.compareAndSet(false, true)) return

        val nextDelta = if (resetToZero) 0L else sync.totalDeltaMs + deltaMs
        viewModelScope.launch(Dispatchers.IO) {
            _uiState.update {
                it.copy(syncDialogState = it.syncDialogState?.copy(isBusy = true, errorMessage = null))
            }
            try {
                val videoFile = File(sync.video.path)
                val shiftedCues = SubtitleSyncTool.shiftCues(sync.baseCues, nextDelta)
                val serialized = SrtParser.serializeSrt(shiftedCues)
                val inPublicStore = storageManager.isInPublicDownloadFastTv(sync.video.path, sync.video.contentUri)

                var savedPath: String
                var savedContentUri: String? = sync.video.subtitleContentUri
                var usedManagedFallback = false

                if (inPublicStore && storageManager.publicDownloadsStore.isMediaStoreDownloadsSupported()) {
                    val targetSubName = com.fasttv.app.storage.PublicDownloadsSpec.buildPairedSubtitleName(sync.video.name, "srt")
                    val finalized = storageManager.publicDownloadsStore.saveSmallFileAtomically(
                        targetName = targetSubName,
                        bytes = serialized.toByteArray(Charsets.UTF_8)
                    )
                    savedPath = finalized.savedPath
                    savedContentUri = finalized.contentUri
                    SubtitleProcessor.clearStaleMappedSubtitle(
                        videoFile = videoFile,
                        savedFile = finalized.file ?: File(savedPath),
                        managedSubtitlesDir = storageManager.getManagedSubtitlesDir()
                    )
                } else {
                    val result = SubtitleSyncTool.saveShiftedCuesSafely(
                        sourceFile = File(sync.subtitleFilePath),
                        videoFile = videoFile,
                        baseCues = sync.baseCues,
                        totalDeltaMs = nextDelta,
                        managedSubtitlesDir = storageManager.getManagedSubtitlesDir()
                    )
                    savedPath = result.savedFile.absolutePath
                    savedContentUri = if (result.usedManagedFallback) null else sync.video.subtitleContentUri
                    usedManagedFallback = result.usedManagedFallback
                }

                // Immediately update persisted library item & bump loopback subtitle version before Play is pressed
                repository.attachSubtitleToLibraryItem(
                    videoNameOrPath = sync.video.name,
                    subtitlePath = savedPath,
                    subtitleContentUri = savedContentUri
                )
                container.bumpLoopbackSubtitleVersion(sync.video.name)

                val preview = SubtitleSyncTool.extractPreviewLinesFromCues(shiftedCues, 5)
                val firstCueTs = formatFirstCueTimestamp(shiftedCues)
                val updatedVideo = sync.video.copy(
                    subtitlePath = savedPath,
                    subtitleContentUri = savedContentUri
                )
                _uiState.update { state ->
                    val updatedLibrary = state.library.map { item ->
                        if (item.path == sync.video.path ||
                            (!sync.video.contentUri.isNullOrBlank() && item.contentUri == sync.video.contentUri)
                        ) {
                            item.copy(subtitlePath = savedPath, subtitleContentUri = savedContentUri)
                        } else {
                            item
                        }
                    }
                    state.copy(
                        library = updatedLibrary,
                        syncDialogState = state.syncDialogState?.copy(
                            video = updatedVideo,
                            subtitleFilePath = savedPath,
                            totalDeltaMs = nextDelta,
                            firstCueTimestamp = firstCueTs,
                            previewLines = preview,
                            isBusy = false,
                            errorMessage = null
                        )
                    )
                }
                refreshStorageAndLibrary()
                val msg = when {
                    resetToZero -> "تمت إعادة ضبط التوقيت إلى 0ms"
                    usedManagedFallback -> "تم الحفظ في ذاكرة FastTV الآمنة (${formatSignedMs(nextDelta)})"
                    else -> "تم تعديل التوقيت إلى ${formatSignedMs(nextDelta)}"
                }
                showToast(msg)
            } catch (e: Exception) {
                val err = "تعذّر تعديل التوقيت: ${e.message}"
                _uiState.update {
                    it.copy(
                        syncDialogState = it.syncDialogState?.copy(
                            isBusy = false,
                            errorMessage = err
                        )
                    )
                }
                showToast(err)
            } finally {
                syncWriteInProgress.set(false)
            }
        }
    }

    private fun formatFirstCueTimestamp(cues: List<SrtCue>): String? {
        val first = cues.firstOrNull() ?: return null
        return "${SrtParser.formatTimestamp(first.startMs)} --> ${SrtParser.formatTimestamp(first.endMs)}"
    }

    private fun formatSignedMs(ms: Long): String {
        val sign = if (ms > 0L) "+" else ""
        return "${sign}${ms}ms"
    }

    fun closeSyncDialog() {
        _uiState.update { it.copy(syncDialogState = null) }
    }

    // ==================== Local Subtitle Pairing & Cleaner ====================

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
            val pairedOk = if (storageManager.isInPublicDownloadFastTv(video.path, video.contentUri)) {
                val res = container.subtitleHook.attachLocalSubtitle(File(video.path), File(pending.subtitlePath))
                res.success
            } else {
                val result = SubtitleProcessor.pairExistingSubtitleToVideo(
                    subtitleFile = File(pending.subtitlePath),
                    videoFile = File(video.path),
                    applyRtlFix = repository.settings.value.rtlPunctuationFix,
                    fallbackSubtitlesDir = storageManager.getManagedSubtitlesDir()
                )
                result != null
            }
            _uiState.update { it.copy(pendingSubtitlePair = null) }
            if (pairedOk) {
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

    fun deleteMediaItem(item: MediaItem) {
        viewModelScope.launch(Dispatchers.IO) {
            val uri = item.contentUri
            if (!uri.isNullOrBlank()) {
                val (deletedNames, freedBytes) = storageManager.publicDownloadsStore
                    .deleteVideoAndPairedSubtitlesByUri(uri, item.name)
                if (deletedNames.isNotEmpty()) {
                    repository.removeLibraryItem(uri)
                    repository.removeLibraryItem(item.path)
                    val msg = if (deletedNames.size > 1) {
                        "تم حذف الفيديو والترجمات المرفقة (${Formatters.formatBytes(freedBytes)})"
                    } else {
                        "تم الحذف وتحرير ${Formatters.formatBytes(freedBytes)}"
                    }
                    showToast(msg)
                    refreshStorageAndLibrary()
                    refreshCleaner()
                    return@launch
                }
            }
            deleteFileWithPairedSubtitlesInternal(item.path)
        }
    }

    fun deleteFileWithPairedSubtitles(path: String) {
        viewModelScope.launch(Dispatchers.IO) {
            deleteFileWithPairedSubtitlesInternal(path)
        }
    }

    private suspend fun deleteFileWithPairedSubtitlesInternal(path: String) {
        val result = StorageCleaner.deleteFileWithPairedSubtitles(File(path))
        if (result.success) {
            repository.removeLibraryItem(path)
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

    fun deleteAllJunk() {
        viewModelScope.launch(Dispatchers.IO) {
            val junk = _uiState.value.junkFiles
            val result = StorageCleaner.deleteAll(junk)
            showToast("تم تنظيف ${result.deletedFiles.size} عنصر وتحرير ${Formatters.formatBytes(result.freedBytes)}")
            refreshStorageAndLibrary()
            refreshCleaner()
        }
    }

    // ==================== Downloads & Transfers ====================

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

    // ==================== Settings, Theme & PIN Key Push ====================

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

    fun selectTheme(themeId: AppThemeId) {
        viewModelScope.launch {
            repository.updateSettings { it.copy(themeId = themeId) }
        }
    }

    fun toggleAmbientGlow() {
        viewModelScope.launch {
            repository.updateSettings { it.copy(ambientGlowEnabled = !it.ambientGlowEnabled) }
        }
    }

    fun selectPreferredStreamPlayer(packageName: String?) {
        val normalized = packageName?.trim()?.takeIf { it.isNotEmpty() }
        viewModelScope.launch {
            repository.updateSettings { it.copy(preferredStreamPlayerPackage = normalized) }
            if (normalized == null) {
                showToast("المشغّل المفضل للبث المباشر: تلقائي / اختيار عند التشغيل")
            } else {
                val label = _uiState.value.installedVideoPlayers
                    .firstOrNull { it.packageName == normalized }
                    ?.label
                    ?: normalized
                showToast("تم اختيار المشغّل المفضل للبث المباشر: $label")
            }
        }
    }

    fun toggleRtlPunctuationFix() {
        viewModelScope.launch {
            repository.updateSettings { it.copy(rtlPunctuationFix = !it.rtlPunctuationFix) }
        }
    }

    fun toggleStripHiBeforeAi() {
        viewModelScope.launch {
            repository.updateSettings { it.copy(stripHiBeforeAi = !it.stripHiBeforeAi) }
        }
    }

    fun saveApiKeys(
        subdlApiKey: String? = null,
        openSubtitlesApiKey: String? = null,
        openSubtitlesBridgeUrl: String? = null,
        geminiApiKey: String? = null,
        geminiModel: String? = null,
        githubToken: String? = null
    ) {
        viewModelScope.launch {
            repository.updateSettings { current ->
                current.copy(
                    subdlApiKey = subdlApiKey?.trim() ?: current.subdlApiKey,
                    openSubtitlesApiKey = openSubtitlesApiKey?.trim() ?: current.openSubtitlesApiKey,
                    openSubtitlesBridgeUrl = openSubtitlesBridgeUrl?.let {
                        AppSettings.normalizeBridgeUrl(it)
                    } ?: current.openSubtitlesBridgeUrl,
                    geminiApiKey = geminiApiKey?.trim() ?: current.geminiApiKey,
                    geminiModel = geminiModel?.trim()?.ifBlank { "gemini-2.5-flash" } ?: current.geminiModel,
                    githubToken = githubToken?.trim() ?: current.githubToken
                )
            }
            showToast("تم حفظ المفاتيح بنجاح")
        }
    }

    fun generateConfigPin() {
        val pin = container.pinManager.generatePin()
        _uiState.update { it.copy(activeConfigPin = pin) }
        showToast("تم توليد رمز PIN لمدة 5 دقائق")
    }

    fun clearConfigPin() {
        container.pinManager.invalidate()
        _uiState.update { it.copy(activeConfigPin = null) }
    }

    // ==================== In-App OTA Updater ====================

    fun checkForUpdates() {
        activeUpdateJob?.cancel()
        _uiState.update {
            it.copy(
                updaterState = UpdaterUiState(isChecking = true)
            )
        }
        activeUpdateJob = viewModelScope.launch {
            try {
                val res = container.appUpdater.checkLatestRelease(
                    currentVersion = BuildConfig.VERSION_NAME,
                    githubToken = repository.settings.value.githubToken
                )
                _uiState.update {
                    it.copy(
                        updaterState = UpdaterUiState(
                            isChecking = false,
                            checkResult = res
                        )
                    )
                }
                showToast(res.messageAr)
            } catch (_: CancellationException) {
                _uiState.update { it.copy(updaterState = UpdaterUiState()) }
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        updaterState = UpdaterUiState(
                            isChecking = false,
                            errorMessage = e.message ?: "تعذّر الاتصال بـ GitHub"
                        )
                    )
                }
            }
        }
    }

    fun downloadAndInstallUpdate() {
        val check = _uiState.value.updaterState.checkResult ?: return
        val asset = check.apkAsset ?: return
        activeUpdateJob?.cancel()
        _uiState.update {
            it.copy(
                updaterState = it.updaterState.copy(
                    isDownloading = true,
                    downloadedBytes = 0L,
                    totalBytes = asset.size,
                    errorMessage = null
                )
            )
        }
        activeUpdateJob = viewModelScope.launch {
            try {
                val updateDir = File(app.filesDir, "updates")
                val apkFile = container.appUpdater.downloadApk(
                    asset = asset,
                    destinationDir = updateDir,
                    githubToken = repository.settings.value.githubToken,
                    onProgress = { dl, total ->
                        _uiState.update {
                            it.copy(
                                updaterState = it.updaterState.copy(
                                    downloadedBytes = dl,
                                    totalBytes = total
                                )
                            )
                        }
                    }
                )
                _uiState.update {
                    it.copy(
                        updaterState = it.updaterState.copy(
                            isDownloading = false,
                            downloadedApkPath = apkFile.absolutePath
                        )
                    )
                }
                launchDownloadedApk(apkFile)
            } catch (_: CancellationException) {
                _uiState.update {
                    it.copy(updaterState = it.updaterState.copy(isDownloading = false))
                }
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        updaterState = it.updaterState.copy(
                            isDownloading = false,
                            errorMessage = e.message ?: "فشل تنزيل التحديث"
                        )
                    )
                }
            }
        }
    }

    fun installDownloadedUpdateAgain() {
        val path = _uiState.value.updaterState.downloadedApkPath ?: return
        launchDownloadedApk(File(path))
    }

    private fun launchDownloadedApk(apkFile: File) {
        when (val res = container.appUpdater.launchApkInstaller(app, apkFile)) {
            InstallLaunchResult.Launched -> showToast("تم فتح مُثبّت التحديث")
            is InstallLaunchResult.NeedsInstallPermission -> showToast(res.messageAr)
            is InstallLaunchResult.Failed -> showToast(res.messageAr)
        }
    }

    fun requestAllFilesAccess() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            showToast("هذه الميزة غير مطلوبة على هذا الإصدار من أندرويد")
            return
        }
        val pm = app.packageManager
        val appIntent = Intent(
            Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
            Uri.parse("package:${app.packageName}")
        ).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val fallbackIntent = Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val targetIntent = when {
            appIntent.resolveActivity(pm) != null -> appIntent
            fallbackIntent.resolveActivity(pm) != null -> fallbackIntent
            else -> null
        }
        val launched = if (targetIntent != null) {
            try {
                app.startActivity(targetIntent)
                true
            } catch (_: ActivityNotFoundException) {
                false
            } catch (_: Exception) {
                false
            }
        } else {
            false
        }
        if (!launched) {
            showToast("نظام هذا التلفاز لا يدعم شاشة صلاحية الذاكرة الشاملة؛ يستخدم التطبيق صلاحية الوسائط تلقائياً")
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
