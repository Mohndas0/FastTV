package com.fasttv.app.fastlink

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import java.util.concurrent.atomic.AtomicBoolean

class NsdAdvertiser(context: Context) {
    private val nsdManager = context.applicationContext.getSystemService(Context.NSD_SERVICE) as? NsdManager
    private val isRegistered = AtomicBoolean(false)
    private var activeListener: NsdManager.RegistrationListener? = null

    fun register(
        serviceName: String,
        port: Int,
        freeBytes: Long,
        totalBytes: Long
    ) {
        val manager = nsdManager ?: return
        if (port <= 0) return

        // Always unregister existing registration safely before re-registering
        unregister()

        val info = NsdServiceInfo().apply {
            this.serviceName = serviceName.take(40).ifBlank { "Fast TV" }
            this.serviceType = SERVICE_TYPE
            this.port = port
            setAttribute("v", "1")
            setAttribute("role", "tv")
            setAttribute("name", serviceName.take(40).ifBlank { "Fast TV" })
            setAttribute("port", port.toString())
            setAttribute("freeBytes", freeBytes.toString())
            setAttribute("totalBytes", totalBytes.toString())
        }

        val listener = object : NsdManager.RegistrationListener {
            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo?, errorCode: Int) {
                isRegistered.set(false)
            }

            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo?, errorCode: Int) {
                isRegistered.set(false)
            }

            override fun onServiceRegistered(serviceInfo: NsdServiceInfo?) {
                isRegistered.set(true)
            }

            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo?) {
                isRegistered.set(false)
            }
        }

        activeListener = listener
        try {
            manager.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (_: Exception) {
            isRegistered.set(false)
            activeListener = null
        }
    }

    fun unregister() {
        val manager = nsdManager ?: return
        val listener = activeListener ?: return
        activeListener = null
        try {
            manager.unregisterService(listener)
        } catch (_: Exception) {
            // Guard against duplicate-unregister IllegalArgumentException
        } finally {
            isRegistered.set(false)
        }
    }

    companion object {
        const val SERVICE_TYPE = "_fastlink._tcp."
    }
}
