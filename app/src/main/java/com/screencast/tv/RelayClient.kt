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
    private val onPeerReady: () -> Unit,
    private val onWebRtcAnswer: (String) -> Unit,
    private val onWebRtcCandidate: (String?, Int, String) -> Unit,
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
        .connectTimeout(20, TimeUnit.SECONDS)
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
                override fun onOpen(ws: WebSocket, response: Response) {
                    onConnected()
                }

                override fun onMessage(ws: WebSocket, text: String) {
                    try {
                        val json = JSONObject(text)
                        when (json.optString("type")) {
                            "peer_ready" -> onPeerReady()
                            "answer" -> {
                                val sdp = json.optString("sdp")
                                if (sdp.isNotEmpty()) onWebRtcAnswer(sdp)
                            }
                            "candidate" -> {
                                val sdpMid = json.optString("sdpMid", "0")
                                val sdpMLineIndex = json.optInt("sdpMLineIndex", 0)
                                val candidate = json.optString("candidate")
                                if (candidate.isNotEmpty()) {
                                    onWebRtcCandidate(sdpMid, sdpMLineIndex, candidate)
                                }
                            }
                        }
                    } catch (_: Exception) {}
                }

                override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                    scheduleReconnect("Relay chiuso, riconnessione...")
                }

                override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                    scheduleReconnect("Relay in attesa (${t.message ?: "risveglio server"})...")
                }
            })
        } catch (e: Exception) {
            onStatusMessage("URL Relay non valido: ${e.message}")
        }
    }

    private fun scheduleReconnect(msg: String) {
        if (!running.get()) return
        onStatusMessage(msg)
        Thread {
            try {
                Thread.sleep(2500)
                if (running.get()) connect()
            } catch (_: Exception) {}
        }.start()
    }

    fun sendSignalingMessage(json: JSONObject) {
        try {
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
