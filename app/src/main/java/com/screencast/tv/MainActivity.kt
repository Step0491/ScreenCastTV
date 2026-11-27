package com.screencast.tv

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.util.DisplayMetrics
import android.view.WindowManager
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.screencast.tv.databinding.ActivityMainBinding
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var isCasting = false

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        requestScreenCapture()
    }

    private val screenCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            startCastService(result.resultCode, result.data!!)
        } else {
            binding.tvStatus.text = "Permesso cattura schermo negato"
        }
    }

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != ScreenCastService.ACTION_STATUS_BROADCAST) return
            val status = intent.getStringExtra(ScreenCastService.EXTRA_STATUS_TEXT) ?: return
            val running = intent.getBooleanExtra(ScreenCastService.EXTRA_IS_RUNNING, false)
            isCasting = running
            updateUiState(status)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        refreshIpAddress()
        updateUiState("Pronto. Attiva Hotspot e connetti la TV.")

        binding.btnRefreshIp.setOnClickListener {
            refreshIpAddress()
        }

        binding.btnToggleCast.setOnClickListener {
            if (isCasting) {
                stopCastService()
            } else {
                checkPermissionsAndStart()
            }
        }
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    override fun onStart() {
        super.onStart()
        val filter = IntentFilter(ScreenCastService.ACTION_STATUS_BROADCAST)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(statusReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(statusReceiver, filter)
        }
    }

    override fun onStop() {
        super.onStop()
        try {
            unregisterReceiver(statusReceiver)
        } catch (_: Exception) {}
    }

    private fun refreshIpAddress() {
        val ip = NetworkUtils.getLocalIpAddress()
        binding.tvUrl.text = "http://$ip:8080"
    }

    private fun checkPermissionsAndStart() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            }
        }
        requestScreenCapture()
    }

    private fun requestScreenCapture() {
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        screenCaptureLauncher.launch(mpm.createScreenCaptureIntent())
    }

    private fun startCastService(resultCode: Int, data: Intent) {
        refreshIpAddress()
        val (nativeW, nativeH, density) = getScreenMetrics()
        val (targetW, targetH, bitrate) = when (binding.rgQuality.checkedRadioButtonId) {
            R.id.rbNative -> Triple(even(nativeW), even(nativeH), 14_000_000)
            R.id.rbHd -> scaleToMaxSide(nativeW, nativeH, 1280, 5_000_000)
            else -> scaleToMaxSide(nativeW, nativeH, 1920, 10_000_000) // FHD default
        }

        val mode = when (binding.rgMode.checkedRadioButtonId) {
            R.id.rbWebRtc -> "webrtc"
            R.id.rbMjpeg -> "mjpeg"
            else -> "auto"
        }

        val fps = if (binding.cbHighFps.isChecked) 60 else 30

        val intent = Intent(this, ScreenCastService::class.java).apply {
            action = ScreenCastService.ACTION_START
            putExtra(ScreenCastService.EXTRA_RESULT_CODE, resultCode)
            putExtra(ScreenCastService.EXTRA_RESULT_DATA, data)
            putExtra(ScreenCastService.EXTRA_WIDTH, targetW)
            putExtra(ScreenCastService.EXTRA_HEIGHT, targetH)
            putExtra(ScreenCastService.EXTRA_DENSITY, density)
            putExtra(ScreenCastService.EXTRA_FPS, fps)
            putExtra(ScreenCastService.EXTRA_BITRATE, bitrate)
            putExtra(ScreenCastService.EXTRA_MODE, mode)
        }
        ContextCompat.startForegroundService(this, intent)
        isCasting = true
        updateUiState("Avvio server ${targetW}x${targetH} @ ${fps}fps...")
    }

    private fun stopCastService() {
        val intent = Intent(this, ScreenCastService::class.java).apply {
            action = ScreenCastService.ACTION_STOP
        }
        startService(intent)
        isCasting = false
        updateUiState("Trasmissione fermata")
    }

    private fun updateUiState(status: String) {
        binding.tvStatus.text = status
        binding.btnToggleCast.text = if (isCasting) "Ferma Trasmissione" else "Avvia Trasmissione"
        binding.rgQuality.isEnabled = !isCasting
        binding.rgMode.isEnabled = !isCasting
        binding.cbHighFps.isEnabled = !isCasting
    }

    private fun getScreenMetrics(): Triple<Int, Int, Int> {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.currentWindowMetrics.bounds
            val density = resources.configuration.densityDpi
            Triple(bounds.width(), bounds.height(), density)
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            Triple(dm.widthPixels, dm.heightPixels, dm.densityDpi)
        }
    }

    private fun scaleToMaxSide(w: Int, h: Int, maxSide: Int, bitrate: Int): Triple<Int, Int, Int> {
        val currentMax = maxOf(w, h)
        if (currentMax <= maxSide) {
            return Triple(even(w), even(h), bitrate)
        }
        val ratio = maxSide.toDouble() / currentMax.toDouble()
        val newW = even((w * ratio).roundToInt())
        val newH = even((h * ratio).roundToInt())
        return Triple(newW, newH, bitrate)
    }

    private fun even(value: Int): Int = if (value % 2 == 0) value else value - 1
}
