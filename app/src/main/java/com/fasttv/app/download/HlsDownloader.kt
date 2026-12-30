package com.fasttv.app.download

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.URI
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

data class HlsKeySpec(
    val method: String,
    val uri: String?,
    val ivHex: String?
)

data class HlsSegment(
    val sequence: Long,
    val uri: String,
    val key: HlsKeySpec?
)

data class HlsMediaPlaylist(
    val baseUrl: String,
    val initMapUri: String?,
    val initMapKey: HlsKeySpec?,
    val segments: List<HlsSegment>
)

data class HlsResult(
    val outputFile: File,
    val totalBytes: Long
)

class HlsDownloader(
    private val client: OkHttpClient,
    private val concurrency: Int = 4
) {
    /**
     * Parses an HLS master or media playlist, downloads segments concurrently with custom headers,
     * handles AES-128 decryption, merges in sequence order into `.ts` (or `.mp4` for fMP4 `#EXT-X-MAP`),
     * and ALWAYS deletes the temporary segment directory on completion, error, or cancellation.
     */
    suspend fun download(
        taskId: String,
        playlistUrl: String,
        headers: Map<String, String>,
        targetDir: File,
        desiredBaseName: String,
        onProgress: suspend (downloadedBytes: Long, speedBytesPerSec: Long, isMerging: Boolean) -> Unit
    ): HlsResult = withContext(Dispatchers.IO) {
        if (!targetDir.exists()) targetDir.mkdirs()
        val tempDir = File(targetDir, ".fasttv_hls_$taskId")
        if (tempDir.exists()) tempDir.deleteRecursively()
        tempDir.mkdirs()

        val partFile = File(targetDir, ".fasttv_hls_${taskId}.part")

        try {
            val (mediaPlaylistUrl, mediaPlaylistText) = resolveMediaPlaylist(playlistUrl, headers)
            val parsed = parseMediaPlaylist(mediaPlaylistUrl, mediaPlaylistText)
            if (parsed.segments.isEmpty()) {
                throw IOException("HLS playlist contains no media segments")
            }

            // Cache fetched AES-128 keys
            val keyCache = mutableMapOf<String, ByteArray>()
            suspend fun getKeyBytes(keyUrl: String): ByteArray {
                return synchronized(keyCache) { keyCache[keyUrl] } ?: fetchBytes(keyUrl, headers).also { bytes ->
                    if (bytes.size != 16) {
                        throw IOException("Invalid AES-128 key length: ${bytes.size}")
                    }
                    synchronized(keyCache) { keyCache[keyUrl] = bytes }
                }
            }

            val totalDownloaded = AtomicLong(0L)
            var lastReportTime = System.currentTimeMillis()
            var lastReportBytes = 0L
            val reportLock = Any()

            suspend fun report(force: Boolean = false, isMerging: Boolean = false) {
                val now = System.currentTimeMillis()
                val current = totalDownloaded.get()
                val shouldReport: Boolean
                val speed: Long
                synchronized(reportLock) {
                    val elapsed = now - lastReportTime
                    if (!force && elapsed < 250L) return
                    val delta = current - lastReportBytes
                    speed = if (elapsed > 0L) (delta * 1000L) / elapsed else 0L
                    lastReportTime = now
                    lastReportBytes = current
                    shouldReport = true
                }
                if (shouldReport) {
                    onProgress(current, speed, isMerging)
                }
            }

            // Optional fMP4 init segment (#EXT-X-MAP)
            val initFile: File? = parsed.initMapUri?.let { mapUri ->
                val raw = fetchBytes(mapUri, headers)
                val decrypted = if (parsed.initMapKey?.method == "AES-128" && parsed.initMapKey.uri != null) {
                    val keyBytes = getKeyBytes(parsed.initMapKey.uri)
                    decryptAes128(raw, keyBytes, parsed.initMapKey.ivHex, 0L)
                } else {
                    raw
                }
                File(tempDir, "init.mp4").also { file ->
                    file.writeBytes(decrypted)
                    totalDownloaded.addAndGet(decrypted.size.toLong())
                }
            }

            val semaphore = Semaphore(concurrency.coerceAtLeast(1))
            val segmentFiles = coroutineScope {
                parsed.segments.mapIndexed { index, segment ->
                    async(Dispatchers.IO) {
                        semaphore.withPermit {
                            val raw = fetchBytes(segment.uri, headers)
                            val data = if (segment.key?.method == "AES-128" && segment.key.uri != null) {
                                val keyBytes = getKeyBytes(segment.key.uri)
                                decryptAes128(raw, keyBytes, segment.key.ivHex, segment.sequence)
                            } else {
                                raw
                            }
                            val segFile = File(tempDir, "seg_${index.toString().padStart(6, '0')}.bin")
                            segFile.writeBytes(data)
                            totalDownloaded.addAndGet(data.size.toLong())
                            report()
                            index to segFile
                        }
                    }
                }.awaitAll()
            }.sortedBy { it.first }.map { it.second }

            report(force = true, isMerging = true)

            val outputExt = if (initFile != null) "mp4" else "ts"
            val targetFile = com.fasttv.app.util.FilenameSanitizer.deduplicateFile(
                targetDir,
                "$desiredBaseName.$outputExt"
            )

            var mergedBytes = 0L
            FileOutputStream(partFile).use { fos ->
                val buffer = ByteArray(65536)
                val appendFile: (File) -> Unit = { file ->
                    file.inputStream().use { input ->
                        while (true) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            fos.write(buffer, 0, read)
                            mergedBytes += read
                        }
                    }
                }
                if (initFile != null) appendFile(initFile)
                for (seg in segmentFiles) {
                    appendFile(seg)
                }
                fos.flush()
            }

            if (!partFile.renameTo(targetFile)) {
                partFile.copyTo(targetFile, overwrite = true)
                partFile.delete()
            }

            HlsResult(outputFile = targetFile, totalBytes = mergedBytes)
        } catch (ce: CancellationException) {
            if (partFile.exists()) partFile.delete()
            throw ce
        } catch (e: Exception) {
            if (partFile.exists()) partFile.delete()
            throw e
        } finally {
            if (tempDir.exists()) {
                tempDir.deleteRecursively()
            }
        }
    }

    private suspend fun resolveMediaPlaylist(
        url: String,
        headers: Map<String, String>,
        depth: Int = 0
    ): Pair<String, String> {
        if (depth > 3) {
            throw IOException("Too many nested HLS master playlists")
        }
        val text = String(fetchBytes(url, headers), Charsets.UTF_8)
        if (!text.contains("#EXT-X-STREAM-INF")) {
            return url to text
        }
        val bestVariantUri = pickHighestBandwidthVariant(url, text)
            ?: throw IOException("No valid variant found in HLS master playlist")
        return resolveMediaPlaylist(bestVariantUri, headers, depth + 1)
    }

    private fun fetchBytes(url: String, headers: Map<String, String>): ByteArray {
        val requestBuilder = Request.Builder().url(url).get()
        headers.forEach { (k, v) -> requestBuilder.header(k, v) }
        client.newCall(requestBuilder.build()).execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("HTTP ${response.code} fetching $url")
            }
            return response.body?.bytes() ?: throw IOException("Empty response from $url")
        }
    }

    companion object {
        private val BANDWIDTH_REGEX = Regex("""BANDWIDTH=(\d+)""")
        private val URI_ATTR_REGEX = Regex("""URI="([^"]+)"""")
        private val METHOD_ATTR_REGEX = Regex("""METHOD=([^,\s]+)""")
        private val IV_ATTR_REGEX = Regex("""IV=0[xX]([0-9a-fA-F]+)""")

        fun pickHighestBandwidthVariant(baseUrl: String, masterPlaylistText: String): String? {
            val lines = masterPlaylistText.replace("\r\n", "\n").split("\n")
            var bestBandwidth = -1L
            var bestUri: String? = null
            var i = 0
            while (i < lines.size) {
                val line = lines[i].trim()
                if (line.startsWith("#EXT-X-STREAM-INF")) {
                    val bw = BANDWIDTH_REGEX.find(line)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
                    var j = i + 1
                    while (j < lines.size && (lines[j].isBlank() || lines[j].trim().startsWith("#"))) {
                        j++
                    }
                    if (j < lines.size) {
                        val candidate = lines[j].trim()
                        if (bw >= bestBandwidth) {
                            bestBandwidth = bw
                            bestUri = resolveUrl(baseUrl, candidate)
                        }
                        i = j
                    }
                }
                i++
            }
            return bestUri
        }

        fun parseMediaPlaylist(baseUrl: String, playlistText: String): HlsMediaPlaylist {
            val lines = playlistText.replace("\r\n", "\n").split("\n")
            var currentSequence = 0L
            var currentKey: HlsKeySpec? = null
            var initMapUri: String? = null
            var initMapKey: HlsKeySpec? = null
            val segments = mutableListOf<HlsSegment>()

            for (rawLine in lines) {
                val line = rawLine.trim()
                if (line.isEmpty()) continue
                when {
                    line.startsWith("#EXT-X-MEDIA-SEQUENCE:") -> {
                        currentSequence = line.substringAfter(':').trim().toLongOrNull() ?: 0L
                    }
                    line.startsWith("#EXT-X-KEY:") -> {
                        val attrs = line.substringAfter(':')
                        val method = METHOD_ATTR_REGEX.find(attrs)?.groupValues?.getOrNull(1)?.uppercase() ?: "NONE"
                        if (method == "NONE") {
                            currentKey = null
                        } else {
                            val rawUri = URI_ATTR_REGEX.find(attrs)?.groupValues?.getOrNull(1)
                            val resolvedUri = rawUri?.let { resolveUrl(baseUrl, it) }
                            val ivHex = IV_ATTR_REGEX.find(attrs)?.groupValues?.getOrNull(1)
                            currentKey = HlsKeySpec(method = method, uri = resolvedUri, ivHex = ivHex)
                        }
                    }
                    line.startsWith("#EXT-X-MAP:") -> {
                        val attrs = line.substringAfter(':')
                        val rawUri = URI_ATTR_REGEX.find(attrs)?.groupValues?.getOrNull(1)
                        if (!rawUri.isNullOrBlank()) {
                            initMapUri = resolveUrl(baseUrl, rawUri)
                            initMapKey = currentKey
                        }
                    }
                    line.startsWith("#") -> {
                        // Ignore other tags (#EXTINF, #EXTM3U, #EXT-X-TARGETDURATION, etc.)
                    }
                    else -> {
                        val resolved = resolveUrl(baseUrl, line)
                        segments.add(
                            HlsSegment(
                                sequence = currentSequence,
                                uri = resolved,
                                key = currentKey
                            )
                        )
                        currentSequence++
                    }
                }
            }

            return HlsMediaPlaylist(
                baseUrl = baseUrl,
                initMapUri = initMapUri,
                initMapKey = initMapKey,
                segments = segments
            )
        }

        fun resolveUrl(baseUrl: String, relativeOrAbsolute: String): String {
            return try {
                URI(baseUrl).resolve(relativeOrAbsolute).toString()
            } catch (_: Exception) {
                relativeOrAbsolute
            }
        }

        fun decryptAes128(
            encryptedBytes: ByteArray,
            keyBytes: ByteArray,
            ivHex: String?,
            mediaSequence: Long
        ): ByteArray {
            val ivBytes = if (!ivHex.isNullOrBlank()) {
                hexToIv16(ivHex)
            } else {
                ByteBuffer.allocate(16)
                    .putLong(0L)
                    .putLong(mediaSequence)
                    .array()
            }
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(keyBytes, "AES"),
                IvParameterSpec(ivBytes)
            )
            return cipher.doFinal(encryptedBytes)
        }

        private fun hexToIv16(hex: String): ByteArray {
            val clean = hex.trim().lowercase().padStart(32, '0').takeLast(32)
            val result = ByteArray(16)
            for (i in 0 until 16) {
                val byteStr = clean.substring(i * 2, i * 2 + 2)
                result[i] = byteStr.toInt(16).toByte()
            }
            return result
        }
    }
}
