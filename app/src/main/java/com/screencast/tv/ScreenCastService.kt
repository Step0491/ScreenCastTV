package com.screencast.tv

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import org.java_websocket.WebSocket

class ScreenCastService : Service() {

    companion object {
        const val ACTION_START = "com.screencast.tv.START"
        const val ACTION_STOP = "com.screencast.tv.STOP"
        const val ACTION_STATUS_BROADCAST = "com.screencast.tv.STATUS"

        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val EXTRA_WIDTH = "width"
        const val EXTRA_HEIGHT = "height"
        const val EXTRA_DENSITY = "density"
        const val EXTRA_FPS = "fps"
        const val EXTRA_BITRATE = "bitrate"
        const val EXTRA_MODE = "mode" // "auto", "h264", "mjpeg"
        const val EXTRA_STATUS_TEXT = "status_text"
        const val EXTRA_IS_RUNNING = "is_running"

        private const val CHANNEL_ID = "screencast_tv_channel"
        private const val NOTIFICATION_ID = 1001
    }

    private var webServer: CastWebServer? = null
    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var h264Caster: H264Caster? = null
    private var mjpegCaster: MjpegCaster? = null

    private var targetWidth: Int = 1920
    private var targetHeight: Int = 1080
    private var densityDpi: Int = 320
    private var targetFps: Int = 60
    private var targetBitrate: Int = 10_000_000
    private var preferredMode: String = "auto"
    private var activeEngine: String? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopCasting()
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_START -> {
                startForegroundNotification()
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
                @Suppress("DEPRECATION")
                val resultData: Intent? = intent.getParcelableExtra(EXTRA_RESULT_DATA)
                targetWidth = intent.getIntExtra(EXTRA_WIDTH, 1920)
                targetHeight = intent.getIntExtra(EXTRA_HEIGHT, 1080)
                densityDpi = intent.getIntExtra(EXTRA_DENSITY, 320)
                targetFps = intent.getIntExtra(EXTRA_FPS, 60)
                targetBitrate = intent.getIntExtra(EXTRA_BITRATE, 10_000_000)
                preferredMode = intent.getStringExtra(EXTRA_MODE) ?: "auto"

                if (resultData == null) {
                    emitStatus("Errore permessi cattura schermo", false)
                    stopSelf()
                    return START_NOT_STICKY
                }

                startProjectionAndServer(resultCode, resultData)
            }
        }
        return START_NOT_STICKY
    }

    private fun startForegroundNotification() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Trasmissione Schermo TV",
                NotificationManager.IMPORTANCE_LOW
            )
            manager.createNotificationChannel(channel)
        }

        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, ScreenCastService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE
        )

        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("ScreenCast TV attivo")
            .setContentText("Apri http://${NetworkUtils.getLocalIpAddress()}:8080 sulla TV")
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentIntent(openAppIntent)
            .addAction(android.R.drawable.ic_media_pause, "Ferma", stopIntent)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun startProjectionAndServer(resultCode: Int, resultData: Intent) {
        stopCasting()

        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = mpm.getMediaProjection(resultCode, resultData)
        mediaProjection = projection

        projection.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                emitStatus("Cattura schermo interrotta dal sistema", false)
                stopCasting()
                stopSelf()
            }
        }, mainHandler)

        val initialEngine = if (preferredMode == "mjpeg") "mjpeg" else "h264"
        val initialSurface = prepareEngine(initialEngine)
        if (initialSurface == null) {
            emitStatus("Impossibile avviare il codificatore video", false)
            stopCasting()
            stopSelf()
            return
        }

        virtualDisplay = projection.createVirtualDisplay(
            "ScreenCastTVDisplay",
            targetWidth,
            targetHeight,
            densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            initialSurface,
            null,
            mainHandler
        )

        val server = CastWebServer(
            context = applicationContext,
            httpPort = 8080,
            wsPort = 8081,
            listener = object : CastWebServer.Listener {
                override fun onH264ClientReady(client: WebSocket) {
                    if (preferredMode == "mjpeg") {
                        client.send("""{"type":"force_mjpeg"}""")
                        return
                    }
                    switchEngine("h264")
                    val caster = h264Caster
                    val initSeg = caster?.currentInitSegment
                    if (caster != null && initSeg != null) {
                        webServer?.sendH264InitToClient(client, caster.currentCodecString, initSeg)
                    }
                    caster?.requestSyncFrame()
                    emitStatus("TV connessa in H.264 FHD (${targetWidth}x${targetHeight})", true)
                }

                override fun onMjpegClientConnected() {
                    switchEngine("mjpeg")
                    emitStatus("TV connessa in MJPEG (${targetWidth}x${targetHeight})", true)
                }

                override fun onClientDisconnected(remainingH264: Int, remainingMjpeg: Int) {
                    if (remainingH264 == 0 && remainingMjpeg == 0) {
                        emitStatus(
                            "In attesa della TV su http://${NetworkUtils.getLocalIpAddress()}:8080",
                            true
                        )
                    }
                }
            }
        )
        webServer = server
        server.start()
        emitStatus("Server attivo. Apri http://${NetworkUtils.getLocalIpAddress()}:8080 sulla TV", true)
    }

    @Synchronized
    private fun switchEngine(engine: String) {
        if (activeEngine == engine) return
        val newSurface = prepareEngine(engine) ?: return
        virtualDisplay?.surface = newSurface
    }

    private fun prepareEngine(engine: String): android.view.Surface? {
        return if (engine == "mjpeg") {
            h264Caster?.stop()
            h264Caster = null
            val mjpeg = MjpegCaster(
                width = targetWidth,
                height = targetHeight,
                onFrame = { jpegBytes -> webServer?.pushMjpegFrame(jpegBytes) }
            )
            val surface = mjpeg.start()
            mjpegCaster = mjpeg
            activeEngine = "mjpeg"
            surface
        } else {
            mjpegCaster?.stop()
            mjpegCaster = null
            val h264 = H264Caster(
                width = targetWidth,
                height = targetHeight,
                fps = targetFps,
                bitrateBps = targetBitrate,
                onInitSegment = { codec, initBytes ->
                    webServer?.broadcastH264Init(codec, initBytes)
                },
                onMediaSegment = { segmentBytes, isKey ->
                    webServer?.broadcastH264Segment(segmentBytes, isKey)
                },
                onError = { msg ->
                    emitStatus(msg, true)
                    switchEngine("mjpeg")
                }
            )
            val surface = h264.start()
            if (surface != null) {
                h264Caster = h264
                activeEngine = "h264"
            }
            surface
        }
    }

    @Synchronized
    private fun stopCasting() {
        webServer?.stop()
        webServer = null

        h264Caster?.stop()
        h264Caster = null

        mjpegCaster?.stop()
        mjpegCaster = null

        activeEngine = null

        try {
            virtualDisplay?.release()
        } catch (_: Exception) {}
        virtualDisplay = null

        try {
            mediaProjection?.stop()
        } catch (_: Exception) {}
        mediaProjection = null

        emitStatus("Trasmissione fermata", false)
    }

    private fun emitStatus(text: String, running: Boolean) {
        val intent = Intent(ACTION_STATUS_BROADCAST).apply {
            setPackage(packageName)
            putExtra(EXTRA_STATUS_TEXT, text)
            putExtra(EXTRA_IS_RUNNING, running)
        }
        sendBroadcast(intent)
    }

    override fun onDestroy() {
        stopCasting()
        super.onDestroy()
    }
}
