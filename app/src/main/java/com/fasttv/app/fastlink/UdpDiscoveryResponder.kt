package com.fasttv.app.fastlink

import com.fasttv.app.data.model.DeviceInfoDto
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.SocketException

interface MulticastLockHook {
    fun acquire()
    fun release()
}

object NoOpMulticastLockHook : MulticastLockHook {
    override fun acquire() = Unit
    override fun release() = Unit
}

class UdpDiscoveryResponder(
    private val deviceInfoProvider: () -> DeviceInfoDto,
    private val multicastLock: MulticastLockHook = NoOpMulticastLockHook,
    private val json: Json = FastLinkServer.DefaultJson
) {
    private var scope: CoroutineScope? = null
    private var listenJob: Job? = null
    private var socket: DatagramSocket? = null

    @Volatile
    var actualPort: Int = 0
        private set

    fun start(listenPort: Int = DEFAULT_UDP_PORT): Int {
        if (socket != null) return actualPort

        val boundSocket = DatagramSocket(null).apply {
            reuseAddress = true
            broadcast = true
            bind(InetSocketAddress("0.0.0.0", listenPort))
        }
        socket = boundSocket
        actualPort = boundSocket.localPort

        multicastLock.acquire()

        val newScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = newScope
        listenJob = newScope.launch {
            val buffer = ByteArray(1024)
            while (isActive && !boundSocket.isClosed) {
                try {
                    val packet = DatagramPacket(buffer, buffer.size)
                    boundSocket.receive(packet)
                    val message = String(packet.data, packet.offset, packet.length, Charsets.UTF_8).trim()
                    if (message == DISCOVER_MAGIC) {
                        val payload = json.encodeToString(deviceInfoProvider()).toByteArray(Charsets.UTF_8)
                        val reply = DatagramPacket(
                            payload,
                            payload.size,
                            packet.address,
                            packet.port
                        )
                        boundSocket.send(reply)
                    }
                } catch (_: SocketException) {
                    break
                } catch (_: Exception) {
                    // Continue serving discovery requests
                }
            }
        }
        return actualPort
    }

    fun stop() {
        listenJob?.cancel()
        listenJob = null
        try {
            socket?.close()
        } catch (_: Exception) {
        }
        socket = null
        actualPort = 0
        scope?.cancel()
        scope = null
        multicastLock.release()
    }

    companion object {
        const val DEFAULT_UDP_PORT = 47656
        const val DISCOVER_MAGIC = "FASTLINK_DISCOVER_V1"
    }
}
