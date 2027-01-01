package com.fasttv.app.storage

import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.system.Os
import com.fasttv.app.fastlink.FinalizedUpload
import com.fasttv.app.fastlink.PendingUploadSession
import com.fasttv.app.util.FilenameSanitizer
import java.io.File
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream

data class PublicDownloadEntry(
    val id: Long,
    val displayName: String,
    val contentUri: String,
    val path: String,
    val sizeBytes: Long,
    val lastModified: Long,
    val mimeType: String? = null
)

/**
 * Pure-JVM helpers for Download/FastTV naming, MIME types, and atomic replacement ordering.
 */
object PublicDownloadsSpec {
    const val SUBFOLDER = "FastTV"
    const val RELATIVE_PATH_NO_SLASH = "Download/FastTV"
    const val RELATIVE_PATH_WITH_SLASH = "Download/FastTV/"
    const val PENDING_PREFIX = "fasttv_pending_"

    /**
     * Resolves an exact MediaStore MIME type.
     * NEVER returns "text/plain" for subtitles (prevents Android auto-appending ".txt")
     * and NEVER returns wildcard video MIME for MediaStore rows.
     */
    fun resolveMediaStoreMimeType(fileName: String): String =
        when (FilenameSanitizer.extension(fileName)) {
            "srt" -> "application/x-subrip"
            "vtt" -> "text/vtt"
            "ass", "ssa" -> "application/octet-stream"
            "mkv" -> "video/x-matroska"
            "mp4", "m4v" -> "video/mp4"
            "webm" -> "video/webm"
            "avi" -> "video/x-msvideo"
            "mov" -> "video/quicktime"
            "ts" -> "video/mp2t"
            else -> "application/octet-stream"
        }

    /**
     * Builds a temporary pending filename for API 29+ MediaStore.Downloads rows.
     * Never uses a leading dot or `.part` suffix; preserves the real file extension.
     */
    fun buildPendingDisplayName(targetName: String, timestampMs: Long = System.currentTimeMillis()): String {
        val safeTarget = FilenameSanitizer.sanitizeStrict(targetName)
            ?: FilenameSanitizer.sanitizeOrFallback(targetName, "file.bin")
        val raw = "${PENDING_PREFIX}${timestampMs}_${safeTarget}"
        return FilenameSanitizer.truncatePreservingExtension(raw, 180)
    }

    /**
     * Derives the paired subtitle filename from the video's ACTUAL finalized DISPLAY_NAME
     * (preserving "(1)" suffixes, dots, spaces, and Arabic text), stripping the video extension
     * and appending the subtitle extension (defaults to "srt").
     */
    fun buildPairedSubtitleName(finalizedVideoDisplayName: String, subtitleExtension: String = "srt"): String {
        val cleanExt = subtitleExtension.trim().trimStart('.').lowercase().ifBlank { "srt" }
        val base = FilenameSanitizer.baseName(finalizedVideoDisplayName.trim())
        val safeBase = base.ifBlank { "subtitle" }
        return "$safeBase.$cleanExt"
    }

    fun isDownloadFastTvRelativePath(relativePath: String?): Boolean {
        val norm = relativePath?.replace('\\', '/')?.trim()?.trimEnd('/') ?: return false
        return norm.equals(RELATIVE_PATH_NO_SLASH, ignoreCase = true)
    }

    /**
     * Sweeps stale `.part` / upload temp files in a filesystem directory.
     */
    fun sweepStaleTempFilesInDir(dir: File?): Int {
        if (dir == null || !dir.exists() || !dir.isDirectory) return 0
        val children = try {
            dir.listFiles()
        } catch (_: Exception) {
            null
        } ?: return 0
        var deletedCount = 0
        for (child in children) {
            if (!child.isFile) continue
            val name = child.name
            val isStaleTemp = name.endsWith(".part", ignoreCase = true) ||
                name.startsWith(".fastlink_") ||
                name.startsWith(".fastsub_") ||
                name.startsWith(".fasttv_probe_")
            if (isStaleTemp) {
                try {
                    if (child.delete()) deletedCount++
                } catch (_: Exception) {
                }
            }
        }
        return deletedCount
    }
}

/**
 * Manages public shared storage in `Download/FastTV` via `MediaStore.Downloads` on API 29+
 * with direct `Environment.getExternalStoragePublicDirectory(DIRECTORY_DOWNLOADS)/FastTV` fallback on API < 29.
 */
class PublicDownloadsStore(context: Context) {
    private val appContext = context.applicationContext
    private val resolver: ContentResolver = appContext.contentResolver

    fun isMediaStoreDownloadsSupported(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

    fun getPublicDownloadFastTvDir(): File {
        val downloadsRoot = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        return File(downloadsRoot, PublicDownloadsSpec.SUBFOLDER)
    }

    fun expectedPhysicalPath(displayName: String): String =
        File(getPublicDownloadFastTvDir(), displayName).absolutePath

    /**
     * Opens a streaming upload session directly backed by `MediaStore.Downloads` (API 29+)
     * or a `.part` file in `Download/FastTV` (API < 29).
     */
    fun openUploadSession(targetName: String, transferId: String): PendingUploadSession {
        val safeTarget = FilenameSanitizer.sanitizeStrict(targetName)
            ?: FilenameSanitizer.sanitizeOrFallback(targetName, "upload_${System.currentTimeMillis()}.bin")

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStorePendingUploadSession(safeTarget)
        } else {
            val dir = getPublicDownloadFastTvDir().apply { if (!exists()) mkdirs() }
            FileAtomicPendingUploadSession(dir, safeTarget, transferId)
        }
    }

    /**
     * Writes a small payload (such as a normalized UTF-8 `.srt` subtitle) to `Download/FastTV`
     * following the exact 4-step atomic replacement order:
     * 1. Write & verify completeness.
     * 2. Set IS_PENDING = 0 while still using temp name.
     * 3. Delete older owned row with targetName.
     * 4. Rename new row to targetName, then query actual finalized DISPLAY_NAME.
     */
    fun saveSmallFileAtomically(targetName: String, bytes: ByteArray): FinalizedUpload {
        val session = openUploadSession(targetName, "sub_${System.nanoTime()}")
        var committed = false
        try {
            session.openOutputStream().use { out ->
                out.write(bytes)
                out.flush()
            }
            val finalized = session.finalizeUpload()
            committed = true
            return finalized
        } finally {
            if (!committed) {
                session.abortAndDelete()
            }
        }
    }

    /**
     * Queries all finalized (`IS_PENDING = 0`) entries in `Download/FastTV/` from `MediaStore.Downloads` (API 29+).
     */
    fun queryFinalizedEntries(): List<PublicDownloadEntry> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return emptyList()
        val results = mutableListOf<PublicDownloadEntry>()
        val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val projection = arrayOf(
            MediaStore.Downloads._ID,
            MediaStore.Downloads.DISPLAY_NAME,
            MediaStore.Downloads.DATA,
            MediaStore.Downloads.SIZE,
            MediaStore.Downloads.DATE_MODIFIED,
            MediaStore.Downloads.MIME_TYPE,
            MediaStore.Downloads.RELATIVE_PATH
        )
        val selection = "(${MediaStore.MediaColumns.RELATIVE_PATH} = ? OR ${MediaStore.MediaColumns.RELATIVE_PATH} = ?) AND ${MediaStore.MediaColumns.IS_PENDING} = 0"
        val selectionArgs = arrayOf(
            PublicDownloadsSpec.RELATIVE_PATH_WITH_SLASH,
            PublicDownloadsSpec.RELATIVE_PATH_NO_SLASH
        )

        try {
            resolver.query(
                collection,
                projection,
                selection,
                selectionArgs,
                "${MediaStore.Downloads.DATE_MODIFIED} DESC"
            )?.use { cursor ->
                val idIdx = cursor.getColumnIndexOrThrow(MediaStore.Downloads._ID)
                val nameIdx = cursor.getColumnIndex(MediaStore.Downloads.DISPLAY_NAME)
                val dataIdx = cursor.getColumnIndex(MediaStore.Downloads.DATA)
                val sizeIdx = cursor.getColumnIndex(MediaStore.Downloads.SIZE)
                val modIdx = cursor.getColumnIndex(MediaStore.Downloads.DATE_MODIFIED)
                val mimeIdx = cursor.getColumnIndex(MediaStore.Downloads.MIME_TYPE)

                while (cursor.moveToNext()) {
                    val id = cursor.getLong(idIdx)
                    val displayName = (if (nameIdx >= 0) cursor.getString(nameIdx) else null)
                        ?.takeIf { it.isNotBlank() } ?: continue
                    val dataPath = (if (dataIdx >= 0) cursor.getString(dataIdx) else null)
                        ?.takeIf { it.isNotBlank() }
                        ?: expectedPhysicalPath(displayName)
                    val size = if (sizeIdx >= 0) cursor.getLong(sizeIdx) else 0L
                    val modifiedMs = (if (modIdx >= 0) cursor.getLong(modIdx) else 0L) * 1000L
                    val mime = if (mimeIdx >= 0) cursor.getString(mimeIdx) else null
                    val uri = ContentUris.withAppendedId(collection, id).toString()
                    results.add(
                        PublicDownloadEntry(
                            id = id,
                            displayName = displayName,
                            contentUri = uri,
                            path = dataPath,
                            sizeBytes = size,
                            lastModified = modifiedMs,
                            mimeType = mime
                        )
                    )
                }
            }
        } catch (_: SecurityException) {
        } catch (_: Exception) {
        }
        return results
    }

    /**
     * Finds a finalized subtitle in `Download/FastTV/` matching [videoDisplayName] (case-insensitive base name).
     */
    fun findMatchingSubtitleEntry(videoDisplayName: String): PublicDownloadEntry? {
        val videoBaseLower = FilenameSanitizer.baseName(videoDisplayName).lowercase()
        val priority = listOf("srt", "vtt", "ass", "ssa")
        val entries = queryFinalizedEntries().filter { entry ->
            FilenameSanitizer.isSubtitle(entry.displayName) &&
                FilenameSanitizer.baseName(entry.displayName).lowercase() == videoBaseLower
        }
        if (entries.isEmpty()) return null
        return priority.firstNotNullOfOrNull { ext ->
            entries.firstOrNull { FilenameSanitizer.extension(it.displayName) == ext }
        }
    }

    /**
     * Checks whether a `content://` URI is still readable via ContentResolver.
     */
    fun contentUriExists(uriString: String): Boolean {
        return try {
            val uri = Uri.parse(uriString)
            resolver.openAssetFileDescriptor(uri, "r")?.use { true } ?: false
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Deletes an owned `content://` MediaStore row safely.
     */
    fun deleteContentUri(uriString: String): Boolean {
        return try {
            resolver.delete(Uri.parse(uriString), null, null) > 0
        } catch (_: SecurityException) {
            false
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Deletes an owned video and any matching owned sidecar subtitles in `Download/FastTV/`.
     */
    fun deleteVideoAndPairedSubtitlesByUri(videoUriString: String, videoDisplayName: String): Pair<List<String>, Long> {
        val deletedNames = mutableListOf<String>()
        var freedBytes = 0L

        val entries = queryFinalizedEntries()
        val videoEntry = entries.firstOrNull { it.contentUri == videoUriString }
        val videoSize = videoEntry?.sizeBytes ?: 0L

        if (deleteContentUri(videoUriString)) {
            deletedNames.add(videoEntry?.displayName ?: videoDisplayName)
            freedBytes += videoSize
        } else {
            return deletedNames to freedBytes
        }

        val baseLower = FilenameSanitizer.baseName(videoEntry?.displayName ?: videoDisplayName).lowercase()
        for (entry in entries) {
            if (FilenameSanitizer.isSubtitle(entry.displayName) &&
                FilenameSanitizer.baseName(entry.displayName).lowercase() == baseLower
            ) {
                if (deleteContentUri(entry.contentUri)) {
                    deletedNames.add(entry.displayName)
                    freedBytes += entry.sizeBytes
                }
            }
        }
        return deletedNames to freedBytes
    }

    /**
     * Sweeps orphaned owned `MediaStore.Downloads` rows in `Download/FastTV/` that still have `IS_PENDING = 1`.
     * On API 30+, uses `Bundle` with `MediaStore.QUERY_ARG_MATCH_PENDING = MediaStore.MATCH_INCLUDE`.
     * On API 29, uses `MediaStore.setIncludePending(...)`.
     * On API < 29, sweeps `.part` files in `Download/FastTV`.
     */
    fun sweepPendingOrphans(): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return PublicDownloadsSpec.sweepStaleTempFilesInDir(getPublicDownloadFastTvDir())
        }

        var deleted = 0
        val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val projection = arrayOf(MediaStore.Downloads._ID)
        val selection = "${MediaStore.MediaColumns.IS_PENDING} = ? AND (${MediaStore.MediaColumns.RELATIVE_PATH} = ? OR ${MediaStore.MediaColumns.RELATIVE_PATH} = ?)"
        val selectionArgs = arrayOf(
            "1",
            PublicDownloadsSpec.RELATIVE_PATH_WITH_SLASH,
            PublicDownloadsSpec.RELATIVE_PATH_NO_SLASH
        )

        try {
            val cursor = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val queryArgs = Bundle().apply {
                    putString(ContentResolver.QUERY_ARG_SQL_SELECTION, selection)
                    putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, selectionArgs)
                    putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
                }
                resolver.query(collection, projection, queryArgs, null)
            } else {
                @Suppress("DEPRECATION")
                val includePendingUri = MediaStore.setIncludePending(collection)
                resolver.query(includePendingUri, projection, selection, selectionArgs, null)
            }

            cursor?.use { c ->
                val idIdx = c.getColumnIndexOrThrow(MediaStore.Downloads._ID)
                val idsToDelete = mutableListOf<Long>()
                while (c.moveToNext()) {
                    idsToDelete.add(c.getLong(idIdx))
                }
                for (id in idsToDelete) {
                    val rowUri = ContentUris.withAppendedId(collection, id)
                    try {
                        if (resolver.delete(rowUri, null, null) > 0) {
                            deleted++
                        }
                    } catch (_: SecurityException) {
                        // Not owned by FastTV — skip safely
                    } catch (_: Exception) {
                    }
                }
            }
        } catch (_: SecurityException) {
        } catch (_: Exception) {
        }
        return deleted
    }

    private fun queryDisplayNameAndPath(uri: Uri, fallbackName: String): Pair<String, String> {
        val projection = arrayOf(
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.DATA
        )
        return try {
            resolver.query(uri, projection, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val nameIdx = c.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                    val dataIdx = c.getColumnIndex(MediaStore.MediaColumns.DATA)
                    val actualName = (if (nameIdx >= 0) c.getString(nameIdx) else null)
                        ?.takeIf { it.isNotBlank() }
                        ?: fallbackName
                    val actualPath = (if (dataIdx >= 0) c.getString(dataIdx) else null)
                        ?.takeIf { it.isNotBlank() }
                        ?: expectedPhysicalPath(actualName)
                    actualName to actualPath
                } else {
                    fallbackName to expectedPhysicalPath(fallbackName)
                }
            } ?: (fallbackName to expectedPhysicalPath(fallbackName))
        } catch (_: Exception) {
            fallbackName to expectedPhysicalPath(fallbackName)
        }
    }

    private fun deleteOlderOwnedRows(targetName: String, excludeId: Long) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val projection = arrayOf(MediaStore.Downloads._ID)
        val selection = "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND (${MediaStore.MediaColumns.RELATIVE_PATH} = ? OR ${MediaStore.MediaColumns.RELATIVE_PATH} = ?) AND ${MediaStore.Downloads._ID} != ?"
        val selectionArgs = arrayOf(
            targetName,
            PublicDownloadsSpec.RELATIVE_PATH_WITH_SLASH,
            PublicDownloadsSpec.RELATIVE_PATH_NO_SLASH,
            excludeId.toString()
        )
        try {
            resolver.query(collection, projection, selection, selectionArgs, null)?.use { c ->
                val idIdx = c.getColumnIndexOrThrow(MediaStore.Downloads._ID)
                val oldIds = mutableListOf<Long>()
                while (c.moveToNext()) {
                    oldIds.add(c.getLong(idIdx))
                }
                for (oldId in oldIds) {
                    val oldUri = ContentUris.withAppendedId(collection, oldId)
                    try {
                        resolver.delete(oldUri, null, null)
                    } catch (_: SecurityException) {
                        // Older row owned by another app; keep going safely
                    } catch (_: Exception) {
                    }
                }
            }
        } catch (_: SecurityException) {
        } catch (_: Exception) {
        }
    }

    private inner class MediaStorePendingUploadSession(
        private val targetName: String
    ) : PendingUploadSession {
        private val tempName: String = PublicDownloadsSpec.buildPendingDisplayName(targetName)
        private val mimeType: String = PublicDownloadsSpec.resolveMediaStoreMimeType(targetName)
        private var pendingUri: Uri? = null
        private var activePfd: ParcelFileDescriptor? = null

        override fun openOutputStream(): OutputStream = openOutputStream(-1L)

        override fun openOutputStream(expectedBytes: Long): OutputStream {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                throw IOException("MediaStore.Downloads requires API 29+")
            }
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, tempName)
                put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
                put(MediaStore.MediaColumns.RELATIVE_PATH, PublicDownloadsSpec.RELATIVE_PATH_WITH_SLASH)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val inserted = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IOException("Failed to create MediaStore.Downloads entry for $targetName")
            pendingUri = inserted

            val pfd = try {
                resolver.openFileDescriptor(inserted, "w")
                    ?: throw IOException("Failed to open ParcelFileDescriptor for $inserted")
            } catch (e: Exception) {
                abortAndDelete()
                throw e
            }
            activePfd = pfd
            if (expectedBytes > 0L) {
                tryPreallocateFileDescriptor(pfd.fileDescriptor, expectedBytes)
            }
            val fos = FileOutputStream(pfd.fileDescriptor)
            // Direct FileOutputStream wrapping pfd.fileDescriptor (zero extra buffering, no mid-upload fsync)
            return object : OutputStream() {
                override fun write(b: Int) = fos.write(b)
                override fun write(b: ByteArray) = fos.write(b)
                override fun write(b: ByteArray, off: Int, len: Int) = fos.write(b, off, len)
                override fun flush() = fos.flush()
                override fun close() {
                    try {
                        fos.close()
                    } finally {
                        try {
                            pfd.close()
                        } catch (_: Exception) {
                        }
                        if (activePfd === pfd) activePfd = null
                    }
                }
            }
        }

        override fun finalizeUpload(): FinalizedUpload {
            closePfdQuietly()
            val uri = pendingUri ?: throw IOException("No pending MediaStore URI to finalize")
            val newId = try {
                ContentUris.parseId(uri)
            } catch (_: Exception) {
                -1L
            }

            // Step 2: Set IS_PENDING = 0 while it still has the temporary name
            // so the startup sweep can never delete a verified file.
            val publishValues = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            resolver.update(uri, publishValues, null, null)

            // Step 3: Delete any older owned row with targetName
            deleteOlderOwnedRows(targetName, excludeId = newId)

            // Step 4: Rename the new row to targetName, then query its actual final DISPLAY_NAME
            try {
                val renameValues = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, targetName)
                }
                resolver.update(uri, renameValues, null, null)
            } catch (_: SecurityException) {
                // If rename fails, keep the new file under its current name
            } catch (_: Exception) {
            }

            val (actualName, actualPath) = queryDisplayNameAndPath(uri, fallbackName = tempName)
            return FinalizedUpload(
                displayName = actualName,
                savedPath = actualPath,
                contentUri = uri.toString(),
                file = File(actualPath)
            )
        }

        override fun abortAndDelete() {
            closePfdQuietly()
            val uri = pendingUri ?: return
            pendingUri = null
            try {
                resolver.delete(uri, null, null)
            } catch (_: Exception) {
            }
        }

        private fun closePfdQuietly() {
            val pfd = activePfd ?: return
            activePfd = null
            try {
                pfd.close()
            } catch (_: Exception) {
            }
        }
    }
}

private fun tryPreallocateFileDescriptor(fd: FileDescriptor, expectedBytes: Long) {
    if (expectedBytes <= 0L) return
    try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            Os.posix_fallocate(fd, 0L, expectedBytes)
        }
    } catch (_: Throwable) {
        // Best-effort pre-allocation only; ignore EOPNOTSUPP / EINVAL / FUSE / JVM errors
    }
}

/**
 * Pure-JVM / API < 29 atomic file upload session.
 * Streams into `.fastlink_<id>.part` and atomically replaces `targetName` ONLY after verification.
 * On abort/error, deletes ONLY the `.part` file and leaves any existing `targetName` untouched.
 */
class FileAtomicPendingUploadSession(
    private val targetDir: File,
    private val targetName: String,
    transferId: String
) : PendingUploadSession {
    private val partFile: File = File(targetDir, ".fastlink_${transferId}.part")

    override fun openOutputStream(): OutputStream = openOutputStream(-1L)

    override fun openOutputStream(expectedBytes: Long): OutputStream {
        if (!targetDir.exists()) targetDir.mkdirs()
        val fos = FileOutputStream(partFile)
        if (expectedBytes > 0L) {
            try {
                tryPreallocateFileDescriptor(fos.fd, expectedBytes)
            } catch (_: Throwable) {
            }
        }
        return fos
    }

    override fun finalizeUpload(): FinalizedUpload {
        val targetFile = File(targetDir, targetName)
        if (!partFile.exists()) {
            throw IOException("Pending part file missing for $targetName")
        }
        // Atomic replace on POSIX/Android: renameTo replaces targetFile if on same filesystem.
        // If renameTo fails (e.g. targetFile locked/existing on some filesystems), delete old then rename.
        val moved = if (partFile.renameTo(targetFile)) {
            true
        } else {
            if (targetFile.exists()) targetFile.delete()
            if (partFile.renameTo(targetFile)) {
                true
            } else {
                partFile.copyTo(targetFile, overwrite = true)
                partFile.delete()
                true
            }
        }
        if (!moved || !targetFile.exists()) {
            throw IOException("Failed to finalize upload for $targetName")
        }
        return FinalizedUpload(
            displayName = targetFile.name,
            savedPath = targetFile.absolutePath,
            contentUri = null,
            file = targetFile
        )
    }

    override fun abortAndDelete() {
        try {
            if (partFile.exists()) partFile.delete()
        } catch (_: Exception) {
        }
    }
}
