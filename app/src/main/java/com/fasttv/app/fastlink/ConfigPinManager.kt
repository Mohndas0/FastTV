package com.fasttv.app.fastlink

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale

data class ActiveConfigPin(
    val pin: String,
    val expiresAtMs: Long
)

/**
 * Thread-safe single-use 4-digit PIN manager protecting LAN API key push (`POST /api/v1/config/keys`).
 */
class ConfigPinManager(
    private val ttlMs: Long = DEFAULT_TTL_MS,
    private val random: SecureRandom = SecureRandom()
) {
    private val lock = Any()

    @Volatile
    private var activePin: ActiveConfigPin? = null

    fun generatePin(nowMs: Long = System.currentTimeMillis()): ActiveConfigPin {
        synchronized(lock) {
            val code = String.format(Locale.US, "%04d", random.nextInt(10_000))
            val created = ActiveConfigPin(
                pin = code,
                expiresAtMs = nowMs + ttlMs
            )
            activePin = created
            return created
        }
    }

    fun getActivePin(nowMs: Long = System.currentTimeMillis()): ActiveConfigPin? {
        synchronized(lock) {
            val current = activePin ?: return null
            if (nowMs >= current.expiresAtMs) {
                activePin = null
                return null
            }
            return current
        }
    }

    fun invalidate() {
        synchronized(lock) {
            activePin = null
        }
    }

    /**
     * Validates [pin] against the active non-expired PIN using constant-time comparison.
     * Consumes (invalidates) the PIN immediately upon a successful match.
     */
    fun validateAndConsume(pin: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val candidate = pin.trim()
        if (candidate.isEmpty()) return false
        synchronized(lock) {
            val current = activePin ?: return false
            if (nowMs >= current.expiresAtMs) {
                activePin = null
                return false
            }
            val matched = MessageDigest.isEqual(
                current.pin.toByteArray(Charsets.UTF_8),
                candidate.toByteArray(Charsets.UTF_8)
            )
            if (matched) {
                activePin = null
            }
            return matched
        }
    }

    companion object {
        const val DEFAULT_TTL_MS: Long = 5L * 60L * 1000L // 5 minutes
    }
}
