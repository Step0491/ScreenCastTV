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
import org.webrtc.ScreenCapturerAndroid
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import org.webrtc.audio.JavaAudioDeviceModule
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

class WebRtcCaster(
    private val context: Context,
    private val resultData: Intent,
    private var width: Int,
    private var height: Int,
    private val fps: Int,
    private val bitrateBps: Int,
    private val isGamesMode: Boolean,
    private val sendSignaling: (JSONObject) -> Unit,
    private val onStateChanged: (String) -> Unit,
    private val onProjectionStopped: () -> Unit
) {

    private var eglBase: EglBase? = null
    private var factory: PeerConnectionFactory? = null
    private var videoCapturer: ScreenCapturerAndroid? = null
    private var surfaceTextureHelper: SurfaceTextureHelper? = null
    private var videoSource: VideoSource? = null
    private var videoTrack: VideoTrack? = null
    private var audioSource: AudioSource? = null
    private var audioTrack: AudioTrack? = null
    private var peerConnection: PeerConnection? = null
    private var videoSender: RtpSender? = null

    private var internalAudioRecord: AudioRecord? = null
    private var audioThread: Thread? = null
    private val audioRunning = AtomicBoolean(false)
    private val audioRing = ByteArray(48_000 * 2 * 2) // 1s stereo PCM16LE ring buffer
    private var ringWritePos = 0
    private var ringReadPos = 0
    private var ringAvailable = 0
    private val ringLock = Any()

    private var lastOfferRequestMs = 0L
    private var remoteDescriptionSet = false
    private val pendingRemoteCandidates = mutableListOf<IceCandidate>()
    private var statsThread: Thread? = null
    private val statsRunning = AtomicBoolean(false)

    private val iceServers = listOf(
        PeerConnection.IceServer.builder("stun:stun.relay.metered.ca:80").createIceServer(),
        PeerConnection.IceServer.builder("turn:standard.relay.metered.ca:80")
            .setUsername("b561af680d91df9324a5c679")
            .setPassword("A+kBgNLZwU9c2zgb")
            .createIceServer(),
        PeerConnection.IceServer.builder("turn:standard.relay.metered.ca:80?transport=tcp")
            .setUsername("b561af680d91df9324a5c679")
            .setPassword("A+kBgNLZwU9c2zgb")
            .createIceServer(),
        PeerConnection.IceServer.builder("turn:standard.relay.metered.ca:443")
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

        // Use safe mono hardware ADM input (supported on all Android devices) and inject internal audio
        val adm = JavaAudioDeviceModule.builder(context)
            .setSampleRate(48_000)
            .setUseStereoInput(false)
            .setUseLowLatency(false)
            .setUseHardwareAcousticEchoCanceler(false)
            .setUseHardwareNoiseSuppressor(false)
            .setAudioRecordDataCallback { _, channelCount, _, audioBuffer ->
                fillWithInternalAudio(channelCount, audioBuffer)
            }
            .createAudioDeviceModule()

        val encoderFactory = DefaultVideoEncoderFactory(egl.eglBaseContext, true, false)
        val decoderFactory = DefaultVideoDecoderFactory(egl.eglBaseContext)

        val pcf = PeerConnectionFactory.builder()
            .setAudioDeviceModule(adm)
            .setVideoEncoderFactory(encoderFactory)
            .setVideoDecoderFactory(decoderFactory)
            .createPeerConnectionFactory()
        factory = pcf
        adm.release()

        val capturer = ScreenCapturerAndroid(
            resultData,
            object : MediaProjection.Callback() {
                override fun onStop() {
                    onStateChanged("Cattura schermo interrotta dal sistema")
                    onProjectionStopped()
                }
            }
        )
        videoCapturer = capturer

        val sth = SurfaceTextureHelper.create("WebRtcScreenThread", egl.eglBaseContext)
        surfaceTextureHelper = sth

        val vSource = pcf.createVideoSource(capturer.isScreencast)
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
                val tmp = ByteArray(3840)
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

    @Synchronized
    fun createOfferForPeer() {
        val now = System.currentTimeMillis()
        if (now - lastOfferRequestMs < 600L) return
        lastOfferRequestMs = now

        val pcf = factory ?: return
        val vTrack = videoTrack ?: return
        val aTrack = audioTrack ?: return

        try {
            peerConnection?.close()
            peerConnection?.dispose()
        } catch (_: Exception) {}
        peerConnection = null
        remoteDescriptionSet = false
        pendingRemoteCandidates.clear()

        val rtcConfig = PeerConnection.RTCConfiguration(iceServers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
        }

        val pc = pcf.createPeerConnection(rtcConfig, object : PeerConnection.Observer {
            override fun onSignalingChange(newState: PeerConnection.SignalingState?) {}

            override fun onIceConnectionChange(newState: PeerConnection.IceConnectionState?) {
                when (newState) {
                    PeerConnection.IceConnectionState.CHECKING ->
                        onStateChanged("Connessione P2P in corso (ICE checking)...")
                    PeerConnection.IceConnectionState.CONNECTED,
                    PeerConnection.IceConnectionState.COMPLETED -> {
                        onStateChanged("Connesso WebRTC (${width}x${height})")
                        startStatsMonitor()
                    }
                    PeerConnection.IceConnectionState.DISCONNECTED -> {
                        stopStatsMonitor()
                        onStateChanged("Ricevitore disconnesso, in attesa...")
                    }
                    PeerConnection.IceConnectionState.FAILED -> {
                        stopStatsMonitor()
                        onStateChanged("Connessione ICE fallita")
                    }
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
                sendSignaling(json)
            }

            override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {}
            override fun onAddStream(stream: MediaStream?) {}
            override fun onRemoveStream(stream: MediaStream?) {}
            override fun onDataChannel(dataChannel: DataChannel?) {}
            override fun onRenegotiationNeeded() {}
            override fun onAddTrack(receiver: RtpReceiver?, mediaStreams: Array<out MediaStream>?) {}
        }) ?: return

        peerConnection = pc
        videoSender = pc.addTrack(vTrack, listOf("SCREEN_STREAM"))
        pc.addTrack(aTrack, listOf("SCREEN_STREAM"))

        // Unified Plan empty constraints: sendonly tracks are added above
        pc.createOffer(object : SdpObserver {
            override fun onCreateSuccess(desc: SessionDescription?) {
                if (desc == null) return
                pc.setLocalDescription(object : SdpObserver {
                    override fun onCreateSuccess(p0: SessionDescription?) {}
                    override fun onSetSuccess() {
                        onStateChanged("Offerta SDP inviata, attendo ricevitore...")
                        val json = JSONObject().apply {
                            put("type", "offer")
                            put("sdp", desc.description)
                        }
                        sendSignaling(json)
                    }
                    override fun onCreateFailure(err: String?) {}
                    override fun onSetFailure(err: String?) {
                        onStateChanged("Errore local SDP: $err")
                    }
                }, desc)
            }

            override fun onSetSuccess() {}
            override fun onCreateFailure(error: String?) {
                onStateChanged("Errore createOffer: $error")
            }
            override fun onSetFailure(error: String?) {}
        }, MediaConstraints())
    }

    private fun configureBitrate() {
        val sender = videoSender ?: return
        try {
            val params = sender.parameters
            params.degradationPreference = if (isGamesMode) {
                RtpParameters.DegradationPreference.MAINTAIN_FRAMERATE
            } else {
                RtpParameters.DegradationPreference.MAINTAIN_RESOLUTION
            }
            for (encoding in params.encodings) {
                encoding.maxBitrateBps = bitrateBps
                encoding.maxFramerate = fps
            }
            sender.parameters = params
        } catch (_: Exception) {}
    }

    @Synchronized
    fun setRemoteAnswer(sdp: String) {
        val pc = peerConnection ?: return
        val desc = SessionDescription(SessionDescription.Type.ANSWER, sdp)
        pc.setRemoteDescription(object : SdpObserver {
            override fun onCreateSuccess(p0: SessionDescription?) {}
            override fun onSetSuccess() {
                synchronized(this@WebRtcCaster) {
                    remoteDescriptionSet = true
                    for (cand in pendingRemoteCandidates) {
                        pc.addIceCandidate(cand)
                    }
                    pendingRemoteCandidates.clear()
                }
                configureBitrate()
                onStateChanged("Answer ricevuta, negoziazione ICE...")
            }
            override fun onCreateFailure(err: String?) {}
            override fun onSetFailure(err: String?) {
                onStateChanged("Errore answer SDP: $err")
            }
        }, desc)
    }

    @Synchronized
    fun addRemoteCandidate(sdpMid: String?, sdpMLineIndex: Int, candidate: String) {
        val pc = peerConnection ?: return
        val ice = IceCandidate(sdpMid ?: "0", sdpMLineIndex, candidate)
        if (remoteDescriptionSet) {
            pc.addIceCandidate(ice)
        } else {
            pendingRemoteCandidates.add(ice)
        }
    }

    fun changeOrientation(newWidth: Int, newHeight: Int) {
        width = newWidth
        height = newHeight
        try {
            videoCapturer?.changeCaptureFormat(newWidth, newHeight, fps)
        } catch (_: Exception) {}
    }

    private fun startStatsMonitor() {
        if (!statsRunning.compareAndSet(false, true)) return
        statsThread = Thread({
            while (statsRunning.get()) {
                try {
                    Thread.sleep(2000)
                    val pc = peerConnection ?: continue
                    val captured = videoCapturer?.numCapturedFrames ?: 0L
                    pc.getStats { report ->
                        var sentPackets = 0L
                        var framesEncoded = 0L
                        for (stat in report.statsMap.values) {
                            if (stat.type == "outbound-rtp" &&
                                stat.members["kind"]?.toString() == "video"
                            ) {
                                sentPackets = (stat.members["packetsSent"] as? Number)?.toLong() ?: 0L
                                framesEncoded = (stat.members["framesEncoded"] as? Number)?.toLong() ?: 0L
                            }
                        }
                        onStateChanged(
                            "WebRTC (${width}x${height}) · Cap:$captured · Enc:$framesEncoded · Pkt:$sentPackets"
                        )
                    }
                } catch (_: InterruptedException) {
                    break
                } catch (_: Exception) {}
            }
        }, "WebRtcStatsThread").apply { start() }
    }

    private fun stopStatsMonitor() {
        statsRunning.set(false)
        try {
            statsThread?.interrupt()
        } catch (_: Exception) {}
        statsThread = null
    }

    fun stop() {
        stopStatsMonitor()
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
            peerConnection?.close()
            peerConnection?.dispose()
        } catch (_: Exception) {}
        peerConnection = null

        try {
            factory?.dispose()
        } catch (_: Exception) {}
        factory = null

        try {
            eglBase?.release()
        } catch (_: Exception) {}
        eglBase = null
    }
}
