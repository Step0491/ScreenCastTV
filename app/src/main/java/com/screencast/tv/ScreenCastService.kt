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
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.Display
import android.view.Surface
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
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
        const val EXTRA_HTTP_PORT = "http_port"
        const val EXTRA_DISPLAY_IP = "display_ip"
        const val EXTRA_UDP_TARGET = "udp_target" // optional "ip:port" for UDP direct
        const val EXTRA_RELAY_URL = "relay_url"
        const val EXTRA_ROOM_CODE = "room_code"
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
    private var audioCaster: AudioCaster? = null
    private var udpStreamer: UdpStreamer? = null
    private var relayClient: RelayClient? = null
    private var displayManager: DisplayManager? = null

    private var shortSide: Int = 1080
    private var longSide: Int = 1920
    private var currentWidth: Int = 1080
    private var currentHeight: Int = 1920
    private var lastIsLandscape: Boolean = false

    private var densityDpi: Int = 320
    private var targetFps: Int = 60
    private var targetBitrate: Int = 5_500_000
    private var preferredMode: String = "auto"
    private var httpPort: Int = 8080
    private var displayIp: String = "192.168.43.1"
    private var udpTarget: String = ""
    private var relayUrl: String = ""
    private var roomCode: String = ""
    private var activeEngine: String? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            if (displayId != Display.DEFAULT_DISPLAY) return
            val isLandscape = isDeviceLandscape()
            if (isLandscape != lastIsLandscape) {
                lastIsLandscape = isLandscape
                applyOrientationChange(isLandscape)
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
                udpTarget = intent.getStringExtra(EXTRA_UDP_TARGET)?.trim().orEmpty()
                relayUrl = intent.getStringExtra(EXTRA_RELAY_URL)?.trim().orEmpty()
                roomCode = intent.getStringExtra(EXTRA_ROOM_CODE)?.trim().orEmpty()
                startForegroundNotification()
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
                @Suppress("DEPRECATION")
                val resultData: Intent? = intent.getParcelableExtra(EXTRA_RESULT_DATA)
                val reqW = intent.getIntExtra(EXTRA_WIDTH, 1080)
                val reqH = intent.getIntExtra(EXTRA_HEIGHT, 1920)
                shortSide = minOf(reqW, reqH)
                longSide = maxOf(reqW, reqH)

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

    @Synchronized
    private fun applyOrientationChange(isLandscape: Boolean) {
        val vd = virtualDisplay ?: return
        val engine = activeEngine ?: return

        updateDimensionsForOrientation(isLandscape)
        val oldH264 = h264Caster
        val oldMjpeg = mjpegCaster
        val newSurface = createEngineSurface(engine) ?: return
        try {
            vd.resize(currentWidth, currentHeight, densityDpi)
            vd.surface = newSurface
        } catch (_: Exception) {
            return
        }
        if (oldH264 !== h264Caster) oldH264?.stop()
        if (oldMjpeg !== mjpegCaster) oldMjpeg?.stop()

        val orientLabel = if (isLandscape) "Orizzontale" else "Verticale"
        emitStatus("Orientamento $orientLabel (${currentWidth}x${currentHeight})", true)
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
            .setContentText("Apri http://$displayIp:$httpPort sulla TV")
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

        val dm = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        displayManager = dm
        lastIsLandscape = isDeviceLandscape()
        updateDimensionsForOrientation(lastIsLandscape)
        dm.registerDisplayListener(displayListener, mainHandler)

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
        val initialSurface = createEngineSurface(initialEngine)
        if (initialSurface == null) {
            emitStatus("Impossibile avviare il codificatore video", false)
            stopCasting()
            stopSelf()
            return
        }

        virtualDisplay = projection.createVirtualDisplay(
            "ScreenCastTVDisplay",
            currentWidth,
            currentHeight,
            densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            initialSurface,
            null,
            mainHandler
        )

        val server = CastWebServer(
            context = applicationContext,
            httpPort = httpPort,
            wsPort = httpPort + 1,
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
                    emitStatus("TV connessa in H.264 FHD (${currentWidth}x${currentHeight})", true)
                }

                override fun onMjpegClientConnected() {
                    switchEngine("mjpeg")
                    emitStatus("TV connessa in MJPEG (${currentWidth}x${currentHeight})", true)
                }

                override fun onClientDisconnected(remainingH264: Int, remainingMjpeg: Int) {
                    if (remainingH264 == 0 && remainingMjpeg == 0) {
                        emitStatus("In attesa della TV su http://$displayIp:$httpPort", true)
                    }
                }

                override fun onVideoCongestionDetected() {
                    h264Caster?.requestSyncFrame()
                }
            }
        )
        webServer = server
        server.start()

        if (udpTarget.isNotEmpty()) {
            val parts = udpTarget.split(":")
            val host = parts.getOrNull(0)?.trim().orEmpty()
            val port = parts.getOrNull(1)?.trim()?.toIntOrNull() ?: 5000
            if (host.isNotEmpty() && port in 1024..65535) {
                udpStreamer = UdpStreamer(host, port).apply { start() }
            }
        }

        if (relayUrl.isNotEmpty() && roomCode.isNotEmpty()) {
            relayClient = RelayClient(
                relayBaseUrl = relayUrl,
                roomCode = roomCode,
                onConnected = {
                    val caster = h264Caster
                    val initSeg = caster?.currentInitSegment
                    if (caster != null && initSeg != null) {
                        relayClient?.sendH264Init(caster.currentCodecString, initSeg)
                    }
                    caster?.requestSyncFrame()
                    val viewerUrl = RelayClient.buildViewerUrl(relayUrl, roomCode)
                    emitStatus("Online attivo: $viewerUrl", true)
                },
                onNeedKeyframe = {
                    h264Caster?.requestSyncFrame()
                },
                onSwitchMjpegRequested = {
                    switchEngine("mjpeg")
                },
                onStatusMessage = { msg ->
                    emitStatus(msg, true)
                }
            ).apply { start() }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            audioCaster = AudioCaster(projection) { audioBytes ->
                webServer?.broadcastAudioPcm(audioBytes)
                relayClient?.sendAudioChunk(audioBytes)
            }.also { it.start() }
        }

        emitStatus("Server attivo (Video+Audio). Apri http://$displayIp:$httpPort sulla TV", true)
    }

    @Synchronized
    private fun switchEngine(engine: String) {
        if (activeEngine == engine) return
        val oldH264 = h264Caster
        val oldMjpeg = mjpegCaster
        val newSurface = createEngineSurface(engine) ?: return
        try {
            virtualDisplay?.surface = newSurface
        } catch (_: Exception) {}
        if (oldH264 !== h264Caster) oldH264?.stop()
        if (oldMjpeg !== mjpegCaster) oldMjpeg?.stop()
    }

    private fun createEngineSurface(engine: String): Surface? {
        return if (engine == "mjpeg") {
            val mjpeg = MjpegCaster(
                width = currentWidth,
                height = currentHeight,
                onFrame = { jpegBytes ->
                    webServer?.pushMjpegFrame(jpegBytes)
                    relayClient?.sendJpegFrame(jpegBytes)
                }
            )
            val surface = mjpeg.start()
            mjpegCaster = mjpeg
            h264Caster = null
            activeEngine = "mjpeg"
            surface
        } else {
            val h264 = H264Caster(
                width = currentWidth,
                height = currentHeight,
                fps = targetFps,
                bitrateBps = targetBitrate,
                onInitSegment = { codec, initBytes ->
                    webServer?.broadcastH264Init(codec, initBytes)
                    relayClient?.sendH264Init(codec, initBytes)
                },
                onMediaSegment = { segmentBytes, isKey ->
                    webServer?.broadcastH264Segment(segmentBytes, isKey)
                    relayClient?.sendH264Segment(segmentBytes, isKey)
                },
                onRawAnnexB = { rawBytes ->
                    udpStreamer?.sendRawAnnexB(rawBytes)
                },
                onError = { msg ->
                    emitStatus(msg, true)
                    switchEngine("mjpeg")
                }
            )
            val surface = h264.start()
            if (surface != null) {
                h264Caster = h264
                mjpegCaster = null
                activeEngine = "h264"
            }
            surface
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

        audioCaster?.stop()
        audioCaster = null

        udpStreamer?.stop()
        udpStreamer = null

        relayClient?.stop()
        relayClient = null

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
