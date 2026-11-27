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

class MjpegCaster(
    private val width: Int,
    private val height: Int,
    private val jpegQuality: Int = 82,
    private val onFrame: (ByteArray) -> Unit
) {

    private var imageReader: ImageReader? = null
    private var handlerThread: HandlerThread? = null
    private val running = AtomicBoolean(false)
    private var lastFrameMs = 0L
    private val minFrameIntervalMs = 33L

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

        val baos = ByteArrayOutputStream(256 * 1024)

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

                val bitmap = Bitmap.createBitmap(bitmapWidth, height, Bitmap.Config.ARGB_8888)
                bitmap.copyPixelsFromBuffer(buffer)

                val cropped = if (bitmapWidth != width) {
                    Bitmap.createBitmap(bitmap, 0, 0, width, height).also { bitmap.recycle() }
                } else {
                    bitmap
                }

                baos.reset()
                cropped.compress(Bitmap.CompressFormat.JPEG, jpegQuality, baos)
                cropped.recycle()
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
            handlerThread?.quitSafely()
        } catch (_: Exception) {}
        handlerThread = null
    }
}
