package com.fasttv.app.fastlink

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.ArrayDeque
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
    val avgReadKiB: Double = 0.0,
    val writeCalls: Long = 0L,
    val avgWriteKiB: Double = 0.0,
    val poolMiB: Int = 0,
    val maxDiskWriteMs: Long = 0L
)

/**
 * Pure-JVM 3-second sliding-window throughput meter so brief eMMC / FUSE writeback pauses
 * never cause jarring KB/s flicker in the TV transfer UI.
 */
class SlidingWindowSpeedMeter(
    private val windowMs: Long = DEFAULT_WINDOW_MS
) {
    private data class Sample(val timeMs: Long, val bytes: Long)

    private val samples = ArrayDeque<Sample>()

    @Synchronized
    fun recordAndComputeBytesPerSec(nowMs: Long, totalBytes: Long): Long {
        val safeBytes = totalBytes.coerceAtLeast(0L)
        if (samples.isEmpty()) {
            samples.addLast(Sample(nowMs, safeBytes))
            return 0L
        }
        val last = samples.peekLast()
        if (last != null && nowMs <= last.timeMs) {
            if (safeBytes > last.bytes) {
                samples.removeLast()
                samples.addLast(Sample(last.timeMs, safeBytes))
            }
        } else {
            samples.addLast(Sample(nowMs, safeBytes))
        }

        val cutoffMs = nowMs - windowMs
        // Keep the newest sample at or before cutoffMs as the window anchor so elapsed stays ~windowMs
        while (samples.size > 2) {
            val first = samples.peekFirst() ?: break
            if (first.timeMs >= cutoffMs) break
            val removed = samples.removeFirst()
            val next = samples.peekFirst()
            if (next != null && next.timeMs > cutoffMs) {
                samples.addFirst(removed)
                break
            }
        }

        val anchor = samples.peekFirst() ?: return 0L
        val elapsedMs = nowMs - anchor.timeMs
        if (elapsedMs <= 0L) return 0L
        val deltaBytes = (safeBytes - anchor.bytes).coerceAtLeast(0L)
        return (deltaBytes * 1000L) / elapsedMs
    }

    companion object {
        const val DEFAULT_WINDOW_MS = 3_000L
    }
}

/**
 * Zero-GC, deadlock-free producer/consumer pipeline for high-throughput LAN uploads.
 *
 * Strictly coalesces fragmented TCP socket reads into full 1 MiB write blocks before enqueueing
 * to the disk writer thread, backed by an adaptive 16-32 MiB shock-absorber buffer pool (with
 * OOM-safe fallback) to absorb Android TV eMMC/FUSE writeback pauses and slash FUSE write() syscalls.
 */
class PooledUploadStreamWriter(
    private val bufferSize: Int = DEFAULT_BUFFER_SIZE,
    private val poolSize: Int = AUTO_POOL_SIZE,
    private val progressIntervalMs: Long = DEFAULT_PROGRESS_INTERVAL_MS,
    private val pollTimeoutMs: Long = DEFAULT_POLL_TIMEOUT_MS,
    private val speedWindowMs: Long = SlidingWindowSpeedMeter.DEFAULT_WINDOW_MS
) {
    private class BufferSlot(
        val data: ByteArray,
        @Volatile var length: Int = 0
    )

    private data class AllocatedPool(
        val freeQueue: ArrayBlockingQueue<BufferSlot>,
        val filledQueue: ArrayBlockingQueue<BufferSlot>,
        val actualSlots: Int,
        val poolMiB: Int
    )

    private fun allocatePool(): AllocatedPool {
        val requestedSlots = if (poolSize == AUTO_POOL_SIZE) {
            computeAdaptivePoolCount(
                maxHeapBytes = Runtime.getRuntime().maxMemory(),
                blockSizeBytes = bufferSize
            )
        } else {
            poolSize
        }
        require(requestedSlots > 0) { "poolSize must be > 0" }

        val fallbackCounts = buildFallbackSlotCounts(requestedSlots, bufferSize)
        var allocatedSlotsList: ArrayList<BufferSlot>? = null

        for (candidateCount in fallbackCounts) {
            val attempt = ArrayList<BufferSlot>(candidateCount)
            try {
                repeat(candidateCount) {
                    attempt.add(BufferSlot(ByteArray(bufferSize)))
                }
                allocatedSlotsList = attempt
                break
            } catch (_: OutOfMemoryError) {
                attempt.clear()
                System.gc()
            }
        }

        val finalSlots = allocatedSlotsList
            ?: throw OutOfMemoryError("Unable to allocate upload buffer pool (blockSize=$bufferSize)")
        val count = finalSlots.size
        val free = ArrayBlockingQueue<BufferSlot>(count)
        free.addAll(finalSlots)
        val filled = ArrayBlockingQueue<BufferSlot>(count + 1)
        val totalMiB = ((count.toLong() * bufferSize.toLong()) / (1024L * 1024L)).toInt()
        return AllocatedPool(
            freeQueue = free,
            filledQueue = filled,
            actualSlots = count,
            poolMiB = totalMiB
        )
    }

    /**
     * Blocking raw InputStream hot path: runs the socket reader on the calling worker thread
     * and the disk writer on a dedicated daemon thread, eliminating per-read coroutine wakeups.
     *
     * Strictly coalesces socket reads until each [bufferSize] (default 1 MiB) slot is completely
     * full (or EOF) before enqueueing to disk, while keeping UI progress callbacks responsive
     * every ~[progressIntervalMs] using a [speedWindowMs] sliding window.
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

        val pool = allocatePool()
        val freeBuffers = pool.freeQueue
        val filledBuffers = pool.filledQueue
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
        val writeCallsCounter = AtomicLong(0L)
        val maxDiskWriteNs = AtomicLong(0L)
        val bytesReceivedCounter = AtomicLong(0L)

        val speedMeter = SlidingWindowSpeedMeter(windowMs = speedWindowMs)
        val progressLock = Any()
        var lastProgressEmitMs = System.currentTimeMillis()
        speedMeter.recordAndComputeBytesPerSec(lastProgressEmitMs, 0L)

        fun maybeEmitProgress(forceBytes: Long) {
            val nowMs = System.currentTimeMillis()
            val shouldEmit: Boolean
            val smoothedSpeed: Long
            val reportedBytes: Long
            synchronized(progressLock) {
                if (nowMs - lastProgressEmitMs < progressIntervalMs) return
                lastProgressEmitMs = nowMs
                reportedBytes = maxOf(forceBytes, bytesWrittenCounter.get())
                smoothedSpeed = speedMeter.recordAndComputeBytesPerSec(nowMs, reportedBytes)
                shouldEmit = true
            }
            if (shouldEmit) {
                onProgress(reportedBytes, smoothedSpeed, nowMs)
            }
        }

        fun isStopped(): Boolean = cancelFlag.get() || aborted.get() || errorRef.get() != null

        val readerThread = Thread.currentThread()
        val startTimeNs = System.nanoTime()

        val writerThread = Thread({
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
                        val writeElapsedNs = System.nanoTime() - writeStartNs
                        diskWaitNs.addAndGet(writeElapsedNs)
                        writeCallsCounter.incrementAndGet()
                        updateMax(maxDiskWriteNs, writeElapsedNs)

                        digest?.update(slot.data, 0, len)
                        val writtenNow = bytesWrittenCounter.addAndGet(len.toLong())

                        slot.length = 0
                        freeBuffers.offer(slot)

                        maybeEmitProgress(writtenNow)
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

                    // Strictly coalesce fragmented TCP reads until the full 1 MiB buffer is filled (or EOF)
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
                        val receivedNow = bytesReceivedCounter.addAndGet(n.toLong())
                        // Keep UI progress responsive (~every 400ms) even while filling a 1 MiB block
                        maybeEmitProgress(receivedNow)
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
            writeCalls = writeCallsCounter.get(),
            poolMiB = pool.poolMiB,
            maxDiskWriteNs = maxDiskWriteNs.get(),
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

        val pool = allocatePool()
        val freeBuffers = pool.freeQueue
        val filledBuffers = pool.filledQueue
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
        val writeCallsCounter = AtomicLong(0L)
        val maxDiskWriteNs = AtomicLong(0L)
        val bytesReceivedCounter = AtomicLong(0L)

        val speedMeter = SlidingWindowSpeedMeter(windowMs = speedWindowMs)
        val lastEmitMs = AtomicLong(System.currentTimeMillis())
        speedMeter.recordAndComputeBytesPerSec(lastEmitMs.get(), 0L)

        suspend fun maybeEmitProgress(currentBytes: Long) {
            val nowMs = System.currentTimeMillis()
            val prev = lastEmitMs.get()
            if (nowMs - prev >= progressIntervalMs && lastEmitMs.compareAndSet(prev, nowMs)) {
                val reported = maxOf(currentBytes, bytesWrittenCounter.get())
                val speed = speedMeter.recordAndComputeBytesPerSec(nowMs, reported)
                onProgress(reported, speed, nowMs)
            }
        }

        fun isStopped(): Boolean = cancelFlag.get() || aborted.get() || errorRef.get() != null

        val startTimeNs = System.nanoTime()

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

                            // Strictly coalesce partial reads until the full buffer is filled (or EOF)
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
                                val receivedNow = bytesReceivedCounter.addAndGet(n.toLong())
                                maybeEmitProgress(receivedNow)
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
                                val writeElapsedNs = System.nanoTime() - writeStartNs
                                diskWaitNs.addAndGet(writeElapsedNs)
                                writeCallsCounter.incrementAndGet()
                                updateMax(maxDiskWriteNs, writeElapsedNs)

                                digest?.update(slot.data, 0, len)
                                val writtenNow = bytesWrittenCounter.addAndGet(len.toLong())

                                slot.length = 0
                                freeBuffers.offer(slot)

                                maybeEmitProgress(writtenNow)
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
            writeCalls = writeCallsCounter.get(),
            poolMiB = pool.poolMiB,
            maxDiskWriteNs = maxDiskWriteNs.get(),
            digest = digest
        )
    }

    private fun updateMax(target: AtomicLong, candidate: Long) {
        while (true) {
            val prev = target.get()
            if (candidate <= prev) return
            if (target.compareAndSet(prev, candidate)) return
        }
    }

    private fun buildStats(
        finalBytes: Long,
        startTimeNs: Long,
        socketWaitNs: Long,
        diskWaitNs: Long,
        backpressureWaitNs: Long,
        readCalls: Long,
        writeCalls: Long,
        poolMiB: Int,
        maxDiskWriteNs: Long,
        digest: MessageDigest?
    ): UploadTransferStats {
        val elapsedNs = (System.nanoTime() - startTimeNs).coerceAtLeast(1L)
        val durationMs = elapsedNs / 1_000_000L
        val averageMbPerSec = (finalBytes.toDouble() / (1024.0 * 1024.0)) / (elapsedNs.toDouble() / 1_000_000_000.0)
        val avgReadKiB = if (readCalls > 0L) (finalBytes.toDouble() / 1024.0) / readCalls.toDouble() else 0.0
        val avgWriteKiB = if (writeCalls > 0L) (finalBytes.toDouble() / 1024.0) / writeCalls.toDouble() else 0.0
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
            avgReadKiB = avgReadKiB,
            writeCalls = writeCalls,
            avgWriteKiB = avgWriteKiB,
            poolMiB = poolMiB,
            maxDiskWriteMs = maxDiskWriteNs / 1_000_000L
        )
    }

    companion object {
        const val DEFAULT_BUFFER_SIZE = 1024 * 1024 // 1 MiB coalesced write blocks
        const val AUTO_POOL_SIZE = -1               // Adaptive 16..32 x 1 MiB pool
        const val MIN_ADAPTIVE_POOL_MIB = 16
        const val MAX_ADAPTIVE_POOL_MIB = 32
        const val DEFAULT_POOL_SIZE = 32            // Target 32 MiB
        const val DEFAULT_PROGRESS_INTERVAL_MS = 400L
        const val DEFAULT_POLL_TIMEOUT_MS = 25L

        /**
         * Adaptively sizes the buffer pool to 16..32 MiB:
         * targets 32 MiB, safely capped at `maxHeapBytes / 8`, with a 16 MiB floor.
         */
        fun computeAdaptivePoolCount(
            maxHeapBytes: Long,
            blockSizeBytes: Int = DEFAULT_BUFFER_SIZE
        ): Int {
            val safeBlock = blockSizeBytes.coerceAtLeast(1)
            val minBytes = MIN_ADAPTIVE_POOL_MIB.toLong() * 1024L * 1024L
            val maxBytes = MAX_ADAPTIVE_POOL_MIB.toLong() * 1024L * 1024L
            val cappedBytes = (maxHeapBytes / 8L).coerceIn(minBytes, maxBytes)
            return (cappedBytes / safeBlock.toLong()).toInt().coerceAtLeast(2)
        }

        internal fun buildFallbackSlotCounts(requestedSlots: Int, blockSizeBytes: Int): List<Int> {
            val list = ArrayList<Int>(4)
            list.add(requestedSlots)
            val slotsFor16MiB = ((16L * 1024L * 1024L) / blockSizeBytes.coerceAtLeast(1)).toInt().coerceAtLeast(2)
            val slotsFor8MiB = ((8L * 1024L * 1024L) / blockSizeBytes.coerceAtLeast(1)).toInt().coerceAtLeast(2)
            val slotsFor4MiB = ((4L * 1024L * 1024L) / blockSizeBytes.coerceAtLeast(1)).toInt().coerceAtLeast(1)
            for (candidate in intArrayOf(slotsFor16MiB, slotsFor8MiB, slotsFor4MiB, 2, 1)) {
                if (candidate < requestedSlots && candidate !in list) {
                    list.add(candidate)
                }
            }
            return list
        }
    }
}
