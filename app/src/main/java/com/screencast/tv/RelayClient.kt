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
    private val onNeedKeyframe: () -> Unit,
    private val onSwitchMjpegRequested: () -> Unit,
    private val onStatusMessage: (String) -> Unit
) {

    companion object {
        private const val PACKET_VIDEO: Byte = 0x01
        private const val PACKET_AUDIO: Byte = 0x02
        private const val PACKET_JPEG: Byte = 0x03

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

    @Volatile
    private var syncedWithKeyframe = false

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
                    syncedWithKeyframe = false
                    onConnected()
                }

                override fun onMessage(message: String?) {
                    if (message.isNullOrEmpty()) return
                    try {
                        val json = JSONObject(message)
                        when (json.optString("type")) {
                            "need_keyframe" -> {
                                syncedWithKeyframe = false
                                onNeedKeyframe()
                            }
                            "switch_mjpeg" -> {
                                onSwitchMjpegRequested()
                            }
                        }
                    } catch (_: Exception) {}
                }

                override fun onClose(code: Int, reason: String?, remote: Boolean) {
                    if (running.get()) {
                        onStatusMessage("Relay disconnesso, riconnessione...")
                        Thread {
                            try {
                                Thread.sleep(2000)
                                connect()
                            } catch (_: Exception) {}
                        }.start()
                    }
                }

                override fun onError(ex: Exception?) {
                    onStatusMessage("Errore Relay: ${ex?.message ?: "connessione"}")
                }
            }
            ws.connectionLostTimeout = 15
            client = ws
            ws.connect()
        } catch (e: Exception) {
            onStatusMessage("URL Relay non valido: ${e.message}")
        }
    }

    fun sendH264Init(codecString: String, initSegment: ByteArray) {
        val ws = client ?: return
        if (!ws.isOpen) return
        try {
            val meta = JSONObject().apply {
                put("type", "init")
                put("codec", "video/mp4; codecs=\"$codecString\"")
                put("sampleRate", AudioCaster.SAMPLE_RATE)
                put("channels", AudioCaster.CHANNELS)
            }
            ws.send(meta.toString())
            ws.send(framePacket(PACKET_VIDEO, initSegment))
            syncedWithKeyframe = false
        } catch (_: Exception) {}
    }

    fun sendH264Segment(segmentBytes: ByteArray, isKeyFrame: Boolean) {
        val ws = client ?: return
        if (!ws.isOpen) return
        if (ws.hasBufferedData() && !isKeyFrame) {
            if (syncedWithKeyframe) {
                syncedWithKeyframe = false
                onNeedKeyframe()
            }
            return
        }
        if (!syncedWithKeyframe && !isKeyFrame) return
        if (!syncedWithKeyframe && isKeyFrame) {
            syncedWithKeyframe = true
        }
        try {
            ws.send(framePacket(PACKET_VIDEO, segmentBytes))
        } catch (_: Exception) {}
    }

    fun sendAudioChunk(audioBytes: ByteArray) {
        val ws = client ?: return
        if (!ws.isOpen || ws.hasBufferedData()) return
        try {
            ws.send(framePacket(PACKET_AUDIO, audioBytes))
        } catch (_: Exception) {}
    }

    fun sendJpegFrame(jpegBytes: ByteArray) {
        val ws = client ?: return
        if (!ws.isOpen || ws.hasBufferedData()) return
        try {
            ws.send(framePacket(PACKET_JPEG, jpegBytes))
        } catch (_: Exception) {}
    }

    private fun framePacket(type: Byte, payload: ByteArray): ByteArray {
        val out = ByteArray(payload.size + 1)
        out[0] = type
        System.arraycopy(payload, 0, out, 1, payload.size)
        return out
    }

    fun stop() {
        running.set(false)
        try {
            client?.close()
        } catch (_: Exception) {}
        client = null
    }
}
