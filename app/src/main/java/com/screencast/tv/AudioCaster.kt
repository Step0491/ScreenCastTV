package com.screencast.tv

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.os.Build
import java.util.concurrent.atomic.AtomicBoolean

class AudioCaster(
    private val mediaProjection: MediaProjection,
    private val onPcmChunk: (ByteArray) -> Unit
) {

    companion object {
        const val SAMPLE_RATE = 48_000
        const val CHANNELS = 2
        // 40ms chunk at 48kHz stereo 16-bit = 1920 frames * 2 ch * 2 bytes = 7680 bytes
        private const val CHUNK_BYTES = 7680
    }

    private var audioRecord: AudioRecord? = null
    private var workerThread: Thread? = null
    private val running = AtomicBoolean(false)

    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        if (!running.compareAndSet(false, true)) return true

        return try {
            val captureConfig = AudioPlaybackCaptureConfiguration.Builder(mediaProjection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()

            val audioFormat = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build()

            val minBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_STEREO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            val bufferSize = maxOf(minBuf * 2, CHUNK_BYTES * 4)

            val record = AudioRecord.Builder()
                .setAudioFormat(audioFormat)
                .setBufferSizeInBytes(bufferSize)
                .setAudioPlaybackCaptureConfig(captureConfig)
                .build()

            if (record.state != AudioRecord.STATE_INITIALIZED) {
                record.release()
                running.set(false)
                return false
            }

            audioRecord = record
            record.startRecording()

            val thread = Thread({
                val buf = ByteArray(CHUNK_BYTES)
                while (running.get()) {
                    val read = record.read(buf, 0, buf.size, AudioRecord.READ_BLOCKING)
                    if (read > 0) {
                        val raw = if (read == buf.size) buf else buf.copyOf(read)
                        val compressed = ImaAdpcmCodec.encodeStereoBlock(raw)
                        if (compressed.isNotEmpty()) {
                            onPcmChunk(compressed)
                        }
                    } else if (read < 0) {
                        break
                    }
                }
            }, "AudioCaptureThread").apply {
                priority = Thread.MAX_PRIORITY
            }
            workerThread = thread
            thread.start()
            true
        } catch (_: Exception) {
            running.set(false)
            stop()
            false
        }
    }

    fun stop() {
        running.set(false)

        try {
            audioRecord?.stop()
        } catch (_: Exception) {}

        try {
            workerThread?.join(300)
        } catch (_: Exception) {}
        workerThread = null

        try {
            audioRecord?.release()
        } catch (_: Exception) {}
        audioRecord = null
    }
}
