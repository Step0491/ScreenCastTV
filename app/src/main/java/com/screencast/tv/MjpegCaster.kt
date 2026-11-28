package com.screencast.tv

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

class MjpegCaster(
    private val width: Int,
    private val height: Int,
    private val jpegQuality: Int = 58,
    private val maxOutputSide: Int = 960,
    private val onFrame: (ByteArray) -> Unit
) {

    private var imageReader: ImageReader? = null
    private var handlerThread: HandlerThread? = null
    private var reusableBitmap: Bitmap? = null
    private val running = AtomicBoolean(false)
    private var lastFrameMs = 0L
    private val minFrameIntervalMs = 28L // ~35fps cap, low CPU load

    @SuppressLint("WrongConstant")
    fun start(): Surface {
        if (!running.compareAndSet(false, true)) {
            return imageReader!!.surface
        }

        val thread = HandlerThread("MjpegCaptureThread").apply { start() }
        handlerThread = thread
        val bgHandler = Handler(thread.looper)

        val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        imageReader = reader

        val baos = ByteArrayOutputStream(96 * 1024)

        reader.setOnImageAvailableListener({ r ->
            if (!running.get()) return@setOnImageAvailableListener
            val image = r.acquireLatestImage() ?: return@setOnImageAvailableListener
            try {
                val now = System.currentTimeMillis()
                if (now - lastFrameMs < minFrameIntervalMs) {
                    return@setOnImageAvailableListener
                }
                lastFrameMs = now

                val plane = image.planes[0]
                val buffer = plane.buffer
                val pixelStride = plane.pixelStride
                val rowStride = plane.rowStride
                val rowPadding = rowStride - pixelStride * width
                val bitmapWidth = width + rowPadding / pixelStride

                var bmp = reusableBitmap
                if (bmp == null || bmp.width != bitmapWidth || bmp.height != height) {
                    bmp?.recycle()
                    bmp = Bitmap.createBitmap(bitmapWidth, height, Bitmap.Config.ARGB_8888)
                    reusableBitmap = bmp
                }
                bmp.copyPixelsFromBuffer(buffer)

                val source = if (bitmapWidth != width) {
                    Bitmap.createBitmap(bmp, 0, 0, width, height)
                } else {
                    bmp
                }

                // Scale down for fast legacy TV decoding (e.g. Vestel MB211 / Vewd 4.9)
                val maxSide = maxOf(width, height)
                val outputBmp = if (maxSide > maxOutputSide) {
                    val ratio = maxOutputSide.toDouble() / maxSide.toDouble()
                    val outW = (width * ratio).roundToInt().coerceAtLeast(2)
                    val outH = (height * ratio).roundToInt().coerceAtLeast(2)
                    Bitmap.createScaledBitmap(source, outW, outH, false)
                } else {
                    source
                }

                baos.reset()
                outputBmp.compress(Bitmap.CompressFormat.JPEG, jpegQuality, baos)
                if (outputBmp !== source) outputBmp.recycle()
                if (source !== bmp) source.recycle()
                onFrame(baos.toByteArray())
            } catch (_: Exception) {
                // Skip transient frame failure
            } finally {
                image.close()
            }
        }, bgHandler)

        return reader.surface
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return

        try {
            imageReader?.close()
        } catch (_: Exception) {}
        imageReader = null

        try {
            reusableBitmap?.recycle()
        } catch (_: Exception) {}
        reusableBitmap = null

        try {
            handlerThread?.quitSafely()
        } catch (_: Exception) {}
        handlerThread = null
    }
}
