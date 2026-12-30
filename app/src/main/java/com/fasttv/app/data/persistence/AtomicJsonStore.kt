package com.fasttv.app.data.persistence

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

class AtomicJsonStore<T>(
    private val file: File,
    private val serializer: KSerializer<T>,
    private val defaultValue: T,
    private val json: Json = DefaultJson
) {
    private val mutex = Mutex()

    suspend fun read(): T = mutex.withLock {
        readUnsafe()
    }

    fun readBlocking(): T {
        return readUnsafe()
    }

    suspend fun write(value: T) = mutex.withLock {
        writeUnsafe(value)
    }

    private fun readUnsafe(): T {
        if (!file.exists() || file.length() == 0L) return defaultValue
        return try {
            val content = file.readText(Charsets.UTF_8)
            json.decodeFromString(serializer, content)
        } catch (_: Exception) {
            defaultValue
        }
    }

    private fun writeUnsafe(value: T) {
        val parent = file.parentFile
        if (parent != null && !parent.exists()) {
            parent.mkdirs()
        }
        val tmpFile = File(parent ?: File("."), ".${file.name}.tmp")
        val encoded = json.encodeToString(serializer, value)
        try {
            FileOutputStream(tmpFile).use { fos ->
                fos.write(encoded.toByteArray(Charsets.UTF_8))
                fos.flush()
                try {
                    fos.fd.sync()
                } catch (_: IOException) {
                    // Best effort fsync on virtual/USB filesystems
                }
            }
            moveAtomically(tmpFile, file)
        } catch (e: Exception) {
            if (tmpFile.exists()) {
                tmpFile.delete()
            }
            throw e
        }
    }

    private fun moveAtomically(source: File, target: File) {
        try {
            Files.move(
                source.toPath(),
                target.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING
            )
            return
        } catch (_: AtomicMoveNotSupportedException) {
            // Fallback below
        } catch (_: UnsupportedOperationException) {
            // Fallback below
        } catch (_: NoClassDefFoundError) {
            // API 24-25 fallback below
        } catch (_: Exception) {
            // Fallback below
        }

        if (target.exists() && !target.delete()) {
            // Try direct rename anyway on some filesystems
        }
        if (!source.renameTo(target)) {
            source.copyTo(target, overwrite = true)
            source.delete()
        }
    }

    companion object {
        val DefaultJson: Json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            prettyPrint = false
            explicitNulls = false
        }
    }
}
