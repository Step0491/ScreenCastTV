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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class CastWebServer(
    private val context: Context,
    private val httpPort: Int = 8080,
    private val wsPort: Int = 8081,
    private val listener: Listener
) {

    interface Listener {
        fun onClientHello(mode: String)
        fun onWebRtcAnswer(sdp: String)
        fun onWebRtcCandidate(sdpMid: String?, sdpMLineIndex: Int, candidate: String)
        fun onClientDisconnected()
    }

    private val running = AtomicBoolean(false)
    private var httpServerSocket: ServerSocket? = null
    private val httpExecutor = Executors.newCachedThreadPool()
    private val mjpegClients = CopyOnWriteArrayList<BufferedOutputStream>()
    private var wsServer: SignalingWebSocketServer? = null
    private var activeWsClient: WebSocket? = null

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

        try {
            wsServer?.stop(500)
        } catch (_: Exception) {}
        wsServer = null
        activeWsClient = null
    }

    fun sendSignalingMessage(json: JSONObject) {
        val client = activeWsClient
        if (client != null && client.isOpen) {
            client.send(json.toString())
        }
    }

    fun pushMjpegFrame(jpegBytes: ByteArray) {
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
            } catch (_: Exception) {
                // Socket closed on stop
            }
        }
    }

    private fun handleHttpClient(socket: Socket) {
        try {
            socket.tcpNoDelay = true
            val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
            val requestLine = reader.readLine() ?: run {
                socket.close()
                return
            }

            // Drain HTTP headers
            var line = reader.readLine()
            while (!line.isNullOrEmpty()) {
                line = reader.readLine()
            }

            val path = requestLine.split(" ").getOrNull(1) ?: "/"
            val out = BufferedOutputStream(socket.getOutputStream())

            when {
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
                    listener.onClientHello("mjpeg")
                }

                else -> {
                    val htmlBytes = loadIndexHtml()
                    val headers = (
                        "HTTP/1.1 200 OK\r\n" +
                            "Content-Type: text/html; charset=utf-8\r\n" +
                            "Content-Length: ${htmlBytes.size}\r\n" +
                            "Cache-Control: no-cache\r\n" +
                            "Connection: close\r\n\r\n"
                        ).toByteArray(Charsets.US_ASCII)
                    out.write(headers)
                    out.write(htmlBytes)
                    out.flush()
                    socket.close()
                }
            }
        } catch (_: Exception) {
            try {
                socket.close()
            } catch (_: Exception) {}
        }
    }

    private fun loadIndexHtml(): ByteArray {
        return context.assets.open("index.html").use { it.readBytes() }
    }

    private fun startWebSocketServer() {
        wsServer = SignalingWebSocketServer(InetSocketAddress(wsPort)).apply {
            isReuseAddr = true
            start()
        }
    }

    private inner class SignalingWebSocketServer(
        address: InetSocketAddress
    ) : WebSocketServer(address) {

        override fun onOpen(conn: WebSocket, handshake: ClientHandshake) {
            activeWsClient = conn
        }

        override fun onClose(conn: WebSocket, code: Int, reason: String, remote: Boolean) {
            if (activeWsClient == conn) {
                activeWsClient = null
                listener.onClientDisconnected()
            }
        }

        override fun onMessage(conn: WebSocket, message: String) {
            try {
                val json = JSONObject(message)
                when (json.optString("type")) {
                    "hello" -> {
                        val mode = json.optString("mode", "webrtc")
                        listener.onClientHello(mode)
                    }
                    "answer" -> {
                        val sdp = json.optString("sdp")
                        if (sdp.isNotEmpty()) {
                            listener.onWebRtcAnswer(sdp)
                        }
                    }
                    "candidate" -> {
                        val sdpMid = json.optString("sdpMid", "")
                        val sdpMLineIndex = json.optInt("sdpMLineIndex", 0)
                        val candidate = json.optString("candidate")
                        if (candidate.isNotEmpty()) {
                            listener.onWebRtcCandidate(sdpMid, sdpMLineIndex, candidate)
                        }
                    }
                }
            } catch (_: Exception) {
                // Ignore malformed signaling payload
            }
        }

        override fun onError(conn: WebSocket?, ex: Exception?) {
            // Handled by connection lifecycle
        }

        override fun onStart() {
            // Ready to accept local TV signaling connections
        }
    }
}
