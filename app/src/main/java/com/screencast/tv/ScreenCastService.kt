package com.screencast.tv

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.Display
import android.view.Surface
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import org.json.JSONObject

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
        const val EXTRA_MODE = "mode"
        const val EXTRA_HTTP_PORT = "http_port"
        const val EXTRA_DISPLAY_IP = "display_ip"
        const val EXTRA_RELAY_URL = "relay_url"
        const val EXTRA_ROOM_CODE = "room_code"
        const val EXTRA_STATUS_TEXT = "status_text"
        const val EXTRA_IS_RUNNING = "is_running"

        private const val CHANNEL_ID = "screencast_tv_channel"
        private const val NOTIFICATION_ID = 1001
    }

    private var webServer: CastWebServer? = null
    private var relayClient: RelayClient? = null
    private var webRtcCaster: WebRtcCaster? = null
    private var displayManager: DisplayManager? = null

    private var shortSide: Int = 720
    private var longSide: Int = 1280
    private var currentWidth: Int = 720
    private var currentHeight: Int = 1280
    private var lastIsLandscape: Boolean = false

    private var targetFps: Int = 60
    private var targetBitrate: Int = 4_000_000
    private var httpPort: Int = 8080
    private var displayIp: String = "192.168.43.1"
    private var relayUrl: String = ""
    private var roomCode: String = ""
    private val mainHandler = Handler(Looper.getMainLooper())

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            if (displayId != Display.DEFAULT_DISPLAY) return
            val isLandscape = isDeviceLandscape()
            if (isLandscape != lastIsLandscape) {
                lastIsLandscape = isLandscape
                updateDimensionsForOrientation(isLandscape)
                webRtcCaster?.changeOrientation(currentWidth, currentHeight)
                val orientLabel = if (isLandscape) "Orizzontale" else "Verticale"
                emitStatus("Orientamento $orientLabel (${currentWidth}x${currentHeight})", true)
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopCasting()
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_START -> {
                httpPort = intent.getIntExtra(EXTRA_HTTP_PORT, 8080).coerceIn(1024, 65534)
                displayIp = intent.getStringExtra(EXTRA_DISPLAY_IP)
                    ?.takeIf { it.isNotBlank() }
                    ?: NetworkUtils.getLocalIpAddress()
                relayUrl = intent.getStringExtra(EXTRA_RELAY_URL)?.trim().orEmpty()
                roomCode = intent.getStringExtra(EXTRA_ROOM_CODE)?.trim().orEmpty()

                val reqW = intent.getIntExtra(EXTRA_WIDTH, 720)
                val reqH = intent.getIntExtra(EXTRA_HEIGHT, 1280)
                shortSide = minOf(reqW, reqH)
                longSide = maxOf(reqW, reqH)
                targetFps = intent.getIntExtra(EXTRA_FPS, 60)
                targetBitrate = intent.getIntExtra(EXTRA_BITRATE, 4_000_000)

                @Suppress("DEPRECATION")
                val resultData: Intent? = intent.getParcelableExtra(EXTRA_RESULT_DATA)

                startForegroundNotification()
                if (resultData == null) {
                    emitStatus("Errore permessi cattura schermo", false)
                    stopSelf()
                    return START_NOT_STICKY
                }

                startWebRtcAndSignaling(resultData)
            }
        }
        return START_NOT_STICKY
    }

    private fun isDeviceLandscape(): Boolean {
        val dm = displayManager ?: (getSystemService(Context.DISPLAY_SERVICE) as DisplayManager)
        val display = dm.getDisplay(Display.DEFAULT_DISPLAY) ?: return false
        return display.rotation == Surface.ROTATION_90 || display.rotation == Surface.ROTATION_270
    }

    private fun updateDimensionsForOrientation(isLandscape: Boolean) {
        if (isLandscape) {
            currentWidth = longSide
            currentHeight = shortSide
        } else {
            currentWidth = shortSide
            currentHeight = longSide
        }
    }

    private fun startForegroundNotification() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Trasmissione Schermo WebRTC",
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

        val contentText = if (relayUrl.isNotEmpty() && roomCode.isNotEmpty()) {
            "Online: ${RelayClient.buildViewerUrl(relayUrl, roomCode)}"
        } else {
            "Apri http://$displayIp:$httpPort sul ricevitore"
        }

        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("ScreenCast WebRTC attivo")
            .setContentText(contentText)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentIntent(openAppIntent)
            .addAction(android.R.drawable.ic_media_pause, "Ferma", stopIntent)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val hasMic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
            val fgsType = if (hasMic) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            }
            startForeground(NOTIFICATION_ID, notification, fgsType)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun startWebRtcAndSignaling(resultData: Intent) {
        stopCasting()

        val dm = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        displayManager = dm
        lastIsLandscape = isDeviceLandscape()
        updateDimensionsForOrientation(lastIsLandscape)
        dm.registerDisplayListener(displayListener, mainHandler)

        val sendSignaling: (JSONObject) -> Unit = { json ->
            webServer?.sendSignalingMessage(json)
            relayClient?.sendSignalingMessage(json)
        }

        val caster = WebRtcCaster(
            context = applicationContext,
            resultData = resultData,
            width = currentWidth,
            height = currentHeight,
            fps = targetFps,
            bitrateBps = targetBitrate,
            isGamesMode = targetFps >= 50,
            sendSignaling = sendSignaling,
            onStateChanged = { msg -> emitStatus(msg, true) },
            onProjectionStopped = {
                stopCasting()
                stopSelf()
            }
        )
        webRtcCaster = caster

        val hasAudioPerm = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        caster.start(enableInternalAudio = hasAudioPerm)

        val server = CastWebServer(
            context = applicationContext,
            httpPort = httpPort,
            wsPort = httpPort + 1,
            listener = object : CastWebServer.Listener {
                override fun onPeerReady() {
                    webRtcCaster?.createOfferForPeer()
                }

                override fun onWebRtcAnswer(sdp: String) {
                    webRtcCaster?.setRemoteAnswer(sdp)
                }

                override fun onWebRtcCandidate(sdpMid: String?, sdpMLineIndex: Int, candidate: String) {
                    webRtcCaster?.addRemoteCandidate(sdpMid, sdpMLineIndex, candidate)
                }

                override fun onPeerDisconnected() {
                    emitStatus("In attesa di connessione su http://$displayIp:$httpPort", true)
                }
            }
        )
        webServer = server
        server.start()

        if (relayUrl.isNotEmpty() && roomCode.isNotEmpty()) {
            relayClient = RelayClient(
                relayBaseUrl = relayUrl,
                roomCode = roomCode,
                onConnected = {
                    val viewerUrl = RelayClient.buildViewerUrl(relayUrl, roomCode)
                    emitStatus("Signaling Online pronto: $viewerUrl", true)
                },
                onPeerReady = {
                    webRtcCaster?.createOfferForPeer()
                },
                onWebRtcAnswer = { sdp ->
                    webRtcCaster?.setRemoteAnswer(sdp)
                },
                onWebRtcCandidate = { sdpMid, sdpMLineIndex, candidate ->
                    webRtcCaster?.addRemoteCandidate(sdpMid, sdpMLineIndex, candidate)
                },
                onStatusMessage = { msg -> emitStatus(msg, true) }
            ).apply { start() }
        } else {
            emitStatus("WebRTC pronto. Apri http://$displayIp:$httpPort sul ricevitore", true)
        }
    }

    @Synchronized
    private fun stopCasting() {
        try {
            displayManager?.unregisterDisplayListener(displayListener)
        } catch (_: Exception) {}
        displayManager = null

        webServer?.stop()
        webServer = null

        relayClient?.stop()
        relayClient = null

        webRtcCaster?.stop()
        webRtcCaster = null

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
