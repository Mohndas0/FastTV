package com.fasttv.app.fastlink

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

data class UploadTransferStats(
    val bytesWritten: Long,
    val durationMs: Long,
    val averageMbPerSec: Double,
    val socketWaitMs: Long,
    val diskWaitMs: Long,
    val backpressureWaitMs: Long,
    val sha256Hex: String?,
    val readCalls: Long = 0L,
    val avgReadKiB: Double = 0.0
)

/**
 * Zero-GC, deadlock-free producer/consumer pipeline for high-throughput LAN uploads.
 *
 * Uses a fixed pre-allocated pool of [poolSize] x [bufferSize] buffers (default 28 x 512 KiB = 14 MiB)
 * so multi-gigabyte (10+ GB) transfers keep RAM flat with zero GC pauses and decouple 5 GHz Wi-Fi
 * socket reads from Android TV eMMC/USB flash writes.
 */
class PooledUploadStreamWriter(
    private val bufferSize: Int = DEFAULT_BUFFER_SIZE,
    private val poolSize: Int = DEFAULT_POOL_SIZE,
    private val progressIntervalMs: Long = DEFAULT_PROGRESS_INTERVAL_MS,
    private val pollTimeoutMs: Long = DEFAULT_POLL_TIMEOUT_MS
) {
    private class BufferSlot(
        val data: ByteArray,
        @Volatile var length: Int = 0
    )

    /**
     * Blocking raw InputStream hot path: runs the socket reader on the calling worker thread
     * and the disk writer on a dedicated daemon thread, eliminating per-read coroutine wakeups.
     */
    fun transferBlocking(
        inputStream: InputStream,
        outputStream: OutputStream,
        cancelFlag: AtomicBoolean,
        computeSha256: Boolean,
        bytesWrittenCounter: AtomicLong = AtomicLong(0L),
        onAbort: () -> Unit = {},
        onProgress: (bytesWritten: Long, speedBytesPerSec: Long, nowMs: Long) -> Unit = { _, _, _ -> }
    ): UploadTransferStats {
        require(bufferSize > 0) { "bufferSize must be > 0" }
        require(poolSize > 0) { "poolSize must be > 0" }

        val freeBuffers = ArrayBlockingQueue<BufferSlot>(poolSize)
        val filledBuffers = ArrayBlockingQueue<BufferSlot>(poolSize + 1)
        repeat(poolSize) {
            freeBuffers.add(BufferSlot(ByteArray(bufferSize)))
        }
        val eofSlot = BufferSlot(ByteArray(0), -1)

        val digest: MessageDigest? = if (computeSha256) {
            MessageDigest.getInstance("SHA-256")
        } else {
            null
        }

        val errorRef = AtomicReference<Throwable?>(null)
        val aborted = AtomicBoolean(false)
        val socketWaitNs = AtomicLong(0L)
        val diskWaitNs = AtomicLong(0L)
        val backpressureWaitNs = AtomicLong(0L)
        val readCallsCounter = AtomicLong(0L)

        fun isStopped(): Boolean = cancelFlag.get() || aborted.get() || errorRef.get() != null

        val readerThread = Thread.currentThread()
        val startTimeNs = System.nanoTime()

        val writerThread = Thread({
            var lastReportTimeMs = System.currentTimeMillis()
            var lastReportBytes = 0L
            try {
                while (true) {
                    if (isStopped()) break
                    val slot = filledBuffers.poll(pollTimeoutMs, TimeUnit.MILLISECONDS) ?: continue
                    if (slot === eofSlot) {
                        break
                    }

                    val len = slot.length
                    if (len > 0) {
                        val writeStartNs = System.nanoTime()
                        outputStream.write(slot.data, 0, len)
                        diskWaitNs.addAndGet(System.nanoTime() - writeStartNs)

                        digest?.update(slot.data, 0, len)
                        val writtenNow = bytesWrittenCounter.addAndGet(len.toLong())

                        slot.length = 0
                        freeBuffers.offer(slot)

                        val nowMs = System.currentTimeMillis()
                        val elapsedMs = nowMs - lastReportTimeMs
                        if (elapsedMs >= progressIntervalMs) {
                            val deltaBytes = writtenNow - lastReportBytes
                            val speed = if (elapsedMs > 0L) (deltaBytes * 1000L) / elapsedMs else 0L
                            lastReportTimeMs = nowMs
                            lastReportBytes = writtenNow
                            onProgress(writtenNow, speed, nowMs)
                        }
                    } else {
                        slot.length = 0
                        freeBuffers.offer(slot)
                    }
                }

                if (!isStopped()) {
                    val flushStartNs = System.nanoTime()
                    outputStream.flush()
                    diskWaitNs.addAndGet(System.nanoTime() - flushStartNs)
                }
            } catch (t: Throwable) {
                errorRef.compareAndSet(null, t)
                aborted.set(true)
                try {
                    onAbort()
                } catch (_: Throwable) {
                }
                readerThread.interrupt()
            }
        }, "FastLink-DiskWriter").apply {
            isDaemon = true
        }

        try {
            writerThread.start()

            try {
                while (true) {
                    if (isStopped()) break

                    var slot: BufferSlot? = null
                    while (slot == null) {
                        if (isStopped()) break
                        val waitStartNs = System.nanoTime()
                        slot = freeBuffers.poll(pollTimeoutMs, TimeUnit.MILLISECONDS)
                        if (slot == null) {
                            backpressureWaitNs.addAndGet(System.nanoTime() - waitStartNs)
                        }
                    }
                    if (slot == null) break

                    // Fill each 512 KiB buffer completely across partial TCP reads before enqueueing
                    val data = slot.data
                    var filled = 0
                    var hitEof = false
                    while (filled < data.size) {
                        if (isStopped()) break
                        val readStartNs = System.nanoTime()
                        val n = inputStream.read(data, filled, data.size - filled)
                        socketWaitNs.addAndGet(System.nanoTime() - readStartNs)
                        if (n < 0) {
                            hitEof = true
                            break
                        }
                        if (n == 0) continue
                        readCallsCounter.incrementAndGet()
                        filled += n
                    }

                    if (isStopped()) {
                        slot.length = 0
                        freeBuffers.offer(slot)
                        break
                    }

                    if (filled > 0) {
                        slot.length = filled
                        var offered = false
                        while (!offered && !isStopped()) {
                            val waitStartNs = System.nanoTime()
                            offered = filledBuffers.offer(slot, pollTimeoutMs, TimeUnit.MILLISECONDS)
                            if (!offered) {
                                backpressureWaitNs.addAndGet(System.nanoTime() - waitStartNs)
                            }
                        }
                        if (!offered) {
                            slot.length = 0
                            freeBuffers.offer(slot)
                            break
                        }
                    } else {
                        slot.length = 0
                        freeBuffers.offer(slot)
                    }

                    if (hitEof) {
                        var eofOffered = false
                        while (!eofOffered && !isStopped()) {
                            eofOffered = filledBuffers.offer(eofSlot, pollTimeoutMs, TimeUnit.MILLISECONDS)
                        }
                        break
                    }
                }
            } catch (ie: InterruptedException) {
                if (errorRef.get() == null && !cancelFlag.get()) {
                    errorRef.compareAndSet(null, CancellationException("Reader interrupted"))
                }
                aborted.set(true)
            } catch (t: Throwable) {
                if (errorRef.get() == null && !cancelFlag.get()) {
                    errorRef.compareAndSet(null, t)
                }
                aborted.set(true)
            }

            // Clear any interrupt flag from writer abort before joining writerThread
            Thread.interrupted()
            try {
                writerThread.join()
            } catch (_: InterruptedException) {
                aborted.set(true)
                writerThread.interrupt()
                try {
                    writerThread.join(1000)
                } catch (_: InterruptedException) {
                }
            }
        } finally {
            freeBuffers.clear()
            filledBuffers.clear()
        }

        val recordedError = errorRef.get()
        if (recordedError != null) {
            throw recordedError
        }
        if (cancelFlag.get()) {
            throw CancellationException("Transfer cancelled by user")
        }

        return buildStats(
            finalBytes = bytesWrittenCounter.get(),
            startTimeNs = startTimeNs,
            socketWaitNs = socketWaitNs.get(),
            diskWaitNs = diskWaitNs.get(),
            backpressureWaitNs = backpressureWaitNs.get(),
            readCalls = readCallsCounter.get(),
            digest = digest
        )
    }

    suspend fun transfer(
        readInto: suspend (buffer: ByteArray, offset: Int, length: Int) -> Int,
        outputStream: OutputStream,
        cancelFlag: AtomicBoolean,
        computeSha256: Boolean,
        bytesWrittenCounter: AtomicLong = AtomicLong(0L),
        onReaderJobCreated: (Job) -> Unit = {},
        onProgress: suspend (bytesWritten: Long, speedBytesPerSec: Long, nowMs: Long) -> Unit = { _, _, _ -> }
    ): UploadTransferStats {
        require(bufferSize > 0) { "bufferSize must be > 0" }
        require(poolSize > 0) { "poolSize must be > 0" }

        val freeBuffers = ArrayBlockingQueue<BufferSlot>(poolSize)
        val filledBuffers = ArrayBlockingQueue<BufferSlot>(poolSize + 1)
        repeat(poolSize) {
            freeBuffers.add(BufferSlot(ByteArray(bufferSize)))
        }
        val eofSlot = BufferSlot(ByteArray(0), -1)

        val digest: MessageDigest? = if (computeSha256) {
            MessageDigest.getInstance("SHA-256")
        } else {
            null
        }

        val errorRef = AtomicReference<Throwable?>(null)
        val aborted = AtomicBoolean(false)
        val socketWaitNs = AtomicLong(0L)
        val diskWaitNs = AtomicLong(0L)
        val backpressureWaitNs = AtomicLong(0L)
        val readCallsCounter = AtomicLong(0L)

        fun isStopped(): Boolean = cancelFlag.get() || aborted.get() || errorRef.get() != null

        val startTimeNs = System.nanoTime()
        var lastReportTimeMs = System.currentTimeMillis()
        var lastReportBytes = 0L

        try {
            coroutineScope {
                val readerJob = launch(Dispatchers.IO) {
                    try {
                        while (true) {
                            if (isStopped()) break

                            var slot: BufferSlot? = null
                            while (slot == null) {
                                if (isStopped()) break
                                val waitStartNs = System.nanoTime()
                                slot = freeBuffers.poll(pollTimeoutMs, TimeUnit.MILLISECONDS)
                                if (slot == null) {
                                    backpressureWaitNs.addAndGet(System.nanoTime() - waitStartNs)
                                }
                            }
                            if (slot == null) break

                            // Fill each 512 KiB buffer completely across partial TCP reads before enqueueing
                            val data = slot.data
                            var filled = 0
                            var hitEof = false
                            while (filled < data.size) {
                                if (isStopped()) break
                                val readStartNs = System.nanoTime()
                                val n = readInto(data, filled, data.size - filled)
                                socketWaitNs.addAndGet(System.nanoTime() - readStartNs)
                                if (n < 0) {
                                    hitEof = true
                                    break
                                }
                                if (n == 0) continue
                                readCallsCounter.incrementAndGet()
                                filled += n
                            }

                            if (isStopped()) {
                                slot.length = 0
                                freeBuffers.offer(slot)
                                break
                            }

                            if (filled > 0) {
                                slot.length = filled
                                var offered = false
                                while (!offered && !isStopped()) {
                                    val waitStartNs = System.nanoTime()
                                    offered = filledBuffers.offer(slot, pollTimeoutMs, TimeUnit.MILLISECONDS)
                                    if (!offered) {
                                        backpressureWaitNs.addAndGet(System.nanoTime() - waitStartNs)
                                    }
                                }
                                if (!offered) {
                                    slot.length = 0
                                    freeBuffers.offer(slot)
                                    break
                                }
                            } else {
                                slot.length = 0
                                freeBuffers.offer(slot)
                            }

                            if (hitEof) {
                                var eofOffered = false
                                while (!eofOffered && !isStopped()) {
                                    eofOffered = filledBuffers.offer(eofSlot, pollTimeoutMs, TimeUnit.MILLISECONDS)
                                }
                                break
                            }
                        }
                    } catch (ce: CancellationException) {
                        // If writer already recorded the root error, preserve it; otherwise propagate cancellation.
                        if (errorRef.get() == null) {
                            errorRef.compareAndSet(null, ce)
                        }
                        aborted.set(true)
                    } catch (t: Throwable) {
                        errorRef.compareAndSet(null, t)
                        aborted.set(true)
                    }
                }
                onReaderJobCreated(readerJob)

                val writerJob = launch(Dispatchers.IO) {
                    try {
                        while (true) {
                            if (isStopped()) break
                            val slot = filledBuffers.poll(pollTimeoutMs, TimeUnit.MILLISECONDS) ?: continue
                            if (slot === eofSlot) {
                                break
                            }

                            val len = slot.length
                            if (len > 0) {
                                val writeStartNs = System.nanoTime()
                                outputStream.write(slot.data, 0, len)
                                diskWaitNs.addAndGet(System.nanoTime() - writeStartNs)

                                digest?.update(slot.data, 0, len)
                                val writtenNow = bytesWrittenCounter.addAndGet(len.toLong())

                                slot.length = 0
                                freeBuffers.offer(slot)

                                val nowMs = System.currentTimeMillis()
                                val elapsedMs = nowMs - lastReportTimeMs
                                if (elapsedMs >= progressIntervalMs) {
                                    val deltaBytes = writtenNow - lastReportBytes
                                    val speed = if (elapsedMs > 0L) (deltaBytes * 1000L) / elapsedMs else 0L
                                    lastReportTimeMs = nowMs
                                    lastReportBytes = writtenNow
                                    onProgress(writtenNow, speed, nowMs)
                                }
                            } else {
                                slot.length = 0
                                freeBuffers.offer(slot)
                            }
                        }

                        if (!isStopped()) {
                            val flushStartNs = System.nanoTime()
                            outputStream.flush()
                            diskWaitNs.addAndGet(System.nanoTime() - flushStartNs)
                        }
                    } catch (t: Throwable) {
                        errorRef.compareAndSet(null, t)
                        aborted.set(true)
                        readerJob.cancel(CancellationException("Disk writer failed", t))
                    }
                }

                readerJob.join()
                writerJob.join()
            }
        } finally {
            freeBuffers.clear()
            filledBuffers.clear()
        }

        val recordedError = errorRef.get()
        if (recordedError != null) {
            throw recordedError
        }
        if (cancelFlag.get()) {
            throw CancellationException("Transfer cancelled by user")
        }

        return buildStats(
            finalBytes = bytesWrittenCounter.get(),
            startTimeNs = startTimeNs,
            socketWaitNs = socketWaitNs.get(),
            diskWaitNs = diskWaitNs.get(),
            backpressureWaitNs = backpressureWaitNs.get(),
            readCalls = readCallsCounter.get(),
            digest = digest
        )
    }

    private fun buildStats(
        finalBytes: Long,
        startTimeNs: Long,
        socketWaitNs: Long,
        diskWaitNs: Long,
        backpressureWaitNs: Long,
        readCalls: Long,
        digest: MessageDigest?
    ): UploadTransferStats {
        val elapsedNs = (System.nanoTime() - startTimeNs).coerceAtLeast(1L)
        val durationMs = elapsedNs / 1_000_000L
        val averageMbPerSec = (finalBytes.toDouble() / (1024.0 * 1024.0)) / (elapsedNs.toDouble() / 1_000_000_000.0)
        val avgReadKiB = if (readCalls > 0L) (finalBytes.toDouble() / 1024.0) / readCalls.toDouble() else 0.0
        val computedSha256 = digest?.digest()?.joinToString("") { "%02x".format(it) }

        return UploadTransferStats(
            bytesWritten = finalBytes,
            durationMs = durationMs,
            averageMbPerSec = averageMbPerSec,
            socketWaitMs = socketWaitNs / 1_000_000L,
            diskWaitMs = diskWaitNs / 1_000_000L,
            backpressureWaitMs = backpressureWaitNs / 1_000_000L,
            sha256Hex = computedSha256,
            readCalls = readCalls,
            avgReadKiB = avgReadKiB
        )
    }

    companion object {
        const val DEFAULT_BUFFER_SIZE = 512 * 1024 // 512 KiB
        const val DEFAULT_POOL_SIZE = 28           // 28 x 512 KiB = 14 MiB
        const val DEFAULT_PROGRESS_INTERVAL_MS = 400L
        const val DEFAULT_POLL_TIMEOUT_MS = 25L
    }
}
