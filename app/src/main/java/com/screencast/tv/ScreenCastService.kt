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

class ScreenCastService : Service() {

    companion object {
        const val ACTION_START = "com.screencast.tv.START"
        const val ACTION_STOP = "com.screencast.tv.STOP"
        const val ACTION_STATUS_BROADCAST = "com.screencast.tv.STATUS"

        const val EXTRA_RESULT_DATA = "result_data"
        const val EXTRA_WIDTH = "width"
        const val EXTRA_HEIGHT = "height"
        const val EXTRA_FPS = "fps"
        const val EXTRA_BITRATE = "bitrate"
        const val EXTRA_IS_GAMES = "is_games"
        const val EXTRA_RELAY_URL = "relay_url"
        const val EXTRA_ROOM_CODE = "room_code"
        const val EXTRA_STATUS_TEXT = "status_text"
        const val EXTRA_IS_RUNNING = "is_running"

        private const val CHANNEL_ID = "screencast_online_channel"
        private const val NOTIFICATION_ID = 1001
    }

    private var relayClient: RelayClient? = null
    private var webRtcCaster: WebRtcCaster? = null
    private var displayManager: DisplayManager? = null

    private var shortSide: Int = 720
    private var longSide: Int = 1280
    private var currentWidth: Int = 720
    private var currentHeight: Int = 1280
    private var lastIsLandscape: Boolean = false

    private var targetFps: Int = 30
    private var targetBitrate: Int = 2_500_000
    private var isGamesMode: Boolean = true
    private var relayUrl: String = "https://screencasttv.onrender.com"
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
                relayUrl = intent.getStringExtra(EXTRA_RELAY_URL)
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
                    ?: "https://screencasttv.onrender.com"
                roomCode = intent.getStringExtra(EXTRA_ROOM_CODE)?.trim().orEmpty()

                val reqW = intent.getIntExtra(EXTRA_WIDTH, 720)
                val reqH = intent.getIntExtra(EXTRA_HEIGHT, 1280)
                shortSide = minOf(reqW, reqH)
                longSide = maxOf(reqW, reqH)
                targetFps = intent.getIntExtra(EXTRA_FPS, 30)
                targetBitrate = intent.getIntExtra(EXTRA_BITRATE, 2_500_000)
                isGamesMode = intent.getBooleanExtra(EXTRA_IS_GAMES, true)

                @Suppress("DEPRECATION")
                val resultData: Intent? = intent.getParcelableExtra(EXTRA_RESULT_DATA)

                startForegroundNotification()
                if (resultData == null || roomCode.isEmpty()) {
                    emitStatus("Errore avvio: permessi o codice stanza mancanti", false)
                    stopSelf()
                    return START_NOT_STICKY
                }

                startOnlineStream(resultData)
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
                "ScreenCast Online",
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

        val viewerUrl = RelayClient.buildViewerUrl(relayUrl, roomCode)
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("ScreenCast Online attivo (Stanza $roomCode)")
            .setContentText(viewerUrl)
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

    private fun startOnlineStream(resultData: Intent) {
        stopCasting()

        val dm = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        displayManager = dm
        lastIsLandscape = isDeviceLandscape()
        updateDimensionsForOrientation(lastIsLandscape)
        dm.registerDisplayListener(displayListener, mainHandler)

        val caster = WebRtcCaster(
            context = applicationContext,
            resultData = resultData,
            width = currentWidth,
            height = currentHeight,
            fps = targetFps,
            bitrateBps = targetBitrate,
            isGamesMode = isGamesMode,
            sendToPeer = { peerId, json ->
                relayClient?.sendToPeer(peerId, json)
            },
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

        relayClient = RelayClient(
            relayBaseUrl = relayUrl,
            roomCode = roomCode,
            onConnected = {
                val viewerUrl = RelayClient.buildViewerUrl(relayUrl, roomCode)
                emitStatus("Online pronto · Stanza $roomCode ($viewerUrl)", true)
            },
            onPeerJoined = { peerId ->
                webRtcCaster?.connectPeer(peerId)
            },
            onPeerLeft = { peerId ->
                webRtcCaster?.removePeer(peerId)
            },
            onWebRtcAnswer = { peerId, sdp ->
                webRtcCaster?.setRemoteAnswer(peerId, sdp)
            },
            onWebRtcCandidate = { peerId, sdpMid, sdpMLineIndex, candidate ->
                webRtcCaster?.addRemoteCandidate(peerId, sdpMid, sdpMLineIndex, candidate)
            },
            onStatusMessage = { msg -> emitStatus(msg, true) }
        ).apply { start() }
    }

    @Synchronized
    private fun stopCasting() {
        try {
            displayManager?.unregisterDisplayListener(displayListener)
        } catch (_: Exception) {}
        displayManager = null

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
