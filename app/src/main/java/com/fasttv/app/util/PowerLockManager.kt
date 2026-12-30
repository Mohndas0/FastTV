package com.fasttv.app.util

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import java.util.concurrent.atomic.AtomicInteger

interface PowerLockHooks {
    fun acquire()
    fun release()
    fun releaseAll()
}

object NoOpPowerLockHooks : PowerLockHooks {
    override fun acquire() = Unit
    override fun release() = Unit
    override fun releaseAll() = Unit
}

class AndroidPowerLockManager(context: Context) : PowerLockHooks {
    private val appContext = context.applicationContext
    private val powerManager = appContext.getSystemService(Context.POWER_SERVICE) as PowerManager
    private val wifiManager = appContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
    private val refCount = AtomicInteger(0)
    private val lockObj = Any()

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun acquire() {
        synchronized(lockObj) {
            if (refCount.getAndIncrement() == 0) {
                try {
                    val wl = wakeLock ?: powerManager.newWakeLock(
                        PowerManager.PARTIAL_WAKE_LOCK,
                        "FastTV:TransferWakeLock"
                    ).apply {
                        setReferenceCounted(false)
                        wakeLock = this
                    }
                    if (!wl.isHeld) {
                        wl.acquire(4L * 60L * 60L * 1000L) // Safety timeout: 4 hours
                    }
                } catch (_: Exception) {
                }

                try {
                    val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                    } else {
                        @Suppress("DEPRECATION")
                        WifiManager.WIFI_MODE_FULL_HIGH_PERF
                    }
                    val wifi = wifiLock ?: wifiManager.createWifiLock(
                        mode,
                        "FastTV:TransferWifiLock"
                    ).apply {
                        setReferenceCounted(false)
                        wifiLock = this
                    }
                    if (!wifi.isHeld) {
                        wifi.acquire()
                    }
                } catch (_: Exception) {
                }
            }
        }
    }

    override fun release() {
        synchronized(lockObj) {
            val remaining = refCount.decrementAndGet()
            if (remaining <= 0) {
                refCount.set(0)
                releaseLocksLocked()
            }
        }
    }

    override fun releaseAll() {
        synchronized(lockObj) {
            refCount.set(0)
            releaseLocksLocked()
        }
    }

    private fun releaseLocksLocked() {
        try {
            wakeLock?.let { if (it.isHeld) it.release() }
        } catch (_: Exception) {
        }
        try {
            wifiLock?.let { if (it.isHeld) it.release() }
        } catch (_: Exception) {
        }
    }
}
