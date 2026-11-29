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
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class CastWebServer(
    private val context: Context,
    private val httpPort: Int = 8080,
    private val wsPort: Int = 8081,
    private val listener: Listener
) {

    interface Listener {
        fun onPeerReady()
        fun onWebRtcAnswer(sdp: String)
        fun onWebRtcCandidate(sdpMid: String?, sdpMLineIndex: Int, candidate: String)
        fun onPeerDisconnected()
    }

    private val running = AtomicBoolean(false)
    private var httpServerSocket: ServerSocket? = null
    private val httpExecutor = Executors.newCachedThreadPool()
    private var wsServer: SignalingWebSocketServer? = null
    private var activeClient: WebSocket? = null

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

        try {
            wsServer?.stop(500)
        } catch (_: Exception) {}
        wsServer = null
        activeClient = null
    }

    fun sendSignalingMessage(json: JSONObject) {
        val client = activeClient
        if (client != null && client.isOpen) {
            try {
                client.send(json.toString())
            } catch (_: Exception) {}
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
            socket.soTimeout = 5000
            val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
            val requestLine = reader.readLine() ?: return
            var line = reader.readLine()
            while (!line.isNullOrEmpty()) {
                line = reader.readLine()
            }

            val path = requestLine.split(" ").getOrNull(1) ?: "/"
            val out = BufferedOutputStream(socket.getOutputStream())

            if (path == "/" || path.startsWith("/index") || path.startsWith("/?")) {
                val htmlBytes = context.assets.open("index.html").use { it.readBytes() }
                val headers = (
                    "HTTP/1.1 200 OK\r\n" +
                        "Content-Type: text/html; charset=utf-8\r\n" +
                        "Content-Length: ${htmlBytes.size}\r\n" +
                        "Cache-Control: no-cache, no-store, must-revalidate\r\n" +
                        "Connection: close\r\n\r\n"
                    ).toByteArray(Charsets.US_ASCII)
                out.write(headers)
                out.write(htmlBytes)
                out.flush()
            } else {
                val body = "Not Found".toByteArray(Charsets.US_ASCII)
                val headers = (
                    "HTTP/1.1 404 Not Found\r\n" +
                        "Content-Length: ${body.size}\r\n" +
                        "Connection: close\r\n\r\n"
                    ).toByteArray(Charsets.US_ASCII)
                out.write(headers)
                out.write(body)
                out.flush()
            }
        } catch (_: Exception) {
        } finally {
            try {
                socket.close()
            } catch (_: Exception) {}
        }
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
            activeClient = conn
        }

        override fun onClose(conn: WebSocket, code: Int, reason: String, remote: Boolean) {
            if (activeClient == conn) {
                activeClient = null
                listener.onPeerDisconnected()
            }
        }

        override fun onMessage(conn: WebSocket, message: String) {
            try {
                val json = JSONObject(message)
                when (json.optString("type")) {
                    "peer_ready" -> {
                        activeClient = conn
                        listener.onPeerReady()
                    }
                    "answer" -> {
                        val sdp = json.optString("sdp")
                        if (sdp.isNotEmpty()) {
                            listener.onWebRtcAnswer(sdp)
                        }
                    }
                    "candidate" -> {
                        val sdpMid = json.optString("sdpMid", "0")
                        val sdpMLineIndex = json.optInt("sdpMLineIndex", 0)
                        val candidate = json.optString("candidate")
                        if (candidate.isNotEmpty()) {
                            listener.onWebRtcCandidate(sdpMid, sdpMLineIndex, candidate)
                        }
                    }
                }
            } catch (_: Exception) {}
        }

        override fun onError(conn: WebSocket?, ex: Exception?) {}
        override fun onStart() {}
    }
}
