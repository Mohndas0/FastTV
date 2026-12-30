package com.fasttv.app.storage

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.provider.MediaStore
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.fasttv.app.data.model.MediaItem
import com.fasttv.app.data.model.StorageVolumeInfo
import com.fasttv.app.fastlink.StorageSpace
import com.fasttv.app.subtitles.SubtitleProcessor
import com.fasttv.app.util.FilenameSanitizer
import java.io.File

data class MediaStoreVideoEntry(
    val name: String,
    val path: String,
    val sizeBytes: Long,
    val lastModified: Long,
    val relativePath: String? = null,
    val contentUri: String? = null
)

/**
 * Pure JVM-testable video library discovery & deduplication helper.
 */
object LibraryVideoScanner {
    private val EXCLUDED_STORAGE_VOLUMES = setOf(
        "emulated",
        "self",
        "enc_emulated",
        "knox-emulated"
    )

    private val EXCLUDED_DIR_NAMES = setOf(
        "android",
        "lost.dir",
        "thumbnails"
    )

    fun isRemovableStorageRoot(dir: File): Boolean {
        val nameLower = dir.name.lowercase()
        return nameLower !in EXCLUDED_STORAGE_VOLUMES && !nameLower.startsWith(".")
    }

    fun scanAndDeduplicate(
        managedDirs: List<File>,
        mediaStoreEntries: List<MediaStoreVideoEntry>,
        publicDirs: List<File>,
        usbRootDirs: List<File>,
        managedSubtitlesDir: File?,
        primaryExternalRootPath: String? = null,
        maxDepth: Int = 3
    ): List<MediaItem> {
        val managedCanonicalDirs = managedDirs
            .mapTo(HashSet()) { safeCanonical(it) }
        val items = mutableListOf<MediaItem>()
        val seenPaths = HashSet<String>()
        val seenNameAndSize = HashSet<String>()

        fun tryAdd(
            name: String,
            path: String,
            sizeBytes: Long,
            lastModified: Long,
            sourceTag: String?,
            isExternal: Boolean,
            contentUri: String? = null
        ) {
            if (name.isBlank() || name.startsWith(".")) return
            if (!FilenameSanitizer.isVideo(name)) return
            val file = File(path)
            val canonical = safeCanonical(file)
            if (canonical in seenPaths) return
            val nameSizeKey = "${name.lowercase()}|$sizeBytes"
            if (sizeBytes > 0L && nameSizeKey in seenNameAndSize) return
            seenPaths.add(canonical)
            if (sizeBytes > 0L) seenNameAndSize.add(nameSizeKey)

            val subtitle = SubtitleProcessor.findMatchingSubtitle(file, managedSubtitlesDir)
            items.add(
                MediaItem(
                    name = name,
                    path = path,
                    sizeBytes = sizeBytes,
                    extension = FilenameSanitizer.extension(name).uppercase(),
                    lastModified = lastModified,
                    subtitlePath = subtitle?.absolutePath,
                    sourceTag = sourceTag,
                    isExternal = isExternal,
                    contentUri = contentUri
                )
            )
        }

        // 1. FastTV managed directories always win deduplication (isExternal = false, sourceTag = null)
        for (dir in managedDirs) {
            if (!dir.exists() || !dir.isDirectory) continue
            val files = dir.listFiles() ?: continue
            for (file in files) {
                if (!file.isFile || file.name.startsWith(".")) continue
                tryAdd(
                    name = file.name,
                    path = file.absolutePath,
                    sizeBytes = file.length(),
                    lastModified = file.lastModified(),
                    sourceTag = null,
                    isExternal = false
                )
            }
        }

        // 2. MediaStore video entries
        for (entry in mediaStoreEntries) {
            if (entry.name.startsWith(".") || !FilenameSanitizer.isVideo(entry.name)) continue
            val file = File(entry.path)
            if (!file.exists()) {
                // Skip stale MediaStore entries when we can verify they're gone or have no contentUri fallback
                if (entry.contentUri.isNullOrBlank()) continue
                val parent = file.parentFile
                if (parent != null && parent.exists() && parent.canRead()) continue
            }
            val canonical = safeCanonical(file)
            val isInsideManaged = isUnderAnyDir(canonical, managedCanonicalDirs)
            val tag = if (isInsideManaged) {
                null
            } else {
                classifySourceTag(
                    path = canonical,
                    relativePath = entry.relativePath,
                    managedCanonicalDirs = managedCanonicalDirs,
                    primaryExternalRootPath = primaryExternalRootPath
                )
            }
            tryAdd(
                name = entry.name,
                path = entry.path,
                sizeBytes = entry.sizeBytes.takeIf { it > 0L } ?: file.length(),
                lastModified = entry.lastModified.takeIf { it > 0L } ?: file.lastModified(),
                sourceTag = tag,
                isExternal = !isInsideManaged,
                contentUri = entry.contentUri
            )
        }

        // 3. Direct recursive scan of readable public folders (Download, Downloads, Movies, Video, DCIM)
        for (pubDir in publicDirs) {
            if (!pubDir.exists() || !pubDir.isDirectory || !pubDir.canRead()) continue
            val pubRootCanonical = safeCanonical(pubDir)
            if (pubRootCanonical in managedCanonicalDirs) continue
            val baseTag = classifySourceTag(
                path = pubRootCanonical,
                relativePath = null,
                managedCanonicalDirs = managedCanonicalDirs,
                primaryExternalRootPath = primaryExternalRootPath
            )
            walkVideos(
                dir = pubDir,
                depth = 0,
                maxDepth = maxDepth,
                managedCanonicalDirs = managedCanonicalDirs
            ) { file ->
                val tag = classifySourceTag(
                    path = safeCanonical(file),
                    relativePath = null,
                    managedCanonicalDirs = managedCanonicalDirs,
                    primaryExternalRootPath = primaryExternalRootPath
                ) ?: baseTag
                tryAdd(
                    name = file.name,
                    path = file.absolutePath,
                    sizeBytes = file.length(),
                    lastModified = file.lastModified(),
                    sourceTag = tag,
                    isExternal = true
                )
            }
        }

        // 4. Direct recursive scan of mounted removable USB storage roots under /storage/
        for (usbDir in usbRootDirs) {
            if (!usbDir.exists() || !usbDir.isDirectory || !usbDir.canRead()) continue
            walkVideos(
                dir = usbDir,
                depth = 0,
                maxDepth = maxDepth,
                managedCanonicalDirs = managedCanonicalDirs
            ) { file ->
                tryAdd(
                    name = file.name,
                    path = file.absolutePath,
                    sizeBytes = file.length(),
                    lastModified = file.lastModified(),
                    sourceTag = "USB",
                    isExternal = true
                )
            }
        }

        return items.sortedByDescending { it.lastModified }
    }

    fun classifySourceTag(
        path: String,
        relativePath: String?,
        managedCanonicalDirs: Set<String>,
        primaryExternalRootPath: String? = null
    ): String? {
        val normalizedPath = path.replace('\\', '/')
        if (isUnderAnyDir(path, managedCanonicalDirs)) return null

        val primaryNorm = primaryExternalRootPath?.replace('\\', '/')?.trimEnd('/')?.lowercase()
        val pathLower = normalizedPath.lowercase()

        // Detect removable USB mount under /storage/<vol> (excluding emulated/self/primary)
        if (pathLower.startsWith("/storage/")) {
            val rest = normalizedPath.substringAfter("/storage/")
            val volumeName = rest.substringBefore('/').lowercase()
            val isPrimaryRoot = primaryNorm != null &&
                (pathLower == primaryNorm || pathLower.startsWith("$primaryNorm/"))
            if (volumeName.isNotBlank() &&
                volumeName !in EXCLUDED_STORAGE_VOLUMES &&
                !isPrimaryRoot
            ) {
                return "USB"
            }
        }

        val combined = "${relativePath.orEmpty().replace('\\', '/')}/$normalizedPath"
        val segments = combined.split('/').filter { it.isNotBlank() }
        for (seg in segments) {
            when (seg.lowercase()) {
                "download", "downloads" -> return "Download"
                "movies" -> return "Movies"
                "video", "videos" -> return "Video"
                "dcim" -> return "DCIM"
            }
        }

        val parentName = File(path).parentFile?.name?.trim().orEmpty()
        return if (parentName.isNotBlank()) parentName.take(16) else "TV"
    }

    private fun walkVideos(
        dir: File,
        depth: Int,
        maxDepth: Int,
        managedCanonicalDirs: Set<String>,
        onVideo: (File) -> Unit
    ) {
        if (depth > maxDepth) return
        val entries = try {
            dir.listFiles()
        } catch (_: SecurityException) {
            null
        } ?: return

        for (entry in entries) {
            if (entry.name.startsWith(".")) continue
            if (entry.isDirectory) {
                if (entry.name.lowercase() in EXCLUDED_DIR_NAMES) continue
                val canonical = safeCanonical(entry)
                if (canonical in managedCanonicalDirs) continue
                walkVideos(entry, depth + 1, maxDepth, managedCanonicalDirs, onVideo)
            } else if (entry.isFile && FilenameSanitizer.isVideo(entry.name)) {
                onVideo(entry)
            }
        }
    }

    private fun isUnderAnyDir(canonicalPath: String, canonicalDirs: Set<String>): Boolean {
        val norm = canonicalPath.replace('\\', '/').trimEnd('/')
        for (dir in canonicalDirs) {
            val dirNorm = dir.replace('\\', '/').trimEnd('/')
            if (norm == dirNorm || norm.startsWith("$dirNorm/")) return true
        }
        return false
    }

    internal fun safeCanonical(file: File): String =
        try {
            file.canonicalPath
        } catch (_: Exception) {
            file.absolutePath
        }
}

class StorageManager(private val context: Context) {
    private val appContext = context.applicationContext

    fun getDefaultSaveDir(): File {
        val base = appContext.getExternalFilesDir(Environment.DIRECTORY_MOVIES)
            ?: File(appContext.filesDir, "Movies")
        val fastTvDir = File(base, "FastTV")
        if (!fastTvDir.exists()) fastTvDir.mkdirs()
        return fastTvDir
    }

    /**
     * Private managed subtitle directory for external videos where Scoped Storage denies
     * writing sidecar `.srt` files directly next to the video.
     */
    fun getManagedSubtitlesDir(): File {
        return File(appContext.filesDir, "subtitles").apply {
            if (!exists()) mkdirs()
        }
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

    fun requiredMediaReadPermission(): String {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_VIDEO
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }
    }

    fun hasMediaReadPermission(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && Environment.isExternalStorageManager()) {
            return true
        }
        return ContextCompat.checkSelfPermission(
            appContext,
            requiredMediaReadPermission()
        ) == PackageManager.PERMISSION_GRANTED
    }

    /**
     * Returns true only if this Android TV ROM actually resolves an All Files Access settings screen.
     * Prevents crashing or showing dead buttons on TV ROMs that strip this Settings activity.
     */
    fun canResolveAllFilesAccessSettings(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        return try {
            val pm = appContext.packageManager
            val appIntent = Intent(
                Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                Uri.parse("package:${appContext.packageName}")
            )
            if (appIntent.resolveActivity(pm) != null) return true
            val genericIntent = Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
            genericIntent.resolveActivity(pm) != null
        } catch (_: Exception) {
            false
        }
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
     * Returns ONLY FastTV-managed directories (active save dir, default app dir, and FastTV dirs on mounted volumes).
     */
    fun getManagedFastTvDirs(configuredPath: String?): List<File> {
        val activeSaveDir = getActiveSaveDir(configuredPath)
        return getCleanerRoots(activeSaveDir)
    }

    /**
     * Cleaner scan roots are STRICTLY scoped to FastTV's managed directories so external user
     * videos in Download/Movies/DCIM/USB are never deleted or modified by cleaner actions.
     * Also excludes `filesDir/subtitles` so mapped external subtitles are never flagged as orphans.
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

        return roots
    }

    fun scanLibrary(configuredPath: String?): List<MediaItem> {
        val managedDirs = getManagedFastTvDirs(configuredPath)
        val mediaStoreEntries = queryMediaStoreVideos()
        val publicDirs = collectPublicVideoDirs()
        val usbRoots = collectRemovableUsbRoots()
        val primaryRoot = try {
            Environment.getExternalStorageDirectory()?.absolutePath
        } catch (_: Exception) {
            null
        }

        return LibraryVideoScanner.scanAndDeduplicate(
            managedDirs = managedDirs,
            mediaStoreEntries = mediaStoreEntries,
            publicDirs = publicDirs,
            usbRootDirs = usbRoots,
            managedSubtitlesDir = getManagedSubtitlesDir(),
            primaryExternalRootPath = primaryRoot
        )
    }

    private fun queryMediaStoreVideos(): List<MediaStoreVideoEntry> {
        val results = mutableListOf<MediaStoreVideoEntry>()
        val includeRelativePath = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
        val projection = mutableListOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.DATA,
            MediaStore.Video.Media.SIZE,
            MediaStore.Video.Media.DATE_MODIFIED
        ).apply {
            if (includeRelativePath) add(MediaStore.Video.Media.RELATIVE_PATH)
        }.toTypedArray()

        try {
            appContext.contentResolver.query(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                projection,
                null,
                null,
                "${MediaStore.Video.Media.DATE_MODIFIED} DESC"
            )?.use { cursor ->
                val idIdx = cursor.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
                val nameIdx = cursor.getColumnIndex(MediaStore.Video.Media.DISPLAY_NAME)
                val dataIdx = cursor.getColumnIndex(MediaStore.Video.Media.DATA)
                val sizeIdx = cursor.getColumnIndex(MediaStore.Video.Media.SIZE)
                val modifiedIdx = cursor.getColumnIndex(MediaStore.Video.Media.DATE_MODIFIED)
                val relIdx = if (includeRelativePath) cursor.getColumnIndex(MediaStore.Video.Media.RELATIVE_PATH) else -1

                while (cursor.moveToNext()) {
                    val id = cursor.getLong(idIdx)
                    val path = if (dataIdx >= 0) cursor.getString(dataIdx).orEmpty() else ""
                    if (path.isBlank()) continue
                    val displayName = (if (nameIdx >= 0) cursor.getString(nameIdx) else null)
                        ?.takeIf { it.isNotBlank() }
                        ?: File(path).name
                    val size = if (sizeIdx >= 0) cursor.getLong(sizeIdx) else 0L
                    val modifiedSec = if (modifiedIdx >= 0) cursor.getLong(modifiedIdx) else 0L
                    val relPath = if (relIdx >= 0) cursor.getString(relIdx) else null
                    val contentUri = ContentUris.withAppendedId(
                        MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                        id
                    ).toString()

                    results.add(
                        MediaStoreVideoEntry(
                            name = displayName,
                            path = path,
                            sizeBytes = size,
                            lastModified = modifiedSec * 1000L,
                            relativePath = relPath,
                            contentUri = contentUri
                        )
                    )
                }
            }
        } catch (_: SecurityException) {
            // Permission not granted yet — caller still scans FastTV managed dirs & readable paths
        } catch (_: Exception) {
            // Defensive on customized Android TV ROMs
        }
        return results
    }

    private fun collectPublicVideoDirs(): List<File> {
        val dirs = mutableListOf<File>()
        val seen = HashSet<String>()
        fun addIfReadable(dir: File?) {
            if (dir == null || !dir.exists() || !dir.isDirectory || !dir.canRead()) return
            if (seen.add(safeCanonical(dir))) dirs.add(dir)
        }

        try {
            addIfReadable(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS))
            addIfReadable(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES))
            addIfReadable(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM))
            val extRoot = Environment.getExternalStorageDirectory()
            if (extRoot != null && extRoot.exists()) {
                listOf("Download", "Downloads", "Movies", "Video", "Videos", "DCIM").forEach { name ->
                    addIfReadable(File(extRoot, name))
                }
            }
        } catch (_: Exception) {
        }
        return dirs
    }

    private fun collectRemovableUsbRoots(): List<File> {
        val roots = mutableListOf<File>()
        val seen = HashSet<String>()
        val storageDir = File("/storage")
        val children = try {
            storageDir.listFiles()
        } catch (_: Exception) {
            null
        } ?: return roots

        for (child in children) {
            if (!child.isDirectory || !child.canRead()) continue
            if (!LibraryVideoScanner.isRemovableStorageRoot(child)) continue
            if (seen.add(safeCanonical(child))) {
                roots.add(child)
            }
        }
        return roots
    }

    fun findLocalSubtitleFiles(configuredPath: String?): List<File> {
        val dirs = mutableListOf<File>()
        dirs.addAll(getCleanerRoots(getActiveSaveDir(configuredPath)))
        dirs.addAll(collectPublicVideoDirs())
        val results = mutableListOf<File>()
        val seen = HashSet<String>()
        for (dir in dirs) {
            val files = try {
                dir.listFiles()
            } catch (_: Exception) {
                null
            } ?: continue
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
