package com.curtinengineering.mxtelemetry

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.ClipData
import android.content.ContentUris
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.util.Log
import android.view.View
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.card.MaterialCardView
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity(), SensorEventListener {

    private lateinit var btnOrientation: Button
    private lateinit var swTrackMode: SwitchCompat

    private lateinit var shiftLightStrip: ShiftLightStripView
    private lateinit var s2000TachView: S2000TachView
    private lateinit var mfdCarouselView: MfdCarouselView

    private lateinit var tvSpeed: TextView
    private lateinit var tvGear: TextView
    private lateinit var tvRpm: TextView
    private lateinit var cardGear: MaterialCardView

    private lateinit var tvPeakBadges: TextView
    private lateinit var btnTare: Button
    private lateinit var btnResetPeaks: Button

    private lateinit var cardSummary: View
    private lateinit var tvSummaryStats: TextView
    private lateinit var btnShareLog: Button

    private lateinit var pbThrottle: ProgressBar
    private lateinit var pbBrake: ProgressBar
    private lateinit var pbClutch: ProgressBar
    private lateinit var tvThrottleBarLabel: TextView
    private lateinit var tvBrakeBarLabel: TextView
    private lateinit var tvClutchBarLabel: TextView

    private lateinit var tvStatus: TextView
    private lateinit var swDemo: SwitchCompat
    private lateinit var spDevices: Spinner
    private lateinit var btnConnect: Button

    private lateinit var btnCheckUpdates: Button
    private lateinit var cardUpdateBanner: View
    private lateinit var tvUpdateTitle: TextView
    private lateinit var tvUpdateNotes: TextView
    private lateinit var pbUpdateProgress: ProgressBar
    private lateinit var btnInstallUpdate: Button

    private var sensorManager: SensorManager? = null
    private var accelSensor: Sensor? = null
    private var rawLatG = 0f
    private var rawLongG = 0f
    private var latGOffset = 0f
    private var longGOffset = 0f

    private var sessionMaxLatG = 0f
    private var sessionMaxDecelG = 0f
    private var sessionPeakRpm = 0f
    private var sessionPeakHp = 0f

    private var devices: List<BluetoothDevice> = emptyList()

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            refreshDevices()
            renderControls()
            if (!hasBtPermission()) {
                toast("Nearby Devices / Bluetooth permission is required to connect to the OBD-II adapter.")
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        val root = findViewById<View>(R.id.root)
        val pad = (8 * resources.displayMetrics.density).toInt()
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val b = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(b.left + pad, b.top + pad, b.right + pad, b.bottom + pad)
            insets
        }

        btnOrientation = findViewById(R.id.btnOrientation)
        swTrackMode = findViewById(R.id.swTrackMode)
        swDemo = findViewById(R.id.swDemo)

        shiftLightStrip = findViewById(R.id.shiftLightStrip)
        s2000TachView = findViewById(R.id.s2000Tach)
        mfdCarouselView = findViewById(R.id.mfdCarousel)

        tvSpeed = findViewById(R.id.tvSpeed)
        tvGear = findViewById(R.id.tvGear)
        tvRpm = findViewById(R.id.tvRpm)
        cardGear = findViewById(R.id.cardGear)

        tvPeakBadges = findViewById(R.id.tvPeakBadges)
        btnTare = findViewById(R.id.btnTare)
        btnResetPeaks = findViewById(R.id.btnResetPeaks)

        cardSummary = findViewById(R.id.cardSummary)
        tvSummaryStats = findViewById(R.id.tvSummaryStats)
        btnShareLog = findViewById(R.id.btnShareLog)

        pbThrottle = findViewById(R.id.pbThrottle)
        pbBrake = findViewById(R.id.pbBrake)
        pbClutch = findViewById(R.id.pbClutch)
        tvThrottleBarLabel = findViewById(R.id.tvThrottleBarLabel)
        tvBrakeBarLabel = findViewById(R.id.tvBrakeBarLabel)
        tvClutchBarLabel = findViewById(R.id.tvClutchBarLabel)

        tvStatus = findViewById(R.id.tvStatus)
        spDevices = findViewById(R.id.spDevices)
        btnConnect = findViewById(R.id.btnConnect)

        btnCheckUpdates = findViewById(R.id.btnCheckUpdates)
        cardUpdateBanner = findViewById(R.id.cardUpdateBanner)
        tvUpdateTitle = findViewById(R.id.tvUpdateTitle)
        tvUpdateNotes = findViewById(R.id.tvUpdateNotes)
        pbUpdateProgress = findViewById(R.id.pbUpdateProgress)
        btnInstallUpdate = findViewById(R.id.btnInstallUpdate)

        // Track Mode Toggle Switch
        val prefs = getSharedPreferences("mxtelemetry_prefs", MODE_PRIVATE)
        val savedTrackMode = prefs.getBoolean("track_mode", false)
        swTrackMode.isChecked = savedTrackMode
        TelemetryHub.trackMode.value = savedTrackMode

        swTrackMode.setOnCheckedChangeListener { _, isChecked ->
            prefs.edit().putBoolean("track_mode", isChecked).apply()
            TelemetryHub.trackMode.value = isChecked
            toast(if (isChecked) "Track Mode Enabled (GPS + Accel Timer)" else "Street Mode Enabled")
        }

        // Demo Mode Toggle Switch
        swDemo.setOnClickListener {
            if (swDemo.isChecked) {
                if (!hasBtPermission()) {
                    swDemo.isChecked = false
                    requestMissingPermissions()
                    return@setOnClickListener
                }
                ObdBluetoothService.send(this, ObdBluetoothService.ACTION_START_DEMO)
            } else {
                ObdBluetoothService.send(this, ObdBluetoothService.ACTION_STOP)
            }
        }

        // Native Hardware Accelerometer Sensor Initialization
        sensorManager = getSystemService(SensorManager::class.java)
        accelSensor = sensorManager?.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)
            ?: sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

        // On-Screen Orientation Lock PopupMenu Anchor
        btnOrientation.setOnClickListener { v ->
            val popup = PopupMenu(this, v)
            popup.menu.add(0, 1, 0, "Auto-Rotate (Sensor)")
            popup.menu.add(0, 2, 1, "Lock Landscape")
            popup.menu.add(0, 3, 2, "Lock Portrait")
            popup.setOnMenuItemClickListener { item ->
                when (item.itemId) {
                    1 -> {
                        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR
                        btnOrientation.text = "ROTATE ▾"
                    }
                    2 -> {
                        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                        btnOrientation.text = "LAND ▾"
                    }
                    3 -> {
                        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                        btnOrientation.text = "PORT ▾"
                    }
                }
                true
            }
            popup.show()
        }

        // Tare / Zero-G Calibration Touch Action
        btnTare.setOnClickListener {
            TelemetryHub.latGOffset += TelemetryHub.latestSensorLatG
            TelemetryHub.longGOffset += TelemetryHub.latestSensorLongG
            toast("G-Meter Calibrated (Zero G set)")
        }

        // Reset Session Peak Hold Touch Action
        btnResetPeaks.setOnClickListener {
            sessionMaxLatG = 0f
            sessionMaxDecelG = 0f
            sessionPeakRpm = 0f
            sessionPeakHp = 0f
            mfdCarouselView.resetPeaks()
            com.curtinengineering.mxtelemetry.car.CarClusterRenderer.resetPeaks()
            updatePeakBadgeText()
            toast("Session peaks reset")
        }

        btnResetPeaks.setOnLongClickListener {
            DriveScoreAndTripTracker(this).resetLifetimeOdo()
            toast("Lifetime Odometer & Trip reset")
            true
        }

        btnShareLog.setOnClickListener { shareLatestLog() }

        btnCheckUpdates.setOnClickListener {
            lifecycleScope.launch {
                AppUpdater.checkForUpdates(this@MainActivity, isAutoCheck = false)
            }
        }

        btnInstallUpdate.setOnClickListener {
            val st = AppUpdater.updateState.value
            if (st is UpdateState.UpdateAvailable) {
                lifecycleScope.launch {
                    AppUpdater.downloadAndInstall(this@MainActivity, st.apkUrl)
                }
            } else if (st is UpdateState.ReadyToInstall) {
                AppUpdater.installUpdate(this@MainActivity, st.apkFile)
            }
        }

        btnConnect.setOnClickListener {
            when (TelemetryHub.mode.value) {
                Mode.BLUETOOTH -> ObdBluetoothService.send(this, ObdBluetoothService.ACTION_STOP)
                Mode.DEMO -> {
                    ObdBluetoothService.send(this, ObdBluetoothService.ACTION_STOP)
                    swDemo.isChecked = false
                }
                Mode.IDLE -> {
                    if (!hasBtPermission()) { requestMissingPermissions(); return@setOnClickListener }
                    val d = devices.getOrNull(spDevices.selectedItemPosition)
                    if (d == null) { toast("Pair the vLinker in Android's Bluetooth settings first"); return@setOnClickListener }
                    getSharedPreferences("mxtelemetry_prefs", MODE_PRIVATE).edit().putString("last_mac", d.address).apply()
                    ObdBluetoothService.send(this, ObdBluetoothService.ACTION_START_BT, d.address)
                }
            }
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { TelemetryHub.telemetry.collect { renderTelemetry(it) } }
                launch { TelemetryHub.mode.collect { renderControls() } }
                launch { TelemetryHub.logging.collect { renderControls() } }
                launch { TelemetryHub.status.collect { updateStatusPill(it) } }
                launch { AppUpdater.updateState.collect { renderUpdateState(it) } }
            }
        }

        if (missingPermissions().isNotEmpty()) requestMissingPermissions()
        updatePostDriveSummary()

        // Single non-blocking launch update check when not actively logging or connected
        if (TelemetryHub.mode.value == Mode.IDLE) {
            lifecycleScope.launch {
                AppUpdater.checkForUpdates(this@MainActivity, isAutoCheck = true)
            }
        }
    }

    private fun renderUpdateState(state: UpdateState) {
        when (state) {
            is UpdateState.Idle -> {
                cardUpdateBanner.visibility = View.GONE
                btnCheckUpdates.isEnabled = true
                btnCheckUpdates.text = "CHECK FOR UPDATES"
            }
            is UpdateState.Checking -> {
                cardUpdateBanner.visibility = View.GONE
                btnCheckUpdates.isEnabled = false
                btnCheckUpdates.text = "CHECKING FOR UPDATES..."
            }
            is UpdateState.UpToDate -> {
                cardUpdateBanner.visibility = View.GONE
                btnCheckUpdates.isEnabled = true
                btnCheckUpdates.text = "APP UP TO DATE (${BuildConfig.VERSION_NAME})"
                toast("MXTelemetry is up to date (${BuildConfig.VERSION_NAME})")
            }
            is UpdateState.UpdateAvailable -> {
                cardUpdateBanner.visibility = View.VISIBLE
                btnCheckUpdates.isEnabled = true
                btnCheckUpdates.text = "UPDATE AVAILABLE!"
                tvUpdateTitle.text = "Update Available: ${state.version}"
                tvUpdateNotes.text = state.notes
                pbUpdateProgress.visibility = View.GONE
                btnInstallUpdate.visibility = View.VISIBLE
                btnInstallUpdate.isEnabled = true
                btnInstallUpdate.text = "DOWNLOAD & INSTALL UPDATE"
            }
            is UpdateState.Downloading -> {
                cardUpdateBanner.visibility = View.VISIBLE
                btnCheckUpdates.isEnabled = false
                tvUpdateTitle.text = "Downloading Update..."
                pbUpdateProgress.visibility = View.VISIBLE
                pbUpdateProgress.progress = state.progressPct
                btnInstallUpdate.visibility = View.VISIBLE
                btnInstallUpdate.isEnabled = false
                btnInstallUpdate.text = "DOWNLOADING... ${state.progressPct}%"
            }
            is UpdateState.ReadyToInstall -> {
                cardUpdateBanner.visibility = View.VISIBLE
                btnCheckUpdates.isEnabled = true
                tvUpdateTitle.text = "Update Ready to Install"
                pbUpdateProgress.visibility = View.GONE
                btnInstallUpdate.visibility = View.VISIBLE
                btnInstallUpdate.isEnabled = true
                btnInstallUpdate.text = "INSTALL UPDATE NOW"
            }
            is UpdateState.Error -> {
                cardUpdateBanner.visibility = View.GONE
                btnCheckUpdates.isEnabled = true
                btnCheckUpdates.text = "CHECK FOR UPDATES"
                toast("Update Check Failed: ${state.message}")
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (TelemetryHub.mode.value == Mode.IDLE) refreshDevices()
        renderControls()
        updatePostDriveSummary()
        accelSensor?.let {
            sensorManager?.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
        }
    }

    override fun onPause() {
        super.onPause()
        sensorManager?.unregisterListener(this)
    }

    override fun onSensorChanged(event: SensorEvent?) {
        if (event == null) return
        val rawX = event.values[0] / 9.80665f
        val rawY = event.values[1] / 9.80665f

        rawLatG += (rawX - rawLatG) * 0.15f
        rawLongG += (rawY - rawLongG) * 0.15f

        val rotation = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            display?.rotation ?: 0
        } else {
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.rotation
        }

        val (mappedLat, mappedLong) = when (rotation) {
            android.view.Surface.ROTATION_90 -> -rawY to rawX
            android.view.Surface.ROTATION_270 -> rawY to -rawX
            else -> rawX to rawY
        }

        TelemetryHub.latestSensorLatG = mappedLat - latGOffset
        TelemetryHub.latestSensorLongG = mappedLong - longGOffset
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    // ---------------------------------------------------------------- permissions

    private fun hasBtPermission(): Boolean {
        if (Build.VERSION.SDK_INT < 31) return true
        val connect = ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        val scan = ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
        return connect && scan
    }

    private fun missingPermissions(): List<String> {
        val list = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 31) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                list += Manifest.permission.BLUETOOTH_CONNECT
            }
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED) {
                list += Manifest.permission.BLUETOOTH_SCAN
            }
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            list += Manifest.permission.POST_NOTIFICATIONS
        }
        return list
    }

    private fun requestMissingPermissions() {
        val list = missingPermissions()
        if (list.isNotEmpty()) permissionLauncher.launch(list.toTypedArray())
    }

    // ---------------------------------------------------------------- device list

    @SuppressLint("MissingPermission")   // guarded by hasBtPermission()
    private fun refreshDevices() {
        if (!hasBtPermission()) {
            devices = emptyList()
            spDevices.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, listOf("(grant Bluetooth permission)"))
            return
        }
        val adapter = getSystemService(BluetoothManager::class.java)?.adapter
        devices = adapter?.bondedDevices?.sortedBy { it.name ?: "" } ?: emptyList()
        val names = devices.map { "${it.name ?: "Unknown"}  (${it.address})" }
            .ifEmpty { listOf("(no paired devices - pair the vLinker in Android settings)") }
        spDevices.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, names)
        val lastMac = getSharedPreferences("mxtelemetry_prefs", MODE_PRIVATE).getString("last_mac", null)
        val savedIndex = if (!lastMac.isNullOrBlank()) devices.indexOfFirst { it.address == lastMac } else -1

        val guess = if (savedIndex >= 0) savedIndex else devices.indexOfFirst {
            val n = (it.name ?: "").lowercase()
            "vlink" in n || "obd" in n || "elm" in n
        }
        if (guess >= 0) spDevices.setSelection(guess)
    }

    // ---------------------------------------------------------------- rendering

    private fun updateStatusPill(status: String) {
        val mode = TelemetryHub.mode.value
        when (mode) {
            Mode.BLUETOOTH -> {
                tvStatus.text = "CONNECTED"
                tvStatus.setTextColor(0xFF00E676.toInt())
            }
            Mode.DEMO -> {
                tvStatus.text = "DEMO MODE"
                tvStatus.setTextColor(0xFFFFB300.toInt())
            }
            Mode.IDLE -> {
                tvStatus.text = "STANDBY"
                tvStatus.setTextColor(0xFF00E5FF.toInt())
            }
        }
    }

    private fun renderControls() {
        val mode = TelemetryHub.mode.value
        swDemo.isChecked = mode == Mode.DEMO
        btnConnect.text = if (mode == Mode.BLUETOOTH) "DISCONNECT" else if (mode == Mode.DEMO) "STOP DEMO" else "CONNECT"
        spDevices.isEnabled = mode == Mode.IDLE

        if (mode != Mode.IDLE || TelemetryHub.logging.value) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            cardSummary.visibility = View.GONE
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            cardSummary.visibility = View.VISIBLE
        }
    }

    private fun updatePeakBadgeText() {
        val curTier = DriverRatingTier.fromPoints(TelemetryHub.currentDriveScore.value)
        tvPeakBadges.text = String.format(
            Locale.US,
            "RATING: %s (%.0f PTS)  |  PEAK HP: %.0f  |  PEAK RPM: %,.0f",
            curTier.letter,
            TelemetryHub.currentDriveScore.value,
            sessionPeakHp,
            sessionPeakRpm
        )
        tvPeakBadges.setTextColor(curTier.colorInt)
    }

    private fun updatePostDriveSummary() {
        val logsDir = CsvLogger.getLogDirectory(this)
        val latestFile = logsDir.listFiles()?.filter { it.name.endsWith(".csv") }?.maxByOrNull { it.lastModified() }
        if (latestFile != null && latestFile.exists()) {
            val trip = TelemetryHub.tripMiles.value
            val ratingLetter = DriverRatingTier.fromPoints(TelemetryHub.currentDriveScore.value).letter
            tvSummaryStats.text = String.format(
                Locale.US,
                "Log: %s\nDistance: %.2f mi  |  Peak RPM: %,.0f  |  Max G: %.2fG\nDriver Rating: %s (%.0f pts)",
                latestFile.name,
                trip,
                sessionPeakRpm,
                sessionMaxLatG,
                ratingLetter,
                TelemetryHub.currentDriveScore.value
            )
        } else {
            tvSummaryStats.text = "No recorded drive logs found yet."
        }
    }

    private fun renderTelemetry(t: TelemetryData?) {
        if (t == null) return

        val speedMph = t.speedKmh * 0.621371f
        tvSpeed.text = String.format(Locale.US, "%.0f", speedMph)
        tvGear.text = t.calculatedGear
        tvRpm.text = String.format(Locale.US, "%,.0f RPM", t.rpm)

        if (t.rpm >= t.dynamicRedlineRpm) {
            cardGear.setCardBackgroundColor(0xFFD31120.toInt())
            cardGear.strokeColor = 0xFFFFFFFF.toInt()
        } else {
            cardGear.setCardBackgroundColor(0xFF0D1117.toInt())
            cardGear.strokeColor = 0xFFD31120.toInt()
        }

        shiftLightStrip.setRpm(t.rpm, t.dynamicRedlineRpm)

        s2000TachView.setTelemetry(
            t.rpm,
            t.speedKmh,
            t.calculatedGear,
            t.targetDownshiftRpm,
            t.isRevMatchReady,
            t.isOverRevRisk,
            t.dynamicRedlineRpm
        )

        val activeLatG = if (TelemetryHub.mode.value == Mode.DEMO) t.lateralG else (rawLatG - latGOffset)
        val activeLongG = if (TelemetryHub.mode.value == Mode.DEMO) t.longitudinalG else (rawLongG - longGOffset)

        mfdCarouselView.setTelemetry(t, activeLatG, activeLongG, TelemetryHub.pollHz.value)

        if (speedMph > 0.5f) {
            val currentAbsLat = abs(activeLatG)
            val currentDecel = if (activeLongG < 0f) abs(activeLongG) else 0f
            if (currentAbsLat > sessionMaxLatG) sessionMaxLatG = currentAbsLat
            if (currentDecel > sessionMaxDecelG) sessionMaxDecelG = currentDecel
        }
        if (t.rpm > sessionPeakRpm) sessionPeakRpm = t.rpm
        if (t.horsepower > sessionPeakHp) sessionPeakHp = t.horsepower
        updatePeakBadgeText()

        val throttlePct = t.pedalPct ?: t.throttlePlatePct ?: 0f
        val throttleInt = throttlePct.roundToInt().coerceIn(0, 100)
        val brakeInt = t.dynamicBrakePct.roundToInt().coerceIn(0, 100)
        val clutchInt = t.dynamicClutchPct.roundToInt().coerceIn(0, 100)

        pbThrottle.progress = throttleInt
        pbBrake.progress = brakeInt
        pbClutch.progress = clutchInt

        tvThrottleBarLabel.text = String.format(Locale.US, "THR\n%d%%", throttleInt)
        tvBrakeBarLabel.text = String.format(Locale.US, "BRK\n%d%%", brakeInt)
        tvClutchBarLabel.text = String.format(Locale.US, "CLT\n%d%%", clutchInt)

        tvThrottleBarLabel.setTextColor(0xFF00E676.toInt())
        tvBrakeBarLabel.setTextColor(0xFFFF1744.toInt())
        tvClutchBarLabel.setTextColor(0xFF00B0FF.toInt())
    }

    // ---------------------------------------------------------------- sharing

    private fun shareLatestLog() {
        try {
            val dir = CsvLogger.getLogDirectory(this)
            val file = TelemetryHub.logPath.value?.let { File(it) }?.takeIf { it.exists() && it.length() > 0 }
                ?: dir.listFiles()?.filter { it.name.endsWith(".csv") && it.length() > 0 }?.maxByOrNull { it.lastModified() }

            if (file == null) {
                toast("No recorded CSV log files found yet.")
                return
            }

            var shareUri: Uri? = null

            // 1. Attempt MediaStore resolution for public Documents/MXTelemetry/Logs/
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                try {
                    val projection = arrayOf(MediaStore.Files.FileColumns._ID, MediaStore.Files.FileColumns.DISPLAY_NAME)
                    val selection = "${MediaStore.Files.FileColumns.DISPLAY_NAME} = ? AND ${MediaStore.Files.FileColumns.SIZE} > 0"
                    val selectionArgs = arrayOf(file.name)
                    val collection = MediaStore.Files.getContentUri("external")

                    contentResolver.query(collection, projection, selection, selectionArgs, "${MediaStore.Files.FileColumns._ID} DESC")?.use { cursor ->
                        if (cursor.moveToFirst()) {
                            val idColumn = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns._ID)
                            val id = cursor.getLong(idColumn)
                            shareUri = ContentUris.withAppendedId(MediaStore.Files.getContentUri("external"), id)
                        }
                    }
                } catch (e: Exception) {
                    Log.w("OBD_RAW", "MediaStore query non-fatal exception: ${e.message}")
                }
            }

            // 2. Fall back to FileProvider URI
            if (shareUri == null) {
                shareUri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            }

            val uri = shareUri ?: run {
                toast("Unable to resolve share URI for ${file.name}")
                return
            }

            val sendIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/csv"
                putExtra(Intent.EXTRA_STREAM, uri)
                clipData = ClipData.newRawUri("MXTelemetry Log", uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }

            val chooserIntent = Intent.createChooser(sendIntent, "Share ${file.name}").apply {
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }

            startActivity(chooserIntent)
        } catch (e: Exception) {
            Log.e("OBD_RAW", "Error sharing CSV log file: ${e.message}", e)
            toast("Error sharing CSV log: ${e.localizedMessage}")
        }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
}
