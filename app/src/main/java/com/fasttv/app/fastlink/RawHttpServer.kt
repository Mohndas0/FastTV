package com.fasttv.app.fastlink

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URLDecoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class PayloadTooLargeException(message: String) : IOException(message)

class BadHttpRequestException(message: String) : IOException(message)

class RawHttpExchange internal constructor(
    val method: String,
    val path: String,
    val rawQuery: String?,
    private val headerMap: Map<String, List<String>>,
    private val socket: Socket,
    private val rawIn: InputStream,
    private val rawOut: OutputStream,
    private val headerBuf: ByteArray,
    private val leftoverOffset: Int,
    private val leftoverLen: Int
) {
    private var continueSent = false
    private var responseSent = false

    @Volatile
    private var bodyFullyConsumed = false

    val queryParams: Map<String, String> by lazy { parseQueryString(rawQuery) }

    val contentLength: Long? by lazy {
        val raw = header("Content-Length")?.trim() ?: return@lazy null
        val parsed = raw.toLongOrNull()
        if (parsed == null || parsed < 0L) {
            throw BadHttpRequestException("Invalid Content-Length: $raw")
        }
        parsed
    }

    val isChunked: Boolean by lazy {
        headers("Transfer-Encoding").any { value ->
            value.split(',').any { token ->
                token.trim().equals("chunked", ignoreCase = true)
            }
        }
    }

    val expectsContinue: Boolean by lazy {
        headers("Expect").any { value ->
            value.trim().equals("100-continue", ignoreCase = true)
        }
    }

    private val hasRequestBody: Boolean
        get() = isChunked || ((header("Content-Length")?.trim()?.toLongOrNull() ?: 0L) > 0L)

    init {
        if (!isChunked && (header("Content-Length")?.trim()?.toLongOrNull() ?: 0L) == 0L) {
            bodyFullyConsumed = true
        }
    }

    val isLoopbackClient: Boolean
        get() = socket.inetAddress?.isLoopbackAddress == true

    fun header(name: String): String? = headerMap[name.lowercase(Locale.US)]?.firstOrNull()

    fun headers(name: String): List<String> = headerMap[name.lowercase(Locale.US)].orEmpty()

    fun setReadTimeoutMs(timeoutMs: Int) {
        socket.soTimeout = timeoutMs
    }

    fun forceCloseSocket() {
        try {
            socket.close()
        } catch (_: Exception) {
        }
    }

    fun sendContinueIfNeeded() {
        if (expectsContinue && !continueSent && !responseSent) {
            continueSent = true
            rawOut.write(CONTINUE_100_BYTES)
            rawOut.flush()
        }
    }

    fun bodyInputStream(): InputStream {
        return if (isChunked) {
            ChunkedInputStream(
                rawIn = rawIn,
                initialBuf = headerBuf,
                initialOffset = leftoverOffset,
                initialLen = leftoverLen,
                onEof = { bodyFullyConsumed = true }
            )
        } else {
            val len = contentLength ?: 0L
            if (len == 0L) {
                bodyFullyConsumed = true
            }
            FixedLengthInputStream(
                rawIn = rawIn,
                leftoverBuf = headerBuf,
                leftoverOffset = leftoverOffset,
                leftoverLen = leftoverLen,
                contentLength = len,
                onEof = { bodyFullyConsumed = true }
            )
        }
    }

    fun readBodyText(maxBytes: Int = RawHttpServer.MAX_CONTROL_BODY_BYTES): String {
        if (!isChunked) {
            val len = contentLength ?: 0L
            if (len > maxBytes.toLong()) {
                throw PayloadTooLargeException("Request body exceeds $maxBytes bytes")
            }
        }
        sendContinueIfNeeded()
        val bodyIn = bodyInputStream()
        val out = ByteArrayOutputStream(minOf(maxBytes, 8 * 1024))
        val buf = ByteArray(8 * 1024)
        var total = 0
        while (true) {
            val n = bodyIn.read(buf)
            if (n < 0) break
            total += n
            if (total > maxBytes) {
                throw PayloadTooLargeException("Request body exceeds $maxBytes bytes")
            }
            out.write(buf, 0, n)
        }
        return out.toString(Charsets.UTF_8.name())
    }

    fun respond(
        statusCode: Int,
        contentType: String,
        body: ByteArray,
        extraHeaders: Map<String, String> = emptyMap(),
        gracefulEarlyClose: Boolean = statusCode >= 400 && !bodyFullyConsumed && hasRequestBody
    ) {
        if (responseSent) return
        responseSent = true

        val sb = StringBuilder(256)
        sb.append("HTTP/1.1 ").append(statusCode).append(' ').append(reasonPhrase(statusCode)).append("\r\n")
        sb.append("Content-Type: ").append(contentType).append("\r\n")
        sb.append("Content-Length: ").append(body.size).append("\r\n")
        sb.append("Connection: close\r\n")
        for ((k, v) in extraHeaders) {
            sb.append(k).append(": ").append(v).append("\r\n")
        }
        sb.append("\r\n")

        rawOut.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
        if (body.isNotEmpty() && method != "HEAD") {
            rawOut.write(body)
        }
        rawOut.flush()

        if (gracefulEarlyClose) {
            gracefullyDrainAfterShutdown(socket, rawIn)
        }
    }

    fun respondHeadersOnly(
        statusCode: Int,
        contentType: String,
        contentLength: Long,
        extraHeaders: Map<String, String> = emptyMap()
    ) {
        if (responseSent) return
        responseSent = true

        val sb = StringBuilder(256)
        sb.append("HTTP/1.1 ").append(statusCode).append(' ').append(reasonPhrase(statusCode)).append("\r\n")
        sb.append("Content-Type: ").append(contentType).append("\r\n")
        sb.append("Content-Length: ").append(contentLength.coerceAtLeast(0L)).append("\r\n")
        sb.append("Connection: close\r\n")
        for ((k, v) in extraHeaders) {
            sb.append(k).append(": ").append(v).append("\r\n")
        }
        sb.append("\r\n")

        rawOut.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
        rawOut.flush()
    }

    /**
     * Streams a response body directly to the socket without buffering into memory.
     * Supports 64-bit Content-Length, automatically suppresses the body on HEAD requests,
     * disables socket timeout during streaming writes, and absorbs client aborts / Broken pipe cleanly.
     */
    fun respondStream(
        statusCode: Int,
        contentType: String,
        contentLength: Long,
        extraHeaders: Map<String, String> = emptyMap(),
        writeBody: (OutputStream) -> Unit
    ) {
        if (responseSent) return
        responseSent = true

        val sb = StringBuilder(256)
        sb.append("HTTP/1.1 ").append(statusCode).append(' ').append(reasonPhrase(statusCode)).append("\r\n")
        sb.append("Content-Type: ").append(contentType).append("\r\n")
        sb.append("Content-Length: ").append(contentLength.coerceAtLeast(0L)).append("\r\n")
        sb.append("Connection: close\r\n")
        for ((k, v) in extraHeaders) {
            sb.append(k).append(": ").append(v).append("\r\n")
        }
        sb.append("\r\n")

        rawOut.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
        rawOut.flush()

        if (method == "HEAD" || contentLength <= 0L) {
            return
        }

        try {
            socket.soTimeout = 0
        } catch (_: Exception) {
        }

        try {
            writeBody(rawOut)
            rawOut.flush()
        } catch (_: SocketException) {
            // Expected when external video player aborts/seeks (Broken pipe / Connection reset)
        } catch (_: IOException) {
            // Expected on abrupt client disconnect during media streaming
        }
    }

    fun respondText(
        statusCode: Int,
        contentType: String,
        body: String,
        extraHeaders: Map<String, String> = emptyMap(),
        gracefulEarlyClose: Boolean = statusCode >= 400 && !bodyFullyConsumed && hasRequestBody
    ) {
        respond(
            statusCode = statusCode,
            contentType = contentType,
            body = body.toByteArray(Charsets.UTF_8),
            extraHeaders = extraHeaders,
            gracefulEarlyClose = gracefulEarlyClose
        )
    }

    fun respondRedirect(location: String, permanent: Boolean = false) {
        val code = if (permanent) 301 else 302
        respond(
            statusCode = code,
            contentType = "text/plain; charset=UTF-8",
            body = ByteArray(0),
            extraHeaders = mapOf("Location" to location),
            gracefulEarlyClose = false
        )
    }

    internal companion object {
        private val CONTINUE_100_BYTES = "HTTP/1.1 100 Continue\r\n\r\n".toByteArray(Charsets.ISO_8859_1)

        fun gracefullyDrainAfterShutdown(socket: Socket, rawIn: InputStream) {
            try {
                socket.shutdownOutput()
            } catch (_: Exception) {
            }
            try {
                socket.soTimeout = RawHttpServer.EARLY_CLOSE_DRAIN_TIMEOUT_MS
                val drainBuf = ByteArray(8 * 1024)
                var drained = 0
                val deadlineNs = System.nanoTime() + RawHttpServer.EARLY_CLOSE_DRAIN_TIMEOUT_MS * 1_000_000L
                while (drained < RawHttpServer.EARLY_CLOSE_DRAIN_MAX_BYTES && System.nanoTime() < deadlineNs) {
                    val toRead = minOf(drainBuf.size, RawHttpServer.EARLY_CLOSE_DRAIN_MAX_BYTES - drained)
                    val n = rawIn.read(drainBuf, 0, toRead)
                    if (n < 0) break
                    drained += n
                }
            } catch (_: SocketTimeoutException) {
            } catch (_: Exception) {
            }
        }

        fun reasonPhrase(code: Int): String = when (code) {
            100 -> "Continue"
            200 -> "OK"
            202 -> "Accepted"
            206 -> "Partial Content"
            301 -> "Moved Permanently"
            302 -> "Found"
            400 -> "Bad Request"
            403 -> "Forbidden"
            404 -> "Not Found"
            405 -> "Method Not Allowed"
            409 -> "Conflict"
            413 -> "Payload Too Large"
            416 -> "Range Not Satisfiable"
            422 -> "Unprocessable Entity"
            431 -> "Request Header Fields Too Large"
            499 -> "Client Closed Request"
            500 -> "Internal Server Error"
            503 -> "Service Unavailable"
            507 -> "Insufficient Storage"
            else -> "Error"
        }

        private fun parseQueryString(rawQuery: String?): Map<String, String> {
            if (rawQuery.isNullOrEmpty()) return emptyMap()
            val result = LinkedHashMap<String, String>()
            for (pair in rawQuery.split('&')) {
                if (pair.isEmpty()) continue
                val eq = pair.indexOf('=')
                val rawKey = if (eq >= 0) pair.substring(0, eq) else pair
                val rawVal = if (eq >= 0) pair.substring(eq + 1) else ""
                val key = try {
                    URLDecoder.decode(rawKey, "UTF-8")
                } catch (_: Exception) {
                    rawKey
                }
                val value = try {
                    URLDecoder.decode(rawVal, "UTF-8")
                } catch (_: Exception) {
                    rawVal
                }
                result[key] = value
            }
            return result
        }
    }
}

/**
 * Zero-copy fixed Content-Length InputStream.
 * Drains any leftover bytes already read alongside HTTP headers, then reads directly
 * from the raw socket InputStream into the caller's buffer.
 */
internal class FixedLengthInputStream(
    private val rawIn: InputStream,
    private val leftoverBuf: ByteArray,
    leftoverOffset: Int,
    leftoverLen: Int,
    contentLength: Long,
    private val onEof: () -> Unit = {}
) : InputStream() {
    private var leftoverPos = leftoverOffset
    private var leftoverRemaining = minOf(leftoverLen.toLong(), contentLength).toInt()
    private var remaining = contentLength
    private var eofSignaled = false

    private fun signalEof() {
        if (!eofSignaled) {
            eofSignaled = true
            onEof()
        }
    }

    override fun read(): Int {
        val single = ByteArray(1)
        val n = read(single, 0, 1)
        return if (n < 0) -1 else (single[0].toInt() and 0xFF)
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (remaining <= 0L) {
            signalEof()
            return -1
        }
        if (len == 0) return 0

        if (leftoverRemaining > 0) {
            val toCopy = minOf(len, leftoverRemaining)
            System.arraycopy(leftoverBuf, leftoverPos, b, off, toCopy)
            leftoverPos += toCopy
            leftoverRemaining -= toCopy
            remaining -= toCopy
            if (remaining <= 0L) signalEof()
            return toCopy
        }

        val toRead = minOf(len.toLong(), remaining).toInt()
        val n = rawIn.read(b, off, toRead)
        if (n < 0) {
            throw EOFException("Unexpected EOF while reading fixed-length body ($remaining bytes remaining)")
        }
        remaining -= n
        if (remaining <= 0L) signalEof()
        return n
    }
}

/**
 * High-throughput HTTP/1.1 Transfer-Encoding: chunked InputStream.
 * Drains leftover bytes read alongside headers, parses hex chunk sizes (ignoring ;ext),
 * bulk-reads chunk payloads directly into caller buffers, consumes trailers, and throws
 * EOFException on any truncation.
 */
internal class ChunkedInputStream(
    private val rawIn: InputStream,
    initialBuf: ByteArray,
    initialOffset: Int,
    initialLen: Int,
    private val onEof: () -> Unit = {}
) : InputStream() {
    private var buf: ByteArray = initialBuf
    private var pos: Int = initialOffset
    private var limit: Int = initialOffset + initialLen
    private val lineScratch = ByteArray(4096)

    private var chunkRemaining: Long = 0L
    private var needChunkTrailingCrlf: Boolean = false
    private var eof: Boolean = false

    private fun readByteFromBufferOrSocket(): Int {
        if (pos >= limit) {
            buf = lineScratch
            pos = 0
            val n = rawIn.read(lineScratch, 0, lineScratch.size)
            if (n < 0) {
                limit = 0
                throw EOFException("Unexpected EOF in chunked stream")
            }
            limit = n
        }
        return buf[pos++].toInt() and 0xFF
    }

    private fun readLineCrlf(): String {
        val sb = StringBuilder(32)
        while (true) {
            val ch = readByteFromBufferOrSocket()
            if (ch == '\r'.code) {
                val lf = readByteFromBufferOrSocket()
                if (lf != '\n'.code) {
                    throw IOException("Expected LF after CR in chunked stream")
                }
                return sb.toString()
            }
            if (sb.length >= MAX_CHUNK_LINE_LENGTH) {
                throw IOException("Chunk header/trailer line too long")
            }
            sb.append(ch.toChar())
        }
    }

    private fun consumeCrlf() {
        val cr = readByteFromBufferOrSocket()
        val lf = readByteFromBufferOrSocket()
        if (cr != '\r'.code || lf != '\n'.code) {
            throw IOException("Expected CRLF after chunk payload")
        }
    }

    private fun consumeTrailers() {
        while (true) {
            val line = readLineCrlf()
            if (line.isEmpty()) return
        }
    }

    override fun read(): Int {
        val single = ByteArray(1)
        val n = read(single, 0, 1)
        return if (n < 0) -1 else (single[0].toInt() and 0xFF)
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (eof) return -1
        if (len == 0) return 0

        while (chunkRemaining == 0L) {
            if (needChunkTrailingCrlf) {
                consumeCrlf()
                needChunkTrailingCrlf = false
            }

            val sizeLine = readLineCrlf()
            val semi = sizeLine.indexOf(';')
            val hexPart = (if (semi >= 0) sizeLine.substring(0, semi) else sizeLine).trim()
            if (hexPart.isEmpty()) {
                throw IOException("Empty chunk size")
            }
            val parsedSize = hexPart.toLongOrNull(16)
                ?: throw IOException("Invalid hex chunk size: $hexPart")
            if (parsedSize < 0L) {
                throw IOException("Negative chunk size: $parsedSize")
            }
            if (parsedSize == 0L) {
                consumeTrailers()
                eof = true
                onEof()
                return -1
            }
            chunkRemaining = parsedSize
        }

        val availInBuf = limit - pos
        if (availInBuf > 0) {
            val toCopy = minOf(len.toLong(), chunkRemaining, availInBuf.toLong()).toInt()
            System.arraycopy(buf, pos, b, off, toCopy)
            pos += toCopy
            chunkRemaining -= toCopy
            if (chunkRemaining == 0L) {
                needChunkTrailingCrlf = true
            }
            return toCopy
        }

        val toRead = minOf(len.toLong(), chunkRemaining).toInt()
        val n = rawIn.read(b, off, toRead)
        if (n < 0) {
            throw EOFException("Unexpected EOF in chunk payload ($chunkRemaining bytes remaining)")
        }
        chunkRemaining -= n
        if (chunkRemaining == 0L) {
            needChunkTrailingCrlf = true
        }
        return n
    }

    companion object {
        private const val MAX_CHUNK_LINE_LENGTH = 8 * 1024
    }
}

/**
 * Lean raw java.net.ServerSocket HTTP/1.1 server built for high-throughput LAN uploads.
 * Eliminates Ktor CIO's 4 KiB channel bottleneck while keeping bounded concurrency and
 * clean lifecycle shutdown.
 */
class RawHttpServer(
    private val host: String = "0.0.0.0",
    private val maxWorkers: Int = MAX_WORKER_THREADS,
    private val handler: (RawHttpExchange) -> Unit
) {
    private val running = AtomicBoolean(false)
    private val activeSockets = ConcurrentHashMap.newKeySet<Socket>()

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var acceptThread: Thread? = null

    @Volatile
    private var executor: ThreadPoolExecutor? = null

    @Volatile
    var actualPort: Int = 0
        private set

    val isRunning: Boolean
        get() = running.get() && actualPort > 0

    fun start(port: Int): Int {
        if (!running.compareAndSet(false, true)) {
            return actualPort
        }

        val ss = ServerSocket()
        try {
            ss.reuseAddress = true
            ss.bind(InetSocketAddress(host, port))
            val boundPort = ss.localPort

            val threadId = AtomicInteger(1)
            val pool = ThreadPoolExecutor(
                maxWorkers,
                maxWorkers,
                30L,
                TimeUnit.SECONDS,
                LinkedBlockingQueue(MAX_PENDING_CONNECTIONS),
                ThreadFactory { r ->
                    Thread(r, "FastLink-Worker-${threadId.getAndIncrement()}").apply {
                        isDaemon = true
                    }
                }
            ).apply {
                allowCoreThreadTimeOut(true)
            }

            serverSocket = ss
            executor = pool
            actualPort = boundPort

            val acceptor = Thread({ acceptLoop(ss, pool) }, "FastLink-Accept").apply {
                isDaemon = true
                start()
            }
            acceptThread = acceptor
            return boundPort
        } catch (t: Throwable) {
            running.set(false)
            actualPort = 0
            serverSocket = null
            try {
                ss.close()
            } catch (_: Exception) {
            }
            executor?.shutdownNow()
            executor = null
            throw t
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) {
            return
        }
        actualPort = 0

        val ss = serverSocket
        serverSocket = null
        try {
            ss?.close()
        } catch (_: Exception) {
        }

        // Immediately close all active sockets so blocked read() calls unblock cleanly
        val snapshot = activeSockets.toList()
        activeSockets.clear()
        for (sock in snapshot) {
            try {
                sock.close()
            } catch (_: Exception) {
            }
        }

        val pool = executor
        executor = null
        try {
            pool?.shutdownNow()
        } catch (_: Exception) {
        }

        val acceptor = acceptThread
        acceptThread = null
        try {
            acceptor?.interrupt()
            acceptor?.join(500)
        } catch (_: Exception) {
        }
    }

    private fun acceptLoop(ss: ServerSocket, pool: ThreadPoolExecutor) {
        while (running.get() && !ss.isClosed) {
            val socket = try {
                ss.accept()
            } catch (_: SocketException) {
                break
            } catch (_: IOException) {
                if (!running.get() || ss.isClosed) break
                continue
            }

            if (!running.get()) {
                try {
                    socket.close()
                } catch (_: Exception) {
                }
                break
            }

            activeSockets.add(socket)
            try {
                pool.execute {
                    handleConnection(socket)
                }
            } catch (_: RejectedExecutionException) {
                activeSockets.remove(socket)
                try {
                    sendSimpleError(socket, 503, "Server busy")
                } catch (_: Exception) {
                } finally {
                    try {
                        socket.close()
                    } catch (_: Exception) {
                    }
                }
            }
        }
    }

    private fun handleConnection(socket: Socket) {
        try {
            socket.tcpNoDelay = true
            // Intentionally do NOT set receiveBufferSize (keep kernel TCP auto-tuning)
            socket.soTimeout = HEADER_SO_TIMEOUT_MS

            val rawIn = socket.getInputStream()
            val rawOut = socket.getOutputStream()

            val headerBuf = ByteArray(MAX_HEADER_BYTES)
            var totalRead = 0
            var headerEnd = -1

            while (headerEnd < 0) {
                if (totalRead >= headerBuf.size) {
                    sendEarlyError(socket, rawIn, rawOut, 431, "Request headers too large")
                    return
                }
                val n = try {
                    rawIn.read(headerBuf, totalRead, headerBuf.size - totalRead)
                } catch (_: SocketTimeoutException) {
                    return
                }
                if (n < 0) {
                    if (totalRead > 0) {
                        sendEarlyError(socket, rawIn, rawOut, 400, "Incomplete HTTP request")
                    }
                    return
                }
                val searchStart = maxOf(0, totalRead - 3)
                totalRead += n
                headerEnd = findHeaderTerminator(headerBuf, searchStart, totalRead)
            }

            val headerText = String(headerBuf, 0, headerEnd, Charsets.ISO_8859_1)
            val lines = headerText.split("\r\n")
            if (lines.isEmpty()) {
                sendEarlyError(socket, rawIn, rawOut, 400, "Empty HTTP request")
                return
            }

            val requestLineParts = lines[0].split(' ')
            if (requestLineParts.size != 3 || !requestLineParts[2].startsWith("HTTP/1.")) {
                sendEarlyError(socket, rawIn, rawOut, 400, "Malformed HTTP request line")
                return
            }

            val method = requestLineParts[0].uppercase(Locale.US)
            val rawTarget = requestLineParts[1]
            val (path, rawQuery) = parseRequestTarget(rawTarget)

            val headers = LinkedHashMap<String, MutableList<String>>()
            for (i in 1 until lines.size) {
                val line = lines[i]
                val colon = line.indexOf(':')
                if (colon <= 0) {
                    sendEarlyError(socket, rawIn, rawOut, 400, "Malformed HTTP header")
                    return
                }
                val name = line.substring(0, colon).trim().lowercase(Locale.US)
                val value = line.substring(colon + 1).trim()
                if (name.isEmpty()) {
                    sendEarlyError(socket, rawIn, rawOut, 400, "Empty HTTP header name")
                    return
                }
                headers.getOrPut(name) { mutableListOf() }.add(value)
            }

            val leftoverOffset = headerEnd + 4
            val leftoverLen = totalRead - leftoverOffset

            val exchange = RawHttpExchange(
                method = method,
                path = path,
                rawQuery = rawQuery,
                headerMap = headers,
                socket = socket,
                rawIn = rawIn,
                rawOut = rawOut,
                headerBuf = headerBuf,
                leftoverOffset = leftoverOffset,
                leftoverLen = leftoverLen
            )

            try {
                handler(exchange)
            } catch (e: PayloadTooLargeException) {
                exchange.respondText(
                    statusCode = 413,
                    contentType = JSON_CONTENT_TYPE,
                    body = """{"status":"error","message":${jsonEscape(e.message ?: "Payload too large")}}""",
                    gracefulEarlyClose = true
                )
            } catch (e: BadHttpRequestException) {
                exchange.respondText(
                    statusCode = 400,
                    contentType = JSON_CONTENT_TYPE,
                    body = """{"status":"error","message":${jsonEscape(e.message ?: "Bad request")}}""",
                    gracefulEarlyClose = true
                )
            }
        } catch (_: SocketException) {
            // Expected when client disconnects or server stops
        } catch (_: IOException) {
            // Connection-level I/O error
        } finally {
            activeSockets.remove(socket)
            try {
                socket.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun parseRequestTarget(target: String): Pair<String, String?> {
        if (target.startsWith("http://", ignoreCase = true) || target.startsWith("https://", ignoreCase = true)) {
            return try {
                val uri = URI(target)
                val p = uri.rawPath.orEmpty().ifEmpty { "/" }
                p to uri.rawQuery
            } catch (_: Exception) {
                target to null
            }
        }
        val qIdx = target.indexOf('?')
        return if (qIdx >= 0) {
            target.substring(0, qIdx) to target.substring(qIdx + 1)
        } else {
            target to null
        }
    }

    private fun findHeaderTerminator(buf: ByteArray, start: Int, end: Int): Int {
        var i = start
        val limit = end - 4
        while (i <= limit) {
            if (buf[i] == CR && buf[i + 1] == LF && buf[i + 2] == CR && buf[i + 3] == LF) {
                return i
            }
            i++
        }
        return -1
    }

    private fun sendEarlyError(
        socket: Socket,
        rawIn: InputStream,
        rawOut: OutputStream,
        statusCode: Int,
        message: String
    ) {
        val body = """{"status":"error","message":${jsonEscape(message)}}""".toByteArray(Charsets.UTF_8)
        val header = buildString(160) {
            append("HTTP/1.1 ").append(statusCode).append(' ').append(RawHttpExchange.reasonPhrase(statusCode)).append("\r\n")
            append("Content-Type: ").append(JSON_CONTENT_TYPE).append("\r\n")
            append("Content-Length: ").append(body.size).append("\r\n")
            append("Connection: close\r\n\r\n")
        }.toByteArray(Charsets.ISO_8859_1)
        rawOut.write(header)
        rawOut.write(body)
        rawOut.flush()
        RawHttpExchange.gracefullyDrainAfterShutdown(socket, rawIn)
    }

    private fun sendSimpleError(socket: Socket, statusCode: Int, message: String) {
        val rawIn = socket.getInputStream()
        val rawOut = socket.getOutputStream()
        sendEarlyError(socket, rawIn, rawOut, statusCode, message)
    }

    private fun jsonEscape(value: String): String {
        val sb = StringBuilder(value.length + 2)
        sb.append('"')
        for (ch in value) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (ch < ' ') sb.append(' ') else sb.append(ch)
            }
        }
        sb.append('"')
        return sb.toString()
    }

    companion object {
        const val MAX_HEADER_BYTES = 32 * 1024
        const val MAX_CONTROL_BODY_BYTES = 1024 * 1024
        const val MAX_WORKER_THREADS = 16
        const val MAX_PENDING_CONNECTIONS = 64
        const val HEADER_SO_TIMEOUT_MS = 15_000
        const val UPLOAD_SO_TIMEOUT_MS = 30_000
        const val EARLY_CLOSE_DRAIN_TIMEOUT_MS = 250
        const val EARLY_CLOSE_DRAIN_MAX_BYTES = 256 * 1024
        const val JSON_CONTENT_TYPE = "application/json; charset=UTF-8"

        private const val CR: Byte = '\r'.code.toByte()
        private const val LF: Byte = '\n'.code.toByte()
    }
}
