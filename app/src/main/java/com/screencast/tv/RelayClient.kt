package com.screencast.tv

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.net.URI
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class RelayClient(
    private val relayBaseUrl: String,
    private val roomCode: String,
    private val onConnected: () -> Unit,
    private val onPeerJoined: (peerId: String) -> Unit,
    private val onPeerLeft: (peerId: String) -> Unit,
    private val onWebRtcAnswer: (peerId: String, sdp: String) -> Unit,
    private val onWebRtcCandidate: (peerId: String, sdpMid: String?, sdpMLineIndex: Int, candidate: String) -> Unit,
    private val onStatusMessage: (String) -> Unit
) {

    companion object {
        fun buildWsUri(baseUrl: String, room: String): URI {
            val cleaned = baseUrl.trim().trimEnd('/')
            val wsBase = when {
                cleaned.startsWith("https://", ignoreCase = true) ->
                    "wss://" + cleaned.substring(8)
                cleaned.startsWith("http://", ignoreCase = true) ->
                    "ws://" + cleaned.substring(7)
                cleaned.startsWith("wss://", ignoreCase = true) ||
                    cleaned.startsWith("ws://", ignoreCase = true) -> cleaned
                else -> "wss://$cleaned"
            }
            return URI("$wsBase/ws?room=$room&role=host")
        }

        fun buildViewerUrl(baseUrl: String, room: String): String {
            val cleaned = baseUrl.trim().trimEnd('/')
            val httpBase = when {
                cleaned.startsWith("wss://", ignoreCase = true) ->
                    "https://" + cleaned.substring(6)
                cleaned.startsWith("ws://", ignoreCase = true) ->
                    "http://" + cleaned.substring(5)
                cleaned.startsWith("https://", ignoreCase = true) ||
                    cleaned.startsWith("http://", ignoreCase = true) -> cleaned
                else -> "https://$cleaned"
            }
            return "$httpBase/?room=$room"
        }
    }

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(25, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(15, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    @Volatile
    private var webSocket: WebSocket? = null
    private val running = AtomicBoolean(false)

    fun start() {
        if (!running.compareAndSet(false, true)) return
        connect()
    }

    private fun connect() {
        if (!running.get()) return
        try {
            val url = buildWsUri(relayBaseUrl, roomCode).toString()
            val request = Request.Builder().url(url).build()
            webSocket = httpClient.newWebSocket(request, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    onConnected()
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    try {
                        val json = JSONObject(text)
                        val peerId = json.optString("peerId", "default")
                        when (json.optString("type")) {
                            "peer_joined" -> onPeerJoined(peerId)
                            "peer_left" -> onPeerLeft(peerId)
                            "answer" -> {
                                val sdp = json.optString("sdp")
                                if (sdp.isNotEmpty()) onWebRtcAnswer(peerId, sdp)
                            }
                            "candidate" -> {
                                val sdpMid = json.optString("sdpMid", "0")
                                val sdpMLineIndex = json.optInt("sdpMLineIndex", 0)
                                val candidate = json.optString("candidate")
                                if (candidate.isNotEmpty()) {
                                    onWebRtcCandidate(peerId, sdpMid, sdpMLineIndex, candidate)
                                }
                            }
                        }
                    } catch (_: Exception) {}
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    scheduleReconnect("Server disconnesso, riconnessione...")
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    scheduleReconnect("Connessione al server in corso...")
                }
            })
        } catch (e: Exception) {
            onStatusMessage("URL Server non valido: ${e.message}")
        }
    }

    private fun scheduleReconnect(msg: String) {
        if (!running.get()) return
        onStatusMessage(msg)
        Thread {
            try {
                Thread.sleep(2000)
                if (running.get()) connect()
            } catch (_: Exception) {}
        }.start()
    }

    fun sendToPeer(peerId: String, json: JSONObject) {
        try {
            json.put("peerId", peerId)
            webSocket?.send(json.toString())
        } catch (_: Exception) {}
    }

    fun stop() {
        running.set(false)
        try {
            webSocket?.close(1000, "Stopped")
        } catch (_: Exception) {}
        webSocket = null
        try {
            httpClient.dispatcher.executorService.shutdown()
        } catch (_: Exception) {}
    }
}
