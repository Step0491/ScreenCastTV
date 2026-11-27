package com.screencast.tv

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.HandlerThread
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean

class MjpegCaster(
    private val context: Context,
    private val resultCode: Int,
    private val resultData: Intent,
    private val width: Int,
    private val height: Int,
    private val densityDpi: Int,
    private val jpegQuality: Int = 82,
    private val onFrame: (ByteArray) -> Unit,
    private val onStateChanged: (String) -> Unit
) {

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var handlerThread: HandlerThread? = null
    private var handler: Handler? = null
    private val running = AtomicBoolean(false)
    private var lastFrameMs = 0L
    private val minFrameIntervalMs = 33L // ~30 fps cap

    @SuppressLint("WrongConstant")
    fun start() {
        if (!running.compareAndSet(false, true)) return

        val thread = HandlerThread("MjpegCaptureThread").apply { start() }
        handlerThread = thread
        val bgHandler = Handler(thread.looper)
        handler = bgHandler

        val mpm = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = mpm.getMediaProjection(resultCode, resultData)
        mediaProjection = projection

        projection.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                onStateChanged("Cattura MJPEG interrotta")
                stop()
            }
        }, bgHandler)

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

        virtualDisplay = projection.createVirtualDisplay(
            "ScreenCastMjpeg",
            width,
            height,
            densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            bgHandler
        )
        onStateChanged("Connesso (MJPEG Compatibile)")
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return

        try {
            virtualDisplay?.release()
        } catch (_: Exception) {}
        virtualDisplay = null

        try {
            imageReader?.close()
        } catch (_: Exception) {}
        imageReader = null

        try {
            mediaProjection?.stop()
        } catch (_: Exception) {}
        mediaProjection = null

        try {
            handlerThread?.quitSafely()
        } catch (_: Exception) {}
        handlerThread = null
        handler = null
    }
}
