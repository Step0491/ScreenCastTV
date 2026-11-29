package com.screencast.tv

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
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
import android.widget.Toast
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

    private val permissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        requestScreenCapture()
    }

    private val screenCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            startCastService(result.data!!)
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

        setupOnlineFields()
        updateUiState("Pronto. Premi Avvia Trasmissione e apri il link sul ricevitore.")
        checkForUpdates(autoPrompt = true)

        binding.btnCopyLink.setOnClickListener {
            val url = getCurrentViewerUrl() ?: return@setOnClickListener
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("ScreenCast URL", url))
            Toast.makeText(this, "Link copiato", Toast.LENGTH_SHORT).show()
        }

        binding.btnShareLink.setOnClickListener {
            val url = getCurrentViewerUrl() ?: return@setOnClickListener
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, url)
            }
            startActivity(Intent.createChooser(shareIntent, "Condividi link stanza"))
        }

        binding.btnNewRoom.setOnClickListener {
            binding.etRoomCode.setText((1000..9999).random().toString())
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
                checkForUpdates(autoPrompt = false)
            }
        }
    }

    private fun setupOnlineFields() {
        val prefs = getSharedPreferences("screencast_prefs", Context.MODE_PRIVATE)
        val savedRelay = prefs.getString("relay_url", "") ?: ""
        binding.etRelayUrl.setText(
            savedRelay.ifEmpty { "https://screencasttv.onrender.com" }
        )
        val savedRoom = prefs.getString("room_code", "") ?: ""
        binding.etRoomCode.setText(
            savedRoom.ifEmpty { (1000..9999).random().toString() }
        )

        val watcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                updateUrlPreview()
            }
        }
        binding.etRelayUrl.addTextChangedListener(watcher)
        binding.etRoomCode.addTextChangedListener(watcher)
        updateUrlPreview()
    }

    private fun getCurrentViewerUrl(): String? {
        val relay = binding.etRelayUrl.text?.toString()?.trim().orEmpty()
        val room = binding.etRoomCode.text?.toString()?.trim().orEmpty()
        if (relay.isEmpty() || room.isEmpty()) return null
        return RelayClient.buildViewerUrl(relay, room)
    }

    private fun updateUrlPreview() {
        binding.tvUrl.text = getCurrentViewerUrl() ?: "Inserisci URL Server e Codice Stanza"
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

    private fun checkForUpdates(autoPrompt: Boolean) {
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

    private fun checkPermissionsAndStart() {
        val relay = binding.etRelayUrl.text?.toString()?.trim().orEmpty()
        val room = binding.etRoomCode.text?.toString()?.trim().orEmpty()
        if (relay.isEmpty() || room.isEmpty()) {
            binding.tvStatus.text = "Inserisci URL Server e Codice Stanza"
            return
        }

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
        // Standard intent allows the user to choose either Full Screen or Single App
        screenCaptureLauncher.launch(mpm.createScreenCaptureIntent())
    }

    private fun startCastService(data: Intent) {
        val relayUrl = binding.etRelayUrl.text?.toString()?.trim().orEmpty()
        val roomCode = binding.etRoomCode.text?.toString()?.trim().orEmpty()
        getSharedPreferences("screencast_prefs", Context.MODE_PRIVATE).edit()
            .putString("relay_url", relayUrl)
            .putString("room_code", roomCode)
            .apply()
        updateUrlPreview()

        val (nativeW, nativeH) = getScreenDimensions()
        val checkedId = binding.rgPreset.checkedRadioButtonId
        val isGamesMode = checkedId != R.id.rbPresetFilm

        val (targetW, targetH, bitrate) = when (checkedId) {
            R.id.rbPresetGames60 -> scaleToMaxSide(nativeW, nativeH, 1280, 4_000_000)
            R.id.rbPresetFilm -> scaleToMaxSide(nativeW, nativeH, 1920, 5_000_000)
            else -> scaleToMaxSide(nativeW, nativeH, 1280, 2_500_000)
        }
        val fps = if (checkedId == R.id.rbPresetGames60) 60 else 30

        val intent = Intent(this, ScreenCastService::class.java).apply {
            action = ScreenCastService.ACTION_START
            putExtra(ScreenCastService.EXTRA_RESULT_DATA, data)
            putExtra(ScreenCastService.EXTRA_WIDTH, targetW)
            putExtra(ScreenCastService.EXTRA_HEIGHT, targetH)
            putExtra(ScreenCastService.EXTRA_FPS, fps)
            putExtra(ScreenCastService.EXTRA_BITRATE, bitrate)
            putExtra(ScreenCastService.EXTRA_IS_GAMES, isGamesMode)
            putExtra(ScreenCastService.EXTRA_RELAY_URL, relayUrl)
            putExtra(ScreenCastService.EXTRA_ROOM_CODE, roomCode)
        }
        ContextCompat.startForegroundService(this, intent)
        isCasting = true
        val modeLabel = when (checkedId) {
            R.id.rbPresetGames60 -> "Giochi 60 FPS"
            R.id.rbPresetFilm -> "Film FHD 30 FPS"
            else -> "Giochi 30 FPS"
        }
        updateUiState("Avvio $modeLabel · Stanza $roomCode...")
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
        binding.etRelayUrl.isEnabled = !isCasting
        binding.etRoomCode.isEnabled = !isCasting
        binding.btnNewRoom.isEnabled = !isCasting
    }

    private fun getScreenDimensions(): Pair<Int, Int> {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.currentWindowMetrics.bounds
            bounds.width() to bounds.height()
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            dm.widthPixels to dm.heightPixels
        }
    }

    private fun scaleToMaxSide(w: Int, h: Int, maxSide: Int, bitrate: Int): Triple<Int, Int, Int> {
        val currentMax = maxOf(w, h)
        if (currentMax <= maxSide) {
            return Triple(align16(w), align16(h), bitrate)
        }
        val ratio = maxSide.toDouble() / currentMax.toDouble()
        val newW = align16((w * ratio).roundToInt())
        val newH = align16((h * ratio).roundToInt())
        return Triple(newW, newH, bitrate)
    }

    private fun align16(value: Int): Int {
        val aligned = (value / 16) * 16
        return if (aligned >= 64) aligned else if (value % 2 == 0) value else value - 1
    }
}
