package com.fasttv.app.storage

import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.StatFs
import com.fasttv.app.data.model.MediaItem
import com.fasttv.app.data.model.StorageVolumeInfo
import com.fasttv.app.fastlink.StorageSpace
import com.fasttv.app.subtitles.SubtitleProcessor
import com.fasttv.app.util.FilenameSanitizer
import java.io.File

class StorageManager(private val context: Context) {
    private val appContext = context.applicationContext

    fun getDefaultSaveDir(): File {
        val base = appContext.getExternalFilesDir(Environment.DIRECTORY_MOVIES)
            ?: File(appContext.filesDir, "Movies")
        val fastTvDir = File(base, "FastTV")
        if (!fastTvDir.exists()) fastTvDir.mkdirs()
        return fastTvDir
    }

    fun getActiveSaveDir(configuredPath: String?): File {
        if (!configuredPath.isNullOrBlank()) {
            val candidate = File(configuredPath)
            if (candidate.exists() || candidate.mkdirs()) {
                if (candidate.canWrite()) return candidate
            }
        }
        return getDefaultSaveDir()
    }

    fun getActiveStorageSpace(configuredPath: String? = null): StorageSpace {
        val dir = getActiveSaveDir(configuredPath)
        val (free, total) = readStatFs(dir)
        return StorageSpace(
            freeBytes = free,
            totalBytes = total,
            storagePath = dir.absolutePath
        )
    }

    fun hasAllFilesAccess(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            true
        }
    }

    /**
     * Lists available storage destinations:
     * - Internal app movies folder (always works with zero permissions)
     * - Mounted USB drives via `getExternalFilesDirs(DIRECTORY_MOVIES)`
     * - Public `/Movies/FastTV` when All Files Access is granted
     */
    fun getAvailableVolumes(): List<StorageVolumeInfo> {
        val volumes = mutableListOf<StorageVolumeInfo>()
        val seenPaths = HashSet<String>()

        val dirs = appContext.getExternalFilesDirs(Environment.DIRECTORY_MOVIES)
        dirs.forEachIndexed { index, dir ->
            if (dir == null) return@forEachIndexed
            val fastTvDir = File(dir, "FastTV").apply { if (!exists()) mkdirs() }
            val canonical = safeCanonical(fastTvDir)
            if (!seenPaths.add(canonical)) return@forEachIndexed
            val (free, total) = readStatFs(fastTvDir)
            val removable = index > 0 || try {
                Environment.isExternalStorageRemovable(dir)
            } catch (_: Exception) {
                false
            }
            val label = if (removable) {
                "ذاكرة USB خارجية${if (index > 1) " ($index)" else ""}"
            } else {
                "الذاكرة الداخلية"
            }
            volumes.add(
                StorageVolumeInfo(
                    id = if (removable) "usb_$index" else "internal",
                    label = label,
                    path = fastTvDir.absolutePath,
                    freeBytes = free,
                    totalBytes = total,
                    isRemovable = removable
                )
            )
        }

        if (hasAllFilesAccess()) {
            val publicMovies = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES),
                "FastTV"
            )
            if (publicMovies.exists() || publicMovies.mkdirs()) {
                val canonical = safeCanonical(publicMovies)
                if (seenPaths.add(canonical) && publicMovies.canWrite()) {
                    val (free, total) = readStatFs(publicMovies)
                    volumes.add(
                        StorageVolumeInfo(
                            id = "public_movies",
                            label = "مجلد الأفلام العام (/Movies/FastTV)",
                            path = publicMovies.absolutePath,
                            freeBytes = free,
                            totalBytes = total,
                            isRemovable = false,
                            isPublic = true
                        )
                    )
                }
            }
        }

        if (volumes.isEmpty()) {
            val fallback = getDefaultSaveDir()
            val (free, total) = readStatFs(fallback)
            volumes.add(
                StorageVolumeInfo(
                    id = "internal",
                    label = "الذاكرة الداخلية",
                    path = fallback.absolutePath,
                    freeBytes = free,
                    totalBytes = total,
                    isRemovable = false
                )
            )
        }
        return volumes
    }

    /**
     * Cleaner scan roots: FastTV folder, Downloads, Movies, and broader external storage
     * when All Files Access (`MANAGE_EXTERNAL_STORAGE`) is granted.
     */
    fun getCleanerRoots(activeSaveDir: File): List<File> {
        val roots = mutableListOf<File>()
        val seen = HashSet<String>()
        fun addIfValid(file: File?) {
            if (file == null || !file.exists() || !file.isDirectory) return
            if (seen.add(safeCanonical(file))) roots.add(file)
        }

        addIfValid(activeSaveDir)
        addIfValid(getDefaultSaveDir())

        appContext.getExternalFilesDirs(Environment.DIRECTORY_MOVIES).forEach { dir ->
            dir?.let { addIfValid(File(it, "FastTV")) }
        }

        if (hasAllFilesAccess()) {
            addIfValid(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS))
            addIfValid(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES))
            addIfValid(Environment.getExternalStorageDirectory())
        } else {
            addIfValid(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS))
            addIfValid(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES))
        }

        return roots
    }

    fun scanLibrary(configuredPath: String?): List<MediaItem> {
        val dirs = mutableListOf<File>()
        dirs.add(getActiveSaveDir(configuredPath))
        appContext.getExternalFilesDirs(Environment.DIRECTORY_MOVIES).forEach { dir ->
            dir?.let {
                val fastTvDir = File(it, "FastTV")
                if (fastTvDir.exists() && dirs.none { existing -> safeCanonical(existing) == safeCanonical(fastTvDir) }) {
                    dirs.add(fastTvDir)
                }
            }
        }

        val items = mutableListOf<MediaItem>()
        val seen = HashSet<String>()
        for (dir in dirs) {
            val files = dir.listFiles() ?: continue
            for (file in files) {
                if (!file.isFile) continue
                if (file.name.startsWith(".")) continue
                if (!FilenameSanitizer.isVideo(file.name)) continue
                val canonical = safeCanonical(file)
                if (!seen.add(canonical)) continue
                val sub = SubtitleProcessor.findMatchingSubtitle(file)
                items.add(
                    MediaItem(
                        name = file.name,
                        path = file.absolutePath,
                        sizeBytes = file.length(),
                        extension = FilenameSanitizer.extension(file.name).uppercase(),
                        lastModified = file.lastModified(),
                        subtitlePath = sub?.absolutePath
                    )
                )
            }
        }
        return items.sortedByDescending { it.lastModified }
    }

    fun findLocalSubtitleFiles(configuredPath: String?): List<File> {
        val dirs = getCleanerRoots(getActiveSaveDir(configuredPath))
        val results = mutableListOf<File>()
        val seen = HashSet<String>()
        for (dir in dirs) {
            val files = dir.listFiles() ?: continue
            for (file in files) {
                if (file.isFile && FilenameSanitizer.isSubtitleOrZip(file.name)) {
                    if (seen.add(safeCanonical(file))) {
                        results.add(file)
                    }
                }
            }
        }
        return results.sortedByDescending { it.lastModified() }
    }

    fun getFreeSpaceBytes(dir: File): Long = readStatFs(dir).first

    fun readStatFs(dir: File): Pair<Long, Long> {
        return try {
            val probe = if (dir.exists()) dir else dir.parentFile ?: appContext.filesDir
            val stat = StatFs(probe.absolutePath)
            stat.availableBytes to stat.totalBytes
        } catch (_: Exception) {
            0L to 0L
        }
    }

    private fun safeCanonical(file: File): String =
        try {
            file.canonicalPath
        } catch (_: Exception) {
            file.absolutePath
        }
}
