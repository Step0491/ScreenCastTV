package com.screencast.tv

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat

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
        const val EXTRA_MODE = "mode" // "auto", "webrtc", "mjpeg"
        const val EXTRA_STATUS_TEXT = "status_text"
        const val EXTRA_IS_RUNNING = "is_running"

        private const val CHANNEL_ID = "screencast_tv_channel"
        private const val NOTIFICATION_ID = 1001
    }

    private var webServer: CastWebServer? = null
    private var webRtcCaster: WebRtcCaster? = null
    private var mjpegCaster: MjpegCaster? = null

    private var resultCode: Int = 0
    private var resultData: Intent? = null
    private var targetWidth: Int = 1920
    private var targetHeight: Int = 1080
    private var densityDpi: Int = 320
    private var targetFps: Int = 60
    private var targetBitrate: Int = 10_000_000
    private var preferredMode: String = "auto"
    private var activeEngine: String? = null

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
                resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
                @Suppress("DEPRECATION")
                resultData = intent.getParcelableExtra(EXTRA_RESULT_DATA)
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

                startServer()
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
            .setSmallIcon(android.R.drawable.ic_menu_share)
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

    private fun startServer() {
        stopServerOnly()
        val server = CastWebServer(
            context = applicationContext,
            httpPort = 8080,
            wsPort = 8081,
            listener = object : CastWebServer.Listener {
                override fun onClientHello(mode: String) {
                    val chosen = when (preferredMode) {
                        "mjpeg" -> "mjpeg"
                        "webrtc" -> "webrtc"
                        else -> mode
                    }
                    if (preferredMode == "mjpeg" && mode == "webrtc") {
                        webServer?.sendSignalingMessage(
                            org.json.JSONObject().put("type", "force_mjpeg")
                        )
                    }
                    startCaptureEngine(chosen)
                }

                override fun onWebRtcAnswer(sdp: String) {
                    webRtcCaster?.setRemoteAnswer(sdp)
                }

                override fun onWebRtcCandidate(sdpMid: String?, sdpMLineIndex: Int, candidate: String) {
                    webRtcCaster?.addRemoteCandidate(sdpMid, sdpMLineIndex, candidate)
                }

                override fun onClientDisconnected() {
                    emitStatus("In attesa della TV su http://${NetworkUtils.getLocalIpAddress()}:8080", true)
                }
            }
        )
        webServer = server
        server.start()
        emitStatus("Server pronto. Apri l'URL sul browser della TV", true)
    }

    @Synchronized
    private fun startCaptureEngine(engine: String) {
        if (activeEngine == engine) return
        val data = resultData ?: return

        // On Android 14+, MediaProjection token can only back one projection session at a time.
        if (activeEngine != null) {
            emitStatus("Riavvia la trasmissione per cambiare modalità", true)
            return
        }

        activeEngine = engine
        if (engine == "mjpeg") {
            val caster = MjpegCaster(
                context = applicationContext,
                resultCode = resultCode,
                resultData = data,
                width = targetWidth,
                height = targetHeight,
                densityDpi = densityDpi,
                onFrame = { bytes -> webServer?.pushMjpegFrame(bytes) },
                onStateChanged = { status -> emitStatus(status, true) }
            )
            mjpegCaster = caster
            caster.start()
        } else {
            val caster = WebRtcCaster(
                context = applicationContext,
                resultData = data,
                width = targetWidth,
                height = targetHeight,
                fps = targetFps,
                bitrateBps = targetBitrate,
                sendSignaling = { json -> webServer?.sendSignalingMessage(json) },
                onStateChanged = { status -> emitStatus(status, true) }
            )
            webRtcCaster = caster
            caster.start()
        }
    }

    private fun stopServerOnly() {
        webServer?.stop()
        webServer = null
    }

    private fun stopCasting() {
        webRtcCaster?.stop()
        webRtcCaster = null
        mjpegCaster?.stop()
        mjpegCaster = null
        activeEngine = null
        stopServerOnly()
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
