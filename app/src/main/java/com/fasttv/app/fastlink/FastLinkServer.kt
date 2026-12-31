package com.fasttv.app.fastlink

import android.util.Log
import com.fasttv.app.data.model.AppSettings
import com.fasttv.app.data.model.ConfigKeysRequestDto
import com.fasttv.app.data.model.ConfigKeysResponseDto
import com.fasttv.app.data.model.DeviceInfoDto
import com.fasttv.app.data.model.DownloadSummaryDto
import com.fasttv.app.data.model.ErrorResponseDto
import com.fasttv.app.data.model.LinkAcceptedDto
import com.fasttv.app.data.model.LinkRequestDto
import com.fasttv.app.data.model.PlayStreamResponseDto
import com.fasttv.app.data.model.RootServiceDto
import com.fasttv.app.data.model.ServerStatusDto
import com.fasttv.app.data.model.TransferRecord
import com.fasttv.app.data.model.TransferStatus
import com.fasttv.app.data.model.TransferSummaryDto
import com.fasttv.app.data.model.UploadCheckRequestDto
import com.fasttv.app.data.model.UploadCheckResponseDto
import com.fasttv.app.data.model.UploadSuccessDto
import com.fasttv.app.storage.FileAtomicPendingUploadSession
import com.fasttv.app.storage.PublicDownloadsSpec
import com.fasttv.app.subtitles.SubtitleProcessor
import com.fasttv.app.util.FilenameSanitizer
import com.fasttv.app.util.Formatters
import com.fasttv.app.util.NoOpPowerLockHooks
import com.fasttv.app.util.PlayStreamLaunchResult
import com.fasttv.app.util.PowerLockHooks
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.net.URI
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

data class StorageSpace(
    val freeBytes: Long,
    val totalBytes: Long,
    val storagePath: String
)

data class FinalizedUpload(
    val displayName: String,
    val savedPath: String,
    val contentUri: String? = null,
    val file: File? = null
)

interface PendingUploadSession {
    fun openOutputStream(): OutputStream
    fun finalizeUpload(): FinalizedUpload
    fun abortAndDelete()
}

interface FastLinkServerCallbacks {
    fun getDeviceName(): String
    fun getAppVersion(): String
    fun getLanIp(): String
    fun getStorageDir(): File
    fun getTempCacheDir(): File? = null
    fun getManagedSubtitlesDir(): File? = null
    fun getStorageSpace(): StorageSpace
    fun getDownloadSummaries(): List<DownloadSummaryDto>
    fun getActiveDownloadCount(): Int
    fun getActiveTransferCount(): Int
    suspend fun enqueueLink(request: LinkRequestDto): String
    suspend fun onTransferUpdated(record: TransferRecord, persist: Boolean)
    suspend fun onVideoUploaded(file: File, sizeBytes: Long)
    suspend fun onVideoUploaded(upload: FinalizedUpload, sizeBytes: Long, requestedFileName: String) {
        upload.file?.let { onVideoUploaded(it, sizeBytes) }
    }
    suspend fun onSubtitleNeedsPairing(subtitleFile: File, targetDir: File)
    suspend fun onSubtitlePaired(videoName: String, subtitleFile: File)
    suspend fun onSubtitlePaired(videoName: String, upload: FinalizedUpload) {
        upload.file?.let { onSubtitlePaired(videoName, it) }
    }
    fun openUploadSession(targetName: String, kind: String, transferId: String): PendingUploadSession? = null
    fun saveProcessedSubtitle(bytes: ByteArray, targetName: String, pairVideoName: String?): FinalizedUpload? = null
    fun resolveFinalizedVideoName(requestedVideoName: String): String = requestedVideoName
    fun sweepOrphanedUploads() {
        PublicDownloadsSpec.sweepStaleTempFilesInDir(getStorageDir())
        PublicDownloadsSpec.sweepStaleTempFilesInDir(getTempCacheDir())
    }
    suspend fun onConfigKeysPush(request: ConfigKeysRequestDto): List<String> = emptyList()
    suspend fun onPlayStream(request: ValidatedPlayStreamRequest): PlayStreamLaunchResult =
        PlayStreamLaunchResult.ForegroundRequired()
}

class FastLinkServer(
    private val callbacks: FastLinkServerCallbacks,
    private val powerLocks: PowerLockHooks = NoOpPowerLockHooks,
    private val json: Json = DefaultJson,
    private val pinManager: ConfigPinManager = ConfigPinManager(),
    private val uploadWriter: PooledUploadStreamWriter = PooledUploadStreamWriter(),
    private val maxConcurrentUploads: Int = MAX_CONCURRENT_UPLOADS,
    private val diagnosticsLogger: (String) -> Unit = { msg ->
        try {
            Log.i(UPLOAD_LOG_TAG, msg)
        } catch (_: Throwable) {
        }
    }
) {
    private var rawServer: RawHttpServer? = null
    private val uploadSemaphore = Semaphore(maxConcurrentUploads.coerceAtLeast(1), true)
    private val activeCancelFlags = ConcurrentHashMap<String, AtomicBoolean>()
    private val activeUploadExchanges = ConcurrentHashMap<String, RawHttpExchange>()
    private val activeTransfers = ConcurrentHashMap<String, TransferRecord>()

    @Volatile
    var actualPort: Int = 0
        private set

    val isRunning: Boolean
        get() = rawServer?.isRunning == true && actualPort > 0

    fun start(requestedPort: Int = DEFAULT_PORT): Int {
        if (rawServer?.isRunning == true) return actualPort

        // Sweep stale partial/pending upload artifacts BEFORE accepting any new connections
        try {
            callbacks.sweepOrphanedUploads()
        } catch (_: Exception) {
        }

        val candidatePorts = if (requestedPort == 0) {
            listOf(0)
        } else {
            (requestedPort..(requestedPort + 10)).toList() + listOf(0)
        }

        var lastError: Throwable? = null
        for (port in candidatePorts) {
            try {
                val created = RawHttpServer(host = "0.0.0.0") { exchange ->
                    routeExchange(exchange)
                }
                val resolvedPort = created.start(port)
                rawServer = created
                actualPort = resolvedPort
                return resolvedPort
            } catch (t: Throwable) {
                lastError = t
            }
        }
        throw IllegalStateException("Failed to start FastLink HTTP server", lastError)
    }

    fun stop() {
        activeCancelFlags.values.forEach { it.set(true) }
        activeCancelFlags.clear()
        activeUploadExchanges.values.forEach { it.forceCloseSocket() }
        activeUploadExchanges.clear()
        val current = rawServer
        rawServer = null
        actualPort = 0
        try {
            current?.stop()
        } catch (_: Exception) {
        }
    }

    fun cancelTransfer(transferId: String) {
        activeCancelFlags[transferId]?.set(true)
        activeUploadExchanges[transferId]?.forceCloseSocket()
    }

    fun buildDeviceInfo(): DeviceInfoDto {
        val space = callbacks.getStorageSpace()
        return DeviceInfoDto(
            protocol = PROTOCOL_NAME,
            app = APP_NAME,
            appVersion = callbacks.getAppVersion(),
            deviceName = callbacks.getDeviceName(),
            ip = callbacks.getLanIp(),
            port = actualPort,
            freeBytes = space.freeBytes,
            totalBytes = space.totalBytes,
            storagePath = space.storagePath,
            activeTransfers = activeTransfers.values.count { it.status == TransferStatus.RECEIVING },
            activeDownloads = callbacks.getActiveDownloadCount()
        )
    }

    private fun routeExchange(exchange: RawHttpExchange) {
        when (exchange.path) {
            "/" -> {
                if (exchange.method != "GET") {
                    exchange.respondMethodNotAllowed("GET")
                    return
                }
                val acceptsHtml = exchange.header("Accept")
                    ?.contains("text/html", ignoreCase = true) == true
                if (acceptsHtml) {
                    exchange.respondRedirect("/setup", permanent = false)
                } else {
                    exchange.respondJson(200, json.encodeToString(RootServiceDto()))
                }
            }

            "/setup" -> {
                if (exchange.method != "GET") {
                    exchange.respondMethodNotAllowed("GET")
                    return
                }
                exchange.respondText(
                    statusCode = 200,
                    contentType = HTML_CONTENT_TYPE,
                    body = FastLinkSetupPage.buildHtml(callbacks.getDeviceName()),
                    extraHeaders = mapOf("Cache-Control" to "no-store")
                )
            }

            "/api/v1/info" -> {
                if (exchange.method != "GET") {
                    exchange.respondMethodNotAllowed("GET")
                    return
                }
                val info = buildDeviceInfo()
                exchange.respondJson(200, json.encodeToString(info))
            }

            "/api/v1/status" -> {
                if (exchange.method != "GET") {
                    exchange.respondMethodNotAllowed("GET")
                    return
                }
                val downloads = callbacks.getDownloadSummaries()
                val transferList = activeTransfers.values
                    .sortedByDescending { it.updatedAt }
                    .take(50)
                    .map {
                        TransferSummaryDto(
                            id = it.id,
                            fileName = it.fileName,
                            kind = it.kind,
                            status = it.status.name.lowercase(),
                            bytesTransferred = it.bytesTransferred,
                            totalBytes = it.totalBytes,
                            speedBytesPerSec = it.speedBytesPerSec,
                            savedPath = it.savedPath,
                            error = it.error
                        )
                    }
                val dto = ServerStatusDto(
                    protocol = PROTOCOL_NAME,
                    activeTransfers = activeTransfers.values.count { it.status == TransferStatus.RECEIVING },
                    activeDownloads = callbacks.getActiveDownloadCount(),
                    transfers = transferList,
                    downloads = downloads
                )
                exchange.respondJson(200, json.encodeToString(dto))
            }

            "/api/v1/link" -> {
                if (exchange.method != "POST") {
                    exchange.respondMethodNotAllowed("POST")
                    return
                }
                handleLinkRequest(exchange)
            }

            "/api/v1/upload/check" -> {
                if (exchange.method != "POST") {
                    exchange.respondMethodNotAllowed("POST")
                    return
                }
                handleUploadCheck(exchange)
            }

            "/api/v1/upload" -> {
                if (exchange.method != "POST") {
                    exchange.respondMethodNotAllowed("POST")
                    return
                }
                handleStreamingUpload(exchange)
            }

            "/api/v1/play-stream" -> {
                if (exchange.method != "POST") {
                    exchange.respondMethodNotAllowed("POST")
                    return
                }
                handlePlayStream(exchange)
            }

            "/api/v1/config/keys" -> {
                if (exchange.method != "POST") {
                    exchange.respondMethodNotAllowed("POST")
                    return
                }
                handleConfigKeys(exchange)
            }

            else -> {
                exchange.respondError(404, "Not found: ${exchange.path}")
            }
        }
    }

    private fun handleLinkRequest(exchange: RawHttpExchange) {
        val raw = exchange.readBodyText()
        val request = try {
            json.decodeFromString<LinkRequestDto>(raw)
        } catch (e: Exception) {
            exchange.respondError(400, "Invalid JSON payload: ${e.message}")
            return
        }

        val uri = try {
            URI(request.url.trim())
        } catch (_: Exception) {
            exchange.respondError(400, "Invalid URL")
            return
        }
        val scheme = uri.scheme?.lowercase()
        if (scheme != "http" && scheme != "https") {
            exchange.respondError(400, "Only http:// and https:// URLs are supported")
            return
        }

        if (!request.subtitleUrl.isNullOrBlank()) {
            val subScheme = try {
                URI(request.subtitleUrl.trim()).scheme?.lowercase()
            } catch (_: Exception) {
                null
            }
            if (subScheme != "http" && subScheme != "https") {
                exchange.respondError(400, "Invalid subtitleUrl scheme")
                return
            }
        }

        val id = runBlocking { callbacks.enqueueLink(request) }
        exchange.respondJson(202, json.encodeToString(LinkAcceptedDto(id = id, status = "queued")))
    }

    private fun handleUploadCheck(exchange: RawHttpExchange) {
        val raw = exchange.readBodyText()
        val request = try {
            json.decodeFromString<UploadCheckRequestDto>(raw)
        } catch (e: Exception) {
            exchange.respondError(400, "Invalid JSON payload: ${e.message}")
            return
        }

        val safeName = FilenameSanitizer.sanitizeStrict(request.fileName)
        val required = safeAddSafetyMargin(request.sizeBytes.coerceAtLeast(0L))
        if (safeName == null) {
            val space = callbacks.getStorageSpace()
            val resp = UploadCheckResponseDto(
                accepted = false,
                reason = "Invalid or unsafe filename",
                freeBytes = space.freeBytes,
                requiredBytes = required
            )
            exchange.respondJson(200, json.encodeToString(resp))
            return
        }

        val space = callbacks.getStorageSpace()
        val accepted = request.sizeBytes >= 0L && space.freeBytes >= required
        val resp = UploadCheckResponseDto(
            accepted = accepted,
            reason = if (accepted) null else "Insufficient storage space (requires ${Formatters.SAFETY_MARGIN_BYTES / (1024 * 1024)} MB safety margin)",
            freeBytes = space.freeBytes,
            requiredBytes = required
        )
        exchange.respondJson(200, json.encodeToString(resp))
    }

    private fun handlePlayStream(exchange: RawHttpExchange) {
        val raw = exchange.readBodyText()
        when (val validated = PlayStreamValidator.parseAndValidate(raw, json)) {
            is PlayStreamValidationResult.Invalid -> {
                exchange.respondError(400, validated.reason)
            }
            is PlayStreamValidationResult.Valid -> {
                when (val result = runBlocking { callbacks.onPlayStream(validated.request) }) {
                    is PlayStreamLaunchResult.Launched -> {
                        exchange.respondJson(
                            200,
                            json.encodeToString(PlayStreamResponseDto(status = "ok", message = result.message))
                        )
                    }
                    is PlayStreamLaunchResult.ForegroundRequired -> {
                        // Return 409 Conflict (never 404/405/501) so phone knows TV app must be opened
                        exchange.respondError(409, result.message)
                    }
                    is PlayStreamLaunchResult.Failed -> {
                        // Return 500 Internal Server Error (never 404/405/501) when launch fails
                        exchange.respondError(500, result.message)
                    }
                }
            }
        }
    }

    private fun handleConfigKeys(exchange: RawHttpExchange) {
        val raw = exchange.readBodyText()
        val request = try {
            json.decodeFromString<ConfigKeysRequestDto>(raw)
        } catch (e: Exception) {
            exchange.respondError(400, "Invalid JSON payload: ${e.message}")
            return
        }

        if (!pinManager.validateAndConsume(request.pin)) {
            exchange.respondError(403, "Invalid or expired PIN")
            return
        }

        val sanitizedRequest = request.copy(
            pin = request.pin.trim(),
            subdlApiKey = request.subdlApiKey?.trim(),
            openSubtitlesApiKey = request.openSubtitlesApiKey?.trim(),
            openSubtitlesBridgeUrl = request.openSubtitlesBridgeUrl?.let {
                AppSettings.normalizeBridgeUrl(it)
            },
            geminiApiKey = request.geminiApiKey?.trim(),
            geminiModel = request.geminiModel?.trim(),
            githubToken = request.githubToken?.trim()
        )
        val updatedFields = runBlocking { callbacks.onConfigKeysPush(sanitizedRequest) }
        exchange.respondJson(
            200,
            json.encodeToString(ConfigKeysResponseDto(status = "ok", updatedFields = updatedFields))
        )
    }

    private fun handleStreamingUpload(exchange: RawHttpExchange) {
        if (!uploadSemaphore.tryAcquire()) {
            exchange.respondError(503, "Too many concurrent uploads")
            return
        }

        try {
            val rawFileNameHeader = exchange.header(HEADER_FILENAME)
            val rawKindHeader = exchange.header(HEADER_KIND)?.lowercase()?.trim()
            val rawTotalBytesHeader = exchange.header(HEADER_TOTAL_BYTES)
            val rawFileSizeHeader = exchange.header(HEADER_FILE_SIZE)
            val rawPairVideoHeader = exchange.header(HEADER_PAIR_VIDEO)
            val rawSha256Header = exchange.header(HEADER_SHA256)?.trim()?.lowercase()
            val contentLengthBytes: Long? = if (exchange.isChunked) null else exchange.contentLength

            if (rawFileNameHeader.isNullOrBlank()) {
                exchange.respondError(400, "Missing $HEADER_FILENAME header")
                return
            }
            val decodedFileName = FilenameSanitizer.decodeHeaderValue(rawFileNameHeader)
            val safeFileName = FilenameSanitizer.sanitizeStrict(decodedFileName)
            if (safeFileName == null) {
                exchange.respondError(400, "Invalid or unsafe filename")
                return
            }

            val kind = when (rawKindHeader) {
                "video", "subtitle", "other" -> rawKindHeader
                else -> {
                    exchange.respondError(400, "Invalid or missing $HEADER_KIND header")
                    return
                }
            }

            val declaredTotalBytes: Long = rawTotalBytesHeader?.trim()?.toLongOrNull() ?: -1L
            val declaredFileSizeBytes: Long = rawFileSizeHeader?.trim()?.toLongOrNull() ?: -1L
            val fallbackContentLen: Long = contentLengthBytes?.takeIf { it >= 0L } ?: -1L
            if (declaredTotalBytes < 0L && declaredFileSizeBytes < 0L && fallbackContentLen < 0L) {
                exchange.respondError(400, "Invalid or missing $HEADER_TOTAL_BYTES header")
                return
            }

            // Determine strict expected byte count from Content-Length, X-FastLink-File-Size, and/or X-FastLink-Total-Bytes
            val expectedBytes: Long = when {
                declaredFileSizeBytes > 0L -> declaredFileSizeBytes
                declaredTotalBytes > 0L -> declaredTotalBytes
                fallbackContentLen > 0L -> fallbackContentLen
                else -> 0L
            }

            val decodedPairVideo = rawPairVideoHeader
                ?.takeIf { it.isNotBlank() }
                ?.let { FilenameSanitizer.decodeHeaderValue(it) }
                ?.let { FilenameSanitizer.sanitizeStrict(it) }
            if (!rawPairVideoHeader.isNullOrBlank() && decodedPairVideo == null) {
                exchange.respondError(400, "Invalid $HEADER_PAIR_VIDEO header")
                return
            }

            val space = callbacks.getStorageSpace()
            val requiredBytes = safeAddSafetyMargin(expectedBytes)
            if (space.freeBytes < requiredBytes) {
                exchange.respondError(
                    507,
                    "Insufficient storage space: free=${space.freeBytes}, required=$requiredBytes"
                )
                return
            }

            val storageDir = callbacks.getStorageDir()
            if (!storageDir.exists()) storageDir.mkdirs()

            val isSubtitleUpload = kind == "subtitle" ||
                (kind == "other" && FilenameSanitizer.isSubtitleOrSupportedArchive(safeFileName))

            val transferId = UUID.randomUUID().toString()
            val cancelFlag = AtomicBoolean(false)
            activeCancelFlags[transferId] = cancelFlag
            activeUploadExchanges[transferId] = exchange

            var transferRecord = TransferRecord(
                id = transferId,
                fileName = safeFileName,
                kind = kind,
                status = TransferStatus.RECEIVING,
                bytesTransferred = 0L,
                totalBytes = expectedBytes,
                speedBytesPerSec = 0L,
                savedPath = null,
                savedContentUri = null
            )
            activeTransfers[transferId] = transferRecord
            runBlocking { callbacks.onTransferUpdated(transferRecord, persist = false) }

            // Compute SHA-256 ONLY if X-FastLink-Sha256 is explicitly present and non-blank
            val shouldComputeSha256 = !rawSha256Header.isNullOrBlank()
            val bytesWrittenCounter = AtomicLong(0L)
            powerLocks.acquire()

            val tempDirForSub = (callbacks.getTempCacheDir() ?: storageDir).apply {
                if (!exists()) mkdirs()
            }
            var pendingSession: PendingUploadSession? = null
            var tempSubPartFile: File? = null
            var tempSubWorkDir: File? = null
            var finalizedSuccessfully = false

            try {
                exchange.setReadTimeoutMs(RawHttpServer.UPLOAD_SO_TIMEOUT_MS)
                exchange.sendContinueIfNeeded()
                val bodyIn = exchange.bodyInputStream()

                val outputStream: OutputStream = if (isSubtitleUpload) {
                    val tmp = File(tempDirForSub, ".fastlink_${transferId}_${safeFileName}.part")
                    tempSubPartFile = tmp
                    FileOutputStream(tmp)
                } else {
                    val session = callbacks.openUploadSession(safeFileName, kind, transferId)
                        ?: FileAtomicPendingUploadSession(storageDir, safeFileName, transferId)
                    pendingSession = session
                    session.openOutputStream()
                }

                // Write directly to OutputStream (FileOutputStream / MediaStore PFD FileOutputStream — zero extra buffering)
                val stats = outputStream.use { out ->
                    uploadWriter.transferBlocking(
                        inputStream = bodyIn,
                        outputStream = out,
                        cancelFlag = cancelFlag,
                        computeSha256 = shouldComputeSha256,
                        bytesWrittenCounter = bytesWrittenCounter,
                        onAbort = { exchange.forceCloseSocket() },
                        onProgress = { writtenNow, speedBytesPerSec, nowMs ->
                            transferRecord = transferRecord.copy(
                                bytesTransferred = writtenNow,
                                speedBytesPerSec = speedBytesPerSec,
                                updatedAt = nowMs
                            )
                            activeTransfers[transferId] = transferRecord
                            runBlocking { callbacks.onTransferUpdated(transferRecord, persist = false) }
                        }
                    )
                }

                if (cancelFlag.get()) {
                    throw CancellationException("Transfer cancelled by user")
                }

                val bytesWritten = stats.bytesWritten

                // Strict completeness check: verify bytesWritten matches every positive declared size header
                val sizeMismatchReason: String? = when {
                    expectedBytes > 0L && bytesWritten != expectedBytes ->
                        "Incomplete upload: expected $expectedBytes bytes, received $bytesWritten"
                    declaredTotalBytes > 0L && bytesWritten != declaredTotalBytes ->
                        "Incomplete upload: expected $declaredTotalBytes bytes, received $bytesWritten"
                    declaredFileSizeBytes > 0L && bytesWritten != declaredFileSizeBytes ->
                        "Incomplete upload: expected $declaredFileSizeBytes bytes, received $bytesWritten"
                    contentLengthBytes != null && contentLengthBytes > 0L && bytesWritten != contentLengthBytes ->
                        "Incomplete upload: expected $contentLengthBytes bytes, received $bytesWritten"
                    else -> null
                }
                if (sizeMismatchReason != null) {
                    pendingSession?.abortAndDelete()
                    tempSubPartFile?.delete()
                    transferRecord = transferRecord.copy(
                        status = TransferStatus.FAILED,
                        bytesTransferred = bytesWritten,
                        speedBytesPerSec = 0L,
                        savedPath = null,
                        savedContentUri = null,
                        error = sizeMismatchReason,
                        updatedAt = System.currentTimeMillis()
                    )
                    activeTransfers[transferId] = transferRecord
                    runBlocking { callbacks.onTransferUpdated(transferRecord, persist = true) }
                    exchange.respondError(400, sizeMismatchReason)
                    return
                }

                diagnosticsLogger(
                    String.format(
                        Locale.US,
                        "Upload complete: file=%s bytes=%d durationMs=%d avg=%.2f MB/s readCalls=%d avgReadKiB=%.1f socketWaitMs=%d diskWaitMs=%d backpressureWaitMs=%d sha256=%s",
                        safeFileName,
                        stats.bytesWritten,
                        stats.durationMs,
                        stats.averageMbPerSec,
                        stats.readCalls,
                        stats.avgReadKiB,
                        stats.socketWaitMs,
                        stats.diskWaitMs,
                        stats.backpressureWaitMs,
                        if (shouldComputeSha256) "verified" else "skipped"
                    )
                )

                // Optional SHA-256 verification
                if (shouldComputeSha256 && !rawSha256Header.isNullOrBlank()) {
                    val computed = stats.sha256Hex.orEmpty()
                    if (!computed.equals(rawSha256Header, ignoreCase = true)) {
                        pendingSession?.abortAndDelete()
                        tempSubPartFile?.delete()
                        transferRecord = transferRecord.copy(
                            status = TransferStatus.FAILED,
                            bytesTransferred = bytesWritten,
                            speedBytesPerSec = 0L,
                            savedPath = null,
                            savedContentUri = null,
                            error = "SHA-256 checksum mismatch",
                            updatedAt = System.currentTimeMillis()
                        )
                        activeTransfers[transferId] = transferRecord
                        runBlocking { callbacks.onTransferUpdated(transferRecord, persist = true) }
                        exchange.respondError(422, "SHA-256 checksum mismatch")
                        return
                    }
                }

                val finalized: FinalizedUpload
                var pairedSubtitleName: String? = null

                if (isSubtitleUpload) {
                    val workDir = File(tempDirForSub, ".fastlink_subwork_${transferId}").apply { mkdirs() }
                    tempSubWorkDir = workDir
                    val rawSubFile = File(workDir, safeFileName)
                    val srcPart = tempSubPartFile!!
                    if (!srcPart.renameTo(rawSubFile)) {
                        srcPart.copyTo(rawSubFile, overwrite = true)
                        srcPart.delete()
                    }
                    val resolvedPairVideo = decodedPairVideo?.let { callbacks.resolveFinalizedVideoName(it) }
                    val processedInWork = SubtitleProcessor.processIncomingSubtitle(
                        rawFile = rawSubFile,
                        targetDir = workDir,
                        pairVideoName = resolvedPairVideo,
                        deleteSource = true
                    )
                    if (processedInWork == null || !processedInWork.exists()) {
                        transferRecord = transferRecord.copy(
                            status = TransferStatus.FAILED,
                            bytesTransferred = bytesWritten,
                            speedBytesPerSec = 0L,
                            savedPath = null,
                            savedContentUri = null,
                            error = "No valid subtitle file found in upload",
                            updatedAt = System.currentTimeMillis()
                        )
                        activeTransfers[transferId] = transferRecord
                        runBlocking { callbacks.onTransferUpdated(transferRecord, persist = true) }
                        exchange.respondError(400, "No valid subtitle file (.srt/.vtt/.ass) found")
                        return
                    }

                    val targetSubName = if (!resolvedPairVideo.isNullOrBlank()) {
                        PublicDownloadsSpec.buildPairedSubtitleName(resolvedPairVideo, "srt")
                    } else {
                        processedInWork.name
                    }
                    val processedBytes = processedInWork.readBytes()

                    val savedViaPublicStore = callbacks.saveProcessedSubtitle(
                        bytes = processedBytes,
                        targetName = targetSubName,
                        pairVideoName = resolvedPairVideo
                    )
                    finalized = if (savedViaPublicStore != null) {
                        savedViaPublicStore
                    } else {
                        val destFile = if (!resolvedPairVideo.isNullOrBlank()) {
                            File(storageDir, targetSubName)
                        } else {
                            FilenameSanitizer.deduplicateFile(storageDir, targetSubName)
                        }
                        destFile.writeBytes(processedBytes)
                        FinalizedUpload(
                            displayName = destFile.name,
                            savedPath = destFile.absolutePath,
                            contentUri = null,
                            file = destFile
                        )
                    }
                    finalizedSuccessfully = true

                    if (!resolvedPairVideo.isNullOrBlank()) {
                        finalized.file?.let { savedFile ->
                            SubtitleProcessor.clearStaleMappedSubtitle(
                                videoFile = File(storageDir, resolvedPairVideo),
                                savedFile = savedFile,
                                managedSubtitlesDir = callbacks.getManagedSubtitlesDir()
                            )
                        }
                        pairedSubtitleName = finalized.displayName
                        runBlocking { callbacks.onSubtitlePaired(resolvedPairVideo, finalized) }
                    } else {
                        val fileForPairing = finalized.file ?: File(finalized.savedPath)
                        runBlocking { callbacks.onSubtitleNeedsPairing(fileForPairing, storageDir) }
                    }
                } else {
                    finalized = pendingSession!!.finalizeUpload()
                    finalizedSuccessfully = true
                    if (kind == "video" || FilenameSanitizer.isVideo(finalized.displayName)) {
                        runBlocking {
                            callbacks.onVideoUploaded(
                                upload = finalized,
                                sizeBytes = bytesWritten,
                                requestedFileName = safeFileName
                            )
                        }
                    }
                }

                transferRecord = transferRecord.copy(
                    fileName = finalized.displayName,
                    status = TransferStatus.COMPLETED,
                    bytesTransferred = bytesWritten,
                    totalBytes = if (expectedBytes > 0L) expectedBytes else bytesWritten,
                    speedBytesPerSec = 0L,
                    savedPath = finalized.savedPath,
                    savedContentUri = finalized.contentUri,
                    pairedSubtitle = pairedSubtitleName,
                    updatedAt = System.currentTimeMillis()
                )
                activeTransfers[transferId] = transferRecord
                runBlocking { callbacks.onTransferUpdated(transferRecord, persist = true) }

                val response = UploadSuccessDto(
                    status = "ok",
                    savedFileName = finalized.displayName,
                    savedPath = finalized.savedPath,
                    bytes = bytesWritten,
                    pairedSubtitle = pairedSubtitleName
                )
                exchange.respondJson(200, json.encodeToString(response))
            } catch (ce: CancellationException) {
                if (!finalizedSuccessfully) {
                    pendingSession?.abortAndDelete()
                }
                transferRecord = transferRecord.copy(
                    status = TransferStatus.CANCELLED,
                    bytesTransferred = bytesWrittenCounter.get(),
                    speedBytesPerSec = 0L,
                    savedPath = null,
                    savedContentUri = null,
                    error = "تم إلغاء النقل",
                    updatedAt = System.currentTimeMillis()
                )
                activeTransfers[transferId] = transferRecord
                runBlocking { callbacks.onTransferUpdated(transferRecord, persist = true) }
                try {
                    exchange.respondError(499, "Transfer cancelled")
                } catch (_: Exception) {
                }
            } catch (eof: EOFException) {
                if (!finalizedSuccessfully) {
                    pendingSession?.abortAndDelete()
                }
                transferRecord = transferRecord.copy(
                    status = TransferStatus.FAILED,
                    bytesTransferred = bytesWrittenCounter.get(),
                    speedBytesPerSec = 0L,
                    savedPath = null,
                    savedContentUri = null,
                    error = eof.message ?: "Truncated upload",
                    updatedAt = System.currentTimeMillis()
                )
                activeTransfers[transferId] = transferRecord
                runBlocking { callbacks.onTransferUpdated(transferRecord, persist = true) }
                try {
                    exchange.respondError(400, eof.message ?: "Truncated upload")
                } catch (_: Exception) {
                }
            } catch (e: Exception) {
                if (!finalizedSuccessfully) {
                    pendingSession?.abortAndDelete()
                }
                transferRecord = transferRecord.copy(
                    status = TransferStatus.FAILED,
                    bytesTransferred = bytesWrittenCounter.get(),
                    speedBytesPerSec = 0L,
                    savedPath = null,
                    savedContentUri = null,
                    error = e.message ?: "Upload failed",
                    updatedAt = System.currentTimeMillis()
                )
                activeTransfers[transferId] = transferRecord
                runBlocking { callbacks.onTransferUpdated(transferRecord, persist = true) }
                try {
                    exchange.respondError(500, e.message ?: "Upload failed")
                } catch (_: Exception) {
                }
            } finally {
                if (!finalizedSuccessfully) {
                    pendingSession?.abortAndDelete()
                }
                try {
                    if (tempSubPartFile?.exists() == true) tempSubPartFile.delete()
                } catch (_: Exception) {
                }
                try {
                    if (tempSubWorkDir?.exists() == true) tempSubWorkDir.deleteRecursively()
                } catch (_: Exception) {
                }
                activeUploadExchanges.remove(transferId)
                activeCancelFlags.remove(transferId)
                powerLocks.release()
            }
        } finally {
            uploadSemaphore.release()
        }
    }

    private fun safeAddSafetyMargin(bytes: Long): Long {
        val clean = bytes.coerceAtLeast(0L)
        return if (clean > Long.MAX_VALUE - Formatters.SAFETY_MARGIN_BYTES) {
            Long.MAX_VALUE
        } else {
            clean + Formatters.SAFETY_MARGIN_BYTES
        }
    }

    private fun RawHttpExchange.respondJson(statusCode: Int, body: String) {
        respondText(statusCode, RawHttpServer.JSON_CONTENT_TYPE, body)
    }

    private fun RawHttpExchange.respondError(statusCode: Int, message: String) {
        respondText(
            statusCode = statusCode,
            contentType = RawHttpServer.JSON_CONTENT_TYPE,
            body = json.encodeToString(ErrorResponseDto(message = message))
        )
    }

    private fun RawHttpExchange.respondMethodNotAllowed(allowedMethod: String) {
        respondText(
            statusCode = 405,
            contentType = RawHttpServer.JSON_CONTENT_TYPE,
            body = json.encodeToString(ErrorResponseDto(message = "Method $method not allowed")),
            extraHeaders = mapOf("Allow" to allowedMethod)
        )
    }

    companion object {
        const val PROTOCOL_NAME = "fastlink-v1"
        const val APP_NAME = "FastTV"
        const val DEFAULT_PORT = 47655
        const val MAX_CONCURRENT_UPLOADS = 2
        const val HEADER_FILENAME = "X-FastLink-Filename"
        const val HEADER_KIND = "X-FastLink-Kind"
        const val HEADER_TOTAL_BYTES = "X-FastLink-Total-Bytes"
        const val HEADER_FILE_SIZE = "X-FastLink-File-Size"
        const val HEADER_PAIR_VIDEO = "X-FastLink-Pair-Video"
        const val HEADER_SHA256 = "X-FastLink-Sha256"

        private const val UPLOAD_LOG_TAG = "FastLinkUpload"
        private const val HTML_CONTENT_TYPE = "text/html; charset=UTF-8"

        val DefaultJson: Json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            explicitNulls = false
        }
    }
}
