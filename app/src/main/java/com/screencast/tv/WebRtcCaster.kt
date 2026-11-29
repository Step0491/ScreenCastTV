package com.screencast.tv

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.os.Build
import org.json.JSONObject
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpParameters
import org.webrtc.RtpReceiver
import org.webrtc.RtpSender
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import org.webrtc.audio.JavaAudioDeviceModule
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

class WebRtcCaster(
    private val context: Context,
    private val resultData: Intent,
    private var width: Int,
    private var height: Int,
    private val fps: Int,
    private val bitrateBps: Int,
    private val isGamesMode: Boolean,
    private val sendToPeer: (peerId: String, JSONObject) -> Unit,
    private val onStateChanged: (String) -> Unit,
    private val onProjectionStopped: () -> Unit
) {

    private class PeerSession(
        val peerId: String,
        val pc: PeerConnection,
        val videoSender: RtpSender?,
        val audioSender: RtpSender?
    ) {
        @Volatile
        var remoteDescriptionSet = false
        val pendingRemoteCandidates = mutableListOf<IceCandidate>()
    }

    private var eglBase: EglBase? = null
    private var factory: PeerConnectionFactory? = null
    private var videoCapturer: SafeScreenCapturer? = null
    private var surfaceTextureHelper: SurfaceTextureHelper? = null
    private var videoSource: VideoSource? = null
    private var videoTrack: VideoTrack? = null
    private var audioSource: AudioSource? = null
    private var audioTrack: AudioTrack? = null
    private val peers = ConcurrentHashMap<String, PeerSession>()

    private var internalAudioRecord: AudioRecord? = null
    private var audioThread: Thread? = null
    private val audioRunning = AtomicBoolean(false)
    private val audioRing = ByteArray(48_000 * 2 * 2) // 1s stereo PCM16LE ring buffer
    private var ringWritePos = 0
    private var ringReadPos = 0
    private var ringAvailable = 0
    private val ringLock = Any()

    // Prioritize direct UDP STUN servers first, then UDP TURN, then TCP/TLS TURN fallback
    private val iceServers = listOf(
        PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer(),
        PeerConnection.IceServer.builder("stun:stun1.l.google.com:19302").createIceServer(),
        PeerConnection.IceServer.builder("stun:stun2.l.google.com:19302").createIceServer(),
        PeerConnection.IceServer.builder("stun:stun.relay.metered.ca:80").createIceServer(),
        PeerConnection.IceServer.builder("turn:standard.relay.metered.ca:80")
            .setUsername("b561af680d91df9324a5c679")
            .setPassword("A+kBgNLZwU9c2zgb")
            .createIceServer(),
        PeerConnection.IceServer.builder("turn:standard.relay.metered.ca:443")
            .setUsername("b561af680d91df9324a5c679")
            .setPassword("A+kBgNLZwU9c2zgb")
            .createIceServer(),
        PeerConnection.IceServer.builder("turn:standard.relay.metered.ca:80?transport=tcp")
            .setUsername("b561af680d91df9324a5c679")
            .setPassword("A+kBgNLZwU9c2zgb")
            .createIceServer(),
        PeerConnection.IceServer.builder("turns:standard.relay.metered.ca:443?transport=tcp")
            .setUsername("b561af680d91df9324a5c679")
            .setPassword("A+kBgNLZwU9c2zgb")
            .createIceServer()
    )

    fun start(enableInternalAudio: Boolean) {
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(context)
                .setEnableInternalTracer(false)
                .createInitializationOptions()
        )

        val egl = EglBase.create()
        eglBase = egl

        val adm = JavaAudioDeviceModule.builder(context)
            .setSampleRate(48_000)
            .setUseStereoInput(false)
            .setUseLowLatency(true)
            .setUseHardwareAcousticEchoCanceler(false)
            .setUseHardwareNoiseSuppressor(false)
            .setAudioRecordDataCallback { _, channelCount, _, audioBuffer ->
                fillWithInternalAudio(channelCount, audioBuffer)
            }
            .createAudioDeviceModule()

        // Zero-copy GPU Texture encoding without High Profile B-frames (0 frame reorder latency)
        val encoderFactory = DefaultVideoEncoderFactory(egl.eglBaseContext, true, false)
        val decoderFactory = DefaultVideoDecoderFactory(egl.eglBaseContext)

        val pcf = PeerConnectionFactory.builder()
            .setAudioDeviceModule(adm)
            .setVideoEncoderFactory(encoderFactory)
            .setVideoDecoderFactory(decoderFactory)
            .createPeerConnectionFactory()
        factory = pcf
        adm.release()

        val capturer = SafeScreenCapturer(
            resultData,
            object : MediaProjection.Callback() {
                override fun onStop() {
                    onStateChanged("Cattura schermo interrotta")
                    onProjectionStopped()
                }
            }
        )
        videoCapturer = capturer

        val sth = SurfaceTextureHelper.create("WebRtcScreenThread", egl.eglBaseContext)
        surfaceTextureHelper = sth

        // Use Motion mode (isScreencast = false) in Games to bypass WebRTC screenshare pacing delay
        val vSource = pcf.createVideoSource(!isGamesMode)
        videoSource = vSource

        capturer.initialize(sth, context, vSource.capturerObserver)
        capturer.startCapture(width, height, fps)

        if (enableInternalAudio && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            capturer.mediaProjection?.let { proj ->
                startInternalAudioCapture(proj)
            }
        }

        val vTrack = pcf.createVideoTrack("SCREEN_VIDEO", vSource).apply { setEnabled(true) }
        videoTrack = vTrack

        val aConstraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("googEchoCancellation", "false"))
            mandatory.add(MediaConstraints.KeyValuePair("googAutoGainControl", "false"))
            mandatory.add(MediaConstraints.KeyValuePair("googNoiseSuppression", "false"))
            mandatory.add(MediaConstraints.KeyValuePair("googHighpassFilter", "false"))
        }
        val aSource = pcf.createAudioSource(aConstraints)
        audioSource = aSource
        audioTrack = pcf.createAudioTrack("SCREEN_AUDIO", aSource).apply { setEnabled(true) }
    }

    @SuppressLint("MissingPermission")
    private fun startInternalAudioCapture(projection: MediaProjection) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        if (!audioRunning.compareAndSet(false, true)) return

        try {
            val config = AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()

            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(48_000)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build()

            val minBuf = AudioRecord.getMinBufferSize(
                48_000,
                AudioFormat.CHANNEL_IN_STEREO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            val record = AudioRecord.Builder()
                .setAudioFormat(format)
                .setBufferSizeInBytes(maxOf(minBuf * 2, 16_384))
                .setAudioPlaybackCaptureConfig(config)
                .build()

            if (record.state != AudioRecord.STATE_INITIALIZED) {
                record.release()
                audioRunning.set(false)
                return
            }

            internalAudioRecord = record
            record.startRecording()

            audioThread = Thread({
                val tmp = ByteArray(1920) // 10ms stereo chunk at 48kHz
                val maxRingLagBytes = 3840 // Cap ring buffer lag at 20ms max
                while (audioRunning.get()) {
                    val read = record.read(tmp, 0, tmp.size, AudioRecord.READ_BLOCKING)
                    if (read > 0) {
                        synchronized(ringLock) {
                            for (i in 0 until read) {
                                audioRing[ringWritePos] = tmp[i]
                                ringWritePos = (ringWritePos + 1) % audioRing.size
                                if (ringAvailable < audioRing.size) {
                                    ringAvailable++
                                } else {
                                    ringReadPos = (ringReadPos + 1) % audioRing.size
                                }
                            }
                            if (ringAvailable > maxRingLagBytes) {
                                val skip = ringAvailable - maxRingLagBytes
                                ringReadPos = (ringReadPos + skip) % audioRing.size
                                ringAvailable = maxRingLagBytes
                            }
                        }
                    } else if (read < 0) {
                        break
                    }
                }
            }, "WebRtcInternalAudio").apply {
                priority = Thread.MAX_PRIORITY
                start()
            }
        } catch (_: Exception) {
            audioRunning.set(false)
        }
    }

    private fun fillWithInternalAudio(targetChannels: Int, target: ByteBuffer) {
        val targetBytes = target.remaining()
        target.rewind()
        if (!audioRunning.get()) {
            for (i in 0 until targetBytes) target.put(0)
            target.rewind()
            return
        }

        val stereoBytesNeeded = if (targetChannels == 1) targetBytes * 2 else targetBytes
        synchronized(ringLock) {
            if (ringAvailable >= stereoBytesNeeded) {
                if (targetChannels == 1) {
                    val samples = targetBytes / 2
                    for (i in 0 until samples) {
                        val lLo = audioRing[ringReadPos].toInt() and 0xFF
                        val lHi = audioRing[(ringReadPos + 1) % audioRing.size].toInt()
                        val rLo = audioRing[(ringReadPos + 2) % audioRing.size].toInt() and 0xFF
                        val rHi = audioRing[(ringReadPos + 3) % audioRing.size].toInt()
                        ringReadPos = (ringReadPos + 4) % audioRing.size
                        val left = (lHi shl 8) or lLo
                        val right = (rHi shl 8) or rLo
                        val mono = (left + right) / 2
                        target.put((mono and 0xFF).toByte())
                        target.put(((mono shr 8) and 0xFF).toByte())
                    }
                } else {
                    for (i in 0 until targetBytes) {
                        target.put(audioRing[ringReadPos])
                        ringReadPos = (ringReadPos + 1) % audioRing.size
                    }
                }
                ringAvailable -= stereoBytesNeeded
            } else {
                for (i in 0 until targetBytes) target.put(0)
            }
        }
        target.rewind()
    }

    fun connectPeer(peerId: String) {
        val pcf = factory ?: return
        val vTrack = videoTrack ?: return
        val aTrack = audioTrack ?: return

        removePeer(peerId)

        val rtcConfig = PeerConnection.RTCConfiguration(iceServers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
            iceCandidatePoolSize = 4
            turnPortPrunePolicy = PeerConnection.PortPrunePolicy.PRUNE_BASED_ON_PRIORITY
            enableDscp = true
            enableCpuOveruseDetection = false
            suspendBelowMinBitrate = false
            combinedAudioVideoBwe = true
            screencastMinBitrate = 600_000
            audioJitterBufferMaxPackets = 4
            audioJitterBufferFastAccelerate = true
        }

        val pc = pcf.createPeerConnection(rtcConfig, object : PeerConnection.Observer {
            override fun onSignalingChange(newState: PeerConnection.SignalingState?) {}

            override fun onIceConnectionChange(newState: PeerConnection.IceConnectionState?) {
                when (newState) {
                    PeerConnection.IceConnectionState.CONNECTED,
                    PeerConnection.IceConnectionState.COMPLETED -> {
                        reportConnectionRoute(peerId)
                    }
                    PeerConnection.IceConnectionState.FAILED -> {
                        onStateChanged("Rinegoziazione P2P in corso...")
                        createOfferInternal(peerId, iceRestart = true)
                    }
                    PeerConnection.IceConnectionState.DISCONNECTED ->
                        onStateChanged("Viewer disconnesso, in attesa...")
                    else -> {}
                }
            }

            override fun onIceConnectionReceivingChange(receiving: Boolean) {}
            override fun onIceGatheringChange(newState: PeerConnection.IceGatheringState?) {}

            override fun onIceCandidate(candidate: IceCandidate?) {
                if (candidate == null) return
                val json = JSONObject().apply {
                    put("type", "candidate")
                    put("sdpMid", candidate.sdpMid)
                    put("sdpMLineIndex", candidate.sdpMLineIndex)
                    put("candidate", candidate.sdp)
                }
                sendToPeer(peerId, json)
            }

            override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {}
            override fun onAddStream(stream: MediaStream?) {}
            override fun onRemoveStream(stream: MediaStream?) {}
            override fun onDataChannel(dataChannel: DataChannel?) {}
            override fun onRenegotiationNeeded() {}
            override fun onAddTrack(receiver: RtpReceiver?, mediaStreams: Array<out MediaStream>?) {}
        }) ?: return

        val vSender = pc.addTrack(vTrack, listOf("SCREEN_STREAM"))
        val aSender = pc.addTrack(aTrack, listOf("SCREEN_STREAM"))
        peers[peerId] = PeerSession(peerId, pc, vSender, aSender)

        createOfferInternal(peerId, iceRestart = false)
    }

    private fun reportConnectionRoute(peerId: String) {
        val session = peers[peerId] ?: return
        session.pc.getStats { report ->
            var route = "UDP STUN/P2P"
            for (stat in report.statsMap.values) {
                if (stat.type == "candidate-pair" && stat.members["nominated"] == true) {
                    val localId = stat.members["localCandidateId"]?.toString()
                    val localCand = localId?.let { report.statsMap[it] }
                    val cType = localCand?.members?.get("candidateType")?.toString()
                    val proto = localCand?.members?.get("protocol")?.toString()?.uppercase() ?: "UDP"
                    route = when (cType) {
                        "relay" -> "TURN Relay ($proto)"
                        "srflx", "prflx" -> "UDP STUN Diretto"
                        "host" -> "LAN Diretto ($proto)"
                        else -> "$proto P2P"
                    }
                    break
                }
            }
            onStateChanged("Connesso [$route] · ${peers.size} viewer · ${width}x${height} ${fps}fps")
        }
    }

    private fun createOfferInternal(peerId: String, iceRestart: Boolean) {
        val session = peers[peerId] ?: return
        val constraints = MediaConstraints().apply {
            if (iceRestart) {
                mandatory.add(MediaConstraints.KeyValuePair("IceRestart", "true"))
            }
        }
        session.pc.createOffer(object : SdpObserver {
            override fun onCreateSuccess(desc: SessionDescription?) {
                if (desc == null) return
                val tunedSdp = tuneSdp(desc.description, bitrateBps / 1000)
                val tunedDesc = SessionDescription(desc.type, tunedSdp)
                session.pc.setLocalDescription(object : SdpObserver {
                    override fun onCreateSuccess(p0: SessionDescription?) {}
                    override fun onSetSuccess() {
                        val json = JSONObject().apply {
                            put("type", "offer")
                            put("sdp", tunedDesc.description)
                        }
                        sendToPeer(peerId, json)
                    }
                    override fun onCreateFailure(err: String?) {}
                    override fun onSetFailure(err: String?) {}
                }, tunedDesc)
            }

            override fun onSetSuccess() {}
            override fun onCreateFailure(error: String?) {}
            override fun onSetFailure(error: String?) {}
        }, constraints)
    }

    private fun configureBitrate(session: PeerSession) {
        try {
            session.videoSender?.let { sender ->
                val params = sender.parameters
                params.degradationPreference = if (isGamesMode) {
                    RtpParameters.DegradationPreference.MAINTAIN_FRAMERATE
                } else {
                    RtpParameters.DegradationPreference.MAINTAIN_RESOLUTION
                }
                for (encoding in params.encodings) {
                    encoding.minBitrateBps = 600_000
                    encoding.maxBitrateBps = bitrateBps
                    encoding.maxFramerate = fps
                    encoding.bitratePriority = 4.0
                    encoding.networkPriority = 3 // HIGH
                }
                sender.parameters = params
            }
            session.audioSender?.let { aSender ->
                val aParams = aSender.parameters
                for (encoding in aParams.encodings) {
                    encoding.maxBitrateBps = 128_000
                    encoding.bitratePriority = 2.0
                }
                aSender.parameters = aParams
            }
        } catch (_: Exception) {}
    }

    fun setRemoteAnswer(peerId: String, sdp: String) {
        val session = peers[peerId] ?: return
        val tunedAnswer = tuneSdp(sdp, bitrateBps / 1000)
        val desc = SessionDescription(SessionDescription.Type.ANSWER, tunedAnswer)
        session.pc.setRemoteDescription(object : SdpObserver {
            override fun onCreateSuccess(p0: SessionDescription?) {}
            override fun onSetSuccess() {
                synchronized(session) {
                    session.remoteDescriptionSet = true
                    for (cand in session.pendingRemoteCandidates) {
                        session.pc.addIceCandidate(cand)
                    }
                    session.pendingRemoteCandidates.clear()
                }
                configureBitrate(session)
            }
            override fun onCreateFailure(err: String?) {}
            override fun onSetFailure(err: String?) {}
        }, desc)
    }

    fun addRemoteCandidate(peerId: String, sdpMid: String?, sdpMLineIndex: Int, candidate: String) {
        val session = peers[peerId] ?: return
        val ice = IceCandidate(sdpMid ?: "0", sdpMLineIndex, candidate)
        synchronized(session) {
            if (session.remoteDescriptionSet) {
                session.pc.addIceCandidate(ice)
            } else {
                session.pendingRemoteCandidates.add(ice)
            }
        }
    }

    fun removePeer(peerId: String) {
        val old = peers.remove(peerId) ?: return
        try {
            old.pc.close()
            old.pc.dispose()
        } catch (_: Exception) {}
        if (peers.isEmpty()) {
            onStateChanged("In attesa di connessione nella stanza...")
        }
    }

    fun changeOrientation(newWidth: Int, newHeight: Int) {
        width = newWidth
        height = newHeight
        try {
            videoCapturer?.changeCaptureFormat(newWidth, newHeight, fps)
        } catch (_: Exception) {}
    }

    fun stop() {
        audioRunning.set(false)
        try {
            internalAudioRecord?.stop()
        } catch (_: Exception) {}
        try {
            audioThread?.join(300)
        } catch (_: Exception) {}
        audioThread = null
        try {
            internalAudioRecord?.release()
        } catch (_: Exception) {}
        internalAudioRecord = null

        for (peerId in peers.keys.toList()) {
            removePeer(peerId)
        }

        try {
            videoCapturer?.stopCapture()
        } catch (_: Exception) {}
        try {
            videoCapturer?.dispose()
        } catch (_: Exception) {}
        videoCapturer = null

        try {
            surfaceTextureHelper?.dispose()
        } catch (_: Exception) {}
        surfaceTextureHelper = null

        try {
            videoTrack?.dispose()
        } catch (_: Exception) {}
        videoTrack = null

        try {
            videoSource?.dispose()
        } catch (_: Exception) {}
        videoSource = null

        try {
            audioTrack?.dispose()
        } catch (_: Exception) {}
        audioTrack = null

        try {
            audioSource?.dispose()
        } catch (_: Exception) {}
        audioSource = null

        try {
            factory?.dispose()
        } catch (_: Exception) {}
        factory = null

        try {
            eglBase?.release()
        } catch (_: Exception) {}
        eglBase = null
    }

    companion object {
        fun tuneSdp(sdp: String, maxBitrateKbps: Int): String {
            val lines = sdp.split("\r\n").toMutableList()
            var h264Payloads = mutableListOf<String>()
            var opusPayload: String? = null
            var videoMLineIdx = -1

            for (i in lines.indices) {
                val line = lines[i]
                if (line.startsWith("m=video ")) {
                    videoMLineIdx = i
                } else if (line.startsWith("a=rtpmap:")) {
                    val payload = line.substringAfter("a=rtpmap:").substringBefore(" ")
                    if (line.contains("H264/90000", ignoreCase = true)) {
                        h264Payloads.add(payload)
                    } else if (line.contains("opus/48000", ignoreCase = true)) {
                        opusPayload = payload
                    }
                }
            }

            // Prefer H.264 Hardware codec first in m=video line
            if (videoMLineIdx >= 0 && h264Payloads.isNotEmpty()) {
                val parts = lines[videoMLineIdx].split(" ").toMutableList()
                if (parts.size > 3) {
                    val header = parts.take(3)
                    val codecs = parts.drop(3).toMutableList()
                    val prioritized = h264Payloads.filter { codecs.contains(it) }
                    val remaining = codecs.filter { !prioritized.contains(it) }
                    lines[videoMLineIdx] = (header + prioritized + remaining).joinToString(" ")
                }
            }

            // Inject balanced bitrate parameters (avoid bufferbloat) & stereo Opus on audio fmtp
            val startKbps = (maxBitrateKbps / 2).coerceIn(1000, 2200)
            val minKbps = 500
            for (i in lines.indices) {
                val line = lines[i]
                if (line.startsWith("a=fmtp:")) {
                    val payload = line.substringAfter("a=fmtp:").substringBefore(" ")
                    if (h264Payloads.contains(payload) && !line.contains("x-google-start-bitrate")) {
                        lines[i] = "$line;x-google-min-bitrate=$minKbps;x-google-start-bitrate=$startKbps;x-google-max-bitrate=$maxBitrateKbps"
                    } else if (payload == opusPayload && !line.contains("maxaveragebitrate")) {
                        lines[i] = "$line;stereo=1;sprop-stereo=1;maxaveragebitrate=128000;useinbandfec=1"
                    }
                }
            }

            return lines.joinToString("\r\n")
        }
    }
}
