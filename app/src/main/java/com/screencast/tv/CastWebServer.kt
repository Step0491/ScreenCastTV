package com.screencast.tv

import android.content.Context
import org.java_websocket.WebSocket
import org.java_websocket.handshake.ClientHandshake
import org.java_websocket.server.WebSocketServer
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class CastWebServer(
    private val context: Context,
    private val httpPort: Int = 8080,
    private val wsPort: Int = 8081,
    private val listener: Listener
) {

    companion object {
        private const val PACKET_VIDEO: Byte = 0x01
        private const val PACKET_AUDIO: Byte = 0x02
    }

    interface Listener {
        fun onH264ClientReady(client: WebSocket)
        fun onMjpegClientConnected()
        fun onClientDisconnected(remainingH264: Int, remainingMjpeg: Int)
        fun onVideoCongestionDetected()
    }

    private val running = AtomicBoolean(false)
    private var httpServerSocket: ServerSocket? = null
    private val httpExecutor = Executors.newCachedThreadPool()
    private val mjpegClients = CopyOnWriteArrayList<BufferedOutputStream>()
    private val h264Clients = ConcurrentHashMap<WebSocket, Boolean>()
    private val audioClients = ConcurrentHashMap.newKeySet<WebSocket>()
    @Volatile
    private var latestJpegFrame: ByteArray? = null
    private var wsServer: StreamWebSocketServer? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        startHttpServer()
        startWebSocketServer()
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return

        try {
            httpServerSocket?.close()
        } catch (_: Exception) {}
        httpServerSocket = null

        for (client in mjpegClients) {
            try {
                client.close()
            } catch (_: Exception) {}
        }
        mjpegClients.clear()
        h264Clients.clear()
        audioClients.clear()

        try {
            wsServer?.stop(500)
        } catch (_: Exception) {}
        wsServer = null
    }

    private fun framePacket(type: Byte, payload: ByteArray): ByteArray {
        val out = ByteArray(payload.size + 1)
        out[0] = type
        System.arraycopy(payload, 0, out, 1, payload.size)
        return out
    }

    fun sendH264InitToClient(client: WebSocket, codecString: String, initSegment: ByteArray) {
        if (!client.isOpen) return
        try {
            val meta = JSONObject().apply {
                put("type", "init")
                put("codec", "video/mp4; codecs=\"$codecString\"")
                put("sampleRate", AudioCaster.SAMPLE_RATE)
                put("channels", AudioCaster.CHANNELS)
            }
            client.send(meta.toString())
            client.send(framePacket(PACKET_VIDEO, initSegment))
            h264Clients[client] = false
        } catch (_: Exception) {
            h264Clients.remove(client)
        }
    }

    fun broadcastH264Init(codecString: String, initSegment: ByteArray) {
        for (client in h264Clients.keys) {
            sendH264InitToClient(client, codecString, initSegment)
        }
    }

    fun broadcastH264Segment(segmentBytes: ByteArray, isKeyFrame: Boolean) {
        if (h264Clients.isEmpty()) return
        val framed = framePacket(PACKET_VIDEO, segmentBytes)
        var congestionDetected = false
        for ((client, synced) in h264Clients) {
            if (!client.isOpen) {
                h264Clients.remove(client)
                continue
            }
            // Smart GOP Dropper: if TCP send buffer is congested, drop P-frames and resync on next IDR
            if (client.hasBufferedData() && !isKeyFrame) {
                if (synced) {
                    h264Clients[client] = false
                    congestionDetected = true
                }
                continue
            }
            val canSend = synced || isKeyFrame
            if (!canSend) continue
            if (!synced && isKeyFrame) {
                h264Clients[client] = true
            }
            try {
                client.send(framed)
            } catch (_: Exception) {
                h264Clients.remove(client)
            }
        }
        if (congestionDetected) {
            listener.onVideoCongestionDetected()
        }
    }

    fun broadcastAudioPcm(pcmBytes: ByteArray) {
        if (audioClients.isEmpty()) return
        val framed = framePacket(PACKET_AUDIO, pcmBytes)
        for (client in audioClients) {
            if (!client.isOpen) {
                audioClients.remove(client)
                continue
            }
            if (client.hasBufferedData()) continue
            try {
                client.send(framed)
            } catch (_: Exception) {
                audioClients.remove(client)
            }
        }
    }

    fun pushMjpegFrame(jpegBytes: ByteArray) {
        latestJpegFrame = jpegBytes
        if (mjpegClients.isEmpty()) return

        val header = (
            "--frame\r\n" +
                "Content-Type: image/jpeg\r\n" +
                "Content-Length: ${jpegBytes.size}\r\n\r\n"
            ).toByteArray(Charsets.US_ASCII)
        val footer = "\r\n".toByteArray(Charsets.US_ASCII)

        val deadClients = mutableListOf<BufferedOutputStream>()
        for (out in mjpegClients) {
            try {
                synchronized(out) {
                    out.write(header)
                    out.write(jpegBytes)
                    out.write(footer)
                    out.flush()
                }
            } catch (_: Exception) {
                deadClients.add(out)
            }
        }
        if (deadClients.isNotEmpty()) {
            mjpegClients.removeAll(deadClients.toSet())
            listener.onClientDisconnected(h264Clients.size, mjpegClients.size)
        }
    }

    private fun startHttpServer() {
        httpExecutor.execute {
            try {
                val server = ServerSocket(httpPort)
                httpServerSocket = server
                while (running.get()) {
                    val socket = server.accept()
                    httpExecutor.execute { handleHttpClient(socket) }
                }
            } catch (_: Exception) {}
        }
    }

    private fun handleHttpClient(socket: Socket) {
        try {
            socket.tcpNoDelay = true
            socket.soTimeout = 10_000
            val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
            val out = BufferedOutputStream(socket.getOutputStream())

            while (running.get() && !socket.isClosed) {
                val requestLine = reader.readLine() ?: break
                if (requestLine.isBlank()) continue

                var line = reader.readLine()
                while (!line.isNullOrEmpty()) {
                    line = reader.readLine()
                }

                val path = requestLine.split(" ").getOrNull(1) ?: "/"

                when {
                    path.startsWith("/frame.jpg") -> {
                        listener.onMjpegClientConnected()
                        var frame = latestJpegFrame
                        var waited = 0
                        while (frame == null && waited < 400 && running.get()) {
                            Thread.sleep(15)
                            waited += 15
                            frame = latestJpegFrame
                        }
                        if (frame != null) {
                            val headers = (
                                "HTTP/1.1 200 OK\r\n" +
                                    "Content-Type: image/jpeg\r\n" +
                                    "Content-Length: ${frame.size}\r\n" +
                                    "Cache-Control: no-cache, no-store, must-revalidate\r\n" +
                                    "Connection: keep-alive\r\n\r\n"
                                ).toByteArray(Charsets.US_ASCII)
                            out.write(headers)
                            out.write(frame)
                            out.flush()
                        } else {
                            val headers = (
                                "HTTP/1.1 204 No Content\r\n" +
                                    "Content-Length: 0\r\n" +
                                    "Connection: keep-alive\r\n\r\n"
                                ).toByteArray(Charsets.US_ASCII)
                            out.write(headers)
                            out.flush()
                        }
                    }

                    path.startsWith("/mjpeg") -> {
                        val headers = (
                            "HTTP/1.1 200 OK\r\n" +
                                "Cache-Control: no-cache, no-store, must-revalidate\r\n" +
                                "Pragma: no-cache\r\n" +
                                "Connection: close\r\n" +
                                "Content-Type: multipart/x-mixed-replace; boundary=frame\r\n\r\n"
                            ).toByteArray(Charsets.US_ASCII)
                        out.write(headers)
                        out.flush()
                        mjpegClients.add(out)
                        listener.onMjpegClientConnected()
                        return // Keep socket open in mjpegClients
                    }

                    path == "/" || path.startsWith("/index") -> {
                        val htmlBytes = loadIndexHtml()
                        val headers = (
                            "HTTP/1.1 200 OK\r\n" +
                                "Content-Type: text/html; charset=utf-8\r\n" +
                                "Content-Length: ${htmlBytes.size}\r\n" +
                                "Cache-Control: no-cache, no-store, must-revalidate\r\n" +
                                "Connection: keep-alive\r\n\r\n"
                            ).toByteArray(Charsets.US_ASCII)
                        out.write(headers)
                        out.write(htmlBytes)
                        out.flush()
                    }

                    else -> {
                        val body = "Not Found".toByteArray(Charsets.US_ASCII)
                        val headers = (
                            "HTTP/1.1 404 Not Found\r\n" +
                                "Content-Length: ${body.size}\r\n" +
                                "Connection: keep-alive\r\n\r\n"
                            ).toByteArray(Charsets.US_ASCII)
                        out.write(headers)
                        out.write(body)
                        out.flush()
                    }
                }
            }
        } catch (_: Exception) {
        } finally {
            try {
                socket.close()
            } catch (_: Exception) {}
        }
    }

    private fun loadIndexHtml(): ByteArray {
        return context.assets.open("index.html").use { it.readBytes() }
    }

    private fun startWebSocketServer() {
        wsServer = StreamWebSocketServer(InetSocketAddress(wsPort)).apply {
            isReuseAddr = true
            start()
        }
    }

    private inner class StreamWebSocketServer(
        address: InetSocketAddress
    ) : WebSocketServer(address) {

        override fun onOpen(conn: WebSocket, handshake: ClientHandshake) {
            h264Clients[conn] = false
            audioClients.add(conn)
            listener.onH264ClientReady(conn)
        }

        override fun onClose(conn: WebSocket, code: Int, reason: String, remote: Boolean) {
            h264Clients.remove(conn)
            audioClients.remove(conn)
            listener.onClientDisconnected(h264Clients.size, mjpegClients.size)
        }

        override fun onMessage(conn: WebSocket, message: String) {
            try {
                val json = JSONObject(message)
                if (json.optString("type") == "switch_mjpeg") {
                    // Keep WebSocket open for lossless audio while video switches to /mjpeg
                    h264Clients.remove(conn)
                }
            } catch (_: Exception) {}
        }

        override fun onError(conn: WebSocket?, ex: Exception?) {
            if (conn != null) {
                h264Clients.remove(conn)
                audioClients.remove(conn)
            }
        }

        override fun onStart() {}
    }
}
