package com.screencast.tv

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.view.Surface
import org.webrtc.CapturerObserver
import org.webrtc.SurfaceTextureHelper
import org.webrtc.ThreadUtils
import org.webrtc.VideoCapturer
import org.webrtc.VideoFrame
import org.webrtc.VideoSink

/**
 * Android 14-safe ScreenCapturer that resizes the existing VirtualDisplay in-place
 * via virtualDisplay.resize() instead of releasing and recreating it (which crashes on API 34+).
 */
class SafeScreenCapturer(
    private val mediaProjectionPermissionResultData: Intent,
    private val mediaProjectionCallback: MediaProjection.Callback
) : VideoCapturer, VideoSink {

    private var surfaceTextureHelper: SurfaceTextureHelper? = null
    private var capturerObserver: CapturerObserver? = null
    private var mediaProjectionManager: MediaProjectionManager? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var surface: Surface? = null

    var mediaProjection: MediaProjection? = null
        private set

    private var width: Int = 720
    private var height: Int = 1280
    private var isDisposed: Boolean = false

    @Synchronized
    override fun initialize(
        surfaceTextureHelper: SurfaceTextureHelper,
        applicationContext: Context,
        capturerObserver: CapturerObserver
    ) {
        if (isDisposed) throw RuntimeException("capturer is disposed.")
        this.surfaceTextureHelper = surfaceTextureHelper
        this.capturerObserver = capturerObserver
        this.mediaProjectionManager =
            applicationContext.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
    }

    @Synchronized
    override fun startCapture(width: Int, height: Int, framerate: Int) {
        if (isDisposed) throw RuntimeException("capturer is disposed.")
        this.width = width
        this.height = height

        val mpm = mediaProjectionManager ?: return
        val sth = surfaceTextureHelper ?: return

        val projection = mpm.getMediaProjection(Activity.RESULT_OK, mediaProjectionPermissionResultData)
        mediaProjection = projection
        projection.registerCallback(mediaProjectionCallback, sth.handler)

        sth.setTextureSize(width, height)
        val surf = Surface(sth.surfaceTexture)
        surface = surf

        virtualDisplay = projection.createVirtualDisplay(
            "WebRTC_SafeScreenCapture",
            width,
            height,
            400,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            surf,
            null,
            sth.handler
        )

        capturerObserver?.onCapturerStarted(true)
        sth.startListening(this)
    }

    @Synchronized
    override fun changeCaptureFormat(width: Int, height: Int, framerate: Int) {
        if (isDisposed) return
        this.width = width
        this.height = height
        val vd = virtualDisplay ?: return
        val sth = surfaceTextureHelper ?: return

        ThreadUtils.invokeAtFrontUninterruptibly(sth.handler) {
            try {
                sth.setTextureSize(width, height)
                vd.resize(width, height, 400)
            } catch (_: Exception) {}
        }
    }

    @Synchronized
    override fun stopCapture() {
        if (isDisposed) return
        val sth = surfaceTextureHelper ?: return
        ThreadUtils.invokeAtFrontUninterruptibly(sth.handler) {
            sth.stopListening()
            capturerObserver?.onCapturerStopped()

            try {
                virtualDisplay?.release()
            } catch (_: Exception) {}
            virtualDisplay = null

            try {
                surface?.release()
            } catch (_: Exception) {}
            surface = null

            try {
                mediaProjection?.unregisterCallback(mediaProjectionCallback)
                mediaProjection?.stop()
            } catch (_: Exception) {}
            mediaProjection = null
        }
    }

    @Synchronized
    override fun dispose() {
        isDisposed = true
    }

    override fun onFrame(frame: VideoFrame) {
        capturerObserver?.onFrameCaptured(frame)
    }

    override fun isScreencast(): Boolean = true
}
