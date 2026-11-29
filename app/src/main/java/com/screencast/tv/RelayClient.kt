package com.screencast.tv

import org.java_websocket.client.WebSocketClient
import org.java_websocket.handshake.ServerHandshake
import org.json.JSONObject
import java.net.URI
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

    private var client: WebSocketClient? = null
    private val running = AtomicBoolean(false)

    fun start() {
        if (!running.compareAndSet(false, true)) return
        connect()
    }

    private fun connect() {
        if (!running.get()) return
        try {
            val uri = buildWsUri(relayBaseUrl, roomCode)
            val ws = object : WebSocketClient(uri) {
                override fun onOpen(handshakedata: ServerHandshake?) {
                    onConnected()
                }

                override fun onMessage(message: String?) {
                    if (message.isNullOrEmpty()) return
                    try {
                        val json = JSONObject(message)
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

                override fun onClose(code: Int, reason: String?, remote: Boolean) {
                    if (running.get()) {
                        onStatusMessage("Signaling Relay disconnesso, riconnessione...")
                        Thread {
                            try {
                                Thread.sleep(2000)
                                connect()
                            } catch (_: Exception) {}
                        }.start()
                    }
                }

                override fun onError(ex: Exception?) {
                    onStatusMessage("Errore Signaling Relay: ${ex?.message ?: "connessione"}")
                }
            }
            ws.connectionLostTimeout = 15
            client = ws
            ws.connect()
        } catch (e: Exception) {
            onStatusMessage("URL Relay non valido: ${e.message}")
        }
    }

    fun sendSignalingMessage(json: JSONObject) {
        val ws = client ?: return
        if (!ws.isOpen) return
        try {
            ws.send(json.toString())
        } catch (_: Exception) {}
    }

    fun stop() {
        running.set(false)
        try {
            client?.close()
        } catch (_: Exception) {}
        client = null
    }
}
