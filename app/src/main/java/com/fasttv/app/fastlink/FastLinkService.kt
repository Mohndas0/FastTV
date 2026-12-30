package com.fasttv.app.fastlink

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.fasttv.app.FastTvApplication
import com.fasttv.app.MainActivity
import com.fasttv.app.R
import com.fasttv.app.util.NetworkUtils
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class FastLinkService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var server: FastLinkServer? = null
    private var udpResponder: UdpDiscoveryResponder? = null
    private var nsdAdvertiser: NsdAdvertiser? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            shutdown()
            stopSelf()
            return START_NOT_STICKY
        }

        startForegroundNotification("جارٍ تشغيل خدمة FastLink...")

        val app = application as FastTvApplication
        val container = app.container

        serviceScope.launch {
            if (server == null) {
                val createdServer = FastLinkServer(
                    callbacks = container.serverCallbacks,
                    powerLocks = container.powerLocks,
                    pinManager = container.pinManager
                )
                try {
                    val requestedPort = container.repository.settings.value.serverPort
                    val boundPort = createdServer.start(requestedPort)
                    server = createdServer
                    container.attachServer(createdServer)

                    val lanIp = NetworkUtils.getLanIpv4Address()
                    val deviceName = container.repository.settings.value.deviceName
                    val space = container.storageManager.getActiveStorageSpace()

                    val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                    val mLock = wifiManager?.createMulticastLock("FastTV:UdpDiscovery")?.apply {
                        setReferenceCounted(false)
                    }
                    multicastLock = mLock
                    val lockHook = object : MulticastLockHook {
                        override fun acquire() {
                            try {
                                mLock?.let { if (!it.isHeld) it.acquire() }
                            } catch (_: Exception) {
                            }
                        }

                        override fun release() {
                            try {
                                mLock?.let { if (it.isHeld) it.release() }
                            } catch (_: Exception) {
                            }
                        }
                    }

                    val responder = UdpDiscoveryResponder(
                        deviceInfoProvider = { createdServer.buildDeviceInfo() },
                        multicastLock = lockHook
                    )
                    try {
                        responder.start(UdpDiscoveryResponder.DEFAULT_UDP_PORT)
                    } catch (_: Exception) {
                        // Port busy fallback handled gracefully; HTTP + NSD still run
                    }
                    udpResponder = responder

                    val nsd = NsdAdvertiser(this@FastLinkService)
                    nsd.register(
                        serviceName = deviceName,
                        port = boundPort,
                        freeBytes = space.freeBytes,
                        totalBytes = space.totalBytes
                    )
                    nsdAdvertiser = nsd

                    container.updateServerStatus(running = true, ip = lanIp, port = boundPort)
                    updateNotification("جاهز للاستقبال على $lanIp:$boundPort")
                } catch (e: Exception) {
                    container.updateServerStatus(
                        running = false,
                        ip = NetworkUtils.getLanIpv4Address(),
                        port = 0,
                        error = e.message
                    )
                    updateNotification("تعذّر تشغيل خادم FastLink")
                }
            } else if (intent?.action == ACTION_REFRESH_ADVERTISE) {
                val activeServer = server ?: return@launch
                val lanIp = NetworkUtils.getLanIpv4Address()
                val deviceName = container.repository.settings.value.deviceName
                val space = container.storageManager.getActiveStorageSpace()
                nsdAdvertiser?.register(
                    serviceName = deviceName,
                    port = activeServer.actualPort,
                    freeBytes = space.freeBytes,
                    totalBytes = space.totalBytes
                )
                container.updateServerStatus(
                    running = true,
                    ip = lanIp,
                    port = activeServer.actualPort
                )
                updateNotification("جاهز للاستقبال على $lanIp:${activeServer.actualPort}")
            }
        }

        return START_STICKY
    }

    override fun onDestroy() {
        shutdown()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun shutdown() {
        val app = application as? FastTvApplication
        app?.container?.let { container ->
            container.downloadEngine.pauseAll()
            container.detachServer()
            container.updateServerStatus(running = false, ip = NetworkUtils.getLanIpv4Address(), port = 0)
            container.powerLocks.releaseAll()
        }
        nsdAdvertiser?.unregister()
        nsdAdvertiser = null
        udpResponder?.stop()
        udpResponder = null
        server?.stop()
        server = null
        try {
            multicastLock?.let { if (it.isHeld) it.release() }
        } catch (_: Exception) {
        }
        multicastLock = null
        serviceScope.cancel()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
    }

    private fun startForegroundNotification(statusText: String) {
        val notification = buildNotification(statusText)
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, type)
    }

    private fun updateNotification(statusText: String) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        manager.notify(NOTIFICATION_ID, buildNotification(statusText))
    }

    private fun buildNotification(statusText: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_tv)
            .setContentTitle("Fast TV • FastLink")
            .setContentText(statusText)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(pendingIntent)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notification_channel_desc)
                setShowBadge(false)
            }
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            manager?.createNotificationChannel(channel)
        }
    }

    companion object {
        const val CHANNEL_ID = "fastlink_service_channel"
        const val NOTIFICATION_ID = 1001
        const val ACTION_START = "com.fasttv.app.action.START_FASTLINK"
        const val ACTION_STOP = "com.fasttv.app.action.STOP_FASTLINK"
        const val ACTION_REFRESH_ADVERTISE = "com.fasttv.app.action.REFRESH_FASTLINK"

        fun start(context: Context) {
            val intent = Intent(context, FastLinkService::class.java).apply {
                action = ACTION_START
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun refreshAdvertise(context: Context) {
            val intent = Intent(context, FastLinkService::class.java).apply {
                action = ACTION_REFRESH_ADVERTISE
            }
            try {
                context.startService(intent)
            } catch (_: Exception) {
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, FastLinkService::class.java).apply {
                action = ACTION_STOP
            }
            try {
                context.startService(intent)
            } catch (_: Exception) {
                context.stopService(Intent(context, FastLinkService::class.java))
            }
        }
    }
}
