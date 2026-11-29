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
import android.text.Editable
import android.text.TextWatcher
import android.util.DisplayMetrics
import android.view.View
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.screencast.tv.databinding.ActivityMainBinding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var isCasting = false
    private var updatingPreset = false
    private val uiScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var pendingUpdateInfo: AppUpdater.UpdateInfo? = null
    private var pendingInstallApk: File? = null
    private var availableIps: List<NetworkUtils.InterfaceIp> = emptyList()

    private val permissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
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

        binding.tvVersion.text =
            "Versione: ${BuildConfig.VERSION_NAME} (build ${BuildConfig.VERSION_CODE})"

        setupAddressEditors()
        setupPresetSelectors()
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

        binding.btnUpdate.setOnClickListener {
            val readyUpdate = pendingUpdateInfo
            if (readyUpdate != null && readyUpdate.isUpdateAvailable) {
                startUpdateDownload(readyUpdate)
            } else {
                checkForUpdates()
            }
        }
    }

    private fun setupAddressEditors() {
        val watcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                updateUrlPreview()
            }
        }
        binding.etManualPort.addTextChangedListener(watcher)
        binding.spinnerIp.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                updateUrlPreview()
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
    }

    private fun setupPresetSelectors() {
        binding.rgPreset.setOnCheckedChangeListener { _, checkedId ->
            if (updatingPreset) return@setOnCheckedChangeListener
            updatingPreset = true
            when (checkedId) {
                R.id.rbPresetFps -> {
                    binding.rbHd.isChecked = true
                    binding.cbHighFps.isChecked = true
                    binding.rbAuto.isChecked = true
                }
                R.id.rbPresetFilm -> {
                    binding.rbFhd.isChecked = true
                    binding.cbHighFps.isChecked = false
                    binding.rbAuto.isChecked = true
                }
            }
            updatingPreset = false
        }

        val markCustom = {
            if (!updatingPreset) {
                updatingPreset = true
                binding.rbPresetCustom.isChecked = true
                updatingPreset = false
            }
        }
        binding.rgQuality.setOnCheckedChangeListener { _, _ -> markCustom() }
        binding.rgMode.setOnCheckedChangeListener { _, _ -> markCustom() }
        binding.cbHighFps.setOnCheckedChangeListener { _, _ -> markCustom() }
    }

    private fun getSelectedIp(): String {
        val idx = binding.spinnerIp.selectedItemPosition
        return availableIps.getOrNull(idx)?.ip ?: NetworkUtils.getLocalIpAddress()
    }

    private fun getSelectedPort(): Int {
        return binding.etManualPort.text?.toString()?.trim()?.toIntOrNull()
            ?.coerceIn(1024, 65534) ?: 8080
    }

    private fun updateUrlPreview() {
        val ip = getSelectedIp()
        val port = getSelectedPort()
        binding.tvUrl.text = "http://$ip:$port"
    }

    override fun onResume() {
        super.onResume()
        val pendingFile = pendingInstallApk
        if (pendingFile != null && pendingFile.exists()) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O ||
                packageManager.canRequestPackageInstalls()
            ) {
                pendingInstallApk = null
                AppUpdater.installApk(this, pendingFile)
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

    override fun onDestroy() {
        uiScope.cancel()
        super.onDestroy()
    }

    private fun checkForUpdates() {
        binding.btnUpdate.isEnabled = false
        binding.progressBarUpdate.visibility = View.VISIBLE
        binding.progressBarUpdate.isIndeterminate = true
        binding.tvUpdateStatus.text = "Controllo build su GitHub..."

        uiScope.launch {
            val result = AppUpdater.checkForUpdate()
            binding.progressBarUpdate.isIndeterminate = false
            binding.btnUpdate.isEnabled = true

            result.onSuccess { info ->
                if (info.isUpdateAvailable) {
                    pendingUpdateInfo = info
                    binding.progressBarUpdate.progress = 0
                    binding.btnUpdate.text =
                        "Scarica e Aggiorna (build ${info.buildNumber})"
                    binding.tvUpdateStatus.text =
                        "Nuova versione disponibile: ${info.versionName} (attuale build ${BuildConfig.VERSION_CODE})"
                } else {
                    pendingUpdateInfo = null
                    binding.progressBarUpdate.visibility = View.GONE
                    binding.btnUpdate.text = "Verifica Aggiornamenti"
                    binding.tvUpdateStatus.text =
                        "App già aggiornata (build ${BuildConfig.VERSION_CODE} >= remota ${info.buildNumber})"
                }
            }.onFailure { err ->
                binding.progressBarUpdate.visibility = View.GONE
                binding.tvUpdateStatus.text = "Errore controllo: ${err.message}"
            }
        }
    }

    private fun startUpdateDownload(info: AppUpdater.UpdateInfo) {
        if (info.buildNumber <= BuildConfig.VERSION_CODE) {
            binding.tvUpdateStatus.text = "Build remota non superiore a quella installata"
            return
        }

        binding.btnUpdate.isEnabled = false
        binding.progressBarUpdate.visibility = View.VISIBLE
        binding.progressBarUpdate.isIndeterminate = false
        binding.progressBarUpdate.progress = 0
        binding.tvUpdateStatus.text = "Download aggiornamento: 0%"

        uiScope.launch {
            val downloadResult = AppUpdater.downloadApk(
                context = applicationContext,
                apkUrl = info.apkUrl,
                onProgress = { pct ->
                    binding.progressBarUpdate.progress = pct
                    binding.tvUpdateStatus.text = "Download aggiornamento: $pct%"
                }
            )

            binding.btnUpdate.isEnabled = true
            downloadResult.onSuccess { apkFile ->
                pendingUpdateInfo = null
                binding.btnUpdate.text = "Verifica Aggiornamenti"
                val started = AppUpdater.installApk(this@MainActivity, apkFile)
                if (started) {
                    binding.tvUpdateStatus.text =
                        "Installer avviato per build ${info.buildNumber}"
                } else {
                    pendingInstallApk = apkFile
                    binding.tvUpdateStatus.text =
                        "Consenti 'Installa app sconosciute', poi torna qui"
                }
            }.onFailure { err ->
                binding.tvUpdateStatus.text = "Errore download: ${err.message}"
            }
        }
    }

    private fun refreshIpAddress() {
        availableIps = NetworkUtils.getAvailableIpAddresses()
        val labels = if (availableIps.isNotEmpty()) {
            availableIps.map { it.displayLabel() }
        } else {
            listOf("192.168.43.1 (Default)")
        }
        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, labels).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        binding.spinnerIp.adapter = adapter
        updateUrlPreview()
    }

    private fun checkPermissionsAndStart() {
        val needed = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (needed.isNotEmpty()) {
            permissionsLauncher.launch(needed.toTypedArray())
            return
        }
        requestScreenCapture()
    }

    private fun requestScreenCapture() {
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        screenCaptureLauncher.launch(mpm.createScreenCaptureIntent())
    }

    private fun startCastService(resultCode: Int, data: Intent) {
        val selectedIp = getSelectedIp()
        val selectedPort = getSelectedPort()
        updateUrlPreview()

        val (nativeW, nativeH, density) = getScreenMetrics()
        val (targetW, targetH, bitrate) = when (binding.rgQuality.checkedRadioButtonId) {
            R.id.rbNative -> Triple(even(nativeW), even(nativeH), 8_000_000)
            R.id.rbHd -> scaleToMaxSide(nativeW, nativeH, 1280, 3_500_000)
            else -> scaleToMaxSide(nativeW, nativeH, 1920, 5_500_000)
        }

        val mode = when (binding.rgMode.checkedRadioButtonId) {
            R.id.rbH264 -> "h264"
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
            putExtra(ScreenCastService.EXTRA_HTTP_PORT, selectedPort)
            putExtra(ScreenCastService.EXTRA_DISPLAY_IP, selectedIp)
            putExtra(
                ScreenCastService.EXTRA_UDP_TARGET,
                binding.etUdpTarget.text?.toString()?.trim().orEmpty()
            )
        }
        ContextCompat.startForegroundService(this, intent)
        isCasting = true
        updateUiState("Avvio trasmissione ${targetW}x${targetH} @ ${fps}fps su :$selectedPort...")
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
        binding.rgPreset.isEnabled = !isCasting
        binding.rgQuality.isEnabled = !isCasting
        binding.rgMode.isEnabled = !isCasting
        binding.cbHighFps.isEnabled = !isCasting
        binding.spinnerIp.isEnabled = !isCasting
        binding.etManualPort.isEnabled = !isCasting
        binding.etUdpTarget.isEnabled = !isCasting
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
