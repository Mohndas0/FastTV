package com.fasttv.app.di

import android.content.Context
import android.net.Uri
import android.os.Build
import com.fasttv.app.BuildConfig
import com.fasttv.app.data.model.AppSettings
import com.fasttv.app.data.model.ConfigKeysRequestDto
import com.fasttv.app.data.model.DownloadSummaryDto
import com.fasttv.app.data.model.IncomingVideoBanner
import com.fasttv.app.data.model.LinkRequestDto
import com.fasttv.app.data.model.MediaItem
import com.fasttv.app.data.model.PendingSubtitlePairRequest
import com.fasttv.app.data.model.TransferRecord
import com.fasttv.app.data.persistence.AppStateRepository
import com.fasttv.app.download.DownloadEngine
import com.fasttv.app.fastlink.AndroidLocalMediaSource
import com.fasttv.app.fastlink.ConfigPinManager
import com.fasttv.app.fastlink.FastLinkServer
import com.fasttv.app.fastlink.FastLinkServerCallbacks
import com.fasttv.app.fastlink.FinalizedUpload
import com.fasttv.app.fastlink.LocalMediaHttpHelper
import com.fasttv.app.fastlink.LocalMediaSource
import com.fasttv.app.fastlink.PendingUploadSession
import com.fasttv.app.fastlink.StorageSpace
import com.fasttv.app.fastlink.ValidatedPlayStreamRequest
import com.fasttv.app.storage.PublicDownloadsSpec
import com.fasttv.app.storage.StorageManager
import com.fasttv.app.subtitles.FastSubEngine
import com.fasttv.app.subtitles.SubtitleHook
import com.fasttv.app.subtitles.SubtitleProcessor
import com.fasttv.app.updater.AppUpdater
import com.fasttv.app.util.AndroidPowerLockManager
import com.fasttv.app.util.FilenameSanitizer
import com.fasttv.app.util.ForegroundActivityTracker
import com.fasttv.app.util.MediaPlayerLauncher
import com.fasttv.app.util.NetworkUtils
import com.fasttv.app.util.PlayStreamLaunchResult
import com.fasttv.app.util.PowerLockHooks
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.File

data class ServerRuntimeState(
    val running: Boolean = false,
    val ip: String = "0.0.0.0",
    val port: Int = 47655,
    val error: String? = null
)

class FastTvContainer(
    context: Context,
    val activityTracker: ForegroundActivityTracker = ForegroundActivityTracker()
) {
    private val appContext = context.applicationContext

    private val defaultDeviceName: String = buildString {
        val model = Build.MODEL?.trim().orEmpty()
        if (model.isNotBlank()) {
            append("Fast TV (")
            append(model.take(20))
            append(")")
        } else {
            append("Fast TV")
        }
    }

    val repository = AppStateRepository(
        stateDir = File(appContext.filesDir, "state"),
        defaultDeviceName = defaultDeviceName
    )
    val storageManager = StorageManager(appContext)
    val pinManager = ConfigPinManager()
    val fastSubEngine = FastSubEngine(
        settingsProvider = { repository.settings.value },
        fallbackSubtitlesDir = storageManager.getManagedSubtitlesDir(),
        publicSubtitleSaver = { videoFile, srtBytes ->
            val inPublic = storageManager.isInPublicDownloadFastTv(videoFile.absolutePath, null)
            if (inPublic) {
                val targetSubName = PublicDownloadsSpec.buildPairedSubtitleName(videoFile.name, "srt")
                val saved = storageManager.publicDownloadsStore.saveSmallFileAtomically(targetSubName, srtBytes)
                runBlocking {
                    repository.attachSubtitleToLibraryItem(
                        videoNameOrPath = videoFile.name,
                        subtitlePath = saved.savedPath,
                        subtitleContentUri = saved.contentUri
                    )
                }
                com.fasttv.app.subtitles.SubtitleBackupStore.clearOrRefreshBackup(
                    backupDir = storageManager.getSubtitleOriginalsDir(),
                    stableName = videoFile.name
                )
                bumpLoopbackSubtitleVersion(videoFile.name)
                saved
            } else {
                null
            }
        }
    )
    val subtitleHook: SubtitleHook = fastSubEngine
    val appUpdater = AppUpdater()
    val powerLocks: PowerLockHooks = AndroidPowerLockManager(appContext)

    private val _serverState = MutableStateFlow(
        ServerRuntimeState(
            running = false,
            ip = NetworkUtils.getLanIpv4Address(),
            port = repository.settings.value.serverPort
        )
    )
    val serverState: StateFlow<ServerRuntimeState> = _serverState.asStateFlow()

    private val _incomingVideoEvents = MutableSharedFlow<IncomingVideoBanner>(extraBufferCapacity = 8)
    val incomingVideoEvents: SharedFlow<IncomingVideoBanner> = _incomingVideoEvents.asSharedFlow()

    private val _subtitlePairEvents = MutableSharedFlow<PendingSubtitlePairRequest>(extraBufferCapacity = 8)
    val subtitlePairEvents: SharedFlow<PendingSubtitlePairRequest> = _subtitlePairEvents.asSharedFlow()

    private val _libraryRefreshSignal = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
    val libraryRefreshSignal: SharedFlow<Unit> = _libraryRefreshSignal.asSharedFlow()

    private val _toastMessages = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val toastMessages: SharedFlow<String> = _toastMessages.asSharedFlow()

    private val _configKeysPushedEvents = MutableSharedFlow<List<String>>(extraBufferCapacity = 8)
    val configKeysPushedEvents: SharedFlow<List<String>> = _configKeysPushedEvents.asSharedFlow()

    @Volatile
    private var activeServer: FastLinkServer? = null

    val downloadEngine = DownloadEngine(
        repository = repository,
        freeSpaceProvider = { dir -> storageManager.getFreeSpaceBytes(dir) },
        onDownloadCompleted = { completed ->
            _libraryRefreshSignal.tryEmit(Unit)
            val savedPath = completed.savedPath
            if (savedPath != null) {
                val file = File(savedPath)
                if (file.exists()) {
                    _incomingVideoEvents.tryEmit(
                        IncomingVideoBanner(
                            fileName = file.name,
                            filePath = file.absolutePath,
                            sizeBytes = file.length()
                        )
                    )
                }
            }
        },
        powerLocks = powerLocks,
        managedSubtitlesDirProvider = { storageManager.getManagedSubtitlesDir() }
    )

    val serverCallbacks = object : FastLinkServerCallbacks {
        override fun getDeviceName(): String = repository.settings.value.deviceName

        override fun getAppVersion(): String = BuildConfig.VERSION_NAME

        override fun getLanIp(): String = NetworkUtils.getLanIpv4Address()

        override fun getStorageDir(): File =
            storageManager.getActiveSaveDir(repository.settings.value.storagePath)

        override fun getTempCacheDir(): File = appContext.cacheDir

        override fun getManagedSubtitlesDir(): File =
            storageManager.getManagedSubtitlesDir()

        override fun getStorageSpace(): StorageSpace =
            storageManager.getActiveStorageSpace(repository.settings.value.storagePath)

        override fun getDownloadSummaries(): List<DownloadSummaryDto> =
            downloadEngine.getSummaries()

        override fun getActiveDownloadCount(): Int =
            downloadEngine.getActiveCount()

        override fun getActiveTransferCount(): Int =
            repository.transfers.value.count {
                it.status == com.fasttv.app.data.model.TransferStatus.RECEIVING
            }

        override fun openUploadSession(
            targetName: String,
            kind: String,
            transferId: String
        ): PendingUploadSession? {
            return if (storageManager.isUsingPublicDownloadsStorage(repository.settings.value.storagePath)) {
                storageManager.publicDownloadsStore.openUploadSession(targetName, transferId)
            } else {
                null
            }
        }

        override fun saveProcessedSubtitle(
            bytes: ByteArray,
            targetName: String,
            pairVideoName: String?
        ): FinalizedUpload? {
            return if (storageManager.isUsingPublicDownloadsStorage(repository.settings.value.storagePath)) {
                storageManager.publicDownloadsStore.saveSmallFileAtomically(targetName, bytes)
            } else {
                null
            }
        }

        override fun resolveFinalizedVideoName(requestedVideoName: String): String {
            return repository.findLibraryItemByName(requestedVideoName)?.name ?: requestedVideoName
        }

        override fun resolveLocalVideoByStableId(stableId: String): LocalMediaSource? {
            return resolvePersistedLocalVideoSource(stableId)
        }

        override fun resolveLocalSubtitleByToken(token: String, rawSegment: String): LocalMediaSource? {
            val videoStableId = token.substringBefore('_').takeIf { it.isNotBlank() } ?: return null
            return resolvePersistedLocalSubtitleSource(videoStableId)
        }

        override fun sweepOrphanedUploads() {
            PublicDownloadsSpec.sweepStaleTempFilesInDir(appContext.cacheDir)
            PublicDownloadsSpec.sweepStaleTempFilesInDir(appContext.externalCacheDir)
            PublicDownloadsSpec.sweepStaleTempFilesInDir(storageManager.getDefaultSaveDir())
            PublicDownloadsSpec.sweepStaleTempFilesInDir(getStorageDir())
            storageManager.publicDownloadsStore.sweepPendingOrphans()
        }

        override suspend fun enqueueLink(request: LinkRequestDto): String {
            val id = downloadEngine.enqueue(
                url = request.url,
                targetDir = getStorageDir(),
                fileName = request.fileName,
                headers = request.headers ?: emptyMap(),
                subtitleUrl = request.subtitleUrl
            )
            _toastMessages.tryEmit("تمت إضافة رابط جديد للتحميل")
            return id
        }

        override suspend fun onTransferUpdated(record: TransferRecord, persist: Boolean) {
            repository.upsertTransfer(record, persist = persist)
        }

        override suspend fun onVideoUploaded(file: File, sizeBytes: Long) {
            onVideoUploaded(
                upload = FinalizedUpload(
                    displayName = file.name,
                    savedPath = file.absolutePath,
                    contentUri = null,
                    file = file
                ),
                sizeBytes = sizeBytes,
                requestedFileName = file.name
            )
        }

        override suspend fun onVideoUploaded(
            upload: FinalizedUpload,
            sizeBytes: Long,
            requestedFileName: String
        ) {
            val matchedSub = if (storageManager.isInPublicDownloadFastTv(upload.savedPath, upload.contentUri)) {
                storageManager.publicDownloadsStore.findMatchingSubtitleEntry(upload.displayName)
            } else {
                null
            }
            val item = MediaItem(
                name = upload.displayName,
                path = upload.savedPath,
                sizeBytes = sizeBytes,
                extension = FilenameSanitizer.extension(upload.displayName).uppercase(),
                lastModified = System.currentTimeMillis(),
                subtitlePath = matchedSub?.path,
                subtitleContentUri = matchedSub?.contentUri,
                sourceTag = if (upload.contentUri != null || storageManager.isInPublicDownloadFastTv(upload.savedPath, upload.contentUri)) {
                    "Download/FastTV"
                } else {
                    null
                },
                isExternal = false,
                contentUri = upload.contentUri
            )
            repository.upsertLibraryItem(item, replacedName = requestedFileName)
            _libraryRefreshSignal.tryEmit(Unit)
            _incomingVideoEvents.tryEmit(
                IncomingVideoBanner(
                    fileName = upload.displayName,
                    filePath = upload.savedPath,
                    sizeBytes = sizeBytes,
                    contentUri = upload.contentUri
                )
            )
        }

        override suspend fun onSubtitleNeedsPairing(subtitleFile: File, targetDir: File) {
            _subtitlePairEvents.tryEmit(
                PendingSubtitlePairRequest(
                    subtitlePath = subtitleFile.absolutePath,
                    subtitleName = subtitleFile.name,
                    targetDir = targetDir.absolutePath
                )
            )
        }

        override suspend fun onSubtitlePaired(videoName: String, subtitleFile: File) {
            onSubtitlePaired(
                videoName = videoName,
                upload = FinalizedUpload(
                    displayName = subtitleFile.name,
                    savedPath = subtitleFile.absolutePath,
                    contentUri = null,
                    file = subtitleFile
                )
            )
        }

        override suspend fun onSubtitlePaired(videoName: String, upload: FinalizedUpload) {
            repository.attachSubtitleToLibraryItem(
                videoNameOrPath = videoName,
                subtitlePath = upload.savedPath,
                subtitleContentUri = upload.contentUri
            )
            com.fasttv.app.subtitles.SubtitleBackupStore.clearOrRefreshBackup(
                backupDir = storageManager.getSubtitleOriginalsDir(),
                stableName = videoName
            )
            bumpLoopbackSubtitleVersion(videoName)
            _libraryRefreshSignal.tryEmit(Unit)
            _toastMessages.tryEmit("تم ربط الترجمة تلقائياً مع $videoName")
        }

        override suspend fun onConfigKeysPush(request: ConfigKeysRequestDto): List<String> {
            val updated = mutableListOf<String>()
            repository.updateSettings { current ->
                var next = current
                request.subdlApiKey?.let {
                    next = next.copy(subdlApiKey = it.trim())
                    updated.add("subdlApiKey")
                }
                request.openSubtitlesApiKey?.let {
                    next = next.copy(openSubtitlesApiKey = it.trim())
                    updated.add("openSubtitlesApiKey")
                }
                request.openSubtitlesBridgeUrl?.let {
                    next = next.copy(openSubtitlesBridgeUrl = AppSettings.normalizeBridgeUrl(it))
                    updated.add("openSubtitlesBridgeUrl")
                }
                request.geminiApiKey?.let {
                    next = next.copy(geminiApiKey = it.trim())
                    updated.add("geminiApiKey")
                }
                request.geminiModel?.let {
                    val trimmed = it.trim().ifBlank { "gemini-2.5-flash" }
                    next = next.copy(geminiModel = trimmed)
                    updated.add("geminiModel")
                }
                request.githubToken?.let {
                    next = next.copy(githubToken = it.trim())
                    updated.add("githubToken")
                }
                next
            }
            _configKeysPushedEvents.tryEmit(updated)
            if (updated.isNotEmpty()) {
                _toastMessages.tryEmit("تم تحديث مفاتيح وإعدادات الخدمة من الهاتف بنجاح (${updated.size})")
            } else {
                _toastMessages.tryEmit("تم التحقق من رمز PIN بنجاح")
            }
            return updated
        }

        override suspend fun onPlayStream(request: ValidatedPlayStreamRequest): PlayStreamLaunchResult {
            val preferredPackage = repository.settings.value.preferredStreamPlayerPackage
            val result = withContext(Dispatchers.Main) {
                val resumedActivity = activityTracker.getResumedActivity()
                val hasBalExemption = activityTracker.hasBalExemption(appContext)
                MediaPlayerLauncher.launchStream(
                    appContext = appContext,
                    resumedActivity = resumedActivity,
                    hasBalExemption = hasBalExemption,
                    request = request,
                    preferredPackage = preferredPackage
                )
            }
            if (result is PlayStreamLaunchResult.Launched) {
                _toastMessages.tryEmit("جارٍ تشغيل البث المباشر: ${request.title}")
            }
            return result
        }
    }

    fun attachServer(server: FastLinkServer) {
        activeServer = server
    }

    fun detachServer() {
        activeServer = null
    }

    fun isServerRunning(): Boolean = activeServer?.isRunning == true

    fun registerLoopbackVideoUrl(videoFile: File, videoContentUri: Uri?): String? {
        val srv = activeServer ?: return null
        if (!srv.isRunning) return null
        val source = AndroidLocalMediaSource(
            context = appContext,
            displayName = videoFile.name,
            contentUri = videoContentUri,
            fallbackFile = videoFile
        )
        return try {
            srv.registerLocalVideo(source)
        } catch (_: Exception) {
            null
        }
    }

    fun registerLoopbackSubtitleUrl(
        videoFile: File,
        subtitlePath: String?,
        subtitleContentUri: Uri?
    ): String? {
        val srv = activeServer ?: return null
        if (!srv.isRunning) return null

        val explicitFile = subtitlePath
            ?.takeIf { !it.startsWith("content://", ignoreCase = true) }
            ?.let { File(it) }
            ?.takeIf { it.exists() && it.isFile && it.length() > 0L }
        val discoveredFile = explicitFile
            ?: SubtitleProcessor.findMatchingSubtitle(videoFile, storageManager.getManagedSubtitlesDir())
        val effectiveUri = subtitleContentUri
            ?: subtitlePath?.takeIf { it.startsWith("content://", ignoreCase = true) }?.let { Uri.parse(it) }

        if (effectiveUri == null && discoveredFile == null) {
            return null
        }

        val displayName = discoveredFile?.name
            ?: subtitlePath?.takeIf { !it.startsWith("content://", ignoreCase = true) }?.let { File(it).name }
            ?: "${FilenameSanitizer.baseName(videoFile.name)}.srt"

        val source = AndroidLocalMediaSource(
            context = appContext,
            displayName = displayName,
            contentUri = effectiveUri,
            fallbackFile = discoveredFile
        )
        return try {
            srv.registerLocalSubtitle(source = source, videoDisplayName = videoFile.name)
        } catch (_: Exception) {
            null
        }
    }

    fun bumpLoopbackSubtitleVersion(videoName: String? = null) {
        activeServer?.bumpSubtitleVersion(videoName)
    }

    private fun resolvePersistedLocalVideoSource(stableId: String): LocalMediaSource? {
        // 1. Persisted library entries
        val persistedMatch = repository.libraryEntries.value.firstOrNull {
            LocalMediaHttpHelper.computeStableVideoId(it.name) == stableId
        }
        if (persistedMatch != null) {
            return AndroidLocalMediaSource(
                context = appContext,
                displayName = persistedMatch.name,
                contentUri = persistedMatch.contentUri?.let { Uri.parse(it) },
                fallbackFile = File(persistedMatch.path)
            )
        }

        // 2. Public Download/FastTV MediaStore.Downloads entries
        val publicEntry = storageManager.publicDownloadsStore.queryFinalizedEntries().firstOrNull {
            FilenameSanitizer.isVideo(it.displayName) &&
                LocalMediaHttpHelper.computeStableVideoId(it.displayName) == stableId
        }
        if (publicEntry != null) {
            return AndroidLocalMediaSource(
                context = appContext,
                displayName = publicEntry.displayName,
                contentUri = Uri.parse(publicEntry.contentUri),
                fallbackFile = File(publicEntry.path)
            )
        }

        // 3. Managed FastTV directories on disk
        val managedDirs = storageManager.getManagedFastTvDirs(repository.settings.value.storagePath)
        for (dir in managedDirs) {
            val match = dir.listFiles()?.firstOrNull { file ->
                file.isFile &&
                    FilenameSanitizer.isVideo(file.name) &&
                    LocalMediaHttpHelper.computeStableVideoId(file.name) == stableId
            }
            if (match != null) {
                return AndroidLocalMediaSource(
                    context = appContext,
                    displayName = match.name,
                    contentUri = null,
                    fallbackFile = match
                )
            }
        }
        return null
    }

    private fun resolvePersistedLocalSubtitleSource(videoStableId: String): LocalMediaSource? {
        // 1. Persisted library entries
        val persistedVideo = repository.libraryEntries.value.firstOrNull {
            LocalMediaHttpHelper.computeStableVideoId(it.name) == videoStableId
        }
        if (persistedVideo != null) {
            val subUri = persistedVideo.subtitleContentUri?.let { Uri.parse(it) }
            val subFile = persistedVideo.subtitlePath?.let { File(it) }?.takeIf { it.exists() && it.length() > 0L }
                ?: SubtitleProcessor.findMatchingSubtitle(File(persistedVideo.path), storageManager.getManagedSubtitlesDir())
            if (subUri != null || subFile != null) {
                val subName = subFile?.name ?: "${FilenameSanitizer.baseName(persistedVideo.name)}.srt"
                return AndroidLocalMediaSource(
                    context = appContext,
                    displayName = subName,
                    contentUri = subUri,
                    fallbackFile = subFile
                )
            }
        }

        // 2. Public Download/FastTV MediaStore.Downloads entries
        val publicEntries = storageManager.publicDownloadsStore.queryFinalizedEntries()
        val publicVideo = publicEntries.firstOrNull {
            FilenameSanitizer.isVideo(it.displayName) &&
                LocalMediaHttpHelper.computeStableVideoId(it.displayName) == videoStableId
        }
        if (publicVideo != null) {
            val matchedSub = storageManager.publicDownloadsStore.findMatchingSubtitleEntry(publicVideo.displayName)
            if (matchedSub != null) {
                return AndroidLocalMediaSource(
                    context = appContext,
                    displayName = matchedSub.displayName,
                    contentUri = Uri.parse(matchedSub.contentUri),
                    fallbackFile = File(matchedSub.path)
                )
            }
            val managedSub = SubtitleProcessor.findMatchingSubtitle(
                File(publicVideo.path),
                storageManager.getManagedSubtitlesDir()
            )
            if (managedSub != null) {
                return AndroidLocalMediaSource(
                    context = appContext,
                    displayName = managedSub.name,
                    contentUri = null,
                    fallbackFile = managedSub
                )
            }
        }
        return null
    }

    fun cancelTransfer(transferId: String) {
        activeServer?.cancelTransfer(transferId)
    }

    fun updateServerStatus(running: Boolean, ip: String, port: Int, error: String? = null) {
        _serverState.value = ServerRuntimeState(
            running = running,
            ip = ip,
            port = port,
            error = error
        )
    }

    fun emitLibraryRefresh() {
        _libraryRefreshSignal.tryEmit(Unit)
    }

    fun emitToast(message: String) {
        _toastMessages.tryEmit(message)
    }
}
