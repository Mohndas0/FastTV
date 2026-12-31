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
import com.fasttv.app.subtitles.SubtitleProcessor
import com.fasttv.app.util.FilenameSanitizer
import com.fasttv.app.util.Formatters
import com.fasttv.app.util.NoOpPowerLockHooks
import com.fasttv.app.util.PlayStreamLaunchResult
import com.fasttv.app.util.PowerLockHooks
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.withCharset
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.cio.CIO
import io.ktor.server.cio.CIOApplicationEngine
import io.ktor.server.engine.ApplicationEngine
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.header
import io.ktor.server.request.receiveChannel
import io.ktor.server.request.receiveText
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.net.URI
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

data class StorageSpace(
    val freeBytes: Long,
    val totalBytes: Long,
    val storagePath: String
)

interface FastLinkServerCallbacks {
    fun getDeviceName(): String
    fun getAppVersion(): String
    fun getLanIp(): String
    fun getStorageDir(): File
    fun getManagedSubtitlesDir(): File? = null
    fun getStorageSpace(): StorageSpace
    fun getDownloadSummaries(): List<DownloadSummaryDto>
    fun getActiveDownloadCount(): Int
    fun getActiveTransferCount(): Int
    suspend fun enqueueLink(request: LinkRequestDto): String
    suspend fun onTransferUpdated(record: TransferRecord, persist: Boolean)
    suspend fun onVideoUploaded(file: File, sizeBytes: Long)
    suspend fun onSubtitleNeedsPairing(subtitleFile: File, targetDir: File)
    suspend fun onSubtitlePaired(videoName: String, subtitleFile: File)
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
    private val diagnosticsLogger: (String) -> Unit = { msg ->
        try {
            Log.i(UPLOAD_LOG_TAG, msg)
        } catch (_: Throwable) {
        }
    }
) {
    private var engine: ApplicationEngine? = null
    private val activeCancelFlags = ConcurrentHashMap<String, AtomicBoolean>()
    private val activeReaderJobs = ConcurrentHashMap<String, Job>()
    private val activeTransfers = ConcurrentHashMap<String, TransferRecord>()

    @Volatile
    var actualPort: Int = 0
        private set

    val isRunning: Boolean
        get() = engine != null && actualPort > 0

    fun start(requestedPort: Int = DEFAULT_PORT): Int {
        if (engine != null) return actualPort

        val candidatePorts = if (requestedPort == 0) {
            listOf(0)
        } else {
            (requestedPort..(requestedPort + 10)).toList() + listOf(0)
        }

        var lastError: Throwable? = null
        for (port in candidatePorts) {
            try {
                val created = buildEngine(port)
                created.start(wait = false)
                val resolvedPort = runBlocking {
                    created.resolvedConnectors().first().port
                }
                engine = created
                actualPort = resolvedPort
                return resolvedPort
            } catch (t: Throwable) {
                lastError = t
            }
        }
        throw IllegalStateException("Failed to start FastLink Ktor CIO server", lastError)
    }

    fun stop() {
        activeCancelFlags.values.forEach { it.set(true) }
        activeCancelFlags.clear()
        activeReaderJobs.values.forEach { it.cancel(CancellationException("Server stopping")) }
        activeReaderJobs.clear()
        val current = engine
        engine = null
        actualPort = 0
        try {
            current?.stop(gracePeriodMillis = 250, timeoutMillis = 1000)
        } catch (_: Exception) {
        }
    }

    fun cancelTransfer(transferId: String) {
        activeCancelFlags[transferId]?.set(true)
        activeReaderJobs[transferId]?.cancel(CancellationException("Transfer cancelled by user"))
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

    private fun buildEngine(port: Int): CIOApplicationEngine {
        return embeddedServer(CIO, port = port, host = "0.0.0.0") {
            routing {
                get("/") {
                    val acceptsHtml = call.request.header("Accept")
                        ?.contains("text/html", ignoreCase = true) == true
                    if (acceptsHtml) {
                        call.respondRedirect("/setup", permanent = false)
                    } else {
                        val body = json.encodeToString(RootServiceDto())
                        call.respondText(body, ContentType.Application.Json, HttpStatusCode.OK)
                    }
                }

                get("/setup") {
                    call.response.headers.append("Cache-Control", "no-store")
                    call.respondText(
                        FastLinkSetupPage.buildHtml(callbacks.getDeviceName()),
                        ContentType.Text.Html.withCharset(Charsets.UTF_8),
                        HttpStatusCode.OK
                    )
                }

                get("/api/v1/info") {
                    val info = buildDeviceInfo()
                    call.respondText(
                        json.encodeToString(info),
                        ContentType.Application.Json,
                        HttpStatusCode.OK
                    )
                }

                get("/api/v1/status") {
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
                    call.respondText(
                        json.encodeToString(dto),
                        ContentType.Application.Json,
                        HttpStatusCode.OK
                    )
                }

                post("/api/v1/link") {
                    val raw = call.receiveText()
                    val request = try {
                        json.decodeFromString<LinkRequestDto>(raw)
                    } catch (e: Exception) {
                        call.respondError(HttpStatusCode.BadRequest, "Invalid JSON payload: ${e.message}")
                        return@post
                    }

                    val uri = try {
                        URI(request.url.trim())
                    } catch (_: Exception) {
                        call.respondError(HttpStatusCode.BadRequest, "Invalid URL")
                        return@post
                    }
                    val scheme = uri.scheme?.lowercase()
                    if (scheme != "http" && scheme != "https") {
                        call.respondError(HttpStatusCode.BadRequest, "Only http:// and https:// URLs are supported")
                        return@post
                    }

                    if (!request.subtitleUrl.isNullOrBlank()) {
                        val subScheme = try {
                            URI(request.subtitleUrl.trim()).scheme?.lowercase()
                        } catch (_: Exception) {
                            null
                        }
                        if (subScheme != "http" && subScheme != "https") {
                            call.respondError(HttpStatusCode.BadRequest, "Invalid subtitleUrl scheme")
                            return@post
                        }
                    }

                    val id = callbacks.enqueueLink(request)
                    call.respondText(
                        json.encodeToString(LinkAcceptedDto(id = id, status = "queued")),
                        ContentType.Application.Json,
                        HttpStatusCode.Accepted
                    )
                }

                post("/api/v1/upload/check") {
                    val raw = call.receiveText()
                    val request = try {
                        json.decodeFromString<UploadCheckRequestDto>(raw)
                    } catch (e: Exception) {
                        call.respondError(HttpStatusCode.BadRequest, "Invalid JSON payload: ${e.message}")
                        return@post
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
                        call.respondText(
                            json.encodeToString(resp),
                            ContentType.Application.Json,
                            HttpStatusCode.OK
                        )
                        return@post
                    }

                    val space = callbacks.getStorageSpace()
                    val accepted = request.sizeBytes >= 0L && space.freeBytes >= required
                    val resp = UploadCheckResponseDto(
                        accepted = accepted,
                        reason = if (accepted) null else "Insufficient storage space (requires ${Formatters.SAFETY_MARGIN_BYTES / (1024 * 1024)} MB safety margin)",
                        freeBytes = space.freeBytes,
                        requiredBytes = required
                    )
                    call.respondText(
                        json.encodeToString(resp),
                        ContentType.Application.Json,
                        HttpStatusCode.OK
                    )
                }

                post("/api/v1/upload") {
                    handleStreamingUpload(call)
                }

                post("/api/v1/play-stream") {
                    val raw = call.receiveText()
                    when (val validated = PlayStreamValidator.parseAndValidate(raw, json)) {
                        is PlayStreamValidationResult.Invalid -> {
                            call.respondError(HttpStatusCode.BadRequest, validated.reason)
                        }
                        is PlayStreamValidationResult.Valid -> {
                            when (val result = callbacks.onPlayStream(validated.request)) {
                                is PlayStreamLaunchResult.Launched -> {
                                    call.respondText(
                                        json.encodeToString(PlayStreamResponseDto(status = "ok", message = result.message)),
                                        ContentType.Application.Json,
                                        HttpStatusCode.OK
                                    )
                                }
                                is PlayStreamLaunchResult.ForegroundRequired -> {
                                    // Return 409 Conflict (never 404/405/501) so phone knows TV app must be opened
                                    call.respondError(HttpStatusCode.Conflict, result.message)
                                }
                                is PlayStreamLaunchResult.Failed -> {
                                    // Return 500 Internal Server Error (never 404/405/501) when launch fails
                                    call.respondError(HttpStatusCode.InternalServerError, result.message)
                                }
                            }
                        }
                    }
                }

                post("/api/v1/config/keys") {
                    val raw = call.receiveText()
                    val request = try {
                        json.decodeFromString<ConfigKeysRequestDto>(raw)
                    } catch (e: Exception) {
                        call.respondError(HttpStatusCode.BadRequest, "Invalid JSON payload: ${e.message}")
                        return@post
                    }

                    if (!pinManager.validateAndConsume(request.pin)) {
                        call.respondError(HttpStatusCode.Forbidden, "Invalid or expired PIN")
                        return@post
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
                    val updatedFields = callbacks.onConfigKeysPush(sanitizedRequest)
                    call.respondText(
                        json.encodeToString(ConfigKeysResponseDto(status = "ok", updatedFields = updatedFields)),
                        ContentType.Application.Json,
                        HttpStatusCode.OK
                    )
                }
            }
        }
    }

    private suspend fun handleStreamingUpload(call: ApplicationCall) {
        val rawFileNameHeader = call.request.header(HEADER_FILENAME)
        val rawKindHeader = call.request.header(HEADER_KIND)?.lowercase()?.trim()
        val rawTotalBytesHeader = call.request.header(HEADER_TOTAL_BYTES)
        val rawPairVideoHeader = call.request.header(HEADER_PAIR_VIDEO)
        val rawSha256Header = call.request.header(HEADER_SHA256)?.trim()?.lowercase()
        val contentLengthBytes: Long? = call.request.header("Content-Length")?.trim()?.toLongOrNull()

        if (rawFileNameHeader.isNullOrBlank()) {
            call.respondError(HttpStatusCode.BadRequest, "Missing $HEADER_FILENAME header")
            return
        }
        val decodedFileName = FilenameSanitizer.decodeHeaderValue(rawFileNameHeader)
        val safeFileName = FilenameSanitizer.sanitizeStrict(decodedFileName)
        if (safeFileName == null) {
            call.respondError(HttpStatusCode.BadRequest, "Invalid or unsafe filename")
            return
        }

        val kind = when (rawKindHeader) {
            "video", "subtitle", "other" -> rawKindHeader
            else -> {
                call.respondError(HttpStatusCode.BadRequest, "Invalid or missing $HEADER_KIND header")
                return
            }
        }

        val declaredTotalBytes: Long = rawTotalBytesHeader?.trim()?.toLongOrNull() ?: -1L
        if (declaredTotalBytes < 0L) {
            call.respondError(HttpStatusCode.BadRequest, "Invalid or missing $HEADER_TOTAL_BYTES header")
            return
        }
        val effectiveDeclaredBytes: Long = if (declaredTotalBytes > 0L) {
            declaredTotalBytes
        } else {
            contentLengthBytes?.coerceAtLeast(0L) ?: 0L
        }

        val decodedPairVideo = rawPairVideoHeader
            ?.takeIf { it.isNotBlank() }
            ?.let { FilenameSanitizer.decodeHeaderValue(it) }
            ?.let { FilenameSanitizer.sanitizeStrict(it) }
        if (!rawPairVideoHeader.isNullOrBlank() && decodedPairVideo == null) {
            call.respondError(HttpStatusCode.BadRequest, "Invalid $HEADER_PAIR_VIDEO header")
            return
        }

        val space = callbacks.getStorageSpace()
        val requiredBytes = safeAddSafetyMargin(effectiveDeclaredBytes)
        if (space.freeBytes < requiredBytes) {
            call.respondError(
                HttpStatusCode.InsufficientStorage,
                "Insufficient storage space: free=${space.freeBytes}, required=$requiredBytes"
            )
            return
        }

        val storageDir = callbacks.getStorageDir()
        if (!storageDir.exists()) storageDir.mkdirs()

        val transferId = UUID.randomUUID().toString()
        val cancelFlag = AtomicBoolean(false)
        activeCancelFlags[transferId] = cancelFlag

        val partFile = File(storageDir, ".fastlink_${transferId}.part")
        var transferRecord = TransferRecord(
            id = transferId,
            fileName = safeFileName,
            kind = kind,
            status = TransferStatus.RECEIVING,
            bytesTransferred = 0L,
            totalBytes = effectiveDeclaredBytes,
            speedBytesPerSec = 0L
        )
        activeTransfers[transferId] = transferRecord
        callbacks.onTransferUpdated(transferRecord, persist = false)

        // Compute SHA-256 ONLY if X-FastLink-Sha256 is explicitly present and non-blank
        val shouldComputeSha256 = !rawSha256Header.isNullOrBlank()
        val bytesWrittenCounter = AtomicLong(0L)
        powerLocks.acquire()

        try {
            val channel = call.receiveChannel()
            val stats = withContext(Dispatchers.IO) {
                // Write directly to FileOutputStream (no BufferedOutputStream, no fdatasync)
                FileOutputStream(partFile).use { fos ->
                    uploadWriter.transfer(
                        readInto = { buffer, offset, length ->
                            channel.readAvailable(buffer, offset, length)
                        },
                        outputStream = fos,
                        cancelFlag = cancelFlag,
                        computeSha256 = shouldComputeSha256,
                        bytesWrittenCounter = bytesWrittenCounter,
                        onReaderJobCreated = { job ->
                            activeReaderJobs[transferId] = job
                        },
                        onProgress = { writtenNow, speedBytesPerSec, nowMs ->
                            transferRecord = transferRecord.copy(
                                bytesTransferred = writtenNow,
                                speedBytesPerSec = speedBytesPerSec,
                                updatedAt = nowMs
                            )
                            activeTransfers[transferId] = transferRecord
                            callbacks.onTransferUpdated(transferRecord, persist = false)
                        }
                    )
                }
            }

            if (cancelFlag.get()) {
                throw CancellationException("Transfer cancelled by user")
            }

            val bytesWritten = stats.bytesWritten
            diagnosticsLogger(
                String.format(
                    Locale.US,
                    "Upload complete: file=%s bytes=%d durationMs=%d avg=%.2f MB/s socketWaitMs=%d diskWaitMs=%d backpressureWaitMs=%d sha256=%s",
                    safeFileName,
                    stats.bytesWritten,
                    stats.durationMs,
                    stats.averageMbPerSec,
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
                    partFile.delete()
                    transferRecord = transferRecord.copy(
                        status = TransferStatus.FAILED,
                        bytesTransferred = bytesWritten,
                        speedBytesPerSec = 0L,
                        error = "SHA-256 checksum mismatch",
                        updatedAt = System.currentTimeMillis()
                    )
                    activeTransfers[transferId] = transferRecord
                    callbacks.onTransferUpdated(transferRecord, persist = true)
                    call.respondError(HttpStatusCode.UnprocessableEntity, "SHA-256 checksum mismatch")
                    return
                }
            }

            val finalSavedFile: File
            var pairedSubtitleName: String? = null

            when {
                kind == "subtitle" || (kind == "other" && FilenameSanitizer.isSubtitleOrSupportedArchive(safeFileName)) -> {
                    val tempSubFile = File(storageDir, ".fastlink_${transferId}_${safeFileName}")
                    if (!partFile.renameTo(tempSubFile)) {
                        partFile.copyTo(tempSubFile, overwrite = true)
                        partFile.delete()
                    }
                    val processed = withContext(Dispatchers.IO) {
                        SubtitleProcessor.processIncomingSubtitle(
                            rawFile = tempSubFile,
                            targetDir = storageDir,
                            pairVideoName = decodedPairVideo,
                            deleteSource = true
                        )
                    }
                    if (processed == null) {
                        transferRecord = transferRecord.copy(
                            status = TransferStatus.FAILED,
                            bytesTransferred = bytesWritten,
                            speedBytesPerSec = 0L,
                            error = "No valid subtitle file found in upload",
                            updatedAt = System.currentTimeMillis()
                        )
                        activeTransfers[transferId] = transferRecord
                        callbacks.onTransferUpdated(transferRecord, persist = true)
                        call.respondError(HttpStatusCode.BadRequest, "No valid subtitle file (.srt/.vtt/.ass) found")
                        return
                    }
                    finalSavedFile = processed
                    if (!decodedPairVideo.isNullOrBlank()) {
                        SubtitleProcessor.clearStaleMappedSubtitle(
                            videoFile = File(storageDir, decodedPairVideo),
                            savedFile = processed,
                            managedSubtitlesDir = callbacks.getManagedSubtitlesDir()
                        )
                        pairedSubtitleName = processed.name
                        callbacks.onSubtitlePaired(decodedPairVideo, processed)
                    } else {
                        callbacks.onSubtitleNeedsPairing(processed, storageDir)
                    }
                }

                else -> {
                    val targetFile = FilenameSanitizer.deduplicateFile(storageDir, safeFileName)
                    withContext(Dispatchers.IO) {
                        if (!partFile.renameTo(targetFile)) {
                            partFile.copyTo(targetFile, overwrite = true)
                            partFile.delete()
                        }
                    }
                    finalSavedFile = targetFile
                    if (kind == "video" || FilenameSanitizer.isVideo(targetFile.name)) {
                        callbacks.onVideoUploaded(targetFile, bytesWritten)
                    }
                }
            }

            transferRecord = transferRecord.copy(
                fileName = finalSavedFile.name,
                status = TransferStatus.COMPLETED,
                bytesTransferred = bytesWritten,
                totalBytes = if (effectiveDeclaredBytes > 0L) effectiveDeclaredBytes else bytesWritten,
                speedBytesPerSec = 0L,
                savedPath = finalSavedFile.absolutePath,
                pairedSubtitle = pairedSubtitleName,
                updatedAt = System.currentTimeMillis()
            )
            activeTransfers[transferId] = transferRecord
            callbacks.onTransferUpdated(transferRecord, persist = true)

            val response = UploadSuccessDto(
                status = "ok",
                savedFileName = finalSavedFile.name,
                savedPath = finalSavedFile.absolutePath,
                bytes = bytesWritten,
                pairedSubtitle = pairedSubtitleName
            )
            call.respondText(
                json.encodeToString(response),
                ContentType.Application.Json,
                HttpStatusCode.OK
            )
        } catch (ce: CancellationException) {
            if (partFile.exists()) partFile.delete()
            transferRecord = transferRecord.copy(
                status = TransferStatus.CANCELLED,
                bytesTransferred = bytesWrittenCounter.get(),
                speedBytesPerSec = 0L,
                error = "تم إلغاء النقل",
                updatedAt = System.currentTimeMillis()
            )
            activeTransfers[transferId] = transferRecord
            callbacks.onTransferUpdated(transferRecord, persist = true)
            try {
                call.respondError(HttpStatusCode.fromValue(499), "Transfer cancelled")
            } catch (_: Exception) {
            }
        } catch (e: Exception) {
            if (partFile.exists()) partFile.delete()
            transferRecord = transferRecord.copy(
                status = TransferStatus.FAILED,
                bytesTransferred = bytesWrittenCounter.get(),
                speedBytesPerSec = 0L,
                error = e.message ?: "Upload failed",
                updatedAt = System.currentTimeMillis()
            )
            activeTransfers[transferId] = transferRecord
            callbacks.onTransferUpdated(transferRecord, persist = true)
            try {
                call.respondError(HttpStatusCode.InternalServerError, e.message ?: "Upload failed")
            } catch (_: Exception) {
            }
        } finally {
            activeReaderJobs.remove(transferId)
            activeCancelFlags.remove(transferId)
            powerLocks.release()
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

    private suspend fun ApplicationCall.respondError(status: HttpStatusCode, message: String) {
        respondText(
            json.encodeToString(ErrorResponseDto(message = message)),
            ContentType.Application.Json,
            status
        )
    }

    companion object {
        const val PROTOCOL_NAME = "fastlink-v1"
        const val APP_NAME = "FastTV"
        const val DEFAULT_PORT = 47655
        const val HEADER_FILENAME = "X-FastLink-Filename"
        const val HEADER_KIND = "X-FastLink-Kind"
        const val HEADER_TOTAL_BYTES = "X-FastLink-Total-Bytes"
        const val HEADER_PAIR_VIDEO = "X-FastLink-Pair-Video"
        const val HEADER_SHA256 = "X-FastLink-Sha256"

        private const val UPLOAD_LOG_TAG = "FastLinkUpload"

        val DefaultJson: Json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            explicitNulls = false
        }
    }
}
