package com.screencast.tv

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.view.Surface
import java.util.concurrent.atomic.AtomicBoolean

class H264Caster(
    private val width: Int,
    private val height: Int,
    private val fps: Int,
    private val bitrateBps: Int,
    private val onInitSegment: (codec: String, initBytes: ByteArray) -> Unit,
    private val onMediaSegment: (segmentBytes: ByteArray, isKeyFrame: Boolean) -> Unit,
    private val onRawAnnexB: ((annexBBytes: ByteArray) -> Unit)? = null,
    private val onError: (String) -> Unit
) {

    private var codec: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var workerThread: Thread? = null
    private val running = AtomicBoolean(false)
    private val muxer = Fmp4Muxer(width, height)

    val currentInitSegment: ByteArray?
        get() = muxer.initSegment

    val currentCodecString: String
        get() = muxer.codecString

    fun start(): Surface? {
        if (!running.compareAndSet(false, true)) return inputSurface

        return try {
            val encoder = configureEncoder(lowLatencyHints = true)
                ?: configureEncoder(lowLatencyHints = false)
                ?: throw IllegalStateException("Impossibile configurare MediaCodec AVC")

            val surface = encoder.createInputSurface()
            encoder.start()

            codec = encoder
            inputSurface = surface
            startDrainLoop(encoder)
            surface
        } catch (e: Exception) {
            running.set(false)
            onError("Errore encoder H.264: ${e.message}")
            null
        }
    }

    private fun configureEncoder(lowLatencyHints: Boolean): MediaCodec? {
        var encoder: MediaCodec? = null
        return try {
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
                )
                setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 16_666L)
                if (lowLatencyHints) {
                    setInteger(MediaFormat.KEY_PRIORITY, 0) // Realtime priority
                    setInteger(MediaFormat.KEY_OPERATING_RATE, fps)
                    setInteger(
                        MediaFormat.KEY_BITRATE_MODE,
                        MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
                    )
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                    }
                }
            }

            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoder
        } catch (_: Exception) {
            try {
                encoder?.release()
            } catch (_: Exception) {}
            null
        }
    }

    fun requestSyncFrame() {
        try {
            val params = Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            }
            codec?.setParameters(params)
        } catch (_: Exception) {}
    }

    private fun startDrainLoop(encoder: MediaCodec) {
        val thread = Thread({
            val info = MediaCodec.BufferInfo()
            while (running.get()) {
                try {
                    val outIndex = encoder.dequeueOutputBuffer(info, 10_000L)
                    if (outIndex >= 0) {
                        val outBuf = encoder.getOutputBuffer(outIndex)
                        if (outBuf != null && info.size > 0) {
                            outBuf.position(info.offset)
                            outBuf.limit(info.offset + info.size)
                            val data = ByteArray(info.size)
                            outBuf.get(data)

                            val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                            onRawAnnexB?.invoke(data)
                            if (isConfig) {
                                handleCodecConfig(data)
                            } else {
                                val isKey = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                                val segment = muxer.muxFrame(data, info.presentationTimeUs, isKey)
                                if (segment != null) {
                                    onMediaSegment(segment, isKey)
                                }
                            }
                        }
                        encoder.releaseOutputBuffer(outIndex, false)
                    }
                } catch (_: Exception) {
                    if (running.get()) {
                        Thread.sleep(5)
                    }
                }
            }
        }, "H264DrainThread").apply {
            priority = Thread.MAX_PRIORITY
        }
        workerThread = thread
        thread.start()
    }

    private fun handleCodecConfig(configData: ByteArray) {
        val nals = Fmp4Muxer.splitAnnexBNals(configData)
        var sps: ByteArray? = null
        var pps: ByteArray? = null
        for (nal in nals) {
            if (nal.isEmpty()) continue
            val nalType = nal[0].toInt() and 0x1F
            if (nalType == 7) sps = nal
            else if (nalType == 8) pps = nal
        }
        if (sps != null && pps != null) {
            muxer.initialize(sps, pps)
            muxer.initSegment?.let { init ->
                onInitSegment(muxer.codecString, init)
            }
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return

        try {
            workerThread?.join(500)
        } catch (_: Exception) {}
        workerThread = null

        try {
            codec?.stop()
        } catch (_: Exception) {}
        try {
            codec?.release()
        } catch (_: Exception) {}
        codec = null

        try {
            inputSurface?.release()
        } catch (_: Exception) {}
        inputSurface = null
    }
}
