package com.screencast.tv

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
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
import androidx.appcompat.app.AlertDialog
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
        refreshIpAddress()
        updateUiState("Pronto. Connetti il dispositivo alla stessa rete e apri l'URL.")
        checkForUpdates(autoPrompt = true)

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
        binding.etRelayUrl.addTextChangedListener(watcher)
        binding.etRoomCode.addTextChangedListener(watcher)

        val prefs = getSharedPreferences("screencast_prefs", Context.MODE_PRIVATE)
        val savedRelay = prefs.getString("relay_url", "") ?: ""
        binding.etRelayUrl.setText(
            savedRelay.ifEmpty { "https://screencasttv.onrender.com" }
        )
        val savedRoom = prefs.getString("room_code", "") ?: ""
        binding.etRoomCode.setText(
            savedRoom.ifEmpty { (1000..9999).random().toString() }
        )

        binding.cbOnlineRelay.setOnCheckedChangeListener { _, isChecked ->
            binding.layoutRelayFields.visibility = if (isChecked) View.VISIBLE else View.GONE
            updateUrlPreview()
        }

        binding.spinnerIp.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                updateUrlPreview()
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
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
        if (binding.cbOnlineRelay.isChecked) {
            val relay = binding.etRelayUrl.text?.toString()?.trim().orEmpty()
            val room = binding.etRoomCode.text?.toString()?.trim().orEmpty()
            binding.tvUrl.text = if (relay.isNotEmpty() && room.isNotEmpty()) {
                RelayClient.buildViewerUrl(relay, room)
            } else {
                "Inserisci URL Relay e Codice Stanza"
            }
        } else {
            val ip = getSelectedIp()
            val port = getSelectedPort()
            binding.tvUrl.text = "http://$ip:$port"
        }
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

    private fun checkForUpdates(autoPrompt: Boolean = false) {
        if (!autoPrompt) {
            binding.btnUpdate.isEnabled = false
            binding.progressBarUpdate.visibility = View.VISIBLE
            binding.progressBarUpdate.isIndeterminate = true
            binding.tvUpdateStatus.text = "Controllo build su GitHub..."
        }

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
                    if (autoPrompt && !isFinishing && !isDestroyed) {
                        AlertDialog.Builder(this@MainActivity)
                            .setTitle("Aggiornamento Disponibile")
                            .setMessage(
                                "È disponibile ${info.versionName} (build ${info.buildNumber}).\nVuoi scaricare e installare ora?"
                            )
                            .setPositiveButton("Aggiorna Ora") { _, _ ->
                                startUpdateDownload(info)
                            }
                            .setNegativeButton("Più tardi", null)
                            .show()
                    }
                } else {
                    pendingUpdateInfo = null
                    binding.progressBarUpdate.visibility = View.GONE
                    binding.btnUpdate.text = "Verifica Aggiornamenti"
                    binding.tvUpdateStatus.text =
                        "App già aggiornata (build ${BuildConfig.VERSION_CODE} >= remota ${info.buildNumber})"
                }
            }.onFailure { err ->
                if (!autoPrompt) {
                    binding.progressBarUpdate.visibility = View.GONE
                    binding.tvUpdateStatus.text = "Errore controllo: ${err.message}"
                }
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
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            mpm.createScreenCaptureIntent()
        }
        screenCaptureLauncher.launch(intent)
    }

    private fun startCastService(resultCode: Int, data: Intent) {
        val selectedIp = getSelectedIp()
        val selectedPort = getSelectedPort()
        updateUrlPreview()

        val (nativeW, nativeH, density) = getScreenMetrics()
        val isGamesMode = binding.rgPreset.checkedRadioButtonId == R.id.rbPresetGames

        val (targetW, targetH, bitrate) = if (isGamesMode) {
            scaleToMaxSide(nativeW, nativeH, 1280, 4_000_000)
        } else {
            scaleToMaxSide(nativeW, nativeH, 1920, 6_000_000)
        }
        val fps = if (isGamesMode) 60 else 30

        val relayEnabled = binding.cbOnlineRelay.isChecked
        val relayUrl = if (relayEnabled) binding.etRelayUrl.text?.toString()?.trim().orEmpty() else ""
        val roomCode = if (relayEnabled) binding.etRoomCode.text?.toString()?.trim().orEmpty() else ""

        if (relayEnabled && relayUrl.isNotEmpty()) {
            getSharedPreferences("screencast_prefs", Context.MODE_PRIVATE).edit()
                .putString("relay_url", relayUrl)
                .putString("room_code", roomCode)
                .apply()
        }

        val intent = Intent(this, ScreenCastService::class.java).apply {
            action = ScreenCastService.ACTION_START
            putExtra(ScreenCastService.EXTRA_RESULT_CODE, resultCode)
            putExtra(ScreenCastService.EXTRA_RESULT_DATA, data)
            putExtra(ScreenCastService.EXTRA_WIDTH, targetW)
            putExtra(ScreenCastService.EXTRA_HEIGHT, targetH)
            putExtra(ScreenCastService.EXTRA_DENSITY, density)
            putExtra(ScreenCastService.EXTRA_FPS, fps)
            putExtra(ScreenCastService.EXTRA_BITRATE, bitrate)
            putExtra(ScreenCastService.EXTRA_MODE, "auto")
            putExtra(ScreenCastService.EXTRA_HTTP_PORT, selectedPort)
            putExtra(ScreenCastService.EXTRA_DISPLAY_IP, selectedIp)
            putExtra(ScreenCastService.EXTRA_RELAY_URL, relayUrl)
            putExtra(ScreenCastService.EXTRA_ROOM_CODE, roomCode)
        }
        ContextCompat.startForegroundService(this, intent)
        isCasting = true
        val modeLabel = if (isGamesMode) "Giochi 60 FPS" else "Film FHD 30 FPS"
        updateUiState("Avvio $modeLabel (${targetW}x${targetH}) su :$selectedPort...")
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
        binding.spinnerIp.isEnabled = !isCasting
        binding.etManualPort.isEnabled = !isCasting
        binding.cbOnlineRelay.isEnabled = !isCasting
        binding.etRelayUrl.isEnabled = !isCasting
        binding.etRoomCode.isEnabled = !isCasting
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

    private fun even(value: Int): Int {
        val aligned = (value / 16) * 16
        return if (aligned >= 64) aligned else if (value % 2 == 0) value else value - 1
    }
}
