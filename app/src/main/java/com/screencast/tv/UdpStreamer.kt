package com.screencast.tv

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicBoolean

class UdpStreamer(
    private val targetHost: String,
    private val targetPort: Int
) {
    companion object {
        // Safe UDP payload below 1500-byte Ethernet/Wi-Fi MTU
        private const val MAX_PACKET_SIZE = 1316
    }

    private var socket: DatagramSocket? = null
    private var address: InetAddress? = null
    private val running = AtomicBoolean(false)

    fun start(): Boolean {
        if (!running.compareAndSet(false, true)) return true
        return try {
            address = InetAddress.getByName(targetHost)
            socket = DatagramSocket().apply {
                sendBufferSize = 256 * 1024
            }
            true
        } catch (_: Exception) {
            running.set(false)
            stop()
            false
        }
    }

    fun sendRawAnnexB(data: ByteArray) {
        if (!running.get()) return
        val sock = socket ?: return
        val addr = address ?: return

        try {
            var offset = 0
            while (offset < data.size) {
                val len = minOf(MAX_PACKET_SIZE, data.size - offset)
                val packet = DatagramPacket(data, offset, len, addr, targetPort)
                sock.send(packet)
                offset += len
            }
        } catch (_: Exception) {
            // Drop packet on transient Wi-Fi error (zero head-of-line blocking)
        }
    }

    fun stop() {
        running.set(false)
        try {
            socket?.close()
        } catch (_: Exception) {}
        socket = null
        address = null
    }
}
