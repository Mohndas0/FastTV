package com.fasttv.app.storage

import com.fasttv.app.data.model.CleanerFileItem
import com.fasttv.app.data.model.CleanerItemCategory
import com.fasttv.app.data.model.DeleteResult
import com.fasttv.app.data.model.FolderEntry
import com.fasttv.app.util.FilenameSanitizer
import java.io.File

object StorageCleaner {
    /**
     * Scans provided roots and returns files sorted descending by size.
     */
    fun scanLargestFiles(
        roots: List<File>,
        limit: Int = 100
    ): List<CleanerFileItem> {
        val seen = HashSet<String>()
        val results = mutableListOf<CleanerFileItem>()

        for (root in roots) {
            if (!root.exists() || !root.isDirectory) continue
            walkFiles(root) { file ->
                val canonical = safeCanonicalPath(file)
                if (!seen.add(canonical)) return@walkFiles
                if (file.name.startsWith(".fasttv_hls_")) return@walkFiles
                val ext = FilenameSanitizer.extension(file.name)
                val category = when {
                    ext in FilenameSanitizer.VIDEO_EXTENSIONS -> CleanerItemCategory.VIDEO
                    ext in FilenameSanitizer.ARCHIVE_EXTENSIONS -> CleanerItemCategory.ARCHIVE
                    ext == "apk" -> CleanerItemCategory.APK
                    ext == "part" || ext == "tmp" -> CleanerItemCategory.PARTIAL
                    else -> CleanerItemCategory.OTHER
                }
                results.add(
                    CleanerFileItem(
                        name = file.name,
                        path = file.absolutePath,
                        sizeBytes = file.length(),
                        isDirectory = false,
                        lastModified = file.lastModified(),
                        category = category
                    )
                )
            }
        }

        return results.sortedByDescending { it.sizeBytes }.take(limit)
    }

    /**
     * Detects junk files across [roots]: `.zip`, `.rar`, `.7z`, `.apk`, `.part`, `.tmp`,
     * leftover `.fasttv_hls_*` temp folders, and orphaned subtitle files (`.srt`, `.vtt`, `.ass`)
     * whose matching video no longer exists in the same folder.
     */
    fun scanJunkAndArchives(roots: List<File>): List<CleanerFileItem> {
        val seen = HashSet<String>()
        val results = mutableListOf<CleanerFileItem>()

        for (root in roots) {
            if (!root.exists() || !root.isDirectory) continue
            scanDirForJunk(root, seen, results)
        }

        return results.sortedByDescending { it.sizeBytes }
    }

    private fun scanDirForJunk(
        dir: File,
        seen: MutableSet<String>,
        results: MutableList<CleanerFileItem>
    ) {
        val entries = dir.listFiles() ?: return

        // Precompute lowercase video base names in this directory for orphan subtitle detection
        val videoBases = entries
            .filter { it.isFile && FilenameSanitizer.isVideo(it.name) }
            .mapTo(HashSet()) { FilenameSanitizer.baseName(it.name).lowercase() }

        for (entry in entries) {
            val canonical = safeCanonicalPath(entry)
            if (entry.isDirectory) {
                if (entry.name.startsWith(".fasttv_hls_") || entry.name.startsWith(".fasttv_tmp_")) {
                    if (seen.add(canonical)) {
                        results.add(
                            CleanerFileItem(
                                name = entry.name,
                                path = entry.absolutePath,
                                sizeBytes = calculateDirectorySize(entry),
                                isDirectory = true,
                                lastModified = entry.lastModified(),
                                category = CleanerItemCategory.TEMP_DIR
                            )
                        )
                    }
                } else if (!entry.name.startsWith(".")) {
                    scanDirForJunk(entry, seen, results)
                }
            } else if (entry.isFile) {
                val ext = FilenameSanitizer.extension(entry.name)
                val category: CleanerItemCategory? = when {
                    ext in FilenameSanitizer.ARCHIVE_EXTENSIONS -> CleanerItemCategory.ARCHIVE
                    ext == "apk" -> CleanerItemCategory.APK
                    ext == "part" || ext == "tmp" -> CleanerItemCategory.PARTIAL
                    ext in FilenameSanitizer.SUBTITLE_EXTENSIONS -> {
                        val baseLower = FilenameSanitizer.baseName(entry.name).lowercase()
                        if (baseLower !in videoBases) CleanerItemCategory.ORPHAN_SUBTITLE else null
                    }
                    else -> null
                }
                if (category != null && seen.add(canonical)) {
                    results.add(
                        CleanerFileItem(
                            name = entry.name,
                            path = entry.absolutePath,
                            sizeBytes = entry.length(),
                            isDirectory = false,
                            lastModified = entry.lastModified(),
                            category = category
                        )
                    )
                }
            }
        }
    }

    /**
     * Lists entries inside [dir] for the D-Pad navigable folder browser.
     */
    fun listFolder(dir: File): List<FolderEntry> {
        if (!dir.exists() || !dir.isDirectory) return emptyList()
        val entries = dir.listFiles() ?: return emptyList()
        return entries.map { entry ->
            if (entry.isDirectory) {
                val children = entry.listFiles()?.size ?: 0
                FolderEntry(
                    name = entry.name,
                    path = entry.absolutePath,
                    isDirectory = true,
                    sizeBytes = calculateDirectorySize(entry),
                    childCount = children
                )
            } else {
                FolderEntry(
                    name = entry.name,
                    path = entry.absolutePath,
                    isDirectory = false,
                    sizeBytes = entry.length()
                )
            }
        }.sortedWith(compareByDescending<FolderEntry> { it.isDirectory }.thenBy { it.name.lowercase() })
    }

    /**
     * Smart paired deletion:
     * When deleting a video file, automatically deletes matching sidecar subtitles
     * (`.srt`, `.vtt`, `.ass`) in the same folder and reports total bytes freed.
     */
    fun deleteFileWithPairedSubtitles(target: File): DeleteResult {
        if (!target.exists()) {
            return DeleteResult(emptyList(), 0L, success = false, error = "الملف غير موجود")
        }

        val deleted = mutableListOf<String>()
        var freed = 0L

        if (target.isDirectory) {
            val dirSize = calculateDirectorySize(target)
            val ok = target.deleteRecursively()
            return if (ok) {
                DeleteResult(listOf(target.name), dirSize, success = true)
            } else {
                DeleteResult(emptyList(), 0L, success = false, error = "تعذّر حذف المجلد")
            }
        }

        val isVideo = FilenameSanitizer.isVideo(target.name)
        val parent = target.parentFile
        val baseLower = FilenameSanitizer.baseName(target.name).lowercase()

        val mainSize = target.length()
        if (!target.delete()) {
            return DeleteResult(emptyList(), 0L, success = false, error = "تعذّر حذف الملف")
        }
        deleted.add(target.name)
        freed += mainSize

        if (isVideo && parent != null && parent.isDirectory) {
            val siblings = parent.listFiles() ?: emptyArray()
            for (sibling in siblings) {
                if (sibling.isFile &&
                    FilenameSanitizer.extension(sibling.name) in FilenameSanitizer.SUBTITLE_EXTENSIONS &&
                    FilenameSanitizer.baseName(sibling.name).lowercase() == baseLower
                ) {
                    val subSize = sibling.length()
                    if (sibling.delete()) {
                        deleted.add(sibling.name)
                        freed += subSize
                    }
                }
            }
        }

        return DeleteResult(deleted, freed, success = true)
    }

    fun deleteAll(items: List<CleanerFileItem>): DeleteResult {
        val deleted = mutableListOf<String>()
        var freed = 0L
        for (item in items) {
            val result = deleteFileWithPairedSubtitles(File(item.path))
            if (result.success) {
                deleted.addAll(result.deletedFiles)
                freed += result.freedBytes
            }
        }
        return DeleteResult(deleted, freed, success = true)
    }

    fun calculateDirectorySize(dir: File, maxDepth: Int = 5): Long {
        if (!dir.exists() || !dir.isDirectory || maxDepth < 0) return 0L
        var total = 0L
        val entries = dir.listFiles() ?: return 0L
        for (entry in entries) {
            total += if (entry.isDirectory) {
                calculateDirectorySize(entry, maxDepth - 1)
            } else {
                entry.length()
            }
        }
        return total
    }

    private fun walkFiles(dir: File, onFile: (File) -> Unit) {
        val entries = dir.listFiles() ?: return
        for (entry in entries) {
            if (entry.isDirectory) {
                if (!entry.name.startsWith(".fasttv_hls_")) {
                    walkFiles(entry, onFile)
                }
            } else if (entry.isFile) {
                onFile(entry)
            }
        }
    }

    private fun safeCanonicalPath(file: File): String =
        try {
            file.canonicalPath
        } catch (_: Exception) {
            file.absolutePath
        }
}
