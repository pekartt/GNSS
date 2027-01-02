package com.gnss.ntrip

import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.View
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.gnss.ntrip.data.PositionCsvExporter
import com.gnss.ntrip.data.RinexDownloadSource
import com.gnss.ntrip.data.SettingsRepository
import com.gnss.ntrip.data.UbxRawLogger
import com.gnss.ntrip.databinding.ActivityPostProcessBinding
import com.gnss.ntrip.geodesy.AntennaPcoCatalog
import com.gnss.ntrip.geodesy.Swen17GeoidModel
import com.gnss.ntrip.gnss.AveragedPosition
import com.gnss.ntrip.ppk.PpkConfig
import com.gnss.ntrip.ppk.PpkEngine
import com.gnss.ntrip.ppk.PpkFilterType
import com.gnss.ntrip.ppk.PpkNativeTools
import com.gnss.ntrip.ppk.PpkResult
import com.gnss.ntrip.ppk.RinexBaseDownloader
import com.gnss.ntrip.ppk.RinexCoordFrameHint
import com.gnss.ntrip.ppk.RinexHeaderInfo
import com.gnss.ntrip.ppk.RinexHeaderParser
import com.gnss.ntrip.ppk.RinexRemoteCandidate
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Locale

class PostProcessActivity : AppCompatActivity() {

    private lateinit var binding: ActivityPostProcessBinding
    private lateinit var settingsRepository: SettingsRepository

    @Volatile
    private var geoidModel: Swen17GeoidModel? = null

    @Volatile
    private var antennaPcoCatalog: AntennaPcoCatalog? = null

    private var roverUri: Uri? = null
    private var roverDisplayName: String = ""
    private var roverSizeBytes: Long = -1L
    private var roverDateUtc: LocalDate? = null
    private var roverHasEmbeddedNav: Boolean? = null
    private var baseUri: Uri? = null
    private var baseLocalFile: File? = null
    private var baseDisplayName: String = ""
    private var baseHeaderPreview: RinexHeaderInfo? = null
    private var navUri: Uri? = null
    private var navDisplayName: String? = null

    private var ppkJob: Job? = null
    private var baseDownloadJob: Job? = null
    private var lastResult: PpkResult? = null

    private val filterTypes = PpkFilterType.values().toList()
    private val elMaskOptions = listOf(10, 15, 20, 25, 30)
    private val snrMaskOptions = listOf(0, 25, 30, 35, 40)

    private val pickRoverLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            roverUri = uri
            val (name, size) = queryDisplayNameAndSize(uri)
            roverDisplayName = name
            roverSizeBytes = size
            roverDateUtc = RinexBaseDownloader.parseDateFromRoverName(name)
            roverHasEmbeddedNav = null
            val sizePart = if (size >= 0L) " (${UbxRawLogger.formatByteCount(size)})" else ""
            binding.tvRoverFileInfo.text = "Vald: $name$sizePart"
            binding.tvRoverFileInfo.setTextColor(getColor(R.color.status_ok))
            updateDownloadBaseButtonLabel()
            inspectRoverFileAsync(uri, name, size)
        }
    }

    private val pickBaseLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            baseDownloadJob?.cancel()
            baseUri = uri
            baseLocalFile = null
            val (name, size) = queryDisplayNameAndSize(uri)
            baseDisplayName = name
            val sizePart = if (size >= 0L) " (${UbxRawLogger.formatByteCount(size)})" else ""
            binding.tvBaseFileInfo.text = "Vald: $name$sizePart"
            binding.tvBaseFileInfo.setTextColor(getColor(R.color.status_ok))
            inspectBaseHeaderAsync(uri, name)
        }
    }

    private val pickNavLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            navUri = uri
            val (name, size) = queryDisplayNameAndSize(uri)
            navDisplayName = name
            val sizePart = if (size >= 0L) " (${UbxRawLogger.formatByteCount(size)})" else ""
            binding.tvNavFileInfo.text = "Vald navigationsfil: $name$sizePart"
            binding.tvNavFileInfo.setTextColor(getColor(R.color.status_ok))
            binding.btnClearNavFile.visibility = View.VISIBLE
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityPostProcessBinding.inflate(layoutInflater)
        setContentView(binding.root)

        settingsRepository = SettingsRepository(this)
        requestedOrientation = settingsRepository.loadScreenOrientation().activityInfoMode

        setupControls()
        loadReferenceModelsAsync()
    }

    private fun setupControls() {
        // Förifyll egen antennhöjd och bas-PCO från appens inställningar
        binding.etPpkRoverHeight.setText(settingsRepository.loadRoverAntennaHeightRaw())
        binding.cbPpkApplyBasePco.isChecked = settingsRepository.load().applyBaseAntennaPco

        // Filterläge
        binding.spinnerPpkFilter.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_item,
            filterTypes.map { it.label }
        ).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        binding.spinnerPpkFilter.setSelection(0) // Combined

        // Elevationsmask
        binding.spinnerPpkElMask.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_item,
            elMaskOptions.map { "$it°" }
        ).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        binding.spinnerPpkElMask.setSelection(elMaskOptions.indexOf(15).coerceAtLeast(0))

        // SNR-mask
        binding.spinnerPpkSnrMask.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_item,
            snrMaskOptions.map { if (it == 0) "Av (0 dBHz)" else "$it dBHz" }
        ).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        binding.spinnerPpkSnrMask.setSelection(0) // Av (0 dBHz)

        val backAction: () -> Unit = { handleNavigateBack() }
        binding.btnBackTop.setOnClickListener { backAction() }
        binding.btnBackBottom.setOnClickListener { backAction() }

        binding.btnPickRoverFile.setOnClickListener {
            pickRoverLauncher.launch(arrayOf("*/*"))
        }
        binding.btnPickBaseFile.setOnClickListener {
            pickBaseLauncher.launch(arrayOf("*/*"))
        }
        binding.btnDownloadBaseFile.setOnClickListener {
            onDownloadBaseFileClicked()
        }
        binding.btnCancelBaseDownload.setOnClickListener {
            baseDownloadJob?.cancel()
        }
        binding.btnPickNavFile.setOnClickListener {
            pickNavLauncher.launch(arrayOf("*/*"))
        }
        binding.btnClearNavFile.setOnClickListener {
            clearSelectedNavFile()
            updateNavSectionUi()
        }

        binding.cbPpkApplyBasePco.setOnCheckedChangeListener { _, _ ->
            updateBaseMetadataUi()
        }

        binding.btnRunPpk.setOnClickListener {
            startPostProcessing()
        }
        binding.btnCancelPpk.setOnClickListener {
            ppkJob?.cancel()
        }
        binding.btnSavePpkCsv.setOnClickListener {
            savePpkResultToCsv()
        }

        updateDownloadBaseButtonLabel()
    }

    private fun updateDownloadBaseButtonLabel() {
        val rinexSettings = settingsRepository.loadRinexDownload()
        val ntripSettings = settingsRepository.load()
        val station = RinexBaseDownloader.resolveEffectiveStation(
            rinexSettings.stationOverride,
            ntripSettings.mountpoint
        )
        val date = roverDateUtc
        val srcLabel = rinexSettings.source.shortLabel

        binding.btnDownloadBaseFile.text = when {
            station != null && date != null -> {
                val doy3 = String.format(Locale.US, "%03d", date.dayOfYear)
                "Hämta $station • ${date.year} dag $doy3 ($srcLabel)"
            }
            station != null -> "Hämta basfil ($station • $srcLabel)"
            date != null -> {
                val doy3 = String.format(Locale.US, "%03d", date.dayOfYear)
                "Hämta basfil • ${date.year} dag $doy3 ($srcLabel)"
            }
            else -> "Hämta basfil automatiskt ($srcLabel)"
        }
    }

    private fun onDownloadBaseFileClicked() {
        if (roverUri == null) {
            Toast.makeText(
                this,
                "Välj din .ubx-fil först så att datumet kan räknas ut.",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        val rinexSettings = settingsRepository.loadRinexDownload()
        val ntripSettings = settingsRepository.load()

        if (rinexSettings.source == RinexDownloadSource.SWEPOS_SFTP &&
            RinexBaseDownloader.resolveSweposCredentials(rinexSettings, ntripSettings) == null
        ) {
            MaterialAlertDialogBuilder(this)
                .setTitle("Swepos-inloggning saknas")
                .setMessage(
                    "För att hämta dygnsfiler från Swepos (sftp://swepos-open.lantmateriet.se) " +
                        "behöver du ange ditt användarnamn och lösenord från Swepos tjänsteportal under Inställningar."
                )
                .setPositiveButton(R.string.btn_ok, null)
                .show()
            return
        }

        val date = roverDateUtc
        if (date == null) {
            promptForUtcDateThenContinue { chosenDate ->
                roverDateUtc = chosenDate
                updateDownloadBaseButtonLabel()
                resolveStationAndStartBaseDownload(chosenDate)
            }
            return
        }

        resolveStationAndStartBaseDownload(date)
    }

    private fun promptForUtcDateThenContinue(onDateReady: (LocalDate) -> Unit) {
        val defaultDate = LocalDate.now(ZoneOffset.UTC).minusDays(1)
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT
            hint = "ÅÅÅÅ-MM-DD (t.ex. $defaultDate)"
            setText(defaultDate.toString())
            setPadding(48, 32, 48, 24)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Ange mätningens datum (UTC)")
            .setMessage("Datum kunde inte läsas ur filnamnet. Ange mätningens datum (ÅÅÅÅ-MM-DD):")
            .setView(input)
            .setPositiveButton("Fortsätt") { _, _ ->
                val parsed = runCatching { LocalDate.parse(input.text.toString().trim()) }.getOrNull()
                if (parsed == null) {
                    Toast.makeText(this, "Ogiltigt datumformat. Använd ÅÅÅÅ-MM-DD.", Toast.LENGTH_LONG).show()
                } else {
                    onDateReady(parsed)
                }
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    private fun resolveStationAndStartBaseDownload(dateUtc: LocalDate) {
        val rinexSettings = settingsRepository.loadRinexDownload()
        val ntripSettings = settingsRepository.load()
        val station = RinexBaseDownloader.resolveEffectiveStation(
            rinexSettings.stationOverride,
            ntripSettings.mountpoint
        )

        if (station != null) {
            startBaseFileLookupAndDownload(station, dateUtc)
            return
        }

        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
            hint = "t.ex. ONSA00SWE eller ONSA"
            setPadding(48, 32, 48, 24)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Ange basstation för RINEX")
            .setMessage(
                "Din NTRIP-station (${ntripSettings.mountpoint.ifBlank { "ej vald" }}) är ingen enskild " +
                    "RINEX-station. Ange 4 eller 9 tecken för basstationen (sparas i Inställningar):"
            )
            .setView(input)
            .setPositiveButton("Hämta") { _, _ ->
                val entered = input.text.toString().trim().uppercase(Locale.US)
                val normalized = RinexBaseDownloader.resolveEffectiveStation(entered, "")
                if (normalized == null || normalized.length < 4) {
                    Toast.makeText(this, "Ange minst 4 tecken (t.ex. ONSA eller ONSA00SWE).", Toast.LENGTH_LONG).show()
                } else {
                    settingsRepository.saveRinexDownload(rinexSettings.copy(stationOverride = normalized))
                    updateDownloadBaseButtonLabel()
                    startBaseFileLookupAndDownload(normalized, dateUtc)
                }
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    private fun setBaseDownloadingUi(downloading: Boolean, statusText: String? = null) {
        binding.btnDownloadBaseFile.isEnabled = !downloading && ppkJob?.isActive != true
        binding.btnPickBaseFile.isEnabled = !downloading && ppkJob?.isActive != true
        binding.btnCancelBaseDownload.visibility = if (downloading) View.VISIBLE else View.GONE
        binding.progressBaseDownload.visibility = if (downloading) View.VISIBLE else View.GONE
        if (statusText != null) {
            binding.tvBaseFileInfo.text = statusText
            binding.tvBaseFileInfo.setTextColor(
                getColor(if (statusText.startsWith("Fel:")) R.color.danger else R.color.status_idle)
            )
        }
    }

    private fun startBaseFileLookupAndDownload(stationQuery: String, dateUtc: LocalDate) {
        val rinexSettings = settingsRepository.loadRinexDownload()
        val ntripSettings = settingsRepository.load()
        val source = rinexSettings.source
        val sweposCreds = if (source == RinexDownloadSource.SWEPOS_SFTP) {
            RinexBaseDownloader.resolveSweposCredentials(rinexSettings, ntripSettings)
        } else {
            null
        }
        val doy3 = String.format(Locale.US, "%03d", dateUtc.dayOfYear)

        baseDownloadJob?.cancel()
        setBaseDownloadingUi(true, "Söker efter $stationQuery (${dateUtc.year} dag $doy3) på ${source.shortLabel}…")

        baseDownloadJob = lifecycleScope.launch {
            try {
                val searchResult = withContext(Dispatchers.IO) {
                    RinexBaseDownloader.searchCandidates(
                        source = source,
                        stationQuery = stationQuery,
                        dateUtc = dateUtc,
                        sweposCredentials = sweposCreds,
                        onStatus = { statusMsg ->
                            runOnUiThread {
                                if (!isDestroyed && !isFinishing) {
                                    binding.tvBaseFileInfo.text = statusMsg
                                }
                            }
                        }
                    )
                }

                val candidates = searchResult.candidates
                if (candidates.isEmpty()) {
                    setBaseDownloadingUi(false)
                    val detail = searchResult.diagnosticMessage
                        ?: "Ingen dygnsfil hittades för $stationQuery (${dateUtc.year} dag $doy3) på ${source.shortLabel}."
                    binding.tvBaseFileInfo.text = detail
                    binding.tvBaseFileInfo.setTextColor(getColor(R.color.status_warn))
                    Toast.makeText(
                        this@PostProcessActivity,
                        searchResult.diagnosticMessage
                            ?: "Ingen fil hittades för $stationQuery dag $doy3. Dygnsfiler publiceras normalt dagen efter mätningen.",
                        Toast.LENGTH_LONG
                    ).show()
                    return@launch
                }

                if (searchResult.isStationFallbackList) {
                    setBaseDownloadingUi(false)
                    showSearchableStationPickerDialog(
                        candidates = candidates,
                        stationQuery = stationQuery,
                        year = dateUtc.year,
                        doy3 = doy3,
                        sweposCreds = sweposCreds
                    )
                } else if (candidates.size == 1) {
                    downloadCandidateAndSelect(candidates.first(), sweposCreds)
                } else {
                    setBaseDownloadingUi(false)
                    showCandidatePickerDialog(candidates, stationQuery, sweposCreds)
                }
            } catch (_: CancellationException) {
                setBaseDownloadingUi(false, "Hämtning av basfil avbröts.")
            } catch (e: Exception) {
                val msg = e.message ?: e.javaClass.simpleName
                setBaseDownloadingUi(false, "Fel: $msg")
                Toast.makeText(
                    this@PostProcessActivity,
                    "Kunde inte hämta basfil: $msg",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun launchCandidateDownload(
        chosen: RinexRemoteCandidate,
        sweposCreds: Pair<String, String>?
    ) {
        baseDownloadJob?.cancel()
        baseDownloadJob = lifecycleScope.launch {
            try {
                downloadCandidateAndSelect(chosen, sweposCreds)
            } catch (_: CancellationException) {
                setBaseDownloadingUi(false, "Hämtning av basfil avbröts.")
            } catch (e: Exception) {
                val msg = e.message ?: e.javaClass.simpleName
                setBaseDownloadingUi(false, "Fel: $msg")
                Toast.makeText(
                    this@PostProcessActivity,
                    "Nedladdning misslyckades: $msg",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun showCandidatePickerDialog(
        candidates: List<RinexRemoteCandidate>,
        stationQuery: String,
        sweposCreds: Pair<String, String>?
    ) {
        val labels = candidates.map { cand ->
            val tag = if (cand.isExactStationMatch) " ★" else ""
            val sizePart = if (cand.sizeBytes > 0L) " (${UbxRawLogger.formatByteCount(cand.sizeBytes)})" else ""
            "${cand.stationId9()}$tag$sizePart\n${cand.fileName}"
        }.toTypedArray()

        MaterialAlertDialogBuilder(this)
            .setTitle("Välj basfil ($stationQuery)")
            .setItems(labels) { _, which ->
                val chosen = candidates.getOrNull(which) ?: return@setItems
                launchCandidateDownload(chosen, sweposCreds)
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    private fun showSearchableStationPickerDialog(
        candidates: List<RinexRemoteCandidate>,
        stationQuery: String,
        year: Int,
        doy3: String,
        sweposCreds: Pair<String, String>?
    ) {
        val padPx = (16 * resources.displayMetrics.density).toInt()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padPx, padPx / 2, padPx, 0)
        }

        val info = TextView(this).apply {
            text = "Ingen fil på Swepos började på $stationQuery ($year dag $doy3). " +
                "Hittade ${candidates.size} Swepos-filer — sök och välj station nedan:"
            textSize = 13f
            setTextColor(getColor(R.color.text_secondary))
        }
        container.addView(info)

        val searchBox = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
            hint = "Sök stationskod (t.ex. ONSA, BORA, MART)…"
            isSingleLine = true
        }
        container.addView(searchBox)

        val filtered = candidates.toMutableList()
        fun formatRow(c: RinexRemoteCandidate): String {
            val sizePart = if (c.sizeBytes > 0L) " (${UbxRawLogger.formatByteCount(c.sizeBytes)})" else ""
            return "${c.stationId9()}$sizePart — ${c.fileName}"
        }

        val adapter = ArrayAdapter(
            this,
            android.R.layout.simple_list_item_1,
            filtered.map { formatRow(it) }.toMutableList()
        )
        val listView = ListView(this).apply {
            this.adapter = adapter
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (340 * resources.displayMetrics.density).toInt()
            )
        }
        container.addView(listView)

        searchBox.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val q = s?.toString().orEmpty().trim().uppercase(Locale.US)
                filtered.clear()
                if (q.isEmpty()) {
                    filtered.addAll(candidates)
                } else {
                    filtered.addAll(
                        candidates.filter {
                            it.stationId9().contains(q) || it.fileName.uppercase(Locale.US).contains(q)
                        }
                    )
                }
                adapter.clear()
                adapter.addAll(filtered.map { formatRow(it) })
                adapter.notifyDataSetChanged()
            }
        })

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle("Välj Swepos-station ($year dag $doy3)")
            .setView(container)
            .setNegativeButton(R.string.btn_cancel, null)
            .create()

        listView.setOnItemClickListener { _, _, position, _ ->
            val chosen = filtered.getOrNull(position) ?: return@setOnItemClickListener
            dialog.dismiss()
            launchCandidateDownload(chosen, sweposCreds)
        }

        dialog.show()
    }

    private suspend fun downloadCandidateAndSelect(
        candidate: RinexRemoteCandidate,
        sweposCreds: Pair<String, String>?
    ) {
        val cacheDir = File(filesDir, "ppk_base_cache")
        setBaseDownloadingUi(true, "Laddar ner ${candidate.fileName} (${candidate.displayOrigin()})…")

        val result = withContext(Dispatchers.IO) {
            var lastUiUpdateMs = 0L
            RinexBaseDownloader.downloadCandidate(
                candidate = candidate,
                cacheDir = cacheDir,
                sweposCredentials = sweposCreds,
                onProgress = { downloaded, total ->
                    val now = System.currentTimeMillis()
                    if (now - lastUiUpdateMs >= 150L || (total > 0L && downloaded >= total)) {
                        lastUiUpdateMs = now
                        val dlStr = UbxRawLogger.formatByteCount(downloaded)
                        val progressMsg = if (total > 0L) {
                            val pct = ((downloaded * 100L) / total).coerceIn(0L, 100L)
                            "Laddar ner ${candidate.fileName}: $dlStr / ${UbxRawLogger.formatByteCount(total)} ($pct %)"
                        } else {
                            "Laddar ner ${candidate.fileName}: $dlStr…"
                        }
                        runOnUiThread {
                            if (!isDestroyed && !isFinishing) {
                                binding.tvBaseFileInfo.text = progressMsg
                            }
                        }
                    }
                }
            )
        }

        setBaseDownloadingUi(false)
        baseUri = null
        baseLocalFile = result.localFile
        baseDisplayName = result.candidate.fileName
        val sizePart = UbxRawLogger.formatByteCount(result.localFile.length())
        val originLabel = if (result.fromCache) {
            "lokal cache"
        } else {
            "hämtad från ${result.candidate.displayOrigin()}"
        }
        binding.tvBaseFileInfo.text = "Vald: ${result.candidate.fileName} ($sizePart) • $originLabel"
        binding.tvBaseFileInfo.setTextColor(getColor(R.color.status_ok))
        inspectBaseHeaderLocalFileAsync(result.localFile)
    }

    private fun handleNavigateBack() {
        if (ppkJob?.isActive == true || baseDownloadJob?.isActive == true) {
            MaterialAlertDialogBuilder(this)
                .setTitle("Avbryt pågående arbete?")
                .setMessage("En hämtning eller efterberäkning pågår. Vill du avbryta och gå tillbaka till mätvyn?")
                .setPositiveButton("Avbryt & gå tillbaka") { _, _ ->
                    baseDownloadJob?.cancel()
                    ppkJob?.cancel()
                    finish()
                }
                .setNegativeButton(R.string.btn_cancel, null)
                .show()
        } else {
            finish()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        handleNavigateBack()
    }

    private fun loadReferenceModelsAsync() {
        lifecycleScope.launch(Dispatchers.IO) {
            geoidModel = runCatching { Swen17GeoidModel.loadFromAssets(applicationContext) }.getOrNull()
            antennaPcoCatalog = runCatching { AntennaPcoCatalog.loadFromAssets(applicationContext) }.getOrNull()
            withContext(Dispatchers.Main) {
                if (baseHeaderPreview != null) {
                    updateBaseMetadataUi()
                }
            }
        }
    }

    private fun clearSelectedNavFile() {
        navUri = null
        navDisplayName = null
        binding.btnClearNavFile.visibility = View.GONE
    }

    private fun inspectRoverFileAsync(uri: Uri, displayName: String, size: Long) {
        val lower = displayName.lowercase(Locale.US)
        val isUbx = lower.endsWith(".ubx") || lower.endsWith(".ubx.gz")
        if (!isUbx) {
            roverHasEmbeddedNav = false
            updateNavSectionUi()
            return
        }

        lifecycleScope.launch(Dispatchers.IO) {
            val hasNav = runCatching {
                contentResolver.openInputStream(uri)?.use { stream ->
                    PpkEngine.ubxContainsNavigationData(stream)
                } ?: false
            }.getOrDefault(false)

            withContext(Dispatchers.Main) {
                if (roverUri != uri) return@withContext
                roverHasEmbeddedNav = hasNav
                val sizePart = if (size >= 0L) " (${UbxRawLogger.formatByteCount(size)})" else ""
                if (hasNav) {
                    binding.tvRoverFileInfo.text = "Vald: $displayName$sizePart • inkl. navigationsdata"
                    clearSelectedNavFile()
                } else {
                    binding.tvRoverFileInfo.text = "Vald: $displayName$sizePart • saknar navigationsdata (SFRBX)"
                }
                updateNavSectionUi()
            }
        }
    }

    private fun updateNavSectionUi() {
        val hasEmbeddedNav = roverHasEmbeddedNav
        if (roverUri == null || hasEmbeddedNav == true) {
            binding.layoutNavFileSection.visibility = View.GONE
            return
        }

        binding.layoutNavFileSection.visibility = View.VISIBLE
        if (navUri == null) {
            val isUbx = roverDisplayName.lowercase(Locale.US).let {
                it.endsWith(".ubx") || it.endsWith(".ubx.gz")
            }
            if (isUbx && hasEmbeddedNav == false) {
                binding.tvNavFileInfo.text =
                    "Rover-filen (.ubx) saknar navigationsdata (SFRBX) – välj separat navigationsfil (MN / .nav / .26p)."
                binding.tvNavFileInfo.setTextColor(getColor(R.color.status_warn))
            } else {
                binding.tvNavFileInfo.text =
                    "Välj separat navigationsfil (MN / .nav / .26p) om den inte redan ingår i basens ZIP-arkiv."
                binding.tvNavFileInfo.setTextColor(getColor(R.color.text_secondary))
            }
            binding.btnClearNavFile.visibility = View.GONE
        }
    }

    private fun applyBaseHeaderPreview(preview: RinexHeaderInfo?) {
        baseHeaderPreview = preview
        when (preview?.coordFrameHint) {
            RinexCoordFrameHint.SWEREF99_ETRS89 -> {
                binding.cbPpkBaseSweref99.isChecked = true
                binding.cbPpkBaseSweref99.visibility = View.GONE
            }
            RinexCoordFrameHint.ITRF_IGS -> {
                binding.cbPpkBaseSweref99.isChecked = false
                binding.cbPpkBaseSweref99.visibility = View.GONE
            }
            else -> {
                binding.cbPpkBaseSweref99.isChecked = true
                binding.cbPpkBaseSweref99.visibility = View.VISIBLE
            }
        }
        updateBaseMetadataUi()
    }

    private fun inspectBaseHeaderLocalFileAsync(localFile: File) {
        binding.tvBaseMetadataInfo.visibility = View.VISIBLE
        binding.tvBaseMetadataInfo.text = "Läser RINEX-huvud…"
        binding.tvBaseMetadataInfo.setTextColor(getColor(R.color.status_idle))

        lifecycleScope.launch(Dispatchers.IO) {
            val preview = runCatching { RinexHeaderParser.parseFile(localFile) }.getOrNull()
            withContext(Dispatchers.Main) {
                if (baseLocalFile != localFile) return@withContext
                applyBaseHeaderPreview(preview)
            }
        }
    }

    private fun inspectBaseHeaderAsync(uri: Uri, displayName: String) {
        binding.tvBaseMetadataInfo.visibility = View.VISIBLE
        binding.tvBaseMetadataInfo.text = "Läser RINEX-huvud…"
        binding.tvBaseMetadataInfo.setTextColor(getColor(R.color.status_idle))

        lifecycleScope.launch(Dispatchers.IO) {
            val preview = runCatching {
                val lower = displayName.lowercase(Locale.US)
                if (lower.endsWith(".zip")) {
                    null
                } else {
                    contentResolver.openInputStream(uri)?.use { stream ->
                        val temp = File(cacheDir, "base_header_preview.tmp")
                        BufferedOutputStream(FileOutputStream(temp)).use { out ->
                            val buf = ByteArray(16 * 1024)
                            var copied = 0
                            while (copied < 256 * 1024) {
                                val r = stream.read(buf)
                                if (r <= 0) break
                                out.write(buf, 0, r)
                                copied += r
                            }
                        }
                        try {
                            RinexHeaderParser.parseFile(temp)
                        } finally {
                            temp.delete()
                        }
                    }
                }
            }.getOrNull()

            withContext(Dispatchers.Main) {
                if (baseUri != uri) return@withContext
                applyBaseHeaderPreview(preview)
            }
        }
    }

    private fun updateBaseMetadataUi() {
        val header = baseHeaderPreview
        if (header == null) {
            if ((baseUri != null || baseLocalFile != null) && baseDisplayName.lowercase(Locale.US).endsWith(".zip")) {
                binding.tvBaseMetadataInfo.visibility = View.VISIBLE
                binding.tvBaseMetadataInfo.text = "ZIP-arkiv packas upp och läses vid beräkning."
                binding.tvBaseMetadataInfo.setTextColor(getColor(R.color.text_secondary))
            } else {
                binding.tvBaseMetadataInfo.visibility = View.GONE
            }
            return
        }

        val sb = StringBuilder()
        if (!header.markerName.isNullOrBlank()) {
            sb.append("Station: ${header.markerName}")
            if (header.isCompactRinex) sb.append(" (Compact RINEX .crx)")
            sb.append("\n")
        } else if (header.isCompactRinex) {
            sb.append("Format: Compact RINEX (.crx – packas upp automatiskt)\n")
        }

        val ant = header.antennaType
        if (!ant.isNullOrBlank()) {
            val match = antennaPcoCatalog?.lookup(ant)
            val deltaStr = String.format(Locale.US, "%.3f m", header.antennaDeltaH).replace('.', ',')
            val pcoText = when {
                match == null -> "okänd i EPN20"
                match.entry.isZeroAntenna -> "0,0 cm"
                binding.cbPpkApplyBasePco.isChecked -> {
                    val fb = if (match.usedNoneRadomeFallback) ", NONE" else ""
                    String.format(Locale.US, "%+.1f cm (aktiv$fb)", match.entry.upMeters * 100.0).replace('.', ',')
                }
                else -> String.format(Locale.US, "%+.1f cm (avstängd)", match.entry.upMeters * 100.0).replace('.', ',')
            }
            sb.append("Basantenn: $ant\nDELTA H: $deltaStr • PCO: $pcoText")
        } else {
            val deltaStr = String.format(Locale.US, "%.3f m", header.antennaDeltaH).replace('.', ',')
            sb.append("Basantenn: ej angiven i header • DELTA H: $deltaStr")
        }

        if (header.coordFrameHint != RinexCoordFrameHint.UNKNOWN) {
            sb.append("\nReferenssystem i header: ${header.coordFrameHint.label}")
        }
        if (header.approxPositionXyz == null) {
            sb.append("\nVarning: Saknar APPROX POSITION XYZ i header!")
        }

        binding.tvBaseMetadataInfo.visibility = View.VISIBLE
        binding.tvBaseMetadataInfo.text = sb.toString()
        binding.tvBaseMetadataInfo.setTextColor(
            getColor(
                if (header.approxPositionXyz == null || header.coordFrameHint == RinexCoordFrameHint.ITRF_IGS) {
                    R.color.status_warn
                } else {
                    R.color.text_secondary
                }
            )
        )
    }

    private fun startPostProcessing() {
        val rUri = roverUri
        val bUri = baseUri
        val bFile = baseLocalFile
        if (rUri == null) {
            Toast.makeText(this, "Välj din rover-fil (.ubx eller .rnx) först.", Toast.LENGTH_LONG).show()
            return
        }
        if (bUri == null && (bFile == null || !bFile.exists())) {
            Toast.makeText(this, "Välj eller hämta basstationens RINEX-fil först.", Toast.LENGTH_LONG).show()
            return
        }

        val roverHeightRaw = binding.etPpkRoverHeight.text?.toString().orEmpty().trim()
        val roverHeightM = SettingsRepository.parseAntennaHeightMeters(roverHeightRaw)
        if (roverHeightM == null) {
            binding.etPpkRoverHeight.error = "Ange giltig höjd i meter (≥ 0) eller lämna tomt"
            return
        }
        binding.etPpkRoverHeight.error = null

        val useGps = binding.cbSysGps.isChecked
        val useGlo = binding.cbSysGlo.isChecked
        val useGal = binding.cbSysGal.isChecked
        val useBds = binding.cbSysBds.isChecked
        if (!useGps && !useGlo && !useGal && !useBds) {
            Toast.makeText(this, "Välj minst ett satellitsystem.", Toast.LENGTH_SHORT).show()
            return
        }

        val filterType = filterTypes.getOrNull(binding.spinnerPpkFilter.selectedItemPosition)
            ?: PpkFilterType.COMBINED
        val elMask = elMaskOptions.getOrNull(binding.spinnerPpkElMask.selectedItemPosition) ?: 15
        val snrMask = snrMaskOptions.getOrNull(binding.spinnerPpkSnrMask.selectedItemPosition) ?: 0
        val applyBasePco = binding.cbPpkApplyBasePco.isChecked
        val baseSweref99 = binding.cbPpkBaseSweref99.isChecked
        val nUri = navUri
        val nName = navDisplayName

        setRunningUi(true, "Kopierar valda filer till arbetsmapp…")
        binding.cardPpkResult.visibility = View.GONE
        lastResult = null

        ppkJob?.cancel()
        ppkJob = lifecycleScope.launch {
            val workDir = File(cacheDir, "ppk_work_${System.currentTimeMillis()}")
            try {
                val result = withContext(Dispatchers.IO) {
                    workDir.mkdirs()
                    val roverLocal = copyUriToFile(rUri, File(workDir, "in_rover_${sanitizeName(roverDisplayName)}"))
                    val baseTarget = File(workDir, "in_base_${sanitizeName(baseDisplayName)}")
                    val baseLocal = if (bFile != null && bFile.exists()) {
                        bFile.copyTo(baseTarget, overwrite = true)
                    } else {
                        copyUriToFile(bUri!!, baseTarget)
                    }
                    val navLocal = if (nUri != null) {
                        copyUriToFile(nUri, File(workDir, "in_nav_${sanitizeName(nName ?: "nav.rnx")}"))
                    } else {
                        null
                    }

                    val geoid = geoidModel ?: runCatching {
                        Swen17GeoidModel.loadFromAssets(applicationContext)
                    }.getOrNull().also { geoidModel = it }

                    val catalog = antennaPcoCatalog ?: runCatching {
                        AntennaPcoCatalog.loadFromAssets(applicationContext)
                    }.getOrNull().also { antennaPcoCatalog = it }

                    val config = PpkConfig(
                        roverFile = roverLocal,
                        roverDisplayName = roverDisplayName,
                        baseFile = baseLocal,
                        baseDisplayName = baseDisplayName,
                        navFile = navLocal,
                        navDisplayName = nName,
                        roverAntennaHeightM = roverHeightM,
                        applyBaseAntennaPco = applyBasePco,
                        baseCoordinatesAreSweref99 = baseSweref99,
                        filterType = filterType,
                        elevationMaskDeg = elMask,
                        snrMaskDbHz = snrMask,
                        useGps = useGps,
                        useGlonass = useGlo,
                        useGalileo = useGal,
                        useBeidou = useBds
                    )

                    PpkEngine.runStaticPpk(
                        tools = PpkNativeTools.fromContext(applicationContext),
                        workDir = workDir,
                        config = config,
                        geoidModel = geoid,
                        pcoCatalog = catalog,
                        onProgress = { msg ->
                            runOnUiThread {
                                if (!isDestroyed && !isFinishing) {
                                    binding.tvPpkProgress.text = msg
                                }
                            }
                        }
                    )
                }

                lastResult = result
                setRunningUi(false, null)
                displayPpkResult(result)
            } catch (_: CancellationException) {
                setRunningUi(false, "Efterberäkningen avbröts.")
            } catch (e: Exception) {
                setRunningUi(false, "Fel: ${e.message ?: e.javaClass.simpleName}")
                Toast.makeText(
                    this@PostProcessActivity,
                    "Efterberäkning misslyckades: ${e.message ?: "okänt fel"}",
                    Toast.LENGTH_LONG
                ).show()
            } finally {
                runCatching { workDir.deleteRecursively() }
            }
        }
    }

    private fun setRunningUi(running: Boolean, statusMessage: String?) {
        val downloading = baseDownloadJob?.isActive == true
        binding.btnRunPpk.isEnabled = !running
        binding.btnPickRoverFile.isEnabled = !running
        binding.btnPickBaseFile.isEnabled = !running && !downloading
        binding.btnDownloadBaseFile.isEnabled = !running && !downloading
        binding.btnPickNavFile.isEnabled = !running
        binding.btnClearNavFile.isEnabled = !running
        binding.btnCancelPpk.visibility = if (running) View.VISIBLE else View.GONE
        binding.progressPpk.visibility = if (running) View.VISIBLE else View.GONE

        if (!statusMessage.isNullOrBlank()) {
            binding.tvPpkProgress.visibility = View.VISIBLE
            binding.tvPpkProgress.text = statusMessage
            binding.tvPpkProgress.setTextColor(
                getColor(if (statusMessage.startsWith("Fel:")) R.color.danger else R.color.text_secondary)
            )
        } else if (!running) {
            binding.tvPpkProgress.visibility = View.GONE
        }
    }

    private fun displayPpkResult(res: PpkResult) {
        val pos = res.sweref99Position
        val best = res.posSummary.bestEpoch
        val sum = res.posSummary

        binding.etPpkNorthing.setText(String.format(Locale.US, "%.3f m", pos.northing))
        binding.etPpkEasting.setText(String.format(Locale.US, "%.3f m", pos.easting))
        binding.etPpkHeight.setText(String.format(Locale.US, "%.3f m", pos.rh2000Height))

        val geoidLine = if (pos.geoidUndulation != null) {
            String.format(
                Locale.US,
                "Geoid: SWEN17_RH2000 (N = %.3f m) • Ellipsoid: %.3f m",
                pos.geoidUndulation,
                pos.ellipsoidalHeight
            )
        } else {
            String.format(Locale.US, "Geoid: Utanför SWEN17 (visar ellipsoidhöjd %.3f m)", pos.ellipsoidalHeight)
        }

        val pcoCm = String.format(Locale.US, "%+.1f cm", res.appliedBasePcoUpM * 100.0).replace('.', ',')
        val antDesc = res.baseHeader.antennaType ?: "ej angiven"
        val roverHeightStr = if (res.appliedRoverHeightM > 0.0) {
            String.format(Locale.US, "−%.3f m", res.appliedRoverHeightM).replace('.', ',')
        } else {
            "0,000 m (fascentrum)"
        }
        val datumStr = if (res.baseCoordinatesWereSweref99) "SWEREF 99 direkt" else "ITRF/WGS 84 → SWEREF 99"
        val elapsedSec = res.elapsedMs / 1000.0

        binding.tvPpkQualitySummary.text = buildString {
            appendLine(
                String.format(
                    Locale.US,
                    "Lösning: %s • %.1f %% Fix (%d / %d epoker)",
                    best.qualityLabel(),
                    sum.fixPercent,
                    sum.fixEpochs,
                    sum.totalEpochs
                ).replace('.', ',')
            )
            appendLine(
                String.format(
                    Locale.US,
                    "Satelliter: %d • Ratio: %.1f • Korr.ålder: %.1f s",
                    best.numSatellites,
                    best.ratio,
                    best.ageSec
                ).replace('.', ',')
            )
            appendLine(
                String.format(
                    Locale.US,
                    "Formell std (N / E / U): %.1f / %.1f / %.1f mm",
                    best.sdnM * 1000.0,
                    best.sdeM * 1000.0,
                    best.sduM * 1000.0
                ).replace('.', ',')
            )
            appendLine(geoidLine)
            appendLine("Basantenn: $antDesc • PCO: $pcoCm • DELTA H: ${String.format(Locale.US, "%.3f m", res.baseHeader.antennaDeltaH).replace('.', ',')}")
            appendLine("Egen fashöjd: $roverHeightStr • Datum: $datumStr")
            append(String.format(Locale.US, "Beräkningstid: %.1f s", elapsedSec).replace('.', ','))
        }

        binding.cardPpkResult.visibility = View.VISIBLE
        binding.scrollPostProcess.post {
            binding.scrollPostProcess.fullScroll(View.FOCUS_DOWN)
        }
    }

    private fun savePpkResultToCsv() {
        val res = lastResult ?: return
        val pos = res.sweref99Position
        val best = res.posSummary.bestEpoch
        val meanEquivalent = AveragedPosition(
            meanNorthing = pos.northing,
            meanEasting = pos.easting,
            meanHeightRh2000 = pos.rh2000Height,
            sampleCount = res.posSummary.totalEpochs,
            stdDevNorthing = best.sdnM,
            stdDevEasting = best.sdeM,
            stdDevHeight = best.sduM
        )
        val fixLabel = "PPK ${best.qualityLabel()}"

        binding.btnSavePpkCsv.isEnabled = false
        lifecycleScope.launch {
            val saveRes = withContext(Dispatchers.IO) {
                runCatching {
                    PositionCsvExporter.saveMeanPosition(
                        context = applicationContext,
                        mean = meanEquivalent,
                        fixLabel = fixLabel,
                        hdop = null,
                        vdop = null,
                        pdop = null,
                        gstHrmsM = null,
                        gstVrmsM = null
                    )
                }
            }
            binding.btnSavePpkCsv.isEnabled = true

            saveRes.onSuccess { saved ->
                val verb = if (saved.appendedToExisting) "Lade till i" else "Skapade"
                Toast.makeText(
                    this@PostProcessActivity,
                    "$verb ${saved.displayPath} (${saved.dateUtc} ${saved.timeUtc} UTC)",
                    Toast.LENGTH_LONG
                ).show()
            }.onFailure { err ->
                Toast.makeText(
                    this@PostProcessActivity,
                    "Kunde inte spara CSV: ${err.message ?: "okänt fel"}",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun copyUriToFile(uri: Uri, dest: File): File {
        contentResolver.openInputStream(uri)?.use { input ->
            BufferedOutputStream(FileOutputStream(dest)).use { out ->
                input.copyTo(out, bufferSize = 32 * 1024)
            }
        } ?: error("Kunde inte läsa vald fil ($uri).")
        return dest
    }

    private fun queryDisplayNameAndSize(uri: Uri): Pair<String, Long> {
        var name = uri.lastPathSegment?.substringAfterLast('/') ?: "fil"
        var size = -1L
        runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (nameIdx >= 0) {
                            cursor.getString(nameIdx)?.takeIf { it.isNotBlank() }?.let { name = it }
                        }
                        val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                        if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                            size = cursor.getLong(sizeIdx)
                        }
                    }
                }
        }
        return Pair(name, size)
    }

    private fun sanitizeName(name: String): String {
        return name.replace(Regex("[^A-Za-z0-9._-]"), "_").take(80).ifEmpty { "file" }
    }

    override fun onDestroy() {
        baseDownloadJob?.cancel()
        ppkJob?.cancel()
        super.onDestroy()
    }
}
