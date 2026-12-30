package com.fasttv.app

import com.fasttv.app.data.model.DeviceInfoDto
import com.fasttv.app.fastlink.UdpDiscoveryResponder
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress

class UdpDiscoveryTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun testUdpDiscoveryRespondsWithDeviceInfoJson() {
        val expected = DeviceInfoDto(
            protocol = "fastlink-v1",
            app = "FastTV",
            appVersion = "1.0.0-test",
            deviceName = "Living Room TV",
            ip = "192.168.1.50",
            port = 47655,
            freeBytes = 4_000_000_000L,
            totalBytes = 16_000_000_000L,
            storagePath = "/movies/FastTV",
            activeTransfers = 0,
            activeDownloads = 0
        )

        val responder = UdpDiscoveryResponder(deviceInfoProvider = { expected })
        val port = responder.start(listenPort = 0)
        try {
            DatagramSocket().use { clientSocket ->
                clientSocket.soTimeout = 3000
                val magic = UdpDiscoveryResponder.DISCOVER_MAGIC.toByteArray(Charsets.UTF_8)
                val request = DatagramPacket(
                    magic,
                    magic.size,
                    InetAddress.getByName("127.0.0.1"),
                    port
                )
                clientSocket.send(request)

                val recvBuf = ByteArray(2048)
                val response = DatagramPacket(recvBuf, recvBuf.size)
                clientSocket.receive(response)

                val payload = String(response.data, response.offset, response.length, Charsets.UTF_8)
                val decoded = json.decodeFromString<DeviceInfoDto>(payload)
                assertEquals("fastlink-v1", decoded.protocol)
                assertEquals("FastTV", decoded.app)
                assertEquals("Living Room TV", decoded.deviceName)
                assertEquals(47655, decoded.port)
                assertEquals(4_000_000_000L, decoded.freeBytes)
            }
        } finally {
            responder.stop()
        }
    }
}
