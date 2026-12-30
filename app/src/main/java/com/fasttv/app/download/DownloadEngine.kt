package com.fasttv.app.download

import com.fasttv.app.data.model.ByteRangeSegment
import com.fasttv.app.data.model.DownloadStatus
import com.fasttv.app.data.model.DownloadSummaryDto
import com.fasttv.app.data.model.DownloadTaskRecord
import com.fasttv.app.data.model.DownloadType
import com.fasttv.app.data.persistence.AppStateRepository
import com.fasttv.app.subtitles.SubtitleProcessor
import com.fasttv.app.util.FilenameSanitizer
import com.fasttv.app.util.Formatters
import com.fasttv.app.util.NoOpPowerLockHooks
import com.fasttv.app.util.PowerLockHooks
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.net.URI
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

class DownloadEngine(
    private val repository: AppStateRepository,
    private val freeSpaceProvider: (File) -> Long,
    private val onDownloadCompleted: suspend (DownloadTaskRecord) -> Unit = {},
    private val powerLocks: PowerLockHooks = NoOpPowerLockHooks,
    private val segmentCount: Int = DEFAULT_SEGMENTS,
    private val multiSegmentThresholdBytes: Long = DEFAULT_MULTI_SEGMENT_THRESHOLD,
    private val hlsConcurrency: Int = DEFAULT_HLS_CONCURRENCY,
    private val safetyMarginBytes: Long = Formatters.SAFETY_MARGIN_BYTES,
    private val okHttpClient: OkHttpClient = defaultOkHttpClient(),
    private val managedSubtitlesDirProvider: () -> File? = { null }
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeJobs = ConcurrentHashMap<String, Job>()
    private val hlsDownloader = HlsDownloader(okHttpClient, concurrency = hlsConcurrency)

    fun getActiveCount(): Int = activeJobs.size

    fun getSummaries(): List<DownloadSummaryDto> =
        repository.downloads.value.take(50).map {
            DownloadSummaryDto(
                id = it.id,
                fileName = it.fileName,
                url = it.url,
                type = it.type.name.lowercase(),
                status = it.status.name.lowercase(),
                bytesDownloaded = it.bytesDownloaded,
                totalBytes = it.totalBytes,
                speedBytesPerSec = it.speedBytesPerSec,
                savedPath = it.savedPath,
                error = it.error
            )
        }

    suspend fun enqueue(
        url: String,
        targetDir: File,
        fileName: String? = null,
        headers: Map<String, String> = emptyMap(),
        subtitleUrl: String? = null
    ): String {
        val cleanUrl = url.trim()
        val id = UUID.randomUUID().toString()
        val inferredType = if (looksLikeHlsUrl(cleanUrl)) DownloadType.HLS else DownloadType.DIRECT
        val derivedName = deriveFileName(cleanUrl, fileName, inferredType)
        val record = DownloadTaskRecord(
            id = id,
            url = cleanUrl,
            fileName = derivedName,
            headers = headers,
            subtitleUrl = subtitleUrl?.trim()?.takeIf { it.isNotBlank() },
            targetDir = targetDir.absolutePath,
            type = inferredType,
            status = DownloadStatus.QUEUED
        )
        repository.upsertDownload(record, persist = true)
        launchTask(record)
        return id
    }

    suspend fun pause(taskId: String) {
        val job = activeJobs.remove(taskId)
        val current = repository.getDownload(taskId) ?: return
        job?.cancel()
        if (current.status == DownloadStatus.DOWNLOADING ||
            current.status == DownloadStatus.QUEUED ||
            current.status == DownloadStatus.MERGING
        ) {
            repository.upsertDownload(
                current.copy(
                    status = DownloadStatus.PAUSED,
                    speedBytesPerSec = 0L,
                    updatedAt = System.currentTimeMillis()
                ),
                persist = true
            )
        }
    }

    fun pauseAll() {
        val ids = activeJobs.keys().toList()
        ids.forEach { id ->
            val job = activeJobs.remove(id)
            job?.cancel()
        }
    }

    suspend fun resume(taskId: String) {
        val current = repository.getDownload(taskId) ?: return
        if (current.status == DownloadStatus.DOWNLOADING || current.status == DownloadStatus.COMPLETED) return
        val updated = current.copy(
            status = DownloadStatus.QUEUED,
            error = null,
            updatedAt = System.currentTimeMillis()
        )
        repository.upsertDownload(updated, persist = true)
        launchTask(updated)
    }

    suspend fun retry(taskId: String) {
        val current = repository.getDownload(taskId) ?: return
        deleteTempArtifacts(current)
        val updated = current.copy(
            status = DownloadStatus.QUEUED,
            bytesDownloaded = 0L,
            speedBytesPerSec = 0L,
            segments = emptyList(),
            error = null,
            updatedAt = System.currentTimeMillis()
        )
        repository.upsertDownload(updated, persist = true)
        launchTask(updated)
    }

    suspend fun cancel(taskId: String) {
        val job = activeJobs.remove(taskId)
        job?.cancel()
        val current = repository.getDownload(taskId) ?: return
        deleteTempArtifacts(current)
        repository.upsertDownload(
            current.copy(
                status = DownloadStatus.CANCELLED,
                speedBytesPerSec = 0L,
                error = null,
                updatedAt = System.currentTimeMillis()
            ),
            persist = true
        )
    }

    suspend fun remove(taskId: String) {
        cancel(taskId)
        repository.removeDownload(taskId)
    }

    private fun launchTask(initial: DownloadTaskRecord) {
        val existing = activeJobs.remove(initial.id)
        existing?.cancel()

        val job = scope.launch {
            powerLocks.acquire()
            try {
                executeTask(initial)
            } catch (_: CancellationException) {
                // Status already updated by pause/cancel or preserve paused state
                val latest = repository.getDownload(initial.id)
                if (latest != null &&
                    latest.status != DownloadStatus.CANCELLED &&
                    latest.status != DownloadStatus.PAUSED
                ) {
                    repository.upsertDownload(
                        latest.copy(
                            status = DownloadStatus.PAUSED,
                            speedBytesPerSec = 0L,
                            updatedAt = System.currentTimeMillis()
                        ),
                        persist = true
                    )
                }
            } catch (e: Exception) {
                val latest = repository.getDownload(initial.id) ?: initial
                repository.upsertDownload(
                    latest.copy(
                        status = DownloadStatus.FAILED,
                        speedBytesPerSec = 0L,
                        error = e.message ?: "فشل التحميل",
                        updatedAt = System.currentTimeMillis()
                    ),
                    persist = true
                )
            } finally {
                activeJobs.remove(initial.id)
                powerLocks.release()
            }
        }
        activeJobs[initial.id] = job
    }

    private suspend fun executeTask(task: DownloadTaskRecord) {
        val targetDir = File(task.targetDir)
        if (!targetDir.exists()) targetDir.mkdirs()

        val freeBytes = freeSpaceProvider(targetDir)
        if (freeBytes < safetyMarginBytes) {
            throw IOException("المساحة الحرة غير كافية (يجب توفر هامش أمان ${safetyMarginBytes / (1024 * 1024)} MB على الأقل)")
        }

        // Probe server to detect content-type, length, and Accept-Ranges support
        val probe = probeUrl(task.url, task.headers)
        val isHls = task.type == DownloadType.HLS || looksLikeHlsContentType(probe.contentType)

        if (isHls) {
            executeHls(task, targetDir)
        } else {
            executeDirect(task, targetDir, probe, freeBytes)
        }
    }

    private suspend fun executeHls(task: DownloadTaskRecord, targetDir: File) {
        var current = task.copy(
            type = DownloadType.HLS,
            status = DownloadStatus.DOWNLOADING,
            error = null,
            updatedAt = System.currentTimeMillis()
        )
        repository.upsertDownload(current, persist = true)

        val baseName = FilenameSanitizer.baseName(current.fileName)
            .ifBlank { "stream_${current.id.take(8)}" }

        val result = hlsDownloader.download(
            taskId = current.id,
            playlistUrl = current.url,
            headers = current.headers,
            targetDir = targetDir,
            desiredBaseName = baseName
        ) { downloadedBytes, speedBytesPerSec, isMerging ->
            current = current.copy(
                status = if (isMerging) DownloadStatus.MERGING else DownloadStatus.DOWNLOADING,
                bytesDownloaded = downloadedBytes,
                speedBytesPerSec = speedBytesPerSec,
                updatedAt = System.currentTimeMillis()
            )
            repository.upsertDownload(current, persist = false)
        }

        val pairedSub = maybeDownloadSubtitle(current, result.outputFile)

        val completed = current.copy(
            fileName = result.outputFile.name,
            status = DownloadStatus.COMPLETED,
            totalBytes = result.totalBytes,
            bytesDownloaded = result.totalBytes,
            speedBytesPerSec = 0L,
            savedPath = result.outputFile.absolutePath,
            pairedSubtitlePath = pairedSub?.absolutePath,
            updatedAt = System.currentTimeMillis()
        )
        repository.upsertDownload(completed, persist = true)
        onDownloadCompleted(completed)
    }

    private suspend fun executeDirect(
        task: DownloadTaskRecord,
        targetDir: File,
        probe: ProbeInfo,
        freeBytes: Long
    ) {
        if (probe.contentLength > 0L && freeBytes < probe.contentLength + safetyMarginBytes) {
            throw IOException("المساحة الحرة غير كافية لحجم الملف + هامش الأمان")
        }

        val partFile = File(targetDir, ".fasttv_dl_${task.id}.part")
        val canUseMultiSegment = probe.acceptsRanges &&
            probe.contentLength > multiSegmentThresholdBytes &&
            segmentCount > 1

        var current = task.copy(
            type = DownloadType.DIRECT,
            status = DownloadStatus.DOWNLOADING,
            totalBytes = probe.contentLength,
            error = null,
            updatedAt = System.currentTimeMillis()
        )

        val finalSavedFile: File = if (canUseMultiSegment) {
            val segments = if (current.segments.isNotEmpty() && current.totalBytes == probe.contentLength) {
                current.segments
            } else {
                buildSegments(probe.contentLength, segmentCount)
            }
            current = current.copy(segments = segments)
            repository.upsertDownload(current, persist = true)
            downloadMultiSegment(current, partFile, probe.contentLength) { updatedRecord, persist ->
                current = updatedRecord
                repository.upsertDownload(updatedRecord, persist = persist)
            }
        } else {
            repository.upsertDownload(current, persist = true)
            downloadSingleStream(current, partFile, probe.contentLength) { updatedRecord, persist ->
                current = updatedRecord
                repository.upsertDownload(updatedRecord, persist = persist)
            }
        }

        val pairedSub = maybeDownloadSubtitle(current, finalSavedFile)
        val finalSize = finalSavedFile.length()
        val completed = current.copy(
            fileName = finalSavedFile.name,
            status = DownloadStatus.COMPLETED,
            totalBytes = if (probe.contentLength > 0L) probe.contentLength else finalSize,
            bytesDownloaded = finalSize,
            speedBytesPerSec = 0L,
            savedPath = finalSavedFile.absolutePath,
            pairedSubtitlePath = pairedSub?.absolutePath,
            updatedAt = System.currentTimeMillis()
        )
        repository.upsertDownload(completed, persist = true)
        onDownloadCompleted(completed)
    }

    private suspend fun downloadMultiSegment(
        task: DownloadTaskRecord,
        partFile: File,
        totalBytes: Long,
        onUpdate: suspend (DownloadTaskRecord, Boolean) -> Unit
    ): File = withContext(Dispatchers.IO) {
        if (!partFile.exists()) {
            RandomAccessFile(partFile, "rw").use { raf ->
                raf.setLength(totalBytes)
            }
        }

        val mutableSegments = task.segments.map { it.copy() }.toMutableList()
        val totalDownloaded = AtomicLong(mutableSegments.sumOf { it.downloaded })
        val reportLock = Any()
        var lastReportTime = System.currentTimeMillis()
        var lastReportBytes = totalDownloaded.get()
        var lastPersistTime = lastReportTime

        RandomAccessFile(partFile, "rw").use { raf ->
            val fileChannel = raf.channel
            coroutineScope {
                mutableSegments.mapIndexed { idx, segment ->
                    async(Dispatchers.IO) {
                        if (segment.completed) return@async
                        val startPos = segment.start + segment.downloaded
                        if (startPos > segment.end) {
                            synchronized(mutableSegments) {
                                mutableSegments[idx] = segment.copy(completed = true)
                            }
                            return@async
                        }

                        val reqBuilder = Request.Builder()
                            .url(task.url)
                            .header("Range", "bytes=$startPos-${segment.end}")
                            .get()
                        task.headers.forEach { (k, v) -> reqBuilder.header(k, v) }

                        okHttpClient.newCall(reqBuilder.build()).execute().use { response ->
                            if (response.code != 206 && response.code != 200) {
                                throw IOException("HTTP ${response.code} for segment ${segment.index}")
                            }
                            val body = response.body ?: throw IOException("Empty body for segment ${segment.index}")
                            body.byteStream().use { input ->
                                val buffer = ByteArray(32768)
                                var position = startPos
                                var segDownloaded = segment.downloaded
                                while (true) {
                                    val read = input.read(buffer)
                                    if (read <= 0) break
                                    val maxAllowed = (segment.end - position + 1L).toInt()
                                    val writeLen = read.coerceAtMost(maxAllowed)
                                    if (writeLen <= 0) break

                                    val byteBuf = ByteBuffer.wrap(buffer, 0, writeLen)
                                    var offset = 0
                                    while (byteBuf.hasRemaining()) {
                                        offset += fileChannel.write(byteBuf, position + offset)
                                    }

                                    position += writeLen
                                    segDownloaded += writeLen
                                    val currentTotal = totalDownloaded.addAndGet(writeLen.toLong())

                                    var persistNow = false
                                    var speed = 0L
                                    var shouldReport = false
                                    val now = System.currentTimeMillis()
                                    synchronized(reportLock) {
                                        mutableSegments[idx] = segment.copy(downloaded = segDownloaded)
                                        val elapsed = now - lastReportTime
                                        if (elapsed >= PROGRESS_INTERVAL_MS) {
                                            val delta = currentTotal - lastReportBytes
                                            speed = if (elapsed > 0L) (delta * 1000L) / elapsed else 0L
                                            lastReportTime = now
                                            lastReportBytes = currentTotal
                                            shouldReport = true
                                            if (now - lastPersistTime >= PERSIST_INTERVAL_MS) {
                                                lastPersistTime = now
                                                persistNow = true
                                            }
                                        }
                                    }
                                    if (shouldReport) {
                                        val snapshot = synchronized(reportLock) { mutableSegments.toList() }
                                        onUpdate(
                                            task.copy(
                                                bytesDownloaded = currentTotal,
                                                speedBytesPerSec = speed,
                                                segments = snapshot,
                                                updatedAt = now
                                            ),
                                            persistNow
                                        )
                                    }
                                }
                                synchronized(reportLock) {
                                    mutableSegments[idx] = segment.copy(
                                        downloaded = segDownloaded,
                                        completed = true
                                    )
                                }
                            }
                        }
                    }
                }.awaitAll()
            }
        }

        val targetFile = FilenameSanitizer.deduplicateFile(partFile.parentFile ?: File("."), task.fileName)
        if (!partFile.renameTo(targetFile)) {
            partFile.copyTo(targetFile, overwrite = true)
            partFile.delete()
        }
        targetFile
    }

    private suspend fun downloadSingleStream(
        task: DownloadTaskRecord,
        partFile: File,
        totalBytes: Long,
        onUpdate: suspend (DownloadTaskRecord, Boolean) -> Unit
    ): File = withContext(Dispatchers.IO) {
        val reqBuilder = Request.Builder().url(task.url).get()
        task.headers.forEach { (k, v) -> reqBuilder.header(k, v) }

        okHttpClient.newCall(reqBuilder.build()).execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("HTTP ${response.code} downloading ${task.url}")
            }
            val body = response.body ?: throw IOException("Empty response body")
            var bytesWritten = 0L
            var lastReportTime = System.currentTimeMillis()
            var lastReportBytes = 0L
            var lastPersistTime = lastReportTime

            FileOutputStream(partFile).use { fos ->
                body.byteStream().use { input ->
                    val buffer = ByteArray(32768)
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        fos.write(buffer, 0, read)
                        bytesWritten += read

                        val now = System.currentTimeMillis()
                        val elapsed = now - lastReportTime
                        if (elapsed >= PROGRESS_INTERVAL_MS) {
                            val delta = bytesWritten - lastReportBytes
                            val speed = if (elapsed > 0L) (delta * 1000L) / elapsed else 0L
                            lastReportTime = now
                            lastReportBytes = bytesWritten
                            val persistNow = now - lastPersistTime >= PERSIST_INTERVAL_MS
                            if (persistNow) lastPersistTime = now
                            onUpdate(
                                task.copy(
                                    totalBytes = totalBytes,
                                    bytesDownloaded = bytesWritten,
                                    speedBytesPerSec = speed,
                                    updatedAt = now
                                ),
                                persistNow
                            )
                        }
                    }
                    fos.flush()
                }
            }
        }

        val targetFile = FilenameSanitizer.deduplicateFile(partFile.parentFile ?: File("."), task.fileName)
        if (!partFile.renameTo(targetFile)) {
            partFile.copyTo(targetFile, overwrite = true)
            partFile.delete()
        }
        targetFile
    }

    private suspend fun maybeDownloadSubtitle(
        task: DownloadTaskRecord,
        videoFile: File
    ): File? = withContext(Dispatchers.IO) {
        val subUrl = task.subtitleUrl ?: return@withContext null
        return@withContext try {
            val reqBuilder = Request.Builder().url(subUrl).get()
            task.headers.forEach { (k, v) -> reqBuilder.header(k, v) }
            okHttpClient.newCall(reqBuilder.build()).execute().use { response ->
                if (!response.isSuccessful) return@withContext null
                val bytes = response.body?.bytes() ?: return@withContext null
                val ext = FilenameSanitizer.extension(subUrl.substringBefore('?')).ifBlank { "srt" }
                val targetDir = videoFile.parentFile ?: return@withContext null
                val saved = if (ext == "zip") {
                    val tmpZip = File(targetDir, ".fasttv_sub_${task.id}.zip")
                    tmpZip.writeBytes(bytes)
                    SubtitleProcessor.extractSubtitleFromZip(
                        zipFile = tmpZip,
                        targetDir = targetDir,
                        pairVideoName = videoFile.name,
                        deleteZipAfter = true
                    )
                } else {
                    SubtitleProcessor.processSubtitleBytes(
                        bytes = bytes,
                        originalName = "subtitle.$ext",
                        targetDir = targetDir,
                        pairVideoName = videoFile.name
                    )
                }
                if (saved != null) {
                    SubtitleProcessor.clearStaleMappedSubtitle(
                        videoFile = videoFile,
                        savedFile = saved,
                        managedSubtitlesDir = managedSubtitlesDirProvider()
                    )
                }
                saved
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun deleteTempArtifacts(task: DownloadTaskRecord) {
        val targetDir = File(task.targetDir)
        val partFile = File(targetDir, ".fasttv_dl_${task.id}.part")
        if (partFile.exists()) partFile.delete()
        val hlsPart = File(targetDir, ".fasttv_hls_${task.id}.part")
        if (hlsPart.exists()) hlsPart.delete()
        val hlsTempDir = File(targetDir, ".fasttv_hls_${task.id}")
        if (hlsTempDir.exists()) hlsTempDir.deleteRecursively()
    }

    private data class ProbeInfo(
        val contentLength: Long,
        val acceptsRanges: Boolean,
        val contentType: String
    )

    private fun probeUrl(url: String, headers: Map<String, String>): ProbeInfo {
        // Try HEAD first
        try {
            val headBuilder = Request.Builder().url(url).head()
            headers.forEach { (k, v) -> headBuilder.header(k, v) }
            okHttpClient.newCall(headBuilder.build()).execute().use { resp ->
                if (resp.isSuccessful) {
                    val len = resp.header("Content-Length")?.toLongOrNull() ?: -1L
                    val accepts = resp.header("Accept-Ranges")?.equals("bytes", ignoreCase = true) == true
                    val ct = resp.header("Content-Type") ?: ""
                    if (len > 0L || looksLikeHlsContentType(ct)) {
                        return ProbeInfo(len, accepts, ct)
                    }
                }
            }
        } catch (_: Exception) {
            // Fall through to ranged GET probe
        }

        // Fallback probe with Range: bytes=0-0 (some hosts reject HEAD)
        return try {
            val getBuilder = Request.Builder().url(url).header("Range", "bytes=0-0").get()
            headers.forEach { (k, v) -> getBuilder.header(k, v) }
            okHttpClient.newCall(getBuilder.build()).execute().use { resp ->
                val ct = resp.header("Content-Type") ?: ""
                if (resp.code == 206) {
                    val cr = resp.header("Content-Range") ?: ""
                    val total = cr.substringAfter('/', "").toLongOrNull() ?: -1L
                    ProbeInfo(total, total > 0L, ct)
                } else {
                    val len = resp.header("Content-Length")?.toLongOrNull() ?: -1L
                    val accepts = resp.header("Accept-Ranges")?.equals("bytes", ignoreCase = true) == true
                    ProbeInfo(len, accepts, ct)
                }
            }
        } catch (_: Exception) {
            ProbeInfo(-1L, false, "")
        }
    }

    private fun buildSegments(totalBytes: Long, count: Int): List<ByteRangeSegment> {
        val actualCount = count.coerceIn(1, 8)
        val chunkSize = totalBytes / actualCount
        val segments = mutableListOf<ByteRangeSegment>()
        var start = 0L
        for (i in 0 until actualCount) {
            val end = if (i == actualCount - 1) totalBytes - 1L else start + chunkSize - 1L
            segments.add(ByteRangeSegment(index = i, start = start, end = end))
            start = end + 1L
        }
        return segments
    }

    private fun deriveFileName(url: String, requestedName: String?, type: DownloadType): String {
        val fallbackExt = if (type == DownloadType.HLS) "ts" else "mp4"
        val fallback = "video_${System.currentTimeMillis()}.$fallbackExt"
        if (!requestedName.isNullOrBlank()) {
            return FilenameSanitizer.sanitizeOrFallback(requestedName, fallback)
        }
        val path = try {
            URI(url).path ?: ""
        } catch (_: Exception) {
            url.substringBefore('?').substringBefore('#')
        }
        val leaf = path.substringAfterLast('/')
        val sanitized = FilenameSanitizer.sanitizeOrFallback(leaf, fallback)
        return if (type == DownloadType.HLS && sanitized.endsWith(".m3u8", ignoreCase = true)) {
            FilenameSanitizer.baseName(sanitized) + ".ts"
        } else {
            sanitized
        }
    }

    companion object {
        const val DEFAULT_SEGMENTS = 6
        const val DEFAULT_MULTI_SEGMENT_THRESHOLD = 2L * 1024L * 1024L // 2 MB
        const val DEFAULT_HLS_CONCURRENCY = 4
        private const val PROGRESS_INTERVAL_MS = 250L
        private const val PERSIST_INTERVAL_MS = 2000L

        fun looksLikeHlsUrl(url: String): Boolean {
            val path = url.substringBefore('?').substringBefore('#').lowercase()
            return path.endsWith(".m3u8")
        }

        fun looksLikeHlsContentType(contentType: String): Boolean {
            val lower = contentType.lowercase()
            return lower.contains("mpegurl") || lower.contains("m3u8")
        }

        fun defaultOkHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .writeTimeout(45, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }
}
