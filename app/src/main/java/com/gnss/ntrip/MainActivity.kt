package com.gnss.ntrip

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.gnss.ntrip.ble.BleDeviceItem
import com.gnss.ntrip.ble.BleGnssManager
import com.gnss.ntrip.data.GeotorgetSettings
import com.gnss.ntrip.data.NtripSettings
import com.gnss.ntrip.data.PositionCsvExporter
import com.gnss.ntrip.data.RinexDownloadSettings
import com.gnss.ntrip.data.RinexDownloadSource
import com.gnss.ntrip.data.ScreenOrientationMode
import com.gnss.ntrip.data.SettingsRepository
import com.gnss.ntrip.data.UbxLogStats
import com.gnss.ntrip.data.UbxRawLogger
import com.gnss.ntrip.databinding.ActivityMainBinding
import com.gnss.ntrip.geodesy.AntennaPcoCatalog
import com.gnss.ntrip.geodesy.AntennaPcoMatch
import com.gnss.ntrip.geodesy.GeodeticCoordinate
import com.gnss.ntrip.geodesy.Swen17GeoidModel
import com.gnss.ntrip.geodesy.Sweref99TmConverter
import com.gnss.ntrip.geodesy.Sweref99TmPosition
import com.gnss.ntrip.geodesy.TargetDistanceCalculator
import com.gnss.ntrip.geotorget.GeotorgetStacClient
import com.gnss.ntrip.geotorget.JonosfarDirektClient
import com.gnss.ntrip.geotorget.JonosfarLevel
import com.gnss.ntrip.geotorget.JonosfarReading
import com.gnss.ntrip.gnss.AveragedPosition
import com.gnss.ntrip.gnss.GgaData
import com.gnss.ntrip.gnss.GnssSatelliteTracker
import com.gnss.ntrip.gnss.GstData
import com.gnss.ntrip.gnss.NmeaLineAssembler
import com.gnss.ntrip.gnss.NmeaParser
import com.gnss.ntrip.gnss.PositionAverager
import com.gnss.ntrip.gnss.Rtcm3Parser
import com.gnss.ntrip.gnss.RtcmAntennaInfo
import com.gnss.ntrip.gnss.UbxStreamDemuxer
import com.gnss.ntrip.ntrip.NtripClient
import com.gnss.ntrip.ntrip.NtripMountpoint
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var settingsRepository: SettingsRepository
    private lateinit var bleGnssManager: BleGnssManager
    private lateinit var ntripClient: NtripClient

    private val ubxStreamDemuxer = UbxStreamDemuxer()
    private val ubxRawLogger = UbxRawLogger()
    private val nmeaAssembler = NmeaLineAssembler()
    private val rtcm3Parser = Rtcm3Parser()
    private val positionAverager = PositionAverager()
    private val satelliteTracker = GnssSatelliteTracker()

    @Volatile
    private var geoidModel: Swen17GeoidModel? = null

    @Volatile
    private var geoidLoadError: String? = null

    @Volatile
    private var antennaPcoCatalog: AntennaPcoCatalog? = null

    @Volatile
    private var applyBaseAntennaPco: Boolean = true

    @Volatile
    private var roverAntennaHeightM: Double = 0.0

    @Volatile
    private var lastRtcmAntenna: RtcmAntennaInfo? = null

    @Volatile
    private var lastAntennaPcoMatch: AntennaPcoMatch? = null

    @Volatile
    private var latestGga: GgaData? = null

    @Volatile
    private var latestSwerefPosition: Sweref99TmPosition? = null

    @Volatile
    private var latestFixQuality: Int? = null

    @Volatile
    private var latestGst: GstData? = null

    private var lastGgaSentToNtripMs: Long = 0L
    private var totalRtcmBytes: Long = 0L
    private var totalRtcmFrames: Long = 0L
    private var lastRtcmStationId: Int? = null
    private var lastRtcmUiUpdateMs: Long = 0L
    private var lastUbxUiUpdateMs: Long = 0L

    private val ortoHalfSpansMeters = doubleArrayOf(5.0, 10.0, 15.0, 30.0, 60.0, 150.0, 300.0, 600.0)
    private var ortoZoomIndex: Int = 2 // Standard: 15 m halvradie (30 × 30 m)
    private var ortoFetchJob: Job? = null
    private var hasAutoFetchedOrtofoto: Boolean = false
    private var lastOrtoAutoFetchFailed: Boolean = false

    private var jonosfarFetchJob: Job? = null
    private var lastJonosfarSuccessMs: Long = 0L
    private var lastJonosfarAttemptMs: Long = 0L
    private var lastJonosfarAttemptFailed: Boolean = false
    private var lastJonosfarReading: JonosfarReading? = null
    private var connectivityManager: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    private val blePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val allGranted = grants.values.all { it }
        if (allGranted) {
            ensureBluetoothEnabledAndScan()
        } else {
            Toast.makeText(
                this,
                "Bluetooth-behörighet krävs för att söka och ansluta till BLE-enheter.",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private val enableBluetoothLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        if (bleGnssManager.isBluetoothEnabled()) {
            showBleScanDialog()
        } else {
            Toast.makeText(this, "Bluetooth aktiverades inte.", Toast.LENGTH_SHORT).show()
        }
    }

    private var activeSweposCatalogStatusView: TextView? = null
    private var activeSweposCatalogResetBtn: View? = null

    private val pickSweposCsvLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
                        ?: error("Kunde inte läsa vald CSV-fil.")
                    com.gnss.ntrip.ppk.SweposStationCatalog.saveCustomCsv(applicationContext, bytes)
                }
            }
            result.onSuccess { catalog ->
                activeSweposCatalogStatusView?.text = "Swepos stationslista: ${catalog.sourceLabel}"
                activeSweposCatalogResetBtn?.visibility =
                    if (catalog.isCustomImported) View.VISIBLE else View.GONE
                Toast.makeText(
                    this@MainActivity,
                    "Swepos-stationslista importerad (${catalog.stations.size} stationer).",
                    Toast.LENGTH_LONG
                ).show()
            }.onFailure { err ->
                Toast.makeText(
                    this@MainActivity,
                    err.message ?: "Kunde inte tolka CSV-filen.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        settingsRepository = SettingsRepository(this)
        applyBaseAntennaPco = settingsRepository.load().applyBaseAntennaPco
        roverAntennaHeightM = settingsRepository.loadRoverAntennaHeightMeters()
        applyScreenOrientation(settingsRepository.loadScreenOrientation())
        bleGnssManager = BleGnssManager(this)
        ntripClient = NtripClient(lifecycleScope)

        loadGeoidModelAsync()
        loadAntennaPcoCatalogAsync()
        setupButtons()
        setupRadiusButtons()
        setupOrtofotoControls()
        setupJonosfarControls()
        setupTargetControls()
    }

    private fun applyScreenOrientation(mode: ScreenOrientationMode) {
        requestedOrientation = mode.activityInfoMode
    }

    private fun setupTargetControls() {
        val (savedN, savedE) = settingsRepository.loadTargetCoordinates()
        val savedH = settingsRepository.loadTargetHeight()
        binding.etTargetNorthing.setText(savedN)
        binding.etTargetEasting.setText(savedE)
        binding.etTargetHeight.setText(savedH)

        val watcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                settingsRepository.saveTargetCoordinates(
                    binding.etTargetNorthing.text?.toString().orEmpty(),
                    binding.etTargetEasting.text?.toString().orEmpty()
                )
                settingsRepository.saveTargetHeight(
                    binding.etTargetHeight.text?.toString().orEmpty()
                )
                updateTargetDistanceUi()
            }
        }
        binding.etTargetNorthing.addTextChangedListener(watcher)
        binding.etTargetEasting.addTextChangedListener(watcher)
        binding.etTargetHeight.addTextChangedListener(watcher)
        updateTargetDistanceUi()
    }

    private fun updateTargetDistanceUi() {
        val mean = positionAverager.current()

        // 1. 2D-avstånd i SWEREF 99 TM (påverkas aldrig av höjd)
        val rawN = binding.etTargetNorthing.text?.toString().orEmpty()
        val rawE = binding.etTargetEasting.text?.toString().orEmpty()

        when {
            rawN.isBlank() || rawE.isBlank() -> {
                binding.etTargetDistance.setText(R.string.target_distance_placeholder)
            }
            else -> {
                val targetN = TargetDistanceCalculator.parseCoordinate(rawN)
                val targetE = TargetDistanceCalculator.parseCoordinate(rawE)
                when {
                    targetN == null || targetE == null ->
                        binding.etTargetDistance.setText("Ogiltiga målkoordinater")
                    mean == null ->
                        binding.etTargetDistance.setText("Väntar på medelvärde…")
                    else -> {
                        val offset = TargetDistanceCalculator.compute2d(
                            meanNorthing = mean.meanNorthing,
                            meanEasting = mean.meanEasting,
                            targetNorthing = targetN,
                            targetEasting = targetE
                        )
                        binding.etTargetDistance.setText(offset.formatDistanceSummary())
                    }
                }
            }
        }

        // 2. Höjdskillnad i RH 2000 (beräknas separat från 2D-avståndet)
        val rawH = binding.etTargetHeight.text?.toString().orEmpty()
        when {
            rawH.isBlank() -> {
                binding.etTargetHeightDiff.setText(R.string.target_height_diff_placeholder)
            }
            else -> {
                val targetH = TargetDistanceCalculator.parseCoordinate(rawH)
                when {
                    targetH == null ->
                        binding.etTargetHeightDiff.setText("Ogiltig målhöjd")
                    mean == null ->
                        binding.etTargetHeightDiff.setText("Väntar på medelvärde…")
                    else -> {
                        val diffH = TargetDistanceCalculator.computeHeightDiff(
                            meanHeightRh2000 = mean.meanHeightRh2000,
                            targetHeightRh2000 = targetH
                        )
                        binding.etTargetHeightDiff.setText(
                            TargetDistanceCalculator.formatHeightDiff(diffH)
                        )
                    }
                }
            }
        }
    }

    private fun roverHeightSuffix(heightM: Double): String {
        if (heightM <= 0.0) return ""
        return String.format(Locale.US, " • Fashöjd: −%.3f m", heightM).replace('.', ',')
    }

    private fun updateIdleGeoidStatusUi() {
        val baseStatus = when {
            geoidModel != null -> "Geoidmodell: SWEN17_RH2000 laddad (54°–70°N, 10°–25°E)"
            geoidLoadError != null -> "Geoidmodell: Laddningsfel (${geoidLoadError})"
            else -> "Geoidmodell: Laddar SWEN17_RH2000…"
        }
        val text = baseStatus + roverHeightSuffix(roverAntennaHeightM)
        if (latestGga == null) {
            binding.tvCurrentGeoidInfo.text = text
        }
        if (positionAverager.current() == null) {
            binding.tvGeoidInfo.text = text
        }
    }

    private fun loadGeoidModelAsync() {
        lifecycleScope.launch(Dispatchers.IO) {
            val result = runCatching { Swen17GeoidModel.loadFromAssets(applicationContext) }
            geoidModel = result.getOrNull()
            geoidLoadError = result.exceptionOrNull()?.let { it.message ?: it.javaClass.simpleName }
            withContext(Dispatchers.Main) {
                updateIdleGeoidStatusUi()
            }
        }
    }

    private fun loadAntennaPcoCatalogAsync() {
        lifecycleScope.launch(Dispatchers.IO) {
            val catalog = runCatching { AntennaPcoCatalog.loadFromAssets(applicationContext) }.getOrNull()
            antennaPcoCatalog = catalog
            val ant = lastRtcmAntenna
            if (catalog != null && ant != null) {
                lastAntennaPcoMatch = catalog.lookup(ant.antennaDescriptor)
                withContext(Dispatchers.Main) {
                    updateBaseAntennaUi()
                }
            }
        }
    }

    private fun setupButtons() {
        binding.btnSettings.setOnClickListener {
            showSettingsDialog()
        }

        binding.btnBluetooth.setOnClickListener {
            requestBlePermissionsAndScan()
        }

        binding.btnNtrip.setOnClickListener {
            toggleNtripConnection()
        }

        binding.btnPostProcess.setOnClickListener {
            val intent = Intent(this, PostProcessActivity::class.java)
            latestGga?.let { gga ->
                intent.putExtra(PostProcessActivity.EXTRA_LAST_LAT, gga.latitudeDeg)
                intent.putExtra(PostProcessActivity.EXTRA_LAST_LON, gga.longitudeDeg)
            }
            startActivity(intent)
        }

        binding.btnOrtofoto.setOnClickListener {
            requestManualOrtofotoUpdate()
        }

        binding.btnReset.setOnClickListener {
            confirmResetAverages()
        }

        binding.btnSave.isEnabled = false
        binding.btnSave.setOnClickListener {
            saveCurrentMeanToCsv()
        }

        binding.btnUbxLog.setOnClickListener {
            toggleUbxLogging()
        }

        binding.btnExit.setOnClickListener {
            confirmExitApplication()
        }
    }

    private fun setupRadiusButtons() {
        val radiusButtons: List<Pair<MaterialButton, Double>> = listOf(
            binding.btnRadius3cm to 0.03,
            binding.btnRadius10cm to 0.10,
            binding.btnRadius50cm to 0.50,
            binding.btnRadius1m to 1.0,
            binding.btnRadius5m to 5.0,
            binding.btnRadius10m to 10.0,
            binding.btnRadius50m to 50.0
        )

        fun applySelection(selectedRadius: Double) {
            binding.positionPlotView.radiusMeters = selectedRadius
            val selectedBg = ColorStateList.valueOf(getColor(R.color.primary))
            val unselectedBg = ColorStateList.valueOf(getColor(R.color.surface))
            val selectedText = getColor(android.R.color.white)
            val unselectedText = getColor(R.color.primary)

            for ((button, radius) in radiusButtons) {
                val isSelected = radius == selectedRadius
                button.backgroundTintList = if (isSelected) selectedBg else unselectedBg
                button.setTextColor(if (isSelected) selectedText else unselectedText)
            }
        }

        for ((button, radius) in radiusButtons) {
            button.setOnClickListener { applySelection(radius) }
        }

        // Standardradie 1 m vid start
        applySelection(1.0)
    }

    private fun setupOrtofotoControls() {
        updateOrtofotoIdleMessage()

        binding.btnOrtoZoomIn.setOnClickListener {
            if (ortoZoomIndex > 0) {
                ortoZoomIndex--
                val span = (ortoHalfSpansMeters[ortoZoomIndex] * 2.0).toInt()
                if (binding.ortofotoMapView.currentTile() != null) {
                    val cur = positionAverager.current()
                    if (cur != null) {
                        fetchOrtofoto(cur.meanNorthing, cur.meanEasting)
                    }
                } else {
                    Toast.makeText(this, "Utsnitt: ${span}×${span} m", Toast.LENGTH_SHORT).show()
                }
            }
        }

        binding.btnOrtoZoomOut.setOnClickListener {
            if (ortoZoomIndex < ortoHalfSpansMeters.lastIndex) {
                ortoZoomIndex++
                val span = (ortoHalfSpansMeters[ortoZoomIndex] * 2.0).toInt()
                if (binding.ortofotoMapView.currentTile() != null) {
                    val cur = positionAverager.current()
                    if (cur != null) {
                        fetchOrtofoto(cur.meanNorthing, cur.meanEasting)
                    }
                } else {
                    Toast.makeText(this, "Utsnitt: ${span}×${span} m", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun requestManualOrtofotoUpdate() {
        val cur = positionAverager.current()
        val fallbackPos = latestSwerefPosition
        val targetN = cur?.meanNorthing ?: fallbackPos?.northing
        val targetE = cur?.meanEasting ?: fallbackPos?.easting
        if (targetN == null || targetE == null) {
            Toast.makeText(this, "Väntar på GNSS-position först.", Toast.LENGTH_SHORT).show()
            return
        }
        val gt = settingsRepository.loadGeotorget()
        if (!gt.hasCredentials) {
            Toast.makeText(this, "Ange inloggning för Geotorget under Inställningar.", Toast.LENGTH_LONG).show()
            showSettingsDialog()
            return
        }
        hasAutoFetchedOrtofoto = true
        lastOrtoAutoFetchFailed = false
        fetchOrtofoto(targetN, targetE, isAutoFetch = false)
    }

    private fun maybeAutoFetchInitialOrtofoto(northing: Double, easting: Double) {
        if (hasAutoFetchedOrtofoto) return
        if (binding.ortofotoMapView.currentTile() != null) {
            hasAutoFetchedOrtofoto = true
            return
        }
        if (ortoFetchJob?.isActive == true) return
        val gt = settingsRepository.loadGeotorget()
        if (!gt.hasCredentials) return

        hasAutoFetchedOrtofoto = true
        lastOrtoAutoFetchFailed = false
        fetchOrtofoto(northing, easting, isAutoFetch = true)
    }

    private fun retryAutoOrtofotoIfNeeded() {
        if (!lastOrtoAutoFetchFailed) return
        if (binding.ortofotoMapView.currentTile() != null) {
            lastOrtoAutoFetchFailed = false
            return
        }
        if (ortoFetchJob?.isActive == true) return
        val pos = latestSwerefPosition ?: return
        val gt = settingsRepository.loadGeotorget()
        if (!gt.hasCredentials) return

        lastOrtoAutoFetchFailed = false
        fetchOrtofoto(pos.northing, pos.easting, isAutoFetch = true)
    }

    private fun updateOrtofotoIdleMessage() {
        val gt = settingsRepository.loadGeotorget()
        if (binding.ortofotoMapView.currentTile() == null) {
            binding.ortofotoMapView.setStatusMessage(
                if (gt.hasCredentials) {
                    "Hämtar ortofoto automatiskt vid första GNSS-position (tryck 'Hämta ortofoto' för att uppdatera)"
                } else {
                    "Ange inloggning till Geotorget under Inställningar för Ortofoto Nedladdning (SWEREF 99 TM)"
                }
            )
        }
    }

    private fun fetchOrtofoto(
        centerNorthing: Double,
        centerEasting: Double,
        isAutoFetch: Boolean = false
    ) {
        val gt = settingsRepository.loadGeotorget()
        if (!gt.hasCredentials) {
            binding.ortofotoMapView.setStatusMessage("Ange användarnamn och lösenord till Geotorget i Inställningar")
            return
        }

        val halfSpan = ortoHalfSpansMeters[ortoZoomIndex]
        ortoFetchJob?.cancel()
        binding.progressOrtofoto.visibility = View.VISIBLE
        binding.btnOrtofoto.isEnabled = false
        if (binding.ortofotoMapView.currentTile() == null) {
            binding.ortofotoMapView.setStatusMessage("Hämtar ortofoto från Geotorget STAC (SWEREF 99 TM)…")
        }

        ortoFetchJob = lifecycleScope.launch {
            val result = GeotorgetStacClient.fetchOrtofoto(
                settings = gt,
                centerNorthing = centerNorthing,
                centerEasting = centerEasting,
                halfSpanMeters = halfSpan
            )
            binding.progressOrtofoto.visibility = View.GONE
            binding.btnOrtofoto.isEnabled = true

            result.onSuccess { tile ->
                lastOrtoAutoFetchFailed = false
                hasAutoFetchedOrtofoto = true
                binding.ortofotoMapView.setTile(tile)
                val latest = positionAverager.current()
                if (latest != null) {
                    binding.ortofotoMapView.setMeanPosition(latest.meanNorthing, latest.meanEasting)
                } else {
                    binding.ortofotoMapView.setMeanPosition(centerNorthing, centerEasting)
                }
            }.onFailure { err ->
                if (isAutoFetch && binding.ortofotoMapView.currentTile() == null) {
                    lastOrtoAutoFetchFailed = true
                }
                binding.ortofotoMapView.setStatusMessage(
                    "Ortofoto: ${err.message ?: "Kunde inte hämtas från Geotorget"}"
                )
            }
        }
    }

    // -------------------------------------------------------------------------
    // Jonosfär Direkt (Lantmäteriet / Swepos)
    // -------------------------------------------------------------------------

    private fun setupJonosfarControls() {
        updateJonosfarIdleUi()
        binding.btnRefreshJonosfar.setOnClickListener {
            requestJonosfarUpdate(force = true)
        }
        registerJonosfarNetworkCallback()
    }

    private fun registerJonosfarNetworkCallback() {
        if (networkCallback != null) return
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                runOnUiThread {
                    if (!isDestroyed && !isFinishing) {
                        requestJonosfarUpdate(force = false, networkJustBecameAvailable = true)
                        retryAutoOrtofotoIfNeeded()
                    }
                }
            }

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                val hasValidatedInternet =
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                if (hasValidatedInternet) {
                    runOnUiThread {
                        if (!isDestroyed && !isFinishing) {
                            requestJonosfarUpdate(force = false, networkJustBecameAvailable = true)
                            retryAutoOrtofotoIfNeeded()
                        }
                    }
                }
            }
        }
        runCatching {
            cm.registerDefaultNetworkCallback(cb)
            connectivityManager = cm
            networkCallback = cb
        }
    }

    private fun unregisterJonosfarNetworkCallback() {
        val cb = networkCallback ?: return
        networkCallback = null
        runCatching {
            connectivityManager?.unregisterNetworkCallback(cb)
        }
    }

    private fun updateJonosfarIdleUi() {
        if (lastJonosfarReading != null) return
        val gt = settingsRepository.loadGeotorget()
        binding.tvJonosfarValue.text = getString(R.string.jonosfar_placeholder_value)
        binding.tvJonosfarValue.setTextColor(getColor(R.color.status_idle))
        binding.tvJonosfarExplanation.text = if (gt.username.isBlank() || gt.password.isBlank()) {
            "Ange inloggning till Geotorget under Inställningar för att hämta jonosfärsvariabilitet (Jonosfär Direkt)."
        } else {
            getString(R.string.jonosfar_placeholder_desc)
        }
    }

    private fun requestJonosfarUpdate(
        force: Boolean,
        networkJustBecameAvailable: Boolean = false
    ) {
        val gt = settingsRepository.loadGeotorget()
        if (gt.username.isBlank() || gt.password.isBlank()) {
            if (force) {
                Toast.makeText(
                    this,
                    "Ange inloggning för Geotorget under Inställningar.",
                    Toast.LENGTH_LONG
                ).show()
                showSettingsDialog()
            } else {
                updateJonosfarIdleUi()
            }
            return
        }

        val gga = latestGga
        if (gga == null) {
            if (force) {
                Toast.makeText(this, "Väntar på GNSS-position först.", Toast.LENGTH_SHORT).show()
            }
            return
        }

        val now = System.currentTimeMillis()
        if (!force) {
            val shouldFetch = JonosfarDirektClient.shouldAutoFetch(
                nowMs = now,
                lastSuccessMs = lastJonosfarSuccessMs,
                lastAttemptMs = lastJonosfarAttemptMs,
                lastAttemptFailed = lastJonosfarAttemptFailed,
                isFetchInProgress = jonosfarFetchJob?.isActive == true,
                networkJustBecameAvailable = networkJustBecameAvailable
            )
            if (!shouldFetch) return
        }
        lastJonosfarAttemptMs = now
        fetchJonosfar(gt, gga.latitudeDeg, gga.longitudeDeg)
    }

    private fun fetchJonosfar(
        settings: GeotorgetSettings,
        latitudeDeg: Double,
        longitudeDeg: Double
    ) {
        jonosfarFetchJob?.cancel()
        binding.progressJonosfar.visibility = View.VISIBLE
        binding.btnRefreshJonosfar.isEnabled = false
        if (lastJonosfarReading == null) {
            binding.tvJonosfarExplanation.text = "Hämtar jonosfärsvariabilitet från Jonosfär Direkt…"
        }

        jonosfarFetchJob = lifecycleScope.launch {
            val result = JonosfarDirektClient.fetchLatest(
                settings = settings,
                latitudeDeg = latitudeDeg,
                longitudeDeg = longitudeDeg
            )
            binding.progressJonosfar.visibility = View.GONE
            binding.btnRefreshJonosfar.isEnabled = true

            result.onSuccess { reading ->
                lastJonosfarSuccessMs = System.currentTimeMillis()
                lastJonosfarAttemptFailed = false
                lastJonosfarReading = reading
                val timePart = reading.formattedTimeShort()
                    .takeIf { it.isNotBlank() }
                    ?.let { "  •  $it GPS" }
                    .orEmpty()
                binding.tvJonosfarValue.text = String.format(
                    Locale.US,
                    "Variabilitet: %.1f mm (%s)%s",
                    reading.variabilityMm,
                    reading.assessment.shortLabel,
                    timePart
                )
                val colorRes = when (reading.assessment.level) {
                    JonosfarLevel.LOW -> R.color.status_ok
                    JonosfarLevel.MODERATE -> R.color.status_warn
                    JonosfarLevel.HIGH -> R.color.danger
                }
                binding.tvJonosfarValue.setTextColor(getColor(colorRes))
                binding.tvJonosfarExplanation.text = reading.assessment.explanation
            }.onFailure { err ->
                lastJonosfarAttemptFailed = true
                val prev = lastJonosfarReading
                if (prev == null) {
                    binding.tvJonosfarValue.text = getString(R.string.jonosfar_placeholder_value)
                    binding.tvJonosfarValue.setTextColor(getColor(R.color.danger))
                    binding.tvJonosfarExplanation.text =
                        "Jonosfär Direkt: ${err.message ?: "Kunde inte hämta data"}"
                } else {
                    binding.tvJonosfarExplanation.text =
                        "${prev.assessment.explanation}\n(Uppdatering misslyckades: ${err.message ?: "ingen anslutning"})"
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // 1. Inställningar-dialog (NTRIP + Lantmäteriet Geotorget STAC)
    // -------------------------------------------------------------------------

    private fun showSettingsDialog() {
        val current = settingsRepository.load()
        val currentGeotorget = settingsRepository.loadGeotorget()
        val currentRinex = settingsRepository.loadRinexDownload()
        val currentOrientation = settingsRepository.loadScreenOrientation()
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_settings, null)

        // NTRIP-fält
        val etHost = view.findViewById<TextInputEditText>(R.id.etCasterHost)
        val etPort = view.findViewById<TextInputEditText>(R.id.etCasterPort)
        val etUser = view.findViewById<TextInputEditText>(R.id.etUsername)
        val etPass = view.findViewById<TextInputEditText>(R.id.etPassword)
        val btnFetch = view.findViewById<Button>(R.id.btnFetchStations)
        val progress = view.findViewById<ProgressBar>(R.id.progressStations)
        val spinner = view.findViewById<Spinner>(R.id.spinnerStation)
        val tvStatus = view.findViewById<TextView>(R.id.tvStationStatus)
        val cbApplyBasePco = view.findViewById<CheckBox>(R.id.cbApplyBasePco)

        // Egen antenn (fashöjd)
        val etRoverAntennaHeight = view.findViewById<TextInputEditText>(R.id.etRoverAntennaHeight)

        // Geotorget-fält (Ortofoto & Jonosfär Direkt)
        val etGtUser = view.findViewById<TextInputEditText>(R.id.etGeotorgetUsername)
        val etGtPass = view.findViewById<TextInputEditText>(R.id.etGeotorgetPassword)

        // Efterberäkning – automatisk RINEX-hämtning (EUREF/BKG eller Swepos SFTP)
        val spinnerRinexSource = view.findViewById<Spinner>(R.id.spinnerRinexSource)
        val etRinexStationOverride = view.findViewById<TextInputEditText>(R.id.etRinexStationOverride)
        val layoutSweposCreds = view.findViewById<View>(R.id.layoutSweposRinexCredentials)
        val etSweposRinexUser = view.findViewById<TextInputEditText>(R.id.etSweposRinexUsername)
        val etSweposRinexPass = view.findViewById<TextInputEditText>(R.id.etSweposRinexPassword)
        val tvSweposCatalogStatus = view.findViewById<TextView>(R.id.tvSweposCatalogStatus)
        val btnImportSweposCsv = view.findViewById<View>(R.id.btnImportSweposCsv)
        val btnResetSweposCsv = view.findViewById<View>(R.id.btnResetSweposCsv)

        activeSweposCatalogStatusView = tvSweposCatalogStatus
        activeSweposCatalogResetBtn = btnResetSweposCsv

        lifecycleScope.launch(Dispatchers.IO) {
            val catalog = com.gnss.ntrip.ppk.SweposStationCatalog.load(applicationContext)
            withContext(Dispatchers.Main) {
                if (activeSweposCatalogStatusView === tvSweposCatalogStatus) {
                    tvSweposCatalogStatus.text = "Swepos stationslista: ${catalog.sourceLabel}"
                    btnResetSweposCsv.visibility = if (catalog.isCustomImported) View.VISIBLE else View.GONE
                }
            }
        }
        btnImportSweposCsv.setOnClickListener {
            pickSweposCsvLauncher.launch(arrayOf("text/csv", "text/comma-separated-values", "text/plain", "*/*"))
        }
        btnResetSweposCsv.setOnClickListener {
            lifecycleScope.launch {
                val catalog = withContext(Dispatchers.IO) {
                    com.gnss.ntrip.ppk.SweposStationCatalog.clearCustomCsv(applicationContext)
                }
                tvSweposCatalogStatus.text = "Swepos stationslista: ${catalog.sourceLabel}"
                btnResetSweposCsv.visibility = View.GONE
                Toast.makeText(this@MainActivity, "Återställde inbyggd Swepos-stationslista.", Toast.LENGTH_SHORT).show()
            }
        }

        val rinexSources = RinexDownloadSource.values().toList()
        spinnerRinexSource.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_item,
            rinexSources.map { it.label }
        ).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        spinnerRinexSource.setSelection(rinexSources.indexOf(currentRinex.source).coerceAtLeast(0))
        etRinexStationOverride.setText(currentRinex.stationOverride)
        etSweposRinexUser.setText(currentRinex.sweposUsername)
        etSweposRinexPass.setText(currentRinex.sweposPassword)
        layoutSweposCreds.visibility =
            if (currentRinex.source == RinexDownloadSource.SWEPOS_SFTP) View.VISIBLE else View.GONE
        spinnerRinexSource.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                val src = rinexSources.getOrNull(pos) ?: RinexDownloadSource.EUREF_BKG
                layoutSweposCreds.visibility =
                    if (src == RinexDownloadSource.SWEPOS_SFTP) View.VISIBLE else View.GONE
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }

        // Skärmorientering
        val spinnerOrientation = view.findViewById<Spinner>(R.id.spinnerScreenOrientation)
        val orientationModes = ScreenOrientationMode.values().toList()
        val orientationAdapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_item,
            orientationModes.map { it.label }
        ).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        spinnerOrientation.adapter = orientationAdapter
        spinnerOrientation.setSelection(orientationModes.indexOf(currentOrientation).coerceAtLeast(0))

        etHost.setText(current.casterHost)
        etPort.setText(current.port.toString())
        etUser.setText(current.username)
        etPass.setText(current.password)
        cbApplyBasePco.isChecked = current.applyBaseAntennaPco
        etRoverAntennaHeight.setText(settingsRepository.loadRoverAntennaHeightRaw())

        etGtUser.setText(currentGeotorget.username)
        etGtPass.setText(currentGeotorget.password)

        // Fyll NTRIP-listrutan med tidigare sparade/cachade stationer tills nya hämtas
        val stationIds = mutableListOf<String>()
        val stationLabels = mutableListOf<String>()

        fun populateSpinner(mountpoints: List<NtripMountpoint>?, fallbackNames: List<String>, selectedName: String) {
            stationIds.clear()
            stationLabels.clear()

            if (!mountpoints.isNullOrEmpty()) {
                for (mp in mountpoints) {
                    stationIds.add(mp.mountpoint)
                    stationLabels.add(mp.displayLabel())
                }
            } else {
                for (name in fallbackNames) {
                    if (name.isNotBlank() && !stationIds.contains(name)) {
                        stationIds.add(name)
                        stationLabels.add(name)
                    }
                }
            }

            if (selectedName.isNotBlank() && !stationIds.contains(selectedName)) {
                stationIds.add(0, selectedName)
                stationLabels.add(0, selectedName)
            }

            if (stationIds.isEmpty()) {
                stationIds.add("")
                stationLabels.add("(Inga stationer hämtade ännu)")
            }

            val adapter = ArrayAdapter(
                this,
                android.R.layout.simple_spinner_item,
                stationLabels
            ).apply {
                setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            }
            spinner.adapter = adapter

            val idx = stationIds.indexOf(selectedName)
            if (idx >= 0) {
                spinner.setSelection(idx)
            }
        }

        val cached = settingsRepository.loadCachedMountpoints()
        populateSpinner(null, cached, current.mountpoint)

        var fetchJob: Job? = null
        fun fetchStations() {
            val host = etHost.text?.toString().orEmpty().trim()
            val port = etPort.text?.toString()?.trim()?.toIntOrNull() ?: 80
            val user = etUser.text?.toString().orEmpty().trim()
            val pass = etPass.text?.toString().orEmpty()
            val currentlySelected = stationIds.getOrNull(spinner.selectedItemPosition).orEmpty()
                .ifBlank { current.mountpoint }

            if (host.isEmpty()) {
                tvStatus.text = "Ange en NTRIP-caster först."
                return
            }

            fetchJob?.cancel()
            progress.visibility = View.VISIBLE
            btnFetch.isEnabled = false
            tvStatus.text = "Hämtar tillgängliga stationer från $host:$port…"

            fetchJob = lifecycleScope.launch {
                val result = ntripClient.fetchSourcetable(host, port, user, pass)
                progress.visibility = View.GONE
                btnFetch.isEnabled = true

                result.onSuccess { list ->
                    settingsRepository.saveCachedMountpoints(list.map { it.mountpoint })
                    populateSpinner(list, emptyList(), currentlySelected)
                    tvStatus.text = "Hittade ${list.size} tillgängliga stationer."
                }.onFailure { err ->
                    tvStatus.text = "Kunde inte hämta stationer: ${err.message}"
                }
            }
        }

        btnFetch.setOnClickListener { fetchStations() }

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.dialog_settings_title_all)
            .setView(view)
            .setPositiveButton(R.string.btn_ok, null)
            .setNegativeButton(R.string.btn_cancel) { d, _ ->
                fetchJob?.cancel()
                d.dismiss()
            }
            .create()

        dialog.setOnShowListener {
            val okButton = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            okButton.setOnClickListener {
                val host = etHost.text?.toString().orEmpty().trim()
                val portText = etPort.text?.toString().orEmpty().trim()
                val port = portText.toIntOrNull()
                val user = etUser.text?.toString().orEmpty().trim()
                val pass = etPass.text?.toString().orEmpty()
                val selectedStation = stationIds.getOrNull(spinner.selectedItemPosition).orEmpty()
                val roverHeightRaw = etRoverAntennaHeight.text?.toString().orEmpty().trim()
                val parsedRoverHeight = SettingsRepository.parseAntennaHeightMeters(roverHeightRaw)

                val gtUser = etGtUser.text?.toString().orEmpty().trim()
                val gtPass = etGtPass.text?.toString().orEmpty()
                val selectedRinexSource = rinexSources.getOrNull(spinnerRinexSource.selectedItemPosition)
                    ?: RinexDownloadSource.EUREF_BKG
                val rinexStationOverride = etRinexStationOverride.text?.toString().orEmpty().trim()
                val sweposRinexUser = etSweposRinexUser.text?.toString().orEmpty().trim()
                val sweposRinexPass = etSweposRinexPass.text?.toString().orEmpty()
                val selectedOrientation = orientationModes.getOrNull(spinnerOrientation.selectedItemPosition)
                    ?: ScreenOrientationMode.AUTO

                if (host.isEmpty()) {
                    etHost.error = "Ange NTRIP caster"
                    return@setOnClickListener
                }
                if (port == null || port !in 1..65535) {
                    etPort.error = "Ange giltig port (1–65535)"
                    return@setOnClickListener
                }
                if (parsedRoverHeight == null) {
                    etRoverAntennaHeight.error = "Ange giltig höjd i meter (≥ 0) eller lämna tomt"
                    return@setOnClickListener
                }

                val applyPco = cbApplyBasePco.isChecked
                settingsRepository.save(
                    NtripSettings(
                        casterHost = host,
                        port = port,
                        username = user,
                        password = pass,
                        mountpoint = selectedStation,
                        applyBaseAntennaPco = applyPco
                    )
                )
                applyBaseAntennaPco = applyPco
                settingsRepository.saveRoverAntennaHeight(roverHeightRaw)
                roverAntennaHeightM = parsedRoverHeight
                settingsRepository.saveGeotorget(
                    GeotorgetSettings(
                        stacUrl = GeotorgetSettings.DEFAULT_STAC_URL,
                        username = gtUser,
                        password = gtPass
                    )
                )
                settingsRepository.saveRinexDownload(
                    RinexDownloadSettings(
                        source = selectedRinexSource,
                        stationOverride = rinexStationOverride,
                        sweposUsername = sweposRinexUser,
                        sweposPassword = sweposRinexPass
                    )
                )
                settingsRepository.saveScreenOrientation(selectedOrientation)
                applyScreenOrientation(selectedOrientation)

                fetchJob?.cancel()
                updateBaseAntennaUi()
                updateIdleGeoidStatusUi()
                updateOrtofotoIdleMessage()
                updateJonosfarIdleUi()
                if (latestGga != null && gtUser.isNotBlank() && gtPass.isNotBlank()) {
                    requestJonosfarUpdate(force = true)
                    latestSwerefPosition?.let { pos ->
                        maybeAutoFetchInitialOrtofoto(pos.northing, pos.easting)
                    }
                }

                Toast.makeText(this, "Inställningar sparade", Toast.LENGTH_SHORT).show()
                dialog.dismiss()
            }

            // Hämta stationer automatiskt om caster är ifylld och vi saknar cachad lista
            if (current.casterHost.isNotBlank() && cached.isEmpty()) {
                fetchStations()
            }
        }

        dialog.setOnDismissListener {
            fetchJob?.cancel()
            activeSweposCatalogStatusView = null
            activeSweposCatalogResetBtn = null
        }
        dialog.show()
    }

    // -------------------------------------------------------------------------
    // 2. Bluetooth LE-skanning och anslutning
    // -------------------------------------------------------------------------

    private fun requiredBlePermissions(): Array<String> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT
            )
        } else {
            arrayOf(
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION
            )
        }
    }

    private fun requestBlePermissionsAndScan() {
        val missing = requiredBlePermissions().filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            ensureBluetoothEnabledAndScan()
        } else {
            blePermissionLauncher.launch(missing.toTypedArray())
        }
    }

    private fun ensureBluetoothEnabledAndScan() {
        if (bleGnssManager.bluetoothAdapter == null) {
            Toast.makeText(this, "Denna enhet saknar Bluetooth.", Toast.LENGTH_LONG).show()
            return
        }
        if (!bleGnssManager.isBluetoothEnabled()) {
            val enableIntent = Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)
            enableBluetoothLauncher.launch(enableIntent)
            return
        }
        showBleScanDialog()
    }

    private fun showBleScanDialog() {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_ble_scan, null)
        val progress = view.findViewById<ProgressBar>(R.id.progressBleScan)
        val tvStatus = view.findViewById<TextView>(R.id.tvBleScanStatus)
        val btnRescan = view.findViewById<Button>(R.id.btnRescanBle)
        val listView = view.findViewById<ListView>(R.id.listBleDevices)
        val tvEmpty = view.findViewById<TextView>(R.id.tvBleEmpty)

        val currentItems = mutableListOf<BleDeviceItem>()
        val displayRows = mutableListOf<String>()
        var selectedAddress: String? = null

        val listAdapter = ArrayAdapter(
            this,
            android.R.layout.simple_list_item_single_choice,
            displayRows
        )
        listView.adapter = listAdapter

        listView.setOnItemClickListener { _, _, position, _ ->
            selectedAddress = currentItems.getOrNull(position)?.address
        }

        var scanTimeoutJob: Job? = null

        fun beginScan() {
            scanTimeoutJob?.cancel()
            progress.visibility = View.VISIBLE
            tvStatus.text = getString(R.string.ble_scanning)

            bleGnssManager.startScan(
                onDevicesUpdated = { devices ->
                    runOnUiThread {
                        currentItems.clear()
                        currentItems.addAll(devices)
                        displayRows.clear()
                        displayRows.addAll(devices.map { it.displayText() })
                        listAdapter.notifyDataSetChanged()

                        tvEmpty.visibility = if (devices.isEmpty()) View.VISIBLE else View.GONE

                        // Behåll användarens markering när RSSI-listan uppdateras
                        val selIdx = selectedAddress?.let { addr ->
                            currentItems.indexOfFirst { it.address == addr }
                        } ?: -1
                        if (selIdx >= 0) {
                            listView.setItemChecked(selIdx, true)
                        }
                    }
                },
                onError = { msg ->
                    runOnUiThread {
                        progress.visibility = View.GONE
                        tvStatus.text = msg
                    }
                }
            )

            scanTimeoutJob = lifecycleScope.launch {
                delay(BLE_SCAN_DURATION_MS)
                bleGnssManager.stopScan()
                progress.visibility = View.GONE
                tvStatus.text = "Skanning klar (${currentItems.size} enheter hittade)."
            }
        }

        btnRescan.setOnClickListener { beginScan() }

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.dialog_ble_title)
            .setView(view)
            .setPositiveButton(R.string.btn_ok, null)
            .setNegativeButton(R.string.btn_cancel) { d, _ ->
                d.dismiss()
            }
            .create()

        dialog.setOnShowListener {
            val okButton = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            okButton.setOnClickListener {
                val chosen = selectedAddress?.let { addr ->
                    currentItems.firstOrNull { it.address == addr }
                }
                if (chosen == null) {
                    Toast.makeText(this, "Välj en Bluetooth LE-enhet i listan.", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                scanTimeoutJob?.cancel()
                bleGnssManager.stopScan()
                dialog.dismiss()
                connectToBleDevice(chosen)
            }
            beginScan()
        }

        dialog.setOnDismissListener {
            scanTimeoutJob?.cancel()
            bleGnssManager.stopScan()
        }
        dialog.show()
    }

    private fun clearLiveGnssState() {
        ubxStreamDemuxer.clear()
        nmeaAssembler.clear()
        satelliteTracker.clear()
        latestGga = null
        latestFixQuality = null
        latestGst = null
        val sampleCount = positionAverager.current()?.sampleCount ?: 0
        runOnUiThread {
            binding.tvGnssInfo.text = "Fix: Väntar på GNSS-data • Medelvärde: $sampleCount mätningar"
            binding.etCurrentNorthing.setText(R.string.coord_placeholder)
            binding.etCurrentEasting.setText(R.string.coord_placeholder)
            binding.etCurrentHeight.setText(R.string.coord_placeholder)
            binding.skyplotView.clear()
            binding.etDopSolution.setText(R.string.dop_solution_placeholder)
        }
    }

    private fun connectToBleDevice(deviceItem: BleDeviceItem) {
        if (ubxRawLogger.isLogging) {
            stopUbxLogging(showToast = true)
        }
        clearLiveGnssState()
        bleGnssManager.connect(
            deviceItem = deviceItem,
            listener = object : BleGnssManager.ConnectionListener {
                override fun onConnecting(deviceName: String) {
                    runOnUiThread {
                        binding.tvBleStatus.text = "Bluetooth: Ansluter till $deviceName…"
                        binding.tvBleStatus.setTextColor(getColor(R.color.status_warn))
                    }
                }

                override fun onConnected(deviceName: String, address: String, canWriteRtcm: Boolean) {
                    runOnUiThread {
                        val rtcmNote = if (canWriteRtcm) "RTCM TX/RX" else "Endast NMEA RX"
                        binding.tvBleStatus.text = "Bluetooth: Ansluten till $deviceName ($rtcmNote)"
                        binding.tvBleStatus.setTextColor(getColor(R.color.status_ok))
                    }
                }

                override fun onDataReceived(bytes: ByteArray) {
                    val demuxed = ubxStreamDemuxer.feed(bytes)
                    if (demuxed.ubxFrames.isNotEmpty() && ubxRawLogger.isLogging) {
                        var latestStats: UbxLogStats? = null
                        for (frame in demuxed.ubxFrames) {
                            try {
                                latestStats = ubxRawLogger.writeFrame(frame)
                            } catch (e: Exception) {
                                val stopped = ubxRawLogger.stop()
                                runOnUiThread {
                                    updateUbxLogStoppedUi(stopped, errorMessage = e.message ?: "Skrivfel")
                                    Toast.makeText(
                                        this@MainActivity,
                                        "UBX-loggning stoppades p.g.a. skrivfel: ${e.message}",
                                        Toast.LENGTH_LONG
                                    ).show()
                                }
                                break
                            }
                        }
                        val now = System.currentTimeMillis()
                        if (latestStats != null && now - lastUbxUiUpdateMs >= 500L) {
                            lastUbxUiUpdateMs = now
                            val snap = latestStats
                            runOnUiThread {
                                if (ubxRawLogger.isLogging) {
                                    updateUbxLogActiveUi(snap)
                                }
                            }
                        }
                    }

                    if (demuxed.nonUbxBytes.isNotEmpty()) {
                        val sentences = nmeaAssembler.append(demuxed.nonUbxBytes)
                        for (sentence in sentences) {
                            handleIncomingNmeaSentence(sentence)
                        }
                    }
                }

                override fun onDisconnected(reason: String) {
                    val stoppedLog = ubxRawLogger.stop()
                    clearLiveGnssState()
                    runOnUiThread {
                        binding.tvBleStatus.text = "Bluetooth: Ej ansluten ($reason)"
                        binding.tvBleStatus.setTextColor(getColor(R.color.status_idle))
                        if (stoppedLog != null) {
                            updateUbxLogStoppedUi(stoppedLog)
                            Toast.makeText(
                                this@MainActivity,
                                "UBX-loggning avslutad (Bluetooth frånkopplad): ${stoppedLog.displayPath}",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                }

                override fun onError(message: String) {
                    if (!bleGnssManager.isConnected) {
                        clearLiveGnssState()
                    }
                    runOnUiThread {
                        binding.tvBleStatus.text = "Bluetooth: Fel – $message"
                        binding.tvBleStatus.setTextColor(getColor(R.color.danger))
                        Toast.makeText(this@MainActivity, message, Toast.LENGTH_LONG).show()
                    }
                }
            }
        )
    }

    // -------------------------------------------------------------------------
    // 3. NTRIP-anslutning och RTCM-korrektioner
    // -------------------------------------------------------------------------

    private fun toggleNtripConnection() {
        if (ntripClient.isConnected) {
            ntripClient.disconnect()
            updateNtripDisconnectedUi("NTRIP: Frånkopplad")
            return
        }

        val settings = settingsRepository.load()
        if (settings.casterHost.isBlank() || settings.mountpoint.isBlank()) {
            Toast.makeText(
                this,
                "Konfigurera NTRIP caster och station under Inställningar först.",
                Toast.LENGTH_LONG
            ).show()
            showSettingsDialog()
            return
        }

        totalRtcmBytes = 0L
        totalRtcmFrames = 0L
        lastRtcmStationId = null
        lastRtcmAntenna = null
        lastAntennaPcoMatch = null
        applyBaseAntennaPco = settings.applyBaseAntennaPco
        rtcm3Parser.reset()

        binding.tvNtripStatus.text = "NTRIP: Ansluter till ${settings.casterHost}/${settings.mountpoint}…"
        binding.tvNtripStatus.setTextColor(getColor(R.color.status_warn))
        binding.tvBaseAntennaInfo.visibility = View.GONE

        ntripClient.connect(
            settings = settings,
            initialGga = latestGga?.rawSentence,
            listener = object : NtripClient.Listener {
                override fun onConnected(mountpoint: String, protocolInfo: String) {
                    lastGgaSentToNtripMs = System.currentTimeMillis()
                    runOnUiThread {
                        binding.btnNtrip.text = getString(R.string.btn_ntrip_disconnect)
                        binding.tvNtripStatus.text = "NTRIP: Ansluten till $mountpoint ($protocolInfo)"
                        binding.tvNtripStatus.setTextColor(getColor(R.color.status_ok))
                        updateBaseAntennaUi()
                    }
                }

                override fun onRtcmDataReceived(data: ByteArray) {
                    // Skicka RTCM-korrektionerna vidare till GNSS-mottagaren över Bluetooth LE
                    bleGnssManager.writeRtcmData(data)

                    totalRtcmBytes += data.size
                    val messages = rtcm3Parser.feed(data)
                    if (messages.isNotEmpty()) {
                        totalRtcmFrames += messages.size
                        messages.firstOrNull { it.stationInfo != null }?.stationInfo?.let { info ->
                            lastRtcmStationId = info.stationId
                        }
                        messages.lastOrNull { it.antennaInfo != null }?.antennaInfo?.let { ant ->
                            val prev = lastRtcmAntenna
                            val changed = prev == null || prev.antennaDescriptor != ant.antennaDescriptor
                            lastRtcmAntenna = ant
                            if (changed || lastAntennaPcoMatch == null) {
                                lastAntennaPcoMatch = antennaPcoCatalog?.lookup(ant.antennaDescriptor)
                                runOnUiThread { updateBaseAntennaUi() }
                            }
                        }
                    }

                    val now = System.currentTimeMillis()
                    if (now - lastRtcmUiUpdateMs >= 500L) {
                        lastRtcmUiUpdateMs = now
                        val kb = totalRtcmBytes / 1024.0
                        val stText = lastRtcmStationId?.let { " • Ref #$it" }.orEmpty()
                        val mp = settings.mountpoint
                        runOnUiThread {
                            if (ntripClient.isConnected) {
                                binding.tvNtripStatus.text = String.format(
                                    Locale.US,
                                    "NTRIP: %s • %.1f kB (%d RTCM-paket%s)",
                                    mp,
                                    kb,
                                    totalRtcmFrames,
                                    stText
                                )
                            }
                        }
                    }
                }

                override fun onDisconnected(reason: String) {
                    runOnUiThread {
                        updateNtripDisconnectedUi("NTRIP: $reason")
                    }
                }

                override fun onError(message: String) {
                    runOnUiThread {
                        updateNtripDisconnectedUi("NTRIP: Fel – $message", isError = true)
                        Toast.makeText(this@MainActivity, message, Toast.LENGTH_LONG).show()
                    }
                }
            }
        )
    }

    private fun updateNtripDisconnectedUi(statusText: String, isError: Boolean = false) {
        lastRtcmAntenna = null
        lastAntennaPcoMatch = null
        binding.btnNtrip.text = getString(R.string.btn_ntrip)
        binding.tvNtripStatus.text = statusText
        binding.tvNtripStatus.setTextColor(
            getColor(if (isError) R.color.danger else R.color.status_idle)
        )
        binding.tvBaseAntennaInfo.visibility = View.GONE
    }

    private fun updateBaseAntennaUi() {
        if (!ntripClient.isConnected) {
            binding.tvBaseAntennaInfo.visibility = View.GONE
            return
        }

        binding.tvBaseAntennaInfo.visibility = View.VISIBLE
        val ant = lastRtcmAntenna
        if (ant == null) {
            binding.tvBaseAntennaInfo.text = "Basantenn: Väntar på RTCM 1007/1008/1033…"
            binding.tvBaseAntennaInfo.setTextColor(getColor(R.color.status_idle))
            return
        }

        val match = lastAntennaPcoMatch
        when {
            match != null && match.entry.isZeroAntenna -> {
                binding.tvBaseAntennaInfo.text =
                    "Basantenn: ${match.requestedDescriptor} • PCO 0,0 cm"
                binding.tvBaseAntennaInfo.setTextColor(getColor(R.color.text_secondary))
            }
            match != null && applyBaseAntennaPco -> {
                val fallbackNote = if (match.usedNoneRadomeFallback) ", NONE" else ""
                binding.tvBaseAntennaInfo.text =
                    "Basantenn: ${match.requestedDescriptor} • PCO ${formatSignedCm(match.entry.upMeters)} (aktiv$fallbackNote)"
                binding.tvBaseAntennaInfo.setTextColor(getColor(R.color.status_ok))
            }
            match != null -> {
                binding.tvBaseAntennaInfo.text =
                    "Basantenn: ${match.requestedDescriptor} • PCO ${formatSignedCm(match.entry.upMeters)} (avstängd)"
                binding.tvBaseAntennaInfo.setTextColor(getColor(R.color.status_warn))
            }
            antennaPcoCatalog == null -> {
                binding.tvBaseAntennaInfo.text =
                    "Basantenn: ${ant.antennaDescriptor} • Laddar EPN20/IGS20-tabell…"
                binding.tvBaseAntennaInfo.setTextColor(getColor(R.color.status_idle))
            }
            else -> {
                binding.tvBaseAntennaInfo.text =
                    "Basantenn: ${ant.antennaDescriptor} • Okänd i EPN20/IGS20 (ingen PCO)"
                binding.tvBaseAntennaInfo.setTextColor(getColor(R.color.status_warn))
            }
        }
    }

    private fun formatSignedCm(meters: Double): String {
        return String.format(Locale.US, "%+.1f cm", meters * 100.0).replace('.', ',')
    }

    // -------------------------------------------------------------------------
    // 4. NMEA-hantering (GGA, GSA, GSV, GST), SWEREF 99 TM + RH 2000 samt medelvärden
    // -------------------------------------------------------------------------

    private fun handleIncomingNmeaSentence(sentence: String) {
        val gga = NmeaParser.parseGga(sentence)
        if (gga != null) {
            handleIncomingGga(gga)
            return
        }

        val ggaFixOnly = NmeaParser.parseGgaFixQuality(sentence)
        if (ggaFixOnly != null) {
            latestFixQuality = ggaFixOnly
            if (ggaFixOnly == 0) {
                latestGga = null
                runOnUiThread {
                    binding.etCurrentNorthing.setText(R.string.coord_placeholder)
                    binding.etCurrentEasting.setText(R.string.coord_placeholder)
                    binding.etCurrentHeight.setText(R.string.coord_placeholder)
                    updateDopSolutionUi()
                }
            } else {
                runOnUiThread { updateDopSolutionUi() }
            }
            return
        }

        val gst = NmeaParser.parseGst(sentence)
        if (gst != null) {
            latestGst = gst
            runOnUiThread { updateDopSolutionUi() }
            return
        }

        val gsa = NmeaParser.parseGsa(sentence)
        if (gsa != null) {
            satelliteTracker.onGsa(gsa)
            val sats = satelliteTracker.currentSatellites()
            runOnUiThread {
                updateDopSolutionUi()
                if (sats.isNotEmpty()) {
                    binding.skyplotView.setSatellites(sats)
                }
            }
            return
        }

        val gsv = NmeaParser.parseGsv(sentence)
        if (gsv != null) {
            if (satelliteTracker.onGsv(gsv)) {
                val sats = satelliteTracker.currentSatellites()
                runOnUiThread {
                    binding.skyplotView.setSatellites(sats)
                }
            }
        }
    }

    private fun updateDopSolutionUi() {
        val dop = satelliteTracker.currentDop()
        val fixQ = latestFixQuality
        val fixLabel = fixQ?.let { GgaData.fixQualityLabel(it) } ?: "---"
        val modeSuffix = dop.fixModeLabel()
            .takeIf { it.isNotEmpty() && fixQ != null && fixQ > 0 }
            ?.let { " ($it)" }
            .orEmpty()
        val diffAgeStr = latestGga?.diffAgeSeconds?.let {
            String.format(Locale.US, "%.1f s", it)
        } ?: "---"

        val hdopStr = dop.hdop?.let { String.format(Locale.US, "%.2f", it) } ?: "---"
        val vdopStr = dop.vdop?.let { String.format(Locale.US, "%.2f", it) } ?: "---"
        val pdopStr = dop.pdop?.let { String.format(Locale.US, "%.2f", it) } ?: "---"

        val gst = latestGst
        val precisionLine = when {
            gst?.hrmsMeters != null && gst.vrmsMeters != null ->
                "Precision (GST 1σ): H ±${NmeaParser.formatAccuracyMeters(gst.hrmsMeters!!)}  •  V ±${NmeaParser.formatAccuracyMeters(gst.vrmsMeters!!)}"
            gst?.hrmsMeters != null ->
                "Precision (GST 1σ): H ±${NmeaParser.formatAccuracyMeters(gst.hrmsMeters!!)}"
            gst?.vrmsMeters != null ->
                "Precision (GST 1σ): V ±${NmeaParser.formatAccuracyMeters(gst.vrmsMeters!!)}"
            else ->
                "Precision (GST 1σ): ---"
        }

        binding.etDopSolution.setText(
            "Lösning: $fixLabel$modeSuffix  •  Korr.ålder: $diffAgeStr\nHDOP: $hdopStr  •  VDOP: $vdopStr  •  PDOP: $pdopStr\n$precisionLine"
        )
    }

    private fun updatePlotSpreadUi(avg: AveragedPosition?) {
        val hrms = avg?.hrmsMeters
        val vrms = avg?.vrmsMeters
        val sdN = avg?.stdDevNorthing
        val sdE = avg?.stdDevEasting
        if (avg == null || hrms == null || vrms == null || sdN == null || sdE == null) {
            binding.tvPlotSpread.setText(R.string.plot_spread_placeholder)
            return
        }
        binding.tvPlotSpread.text =
            "Faktisk spridning (1σ, n=${avg.sampleCount}): H ±${NmeaParser.formatAccuracyMeters(hrms)}  •  V ±${NmeaParser.formatAccuracyMeters(vrms)}\n" +
                "σN ±${NmeaParser.formatAccuracyMeters(sdN)}  •  σE ±${NmeaParser.formatAccuracyMeters(sdE)}"
    }

    private fun handleIncomingGga(gga: GgaData) {
        latestGga = gga
        latestFixQuality = gga.fixQuality
        satelliteTracker.onGgaHdop(gga.hdop)

        // Vidarebefordra NMEA GGA regelbundet till NTRIP-castern (för VRS/nätverks-RTK)
        if (ntripClient.isConnected) {
            val now = System.currentTimeMillis()
            if (now - lastGgaSentToNtripMs >= GGA_UPLINK_INTERVAL_MS) {
                lastGgaSentToNtripMs = now
                ntripClient.sendGga(gga.rawSentence)
            }
        }

        // När mottagaren har RTK/DGNSS-fix mot t.ex. SWEPOS ligger positionen redan i SWEREF 99.
        // Annars (fristående WGS 84) transformeras koordinaten först från WGS 84 till SWEREF 99.
        val isAlreadySweref99 = gga.isDifferentiallyCorrected && ntripClient.isConnected
        val activePco = if (isAlreadySweref99 && applyBaseAntennaPco) {
            lastAntennaPcoMatch?.entry
        } else {
            null
        }
        val inputGeodetic = GeodeticCoordinate(
            latitudeDeg = gga.latitudeDeg,
            longitudeDeg = gga.longitudeDeg,
            ellipsoidalHeightM = gga.ellipsoidalHeight
        )

        val model = geoidModel
        val currentRoverHeightM = roverAntennaHeightM
        val pos = Sweref99TmConverter.toSweref99TmAndRh2000(
            input = inputGeodetic,
            isAlreadySweref99 = isAlreadySweref99,
            geoidModel = model,
            fallbackMslHeight = gga.altitudeMsl,
            hasEllipsoidalHeight = gga.hasEllipsoidalHeight,
            basePcoNorthM = activePco?.northMeters ?: 0.0,
            basePcoEastM = activePco?.eastMeters ?: 0.0,
            basePcoUpM = activePco?.upMeters ?: 0.0,
            roverAntennaHeightM = currentRoverHeightM
        )
        latestSwerefPosition = pos

        val isInsideSwen17 = pos.geoidUndulation != null ||
            (model?.getGeoidUndulation(gga.latitudeDeg, gga.longitudeDeg) != null)
        val includeInAverage = PositionAverager.shouldIncludeInAverage(
            geoidModelLoaded = model != null,
            geoidLoadFailed = geoidLoadError != null,
            isInsideSwen17 = isInsideSwen17,
            hasSwen17Height = pos.geoidUndulation != null,
            averagerHasSwen17Samples = positionAverager.currentHeightUsesSwen17()
        )
        val avg = if (includeInAverage) {
            positionAverager.addSample(pos)
        } else {
            positionAverager.current()
        }

        runOnUiThread {
            binding.etCurrentNorthing.setText(String.format(Locale.US, "%.3f m", pos.northing))
            binding.etCurrentEasting.setText(String.format(Locale.US, "%.3f m", pos.easting))
            binding.etCurrentHeight.setText(String.format(Locale.US, "%.3f m", pos.rh2000Height))
            updateDopSolutionUi()
            requestJonosfarUpdate(force = false)
            maybeAutoFetchInitialOrtofoto(pos.northing, pos.easting)

            if (includeInAverage && avg != null) {
                binding.etNorthing.setText(String.format(Locale.US, "%.3f m", avg.meanNorthing))
                binding.etEasting.setText(String.format(Locale.US, "%.3f m", avg.meanEasting))
                binding.etHeight.setText(String.format(Locale.US, "%.3f m", avg.meanHeightRh2000))
                binding.btnSave.isEnabled = avg.sampleCount > 0
                updatePlotSpreadUi(avg)

                binding.positionPlotView.addPoint(
                    northing = pos.northing,
                    easting = pos.easting,
                    currentMeanN = avg.meanNorthing,
                    currentMeanE = avg.meanEasting
                )

                binding.ortofotoMapView.setMeanPosition(avg.meanNorthing, avg.meanEasting)
                updateTargetDistanceUi()
            }

            val datumLabel = if (isAlreadySweref99) "SWEREF 99 via NTRIP" else "WGS 84 → SWEREF 99"
            val sampleCount = avg?.sampleCount ?: 0
            val skippedNote = if (!includeInAverage) " • (ej med i medelvärde: saknar SWEN17)" else ""
            binding.tvGnssInfo.text = String.format(
                Locale.US,
                "Fix: %s (%d sat) • %s • Medelvärde: %d mätningar%s",
                gga.fixQualityLabel(),
                gga.satellites,
                datumLabel,
                sampleCount,
                skippedNote
            )

            val currentGeoidText = when {
                pos.geoidUndulation != null ->
                    String.format(Locale.US, "Geoidmodell: SWEN17_RH2000 (N = %.3f m)", pos.geoidUndulation)
                !gga.hasEllipsoidalHeight && isInsideSwen17 ->
                    "Geoidmodell: GGA saknar geoidseparation – visas som MSL (ej med i medelvärde)"
                !gga.hasEllipsoidalHeight ->
                    "Geoidmodell: GGA saknar geoidseparation – visar NMEA MSL-höjd"
                model == null && geoidLoadError != null ->
                    "Geoidmodell: Laddningsfel (${geoidLoadError}) – visar NMEA MSL-höjd"
                model == null ->
                    "Geoidmodell: Laddar SWEN17_RH2000… (väntar med medelvärde)"
                else ->
                    "Geoidmodell: Utanför SWEN17-området (visar NMEA MSL-höjd)"
            } + roverHeightSuffix(currentRoverHeightM)
            binding.tvCurrentGeoidInfo.text = currentGeoidText
            if (includeInAverage) {
                binding.tvGeoidInfo.text = currentGeoidText
            }
        }
    }

    // -------------------------------------------------------------------------
    // 5. Reset, Spara CSV & Avsluta
    // -------------------------------------------------------------------------

    private fun saveCurrentMeanToCsv() {
        val mean = positionAverager.current()
        if (mean == null) {
            binding.btnSave.isEnabled = false
            return
        }

        val dop = satelliteTracker.currentDop()
        val gst = latestGst
        val fixLabel = latestFixQuality?.let { GgaData.fixQualityLabel(it) } ?: "Okänd"

        binding.btnSave.isEnabled = false
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    PositionCsvExporter.saveMeanPosition(
                        context = applicationContext,
                        mean = mean,
                        fixLabel = fixLabel,
                        hdop = dop.hdop,
                        vdop = dop.vdop,
                        pdop = dop.pdop,
                        gstHrmsM = gst?.hrmsMeters,
                        gstVrmsM = gst?.vrmsMeters
                    )
                }
            }
            binding.btnSave.isEnabled = positionAverager.current() != null

            result.onSuccess { saved ->
                val verb = if (saved.appendedToExisting) "Lade till i" else "Skapade"
                Toast.makeText(
                    this@MainActivity,
                    "$verb ${saved.displayPath} (${saved.dateUtc} ${saved.timeUtc} UTC)",
                    Toast.LENGTH_LONG
                ).show()
            }.onFailure { err ->
                Toast.makeText(
                    this@MainActivity,
                    "Kunde inte spara CSV: ${err.message ?: "okänt fel"}",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun buildResetDialogMessage(): String {
        val count = positionAverager.current()?.sampleCount ?: 0
        return if (count > 0) {
            "Är du säker på att du vill nollställa medelvärdet ($count mätningar) och alla plottade punkter?"
        } else {
            "Är du säker på att du vill nollställa medelvärdesbildningen?"
        }
    }

    private fun confirmResetAverages() {
        var refreshJob: Job? = null
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.dialog_reset_title)
            .setMessage(buildResetDialogMessage())
            .setPositiveButton(R.string.btn_reset) { _, _ ->
                resetAverages()
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .create()

        dialog.setOnShowListener {
            refreshJob = lifecycleScope.launch {
                while (dialog.isShowing) {
                    delay(DIALOG_LIVE_REFRESH_MS)
                    if (!dialog.isShowing || isFinishing || isDestroyed) break
                    dialog.setMessage(buildResetDialogMessage())
                }
            }
        }
        dialog.setOnDismissListener {
            refreshJob?.cancel()
        }
        dialog.show()
    }

    private fun resetAverages() {
        positionAverager.reset()
        binding.btnSave.isEnabled = false
        binding.positionPlotView.clearPoints()
        binding.ortofotoMapView.clearMarker()
        binding.etNorthing.setText(R.string.coord_placeholder)
        binding.etEasting.setText(R.string.coord_placeholder)
        binding.etHeight.setText(R.string.coord_placeholder)
        updatePlotSpreadUi(null)
        updateTargetDistanceUi()
        updateIdleGeoidStatusUi()

        val fixInfo = latestGga?.let { "${it.fixQualityLabel()} (${it.satellites} sat)" } ?: "Väntar på GNSS-data"
        binding.tvGnssInfo.text = "Fix: $fixInfo • Medelvärde: 0 mätningar (nollställt)"
        Toast.makeText(this, "Medelvärden och plottade punkter nollställda", Toast.LENGTH_SHORT).show()
    }

    private fun buildStopUbxDialogMessage(stats: UbxLogStats): String {
        val elapsedSec = ((System.currentTimeMillis() - stats.startedAtMs).coerceAtLeast(0L)) / 1000L
        val dur = formatElapsedDuration(elapsedSec)
        val sizeText = UbxRawLogger.formatByteCount(stats.totalBytes)
        return "Är du säker på att du vill stoppa pågående UBX-loggning?\n\n" +
            "Fil: ${stats.fileName}\n" +
            "Tid: $dur • ${stats.totalFrames} paket ($sizeText)"
    }

    private fun confirmStopUbxLogging() {
        var refreshJob: Job? = null
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.dialog_stop_ubx_title)
            .setMessage(buildStopUbxDialogMessage(ubxRawLogger.currentStats()))
            .setPositiveButton(R.string.btn_stop) { _, _ ->
                if (ubxRawLogger.isLogging) {
                    stopUbxLogging(showToast = true)
                }
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .create()

        dialog.setOnShowListener {
            refreshJob = lifecycleScope.launch {
                while (dialog.isShowing) {
                    delay(DIALOG_LIVE_REFRESH_MS)
                    if (!dialog.isShowing || isFinishing || isDestroyed) break
                    if (!ubxRawLogger.isLogging) {
                        dialog.dismiss()
                        break
                    }
                    dialog.setMessage(buildStopUbxDialogMessage(ubxRawLogger.currentStats()))
                }
            }
        }
        dialog.setOnDismissListener {
            refreshJob?.cancel()
        }
        dialog.show()
    }

    private fun toggleUbxLogging() {
        if (ubxRawLogger.isLogging) {
            confirmStopUbxLogging()
            return
        }

        if (!bleGnssManager.isConnected) {
            Toast.makeText(
                this,
                "Anslut Bluetooth-enheten först innan du startar UBX-loggning.",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        binding.btnUbxLog.isEnabled = false
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { ubxRawLogger.start(applicationContext) }
            }
            binding.btnUbxLog.isEnabled = true

            result.onSuccess { stats ->
                lastUbxUiUpdateMs = 0L
                updateUbxLogActiveUi(stats)
                Toast.makeText(
                    this@MainActivity,
                    "UBX-loggning startad: ${stats.displayPath}",
                    Toast.LENGTH_SHORT
                ).show()
            }.onFailure { err ->
                Toast.makeText(
                    this@MainActivity,
                    "Kunde inte starta UBX-loggning: ${err.message ?: "okänt fel"}",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun stopUbxLogging(showToast: Boolean) {
        val stopped = ubxRawLogger.stop()
        updateUbxLogStoppedUi(stopped)
        if (showToast && stopped != null) {
            Toast.makeText(
                this,
                "UBX-logg sparad: ${stopped.displayPath} (${stopped.totalFrames} paket, ${UbxRawLogger.formatByteCount(stopped.totalBytes)})",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun updateUbxLogActiveUi(stats: UbxLogStats) {
        binding.btnUbxLog.text = getString(R.string.btn_ubx_log_stop)
        binding.btnUbxLog.backgroundTintList = ColorStateList.valueOf(getColor(R.color.status_warn))
        binding.btnUbxLog.setTextColor(getColor(android.R.color.white))

        val elapsedSec = ((System.currentTimeMillis() - stats.startedAtMs).coerceAtLeast(0L)) / 1000L
        val dur = formatElapsedDuration(elapsedSec)
        val sizeText = UbxRawLogger.formatByteCount(stats.totalBytes)
        binding.tvUbxLogStatus.text = if (stats.totalFrames == 0L) {
            "Loggar ${stats.fileName} (UTC) • $dur\nVäntar på UBX-paket (RAWX/SFRBX)…"
        } else {
            "Loggar ${stats.fileName} (UTC) • $dur\nRAWX: ${stats.rawxFrames} • SFRBX: ${stats.sfrbxFrames} • Totalt: ${stats.totalFrames} paket ($sizeText)"
        }
        binding.tvUbxLogStatus.setTextColor(getColor(R.color.status_ok))
    }

    private fun updateUbxLogStoppedUi(stats: UbxLogStats?, errorMessage: String? = null) {
        binding.btnUbxLog.text = getString(R.string.btn_ubx_log_start)
        binding.btnUbxLog.backgroundTintList = ColorStateList.valueOf(getColor(R.color.primary))
        binding.btnUbxLog.setTextColor(getColor(android.R.color.white))

        when {
            errorMessage != null -> {
                binding.tvUbxLogStatus.text = "Fel vid UBX-loggning: $errorMessage"
                binding.tvUbxLogStatus.setTextColor(getColor(R.color.danger))
            }
            stats != null -> {
                val sizeText = UbxRawLogger.formatByteCount(stats.totalBytes)
                binding.tvUbxLogStatus.text =
                    "Sparad: ${stats.displayPath}\nRAWX: ${stats.rawxFrames} • SFRBX: ${stats.sfrbxFrames} • Totalt: ${stats.totalFrames} paket ($sizeText)"
                binding.tvUbxLogStatus.setTextColor(getColor(R.color.status_idle))
            }
            else -> {
                binding.tvUbxLogStatus.setText(R.string.ubx_log_idle)
                binding.tvUbxLogStatus.setTextColor(getColor(R.color.status_idle))
            }
        }
    }

    private fun formatElapsedDuration(totalSeconds: Long): String {
        val hours = totalSeconds / 3600L
        val minutes = (totalSeconds % 3600L) / 60L
        val seconds = totalSeconds % 60L
        return if (hours > 0L) {
            String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.US, "%02d:%02d", minutes, seconds)
        }
    }

    private fun buildExitDialogMessage(): String {
        return if (ubxRawLogger.isLogging) {
            val stats = ubxRawLogger.currentStats()
            val elapsedSec = ((System.currentTimeMillis() - stats.startedAtMs).coerceAtLeast(0L)) / 1000L
            val dur = formatElapsedDuration(elapsedSec)
            val sizeText = UbxRawLogger.formatByteCount(stats.totalBytes)
            "Är du säker på att du vill avsluta appen?\n\n" +
                "Pågående UBX-loggning stoppas och sparas säkert:\n" +
                "Fil: ${stats.fileName}\n" +
                "Tid: $dur • ${stats.totalFrames} paket ($sizeText)"
        } else {
            "Är du säker på att du vill avsluta appen? Bluetooth och NTRIP kopplas ner."
        }
    }

    private fun confirmExitApplication() {
        var refreshJob: Job? = null
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.dialog_exit_title)
            .setMessage(buildExitDialogMessage())
            .setPositiveButton(R.string.btn_exit) { _, _ ->
                exitApplication()
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .create()

        dialog.setOnShowListener {
            refreshJob = lifecycleScope.launch {
                while (dialog.isShowing) {
                    delay(DIALOG_LIVE_REFRESH_MS)
                    if (!dialog.isShowing || isFinishing || isDestroyed) break
                    dialog.setMessage(buildExitDialogMessage())
                }
            }
        }
        dialog.setOnDismissListener {
            refreshJob?.cancel()
        }
        dialog.show()
    }

    private fun exitApplication() {
        val stoppedLog = shutdownAllConnections()
        if (stoppedLog != null) {
            Toast.makeText(
                applicationContext,
                "UBX-logg sparad: ${stoppedLog.displayPath} (${stoppedLog.totalFrames} paket, ${UbxRawLogger.formatByteCount(stoppedLog.totalBytes)})",
                Toast.LENGTH_LONG
            ).show()
        }
        finishAffinity()
    }

    private fun shutdownAllConnections(): UbxLogStats? {
        unregisterJonosfarNetworkCallback()
        ortoFetchJob?.cancel()
        jonosfarFetchJob?.cancel()
        val stoppedLog = ubxRawLogger.stop()
        bleGnssManager.disconnect()
        ntripClient.disconnect()
        return stoppedLog
    }

    override fun onStop() {
        ubxRawLogger.flush()
        super.onStop()
    }

    override fun onDestroy() {
        shutdownAllConnections()
        super.onDestroy()
    }

    companion object {
        private const val BLE_SCAN_DURATION_MS = 15_000L
        private const val GGA_UPLINK_INTERVAL_MS = 2_000L
        private const val DIALOG_LIVE_REFRESH_MS = 500L
    }
}
