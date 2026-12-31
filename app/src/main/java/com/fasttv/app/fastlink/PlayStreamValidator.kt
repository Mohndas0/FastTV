package com.fasttv.app.fastlink

import com.fasttv.app.data.model.PlayStreamRequestDto
import kotlinx.serialization.json.Json
import java.net.URI

data class ValidatedPlayStreamRequest(
    val protocolVersion: Int,
    val streamUrl: String,
    val subtitleUrl: String?,
    val title: String,
    val mimeType: String,
    val fileSize: Long
)

sealed class PlayStreamValidationResult {
    data class Valid(val request: ValidatedPlayStreamRequest) : PlayStreamValidationResult()
    data class Invalid(val reason: String) : PlayStreamValidationResult()
}

/**
 * Pure-Kotlin validator for POST /api/v1/play-stream payloads.
 *
 * Strictly parses literal private IPv4 addresses by reading the 4 decimal octets directly
 * without ever invoking DNS hostname resolution.
 */
object PlayStreamValidator {
    private val defaultJson = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    fun parseAndValidate(rawJson: String, json: Json = defaultJson): PlayStreamValidationResult {
        val dto = try {
            json.decodeFromString<PlayStreamRequestDto>(rawJson)
        } catch (e: Exception) {
            return PlayStreamValidationResult.Invalid("Invalid JSON payload: ${e.message}")
        }
        return validate(dto)
    }

    fun validate(dto: PlayStreamRequestDto): PlayStreamValidationResult {
        if (dto.protocolVersion < 1) {
            return PlayStreamValidationResult.Invalid("Unsupported protocol_version: ${dto.protocolVersion}")
        }
        if (dto.fileSize < 0L) {
            return PlayStreamValidationResult.Invalid("file_size must be non-negative")
        }

        val cleanStreamUrl = dto.streamUrl.trim()
        if (!isValidPrivateLanHttpUrl(cleanStreamUrl)) {
            return PlayStreamValidationResult.Invalid(
                "stream_url must use http:// with a literal private LAN IPv4 address and valid port"
            )
        }

        val cleanSubtitleUrl: String? = dto.subtitleUrl
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

        if (cleanSubtitleUrl != null && !isValidPrivateLanHttpUrl(cleanSubtitleUrl)) {
            return PlayStreamValidationResult.Invalid(
                "subtitle_url must use http:// with a literal private LAN IPv4 address and valid port"
            )
        }

        val effectiveMime = dto.mimeType?.trim().orEmpty().ifBlank { "video/*" }
        if (!isSafeMimeType(effectiveMime)) {
            return PlayStreamValidationResult.Invalid("Invalid mime_type")
        }

        val effectiveTitle = dto.title?.trim().orEmpty().ifBlank {
            extractFallbackTitle(cleanStreamUrl)
        }

        return PlayStreamValidationResult.Valid(
            ValidatedPlayStreamRequest(
                protocolVersion = dto.protocolVersion,
                streamUrl = cleanStreamUrl,
                subtitleUrl = cleanSubtitleUrl,
                title = effectiveTitle,
                mimeType = effectiveMime,
                fileSize = dto.fileSize
            )
        )
    }

    /**
     * Validates that [rawUrl] is an http:// URL pointing to a literal private IPv4 address
     * (10.0.0.0/8, 172.16.0.0/12, 192.168.0.0/16, 169.254.0.0/16) on a valid port (1..65535).
     * Never performs DNS lookups.
     */
    fun isValidPrivateLanHttpUrl(rawUrl: String): Boolean {
        if (rawUrl.isEmpty()) return false
        // Reject raw whitespace or control characters
        for (ch in rawUrl) {
            if (ch.code <= 0x20 || ch.code >= 0x7F) return false
        }

        val uri = try {
            URI(rawUrl)
        } catch (_: Exception) {
            return false
        }

        if (!uri.scheme.equals("http", ignoreCase = true)) return false
        if (uri.userInfo != null) return false

        val authority = uri.rawAuthority ?: return false
        if (authority.isEmpty() || authority.contains('@') || authority.contains('[') || authority.contains(']')) {
            return false
        }

        val colonIdx = authority.indexOf(':')
        val hostPart: String
        val port: Int
        if (colonIdx >= 0) {
            // Reject multiple colons
            if (authority.indexOf(':', colonIdx + 1) >= 0) return false
            hostPart = authority.substring(0, colonIdx)
            val portStr = authority.substring(colonIdx + 1)
            if (portStr.isEmpty() || portStr.length > 5) return false
            if (portStr.length > 1 && portStr[0] == '0') return false
            for (ch in portStr) {
                if (ch !in '0'..'9') return false
            }
            port = portStr.toIntOrNull() ?: return false
        } else {
            hostPart = authority
            port = 80
        }

        if (port !in 1..65535) return false
        if (!isLiteralPrivateIpv4(hostPart)) return false

        val path = uri.rawPath
        if (path.isNullOrEmpty() || !path.startsWith('/')) return false

        return true
    }

    /**
     * Parses 4 decimal octets strictly (no octal leading zeros, no hex, no hostnames, no DNS).
     * Accepts only RFC1918 + RFC3927 link-local ranges:
     * - 10.0.0.0/8
     * - 172.16.0.0/12
     * - 192.168.0.0/16
     * - 169.254.0.0/16
     */
    fun isLiteralPrivateIpv4(host: String): Boolean {
        val parts = host.split('.')
        if (parts.size != 4) return false
        val octets = IntArray(4)
        for (i in 0 until 4) {
            val part = parts[i]
            if (part.isEmpty() || part.length > 3) return false
            if (part.length > 1 && part[0] == '0') return false
            for (ch in part) {
                if (ch !in '0'..'9') return false
            }
            val value = part.toIntOrNull() ?: return false
            if (value !in 0..255) return false
            octets[i] = value
        }

        val first = octets[0]
        val second = octets[1]
        return when {
            first == 10 -> true
            first == 172 && second in 16..31 -> true
            first == 192 && second == 168 -> true
            first == 169 && second == 254 -> true
            else -> false
        }
    }

    private fun isSafeMimeType(mime: String): Boolean {
        val slash = mime.indexOf('/')
        if (slash <= 0 || slash >= mime.length - 1) return false
        if (mime.indexOf('/', slash + 1) >= 0) return false
        return mime.all { ch ->
            ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' ||
                ch == '/' || ch == '-' || ch == '.' || ch == '+' || ch == '*'
        }
    }

    private fun extractFallbackTitle(streamUrl: String): String {
        return try {
            val path = URI(streamUrl).path.orEmpty()
            path.substringAfterLast('/').ifBlank { "Fast TV Stream" }
        } catch (_: Exception) {
            "Fast TV Stream"
        }
    }
}
