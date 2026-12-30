package com.fasttv.app.util

import java.util.Locale

enum class StorageHealth {
    GOOD,
    WARNING,
    CRITICAL
}

object Formatters {
    const val SAFETY_MARGIN_BYTES: Long = 150L * 1024L * 1024L // 150 MB
    private const val GOOD_THRESHOLD_BYTES: Long = 3L * 1024L * 1024L * 1024L // 3 GB
    private const val WARN_THRESHOLD_BYTES: Long = (1.5 * 1024 * 1024 * 1024).toLong() // 1.5 GB

    fun storageHealth(freeBytes: Long): StorageHealth = when {
        freeBytes > GOOD_THRESHOLD_BYTES -> StorageHealth.GOOD
        freeBytes >= WARN_THRESHOLD_BYTES -> StorageHealth.WARNING
        else -> StorageHealth.CRITICAL
    }

    fun formatBytes(bytes: Long): String {
        if (bytes < 0L) return "غير معروف"
        val kb = 1024.0
        val mb = kb * 1024.0
        val gb = mb * 1024.0
        return when {
            bytes >= gb -> String.format(Locale.US, "%.2f GB", bytes / gb)
            bytes >= mb -> String.format(Locale.US, "%.1f MB", bytes / mb)
            bytes >= kb -> String.format(Locale.US, "%.0f KB", bytes / kb)
            else -> "$bytes B"
        }
    }

    fun formatSpeed(bytesPerSec: Long): String {
        if (bytesPerSec <= 0L) return "0 KB/s"
        val kb = 1024.0
        val mb = kb * 1024.0
        return if (bytesPerSec >= mb) {
            String.format(Locale.US, "%.2f MB/s", bytesPerSec / mb)
        } else {
            String.format(Locale.US, "%.0f KB/s", bytesPerSec / kb)
        }
    }

    fun formatPercent(current: Long, total: Long): String {
        if (total <= 0L) return "--"
        val pct = ((current.toDouble() / total.toDouble()) * 100.0).coerceIn(0.0, 100.0)
        return String.format(Locale.US, "%.0f%%", pct)
    }
}
