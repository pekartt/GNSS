package com.gnss.ntrip.ppk

import com.gnss.ntrip.data.NtripSettings
import com.gnss.ntrip.data.RinexDownloadSettings
import com.gnss.ntrip.data.RinexDownloadSource
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.JSch
import com.jcraft.jsch.SftpException
import com.jcraft.jsch.SftpProgressMonitor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.time.LocalDate
import java.util.Locale
import java.util.Properties

data class RinexRemoteCandidate(
    val fileName: String,
    val remotePathOrUrl: String,
    val source: RinexDownloadSource,
    val isExactStationMatch: Boolean,
    val sizeBytes: Long = -1L,
    val mirrorLabel: String = ""
) {
    fun stationId9(): String = fileName.substringBefore('_').uppercase(Locale.US)
    fun displayOrigin(): String = mirrorLabel.ifBlank { source.shortLabel }
}

data class RinexDownloadResult(
    val localFile: File,
    val candidate: RinexRemoteCandidate,
    val fromCache: Boolean
)

data class RinexSearchResult(
    val candidates: List<RinexRemoteCandidate>,
    val isStationFallbackList: Boolean = false,
    val diagnosticMessage: String? = null
)

/**
 * Hämtar dagliga RINEX 3-basfiler (*_MO.crx.gz / *_MO.rnx.gz) automatiskt från:
 * - EUREF (öppen HTTPS utan inloggning, med automatisk failover mellan 3 officiella speglar):
 *   1. EPN-HDC / ROB (Belgien, primär): https://gnss.be/api/v1/epn/station-data/<STATION9>
 *      samt direktarkiv https://epncb.oma.be/pub/RINEX/<ÅR>/<DOY>/ och https://gnss.be/pub/RINEX/<ÅR>/<DOY>/
 *   2. BEV (Österrike): https://gnss.bev.gv.at/at.gv.bev.dc/data/obs/<ÅR>/<DOY>/
 *   3. BKG (Tyskland): https://igs.bkg.bund.de/root_ftp/EUREF/obs/<ÅR>/<DOY>/ (+ IGS/obs/)
 * - Swepos (krypterad SFTP med Swepos-konto): sftp://swepos-open.lantmateriet.se/rinex3/<ÅR>/<DOY>/
 */
object RinexBaseDownloader {

    const val EPNCB_RINEX_BASE = "https://epncb.oma.be/pub/RINEX"
    const val GNSS_BE_RINEX_BASE = "https://gnss.be/pub/RINEX"
    const val GNSS_BE_API_BASE = "https://gnss.be/api/v1/epn/station-data"
    const val BEV_OBS_BASE = "https://gnss.bev.gv.at/at.gv.bev.dc/data/obs"
    const val BKG_EUREF_OBS_BASE = "https://igs.bkg.bund.de/root_ftp/EUREF/obs"
    const val BKG_IGS_OBS_BASE = "https://igs.bkg.bund.de/root_ftp/IGS/obs"
    const val SWEPOS_SFTP_HOST = "swepos-open.lantmateriet.se"
    const val SWEPOS_SFTP_PORT = 22

    private const val PROBE_CONNECT_TIMEOUT_MS = 6_000
    private const val PROBE_READ_TIMEOUT_MS = 15_000
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 45_000
    private const val MAX_PROBE_ATTEMPTS = 2
    private const val MAX_HTTP_ATTEMPTS = 3
    private const val MAX_CACHED_FILES = 20
    private const val HTTP_USER_AGENT = "Mozilla/5.0 (compatible; GnssNtripApp/1.34)"

    private const val MIRROR_EPN_HDC = "EUREF/EPN-HDC"
    private const val MIRROR_BEV = "EUREF/BEV"
    private const val MIRROR_BKG = "EUREF/BKG"

    private val REGEX_YYYYMMDD = Regex("""(?:^|[^0-9])(20\d{2})(0[1-9]|1[0-2])(0[1-9]|[12]\d|3[01])(?:[^0-9]|$)""")
    private val REGEX_YYYY_MM_DD = Regex("""(20\d{2})-(0[1-9]|1[0-2])-(0[1-9]|[12]\d|3[01])""")
    private val REGEX_RINEX3_DOY = Regex("""_[RS]_(20\d{2})([0-3]\d{2})\d{4}_""", RegexOption.IGNORE_CASE)
    private val REGEX_HREF = Regex("""href\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
    private val REGEX_STATION9 = Regex("""^[A-Z0-9]{4}\d{2}[A-Z]{3}$""")
    private val REGEX_EUREF_MOUNTPOINT10 = Regex("""^([A-Z0-9]{4}\d{2}[A-Z]{3})\d$""")
    private val REGEX_SHORT_MOUNTPOINT = Regex("""^([A-Z0-9]{4})\d?$""")

    private val NON_STATION_PREFIXES = listOf(
        "MSM", "RTCM", "VRS", "NEAR", "AUTO", "MAC", "FKP", "SWEPOS", "DGNSS", "NET", "RTK", "IMAX"
    )

    private sealed class ProbeOutcome {
        data class Found(val sizeBytes: Long) : ProbeOutcome()
        object NotFound : ProbeOutcome()
        data class HostError(val error: Exception) : ProbeOutcome()
    }

    /**
     * Läser datum (UTC) ur filnamn som t.ex. "20261230_101500.ubx", "2026-12-30.ubx"
     * eller RINEX 3-filnamn "XXXX00SWE_R_20263640000_01D_30S_MO.rnx".
     */
    fun parseDateFromRoverName(displayName: String): LocalDate? {
        val base = displayName.substringAfterLast('/').substringAfterLast('\\')

        REGEX_RINEX3_DOY.find(base)?.let { m ->
            val year = m.groupValues[1].toIntOrNull()
            val doy = m.groupValues[2].toIntOrNull()
            if (year != null && doy != null && doy in 1..366) {
                return runCatching { LocalDate.ofYearDay(year, doy) }.getOrNull()
            }
        }

        REGEX_YYYY_MM_DD.find(base)?.let { m ->
            val y = m.groupValues[1].toIntOrNull()
            val mo = m.groupValues[2].toIntOrNull()
            val d = m.groupValues[3].toIntOrNull()
            if (y != null && mo != null && d != null) {
                return runCatching { LocalDate.of(y, mo, d) }.getOrNull()
            }
        }

        REGEX_YYYYMMDD.find(base)?.let { m ->
            val y = m.groupValues[1].toIntOrNull()
            val mo = m.groupValues[2].toIntOrNull()
            val d = m.groupValues[3].toIntOrNull()
            if (y != null && mo != null && d != null) {
                return runCatching { LocalDate.of(y, mo, d) }.getOrNull()
            }
        }

        return null
    }

    /**
     * Plockar ut RINEX-stationskod (9 tecken eller 4 tecken) ur en NTRIP-mountpoint,
     * t.ex. "ONSA00SWE0" -> "ONSA00SWE" eller "ONSA0" -> "ONSA".
     * Returnerar null för nätverks-RTK-mountpoints som t.ex. "MSM_GNSS".
     */
    fun extractStationCodeFromMountpoint(mountpoint: String): String? {
        val cleaned = mountpoint.trim().uppercase(Locale.US)
        if (cleaned.length < 4 || cleaned.contains('_') || cleaned.contains('-')) return null
        if (NON_STATION_PREFIXES.any { cleaned.startsWith(it) }) return null

        REGEX_EUREF_MOUNTPOINT10.matchEntire(cleaned)?.let { m ->
            return m.groupValues[1]
        }
        if (REGEX_STATION9.matches(cleaned)) {
            return cleaned
        }
        REGEX_SHORT_MOUNTPOINT.matchEntire(cleaned)?.let { m ->
            return m.groupValues[1]
        }
        return null
    }

    /**
     * Bestämmer effektiv stationskod: manuell överstyrning först, annars härledd från NTRIP-mountpoint.
     */
    fun resolveEffectiveStation(overrideStation: String, ntripMountpoint: String): String? {
        val ov = overrideStation.trim().uppercase(Locale.US)
        if (ov.isNotEmpty()) {
            REGEX_EUREF_MOUNTPOINT10.matchEntire(ov)?.let { return it.groupValues[1] }
            return ov
        }
        return extractStationCodeFromMountpoint(ntripMountpoint)
    }

    /**
     * Avgör vilka inloggningsuppgifter som används mot Swepos SFTP:
     * egna Swepos-fält först, med automatisk fallback till NTRIP-inloggning om NTRIP-castern är Swepos.
     */
    fun resolveSweposCredentials(
        rinexSettings: RinexDownloadSettings,
        ntripSettings: NtripSettings
    ): Pair<String, String>? {
        if (rinexSettings.hasOwnSweposCredentials) {
            return Pair(rinexSettings.sweposUsername.trim(), rinexSettings.sweposPassword)
        }
        val hostLower = ntripSettings.casterHost.trim().lowercase(Locale.US)
        val isSweposHost = hostLower.contains("swepos") || hostLower.contains("lm.se") || hostLower.contains("lantmateriet")
        if (isSweposHost && ntripSettings.username.isNotBlank() && ntripSettings.password.isNotBlank()) {
            return Pair(ntripSettings.username.trim(), ntripSettings.password)
        }
        return null
    }

    fun buildBevDirectoryUrl(year: Int, doy: Int): String {
        val doy3 = String.format(Locale.US, "%03d", doy)
        return "$BEV_OBS_BASE/$year/$doy3/"
    }

    fun buildBkgDirectoryUrl(year: Int, doy: Int): String {
        val doy3 = String.format(Locale.US, "%03d", doy)
        return "$BKG_EUREF_OBS_BASE/$year/$doy3/"
    }

    fun buildEpncbDirectoryUrl(year: Int, doy: Int): String {
        val doy3 = String.format(Locale.US, "%03d", doy)
        return "$EPNCB_RINEX_BASE/$year/$doy3/"
    }

    fun buildGnssBeDirectoryUrl(year: Int, doy: Int): String {
        val doy3 = String.format(Locale.US, "%03d", doy)
        return "$GNSS_BE_RINEX_BASE/$year/$doy3/"
    }

    fun buildGnssBeStationApiUrl(station9: String, dateUtc: LocalDate): String {
        val st = station9.trim().uppercase(Locale.US)
        val iso = dateUtc.toString()
        return "$GNSS_BE_API_BASE/$st?rinexVersion=latest&startDate=$iso&endDate=$iso"
    }

    fun buildSweposDirectoryPath(year: Int, doy: Int): String {
        val doy3 = String.format(Locale.US, "%03d", doy)
        return "rinex3/$year/$doy3"
    }

    internal fun parseHtmlDirectoryLinks(html: String): List<String> {
        val out = LinkedHashSet<String>()
        for (m in REGEX_HREF.findAll(html)) {
            val href = m.groupValues[1].trim()
            if (href.isEmpty() || href.startsWith("?") || href.startsWith("#") || href.endsWith("/")) continue
            val clean = href.substringBefore('?').substringBefore('#').substringAfterLast('/')
            if (clean.isNotEmpty() && clean != "." && clean != "..") {
                out.add(clean)
            }
        }
        return out.toList()
    }

    /**
     * Tolkar JSON-svar från EPN-HDC REST API (https://gnss.be/api/v1/epn/station-data/<STATION9>).
     * Prioriterar RINEX 3/4 observationsfiler (*_MO.crx.gz / *_MO.rnx.gz).
     */
    internal fun parseGnssBeApiJson(
        jsonBody: String,
        stationQuery: String,
        year: Int,
        doy: Int
    ): List<RinexRemoteCandidate> {
        val trimmed = jsonBody.trim()
        if (trimmed.isEmpty()) return emptyList()

        val array = when {
            trimmed.startsWith("[") -> JSONArray(trimmed)
            trimmed.startsWith("{") -> {
                val obj = JSONObject(trimmed)
                obj.optJSONArray("data") ?: obj.optJSONArray("files") ?: return emptyList()
            }
            else -> return emptyList()
        }

        val queryUpper = stationQuery.trim().uppercase(Locale.US)
        val out = mutableListOf<RinexRemoteCandidate>()
        val seenUrls = HashSet<String>()

        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            val url = item.optString("url", "").trim()
            if (url.isEmpty() || !seenUrls.add(url)) continue

            val itemYear = item.optInt("year", year)
            val itemDoy = item.optInt("DOY", item.optInt("doy", doy))
            if (itemYear != year || itemDoy != doy) continue

            val fileName = item.optString("filename", "").trim().ifEmpty {
                url.substringBefore('?').substringAfterLast('/')
            }
            if (fileName.isEmpty()) continue

            val upper = fileName.uppercase(Locale.US)
            val isObsFile = upper.endsWith("_MO.CRX.GZ") ||
                upper.endsWith("_MO.RNX.GZ") ||
                upper.endsWith("_MO.CRX") ||
                upper.endsWith("_MO.RNX") ||
                Regex("""_[A-Z]O\.(?:CRX|RNX)(?:\.GZ)?$""").containsMatchIn(upper)
            if (!isObsFile) continue

            val stationFromItem = item.optString("stationId", "").trim().uppercase(Locale.US)
                .ifEmpty { upper.substringBefore('_') }
            val isExact = if (queryUpper.length >= 9) {
                stationFromItem == queryUpper
            } else {
                stationFromItem.startsWith(queryUpper)
            }

            out.add(
                RinexRemoteCandidate(
                    fileName = fileName,
                    remotePathOrUrl = url,
                    source = RinexDownloadSource.EUREF_BKG,
                    isExactStationMatch = isExact,
                    sizeBytes = -1L,
                    mirrorLabel = MIRROR_EPN_HDC
                )
            )
        }

        return out.sortedWith(
            compareByDescending<RinexRemoteCandidate> { it.isExactStationMatch }
                .thenByDescending { it.fileName.uppercase(Locale.US).contains("_01D_") }
                .thenByDescending { it.fileName.uppercase(Locale.US).contains("_R_") }
                .thenByDescending { it.fileName.uppercase(Locale.US).endsWith("_MO.CRX.GZ") }
                .thenBy { it.fileName }
        )
    }

    internal fun isSupportedRinexObsFileName(upperName: String): Boolean {
        return upperName.endsWith("_MO.CRX.GZ") ||
            upperName.endsWith("_MO.RNX.GZ") ||
            upperName.endsWith("_MO.CRX.ZIP") ||
            upperName.endsWith("_MO.RNX.ZIP") ||
            upperName.endsWith("_MO.CRX") ||
            upperName.endsWith("_MO.RNX")
    }

    /**
     * Filtrerar och rangordnar RINEX 3 observationsfiler (*_MO.crx.gz / *_MO.rnx.gz) för önskad station och dag.
     * Inkluderar både exakt 9-teckensmatch och ev. systerpelare med samma 4-teckens stationsprefix.
     */
    internal fun filterAndRankCandidates(
        fileNames: List<String>,
        stationQuery: String,
        year: Int,
        doy: Int,
        source: RinexDownloadSource,
        remotePrefix: String,
        sizeLookup: Map<String, Long> = emptyMap(),
        mirrorLabel: String = "",
        remotePathOverride: Map<String, String> = emptyMap()
    ): List<RinexRemoteCandidate> {
        val queryUpper = stationQuery.trim().uppercase(Locale.US)
        if (queryUpper.length < 4) return emptyList()
        val site4 = queryUpper.take(4)
        val doyTag = String.format(Locale.US, "%04d%03d", year, doy)

        val matched = fileNames.distinct().mapNotNull { name ->
            val upper = name.uppercase(Locale.US)
            if (!isSupportedRinexObsFileName(upper)) return@mapNotNull null
            if (!upper.contains(doyTag)) return@mapNotNull null
            if (!upper.startsWith(site4)) return@mapNotNull null

            val stationPart = upper.substringBefore('_')
            val isExact = if (queryUpper.length >= 9) {
                stationPart == queryUpper
            } else {
                stationPart.startsWith(queryUpper)
            }

            val fullRemote = remotePathOverride[name] ?: if (remotePrefix.endsWith("/")) {
                "$remotePrefix$name"
            } else {
                "$remotePrefix/$name"
            }
            RinexRemoteCandidate(
                fileName = name,
                remotePathOrUrl = fullRemote,
                source = source,
                isExactStationMatch = isExact,
                sizeBytes = sizeLookup[name] ?: -1L,
                mirrorLabel = mirrorLabel
            )
        }

        return matched.sortedWith(
            compareByDescending<RinexRemoteCandidate> { it.isExactStationMatch }
                .thenByDescending { it.fileName.uppercase(Locale.US).contains("_01D_") }
                .thenByDescending { it.fileName.uppercase(Locale.US).contains("_R_") }
                .thenByDescending { it.fileName.uppercase(Locale.US).endsWith("_MO.CRX.GZ") }
                .thenBy { it.fileName }
        )
    }

    /**
     * Swepos-specifik matchning:
     * - Om preferSweposStationList == true (ingen manuell Swepos-station vald): returnerar alla
     *   dagens Swepos-filer så användaren kan välja närmaste station sorterad efter avstånd.
     * - Annars:
     *   1. Exakt 9-teckens / 4-teckens stationsmatch (t.ex. 0BOR00SWE eller 0BOR).
     *   2. Översättning via SweposStationCatalog (t.ex. MAR6 -> 6MAR, ONSA -> 0ONS, SPT0 -> 0BOR).
     *   3. 3-bokstavsprefix om 4:e tecknet är en siffra.
     *   4. Fallback: samtliga dagens Swepos-filer för sökbar & avståndssorterad valdialog.
     */
    internal fun filterSweposCandidatesWithFallback(
        fileNames: List<String>,
        stationQuery: String,
        year: Int,
        doy: Int,
        remotePrefix: String,
        sizeLookup: Map<String, Long> = emptyMap(),
        remotePathOverride: Map<String, String> = emptyMap(),
        sweposCatalog: SweposStationCatalog? = null,
        preferSweposStationList: Boolean = false
    ): RinexSearchResult {
        val queryUpper = stationQuery.trim().uppercase(Locale.US)
        val site4 = queryUpper.take(4)
        val doyTag = String.format(Locale.US, "%04d%03d", year, doy)

        val resolvedCatalogFileIds: Set<String> = if (sweposCatalog != null && queryUpper.length >= 4) {
            sweposCatalog.resolveSweposFileIds(queryUpper).toSet()
        } else {
            emptySet()
        }

        val allObsForDay = fileNames.distinct().mapNotNull { name ->
            val upper = name.uppercase(Locale.US)
            if (!isSupportedRinexObsFileName(upper)) return@mapNotNull null
            if (!upper.contains(doyTag)) return@mapNotNull null
            val fullRemote = remotePathOverride[name] ?: if (remotePrefix.endsWith("/")) {
                "$remotePrefix$name"
            } else {
                "$remotePrefix/$name"
            }
            val filePrefix4 = upper.take(4)
            val isMatched = (site4.length == 4 && filePrefix4 == site4) ||
                (filePrefix4 in resolvedCatalogFileIds)
            RinexRemoteCandidate(
                fileName = name,
                remotePathOrUrl = fullRemote,
                source = RinexDownloadSource.SWEPOS_SFTP,
                isExactStationMatch = isMatched,
                sizeBytes = sizeLookup[name] ?: -1L
            )
        }.sortedWith(
            compareBy<RinexRemoteCandidate> { it.stationId9() }
                .thenByDescending { it.fileName.uppercase(Locale.US).contains("_01D_") }
                .thenByDescending { it.fileName.uppercase(Locale.US).contains("_R_") }
                .thenBy { it.fileName }
        )

        if (allObsForDay.isEmpty()) {
            val sample = fileNames.filter { it != "." && it != ".." }.take(5).joinToString(", ")
            val diag = if (sample.isNotEmpty()) {
                "Katalogen $remotePrefix hittades på Swepos (${fileNames.size} objekt), men inga RINEX 3-observationsfiler (*_MO.*) för $doyTag. Exempel: $sample"
            } else {
                "Katalogen $remotePrefix på Swepos var tom."
            }
            return RinexSearchResult(candidates = emptyList(), diagnosticMessage = diag)
        }

        if (preferSweposStationList) {
            return RinexSearchResult(
                candidates = allObsForDay,
                isStationFallbackList = true
            )
        }

        // Steg 1: Exakt 9-teckens / 4-teckens match (t.ex. 0BOR eller 0BOR00SWE)
        val exactOrSite4 = filterAndRankCandidates(
            fileNames = fileNames,
            stationQuery = stationQuery,
            year = year,
            doy = doy,
            source = RinexDownloadSource.SWEPOS_SFTP,
            remotePrefix = remotePrefix,
            sizeLookup = sizeLookup,
            remotePathOverride = remotePathOverride
        )
        if (exactOrSite4.isNotEmpty()) {
            return RinexSearchResult(candidates = exactOrSite4, isStationFallbackList = false)
        }

        // Steg 2: Översättning via SweposStationCatalog (t.ex. MAR6 -> 6MAR, ONSA -> 0ONS, SPT0 -> 0BOR)
        if (resolvedCatalogFileIds.isNotEmpty()) {
            val catalogMatched = allObsForDay.filter { it.fileName.uppercase(Locale.US).take(4) in resolvedCatalogFileIds }
            if (catalogMatched.isNotEmpty()) {
                return RinexSearchResult(candidates = catalogMatched, isStationFallbackList = false)
            }
        }

        // Steg 3: 3-bokstavsprefix för EUREF-namn där 4:e tecknet är en siffra (t.ex. MAR6 -> MART)
        if (site4.length == 4 && site4[3].isDigit()) {
            val site3 = site4.take(3)
            val prefix3 = allObsForDay.filter { it.fileName.uppercase(Locale.US).startsWith(site3) }
            if (prefix3.isNotEmpty()) {
                return RinexSearchResult(candidates = prefix3, isStationFallbackList = false)
            }
        }

        // Steg 4: Visa sökbar & avståndssorterad lista över alla Swepos-stationer som finns denna dag
        return RinexSearchResult(
            candidates = allObsForDay,
            isStationFallbackList = true
        )
    }

    /**
     * Söker efter tillgängliga basfiler på vald server (EUREF med automatisk reservspegel, eller Swepos SFTP).
     */
    suspend fun searchCandidates(
        source: RinexDownloadSource,
        stationQuery: String,
        dateUtc: LocalDate,
        sweposCredentials: Pair<String, String>? = null,
        sweposCatalog: SweposStationCatalog? = null,
        preferSweposStationList: Boolean = false,
        onStatus: ((String) -> Unit)? = null
    ): RinexSearchResult {
        currentCoroutineContext().ensureActive()
        return when (source) {
            RinexDownloadSource.EUREF_BKG -> RinexSearchResult(
                candidates = findEurefCandidates(stationQuery, dateUtc, onStatus)
            )
            RinexDownloadSource.SWEPOS_SFTP -> {
                val creds = sweposCredentials
                    ?: error("Ange användarnamn och lösenord för Swepos under Inställningar.")
                findSweposSftpCandidates(
                    stationQuery = stationQuery,
                    dateUtc = dateUtc,
                    username = creds.first,
                    password = creds.second,
                    sweposCatalog = sweposCatalog,
                    preferSweposStationList = preferSweposStationList,
                    onStatus = onStatus
                )
            }
        }
    }

    suspend fun findCandidates(
        source: RinexDownloadSource,
        stationQuery: String,
        dateUtc: LocalDate,
        sweposCredentials: Pair<String, String>? = null,
        onStatus: ((String) -> Unit)? = null
    ): List<RinexRemoteCandidate> {
        return searchCandidates(
            source = source,
            stationQuery = stationQuery,
            dateUtc = dateUtc,
            sweposCredentials = sweposCredentials,
            onStatus = onStatus
        ).candidates
    }

    /**
     * Laddar ner vald basfil (eller återanvänder direkt från lokal cache om den redan finns).
     */
    suspend fun downloadCandidate(
        candidate: RinexRemoteCandidate,
        cacheDir: File,
        sweposCredentials: Pair<String, String>? = null,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit
    ): RinexDownloadResult {
        currentCoroutineContext().ensureActive()
        cacheDir.mkdirs()

        val safeName = candidate.fileName.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val targetFile = File(cacheDir, safeName)
        if (targetFile.exists() && targetFile.length() > 1024L) {
            targetFile.setLastModified(System.currentTimeMillis())
            return RinexDownloadResult(targetFile, candidate, fromCache = true)
        }

        val partFile = File(cacheDir, "$safeName.part")
        if (partFile.exists()) partFile.delete()

        try {
            when (candidate.source) {
                RinexDownloadSource.EUREF_BKG -> {
                    downloadHttpFile(candidate.remotePathOrUrl, partFile, onProgress)
                }
                RinexDownloadSource.SWEPOS_SFTP -> {
                    val creds = sweposCredentials
                        ?: error("Ange användarnamn och lösenord för Swepos under Inställningar.")
                    downloadSftpFile(
                        remotePath = candidate.remotePathOrUrl,
                        destFile = partFile,
                        username = creds.first,
                        password = creds.second,
                        expectedSize = candidate.sizeBytes,
                        onProgress = onProgress
                    )
                }
            }

            if (!partFile.exists() || partFile.length() == 0L) {
                error("Nedladdad fil blev tom.")
            }
            if (targetFile.exists()) targetFile.delete()
            if (!partFile.renameTo(targetFile)) {
                partFile.copyTo(targetFile, overwrite = true)
                partFile.delete()
            }
            pruneCacheDir(cacheDir)
            return RinexDownloadResult(targetFile, candidate, fromCache = false)
        } catch (e: Throwable) {
            partFile.delete()
            throw e
        }
    }

    internal fun buildDirectProbeNames(station9: String, year: Int, doy: Int): List<String> {
        val q = station9.trim().uppercase(Locale.US)
        val doy3 = String.format(Locale.US, "%03d", doy)
        return listOf(
            "${q}_R_${year}${doy3}0000_01D_30S_MO.crx.gz",
            "${q}_S_${year}${doy3}0000_01D_30S_MO.crx.gz",
            "${q}_R_${year}${doy3}0000_01D_30S_MO.rnx.gz",
            "${q}_S_${year}${doy3}0000_01D_30S_MO.rnx.gz"
        )
    }

    internal fun isFastFailHostError(error: Throwable): Boolean {
        var cur: Throwable? = error
        while (cur != null) {
            if (cur is ConnectException ||
                cur is UnknownHostException ||
                cur is NoRouteToHostException ||
                cur is SocketTimeoutException
            ) {
                return true
            }
            cur = cur.cause
        }
        return false
    }

    private fun openCleanHttpConnection(
        urlStr: String,
        method: String,
        connectTimeoutMs: Int = CONNECT_TIMEOUT_MS,
        readTimeoutMs: Int = READ_TIMEOUT_MS
    ): HttpURLConnection {
        return (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            instanceFollowRedirects = true
            useCaches = false
            // Förhindrar "unexpected end of stream" från Androids OkHttp keep-alive-pool
            setRequestProperty("Connection", "close")
            setRequestProperty("Accept-Encoding", "identity")
            setRequestProperty("User-Agent", HTTP_USER_AGENT)
        }
    }

    private suspend fun <T> withHttpRetry(
        maxAttempts: Int = MAX_HTTP_ATTEMPTS,
        failFastOnUnreachable: Boolean = false,
        block: suspend () -> T
    ): T {
        var lastError: Exception? = null
        for (attempt in 1..maxAttempts) {
            currentCoroutineContext().ensureActive()
            try {
                return block()
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: IOException) {
                lastError = e
                if (failFastOnUnreachable && isFastFailHostError(e)) {
                    throw e
                }
                if (attempt < maxAttempts) {
                    kotlinx.coroutines.delay(400L * attempt)
                }
            }
        }
        throw lastError ?: IOException("Nätverksfel vid kontakt med servern.")
    }

    /**
     * Söker efter EUREF-basfil över tre officiella europeiska speglar med snabb failover:
     * 1. EPN-HDC / ROB (Belgien, förstahandsval): gnss.be REST API + direktarkiv epncb.oma.be & gnss.be
     * 2. BEV (Österrike): gnss.bev.gv.at/at.gv.bev.dc/data/obs/<ÅR>/<DOY>/
     * 3. BKG (Tyskland): igs.bkg.bund.de/root_ftp/EUREF/obs/<ÅR>/<DOY>/ (+ IGS/obs/)
     */
    private suspend fun findEurefCandidates(
        stationQuery: String,
        dateUtc: LocalDate,
        onStatus: ((String) -> Unit)?
    ): List<RinexRemoteCandidate> {
        val year = dateUtc.year
        val doy = dateUtc.dayOfYear
        val doy3 = String.format(Locale.US, "%03d", doy)
        val q = stationQuery.trim().uppercase(Locale.US)

        val mirrorErrors = mutableListOf<String>()
        var anyMirrorRespondedCleanly = false

        // --- Spegel 1: EPN-HDC / ROB (Belgien, förstahandsval) ---
        onStatus?.invoke("Söker efter $q ($year dag $doy3) på EPN-HDC (Belgien)…")
        var gnssBeApiRespondedCleanly = false
        var gnssBeHostDead = false
        if (q.length == 9) {
            val apiUrl = buildGnssBeStationApiUrl(q, dateUtc)
            try {
                val apiCandidates = fetchGnssBeApiCandidates(apiUrl, q, year, doy)
                gnssBeApiRespondedCleanly = true
                anyMirrorRespondedCleanly = true
                if (apiCandidates.isNotEmpty()) {
                    return apiCandidates
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                gnssBeHostDead = true
                mirrorErrors.add("gnss.be API: ${e.message ?: e.javaClass.simpleName}")
            }
        }

        val epnDirs = buildList {
            add(buildEpncbDirectoryUrl(year, doy))
            if (!gnssBeHostDead) {
                add(buildGnssBeDirectoryUrl(year, doy))
            }
        }
        val epnResult = searchHttpMirror(
            stationQuery = q,
            year = year,
            doy = doy,
            directoryUrls = epnDirs,
            mirrorLabel = MIRROR_EPN_HDC,
            allowDirectoryFallback = !gnssBeApiRespondedCleanly || q.length < 9
        )
        if (epnResult.candidates.isNotEmpty()) {
            return epnResult.candidates
        }
        val belgiumHadHostError = epnResult.hostError != null && !gnssBeApiRespondedCleanly
        if (epnResult.hostError != null) {
            val shortErr = epnResult.hostError.message ?: epnResult.hostError.javaClass.simpleName
            mirrorErrors.add("EPN-HDC: $shortErr")
        } else {
            anyMirrorRespondedCleanly = true
        }

        // --- Spegel 2: BEV (Österrike) ---
        onStatus?.invoke(
            if (belgiumHadHostError) {
                "EPN-HDC (Belgien) svarar inte – provar BEV (Österrike)…"
            } else {
                "Ingen träff i Belgien – provar BEV (Österrike)…"
            }
        )
        val bevResult = searchHttpMirror(
            stationQuery = q,
            year = year,
            doy = doy,
            directoryUrls = listOf(buildBevDirectoryUrl(year, doy)),
            mirrorLabel = MIRROR_BEV
        )
        if (bevResult.candidates.isNotEmpty()) {
            return bevResult.candidates
        }
        if (bevResult.hostError != null) {
            val shortErr = bevResult.hostError.message ?: bevResult.hostError.javaClass.simpleName
            mirrorErrors.add("BEV: $shortErr")
            onStatus?.invoke("BEV (Österrike) svarar inte – provar BKG (Tyskland)…")
        } else {
            anyMirrorRespondedCleanly = true
            onStatus?.invoke("Ingen träff hos BEV – provar BKG (Tyskland)…")
        }

        // --- Spegel 3: BKG (Tyskland) ---
        val bkgDirs = listOf(
            buildBkgDirectoryUrl(year, doy),
            "$BKG_IGS_OBS_BASE/$year/$doy3/"
        )
        val bkgResult = searchHttpMirror(
            stationQuery = q,
            year = year,
            doy = doy,
            directoryUrls = bkgDirs,
            mirrorLabel = MIRROR_BKG
        )
        if (bkgResult.candidates.isNotEmpty()) {
            return bkgResult.candidates
        }
        if (bkgResult.hostError != null) {
            val shortErr = bkgResult.hostError.message ?: bkgResult.hostError.javaClass.simpleName
            mirrorErrors.add("BKG: $shortErr")
        } else {
            anyMirrorRespondedCleanly = true
        }

        if (!anyMirrorRespondedCleanly && mirrorErrors.isNotEmpty()) {
            throw IOException("Ingen EUREF-server svarade (${mirrorErrors.joinToString("; ")})")
        }
        return emptyList()
    }

    private data class MirrorSearchResult(
        val candidates: List<RinexRemoteCandidate>,
        val hostError: Exception?
    )

    /**
     * Söker igenom en uppsättning katalog-URL:er på en HTTPS-spegel.
     * Om en värd inte svarar (t.ex. ConnectException / timeout) hoppas övriga filer på samma värd
     * över omedelbart så att failover till nästa spegel tar sekunder istället för minuter.
     */
    private suspend fun searchHttpMirror(
        stationQuery: String,
        year: Int,
        doy: Int,
        directoryUrls: List<String>,
        mirrorLabel: String,
        allowDirectoryFallback: Boolean = true
    ): MirrorSearchResult {
        val deadHosts = HashSet<String>()
        var lastHostError: Exception? = null
        var anyDirResponded = false

        // 1. Snabb direktprobe för 9-teckens stationsnamn (slipper ladda ner stora HTML-listor)
        if (stationQuery.length == 9) {
            val probeNames = buildDirectProbeNames(stationQuery, year, doy)
            for (name in probeNames) {
                for (dirUrl in directoryUrls) {
                    val host = runCatching { URL(dirUrl).host.lowercase(Locale.US) }.getOrDefault("")
                    if (host in deadHosts) continue

                    currentCoroutineContext().ensureActive()
                    val probeUrl = "$dirUrl$name"
                    when (val outcome = probeFileExists(probeUrl)) {
                        is ProbeOutcome.Found -> {
                            return MirrorSearchResult(
                                candidates = listOf(
                                    RinexRemoteCandidate(
                                        fileName = name,
                                        remotePathOrUrl = probeUrl,
                                        source = RinexDownloadSource.EUREF_BKG,
                                        isExactStationMatch = true,
                                        sizeBytes = outcome.sizeBytes,
                                        mirrorLabel = mirrorLabel
                                    )
                                ),
                                hostError = null
                            )
                        }
                        is ProbeOutcome.NotFound -> {
                            anyDirResponded = true
                        }
                        is ProbeOutcome.HostError -> {
                            lastHostError = outcome.error
                            if (host.isNotEmpty()) deadHosts.add(host)
                        }
                    }
                }
            }
        }

        // 2. HTML-kataloglistning som fallback (vid 4-teckens stationskod eller avvikande filnamn)
        if (allowDirectoryFallback) {
            for (dirUrl in directoryUrls) {
                val host = runCatching { URL(dirUrl).host.lowercase(Locale.US) }.getOrDefault("")
                if (host in deadHosts) continue
                currentCoroutineContext().ensureActive()
                try {
                    val links = withHttpRetry(
                        maxAttempts = MAX_PROBE_ATTEMPTS,
                        failFastOnUnreachable = true
                    ) {
                        fetchHtmlDirectoryLinks(dirUrl, mirrorLabel)
                    }
                    anyDirResponded = true
                    if (links.isEmpty()) continue
                    val ranked = filterAndRankCandidates(
                        fileNames = links,
                        stationQuery = stationQuery,
                        year = year,
                        doy = doy,
                        source = RinexDownloadSource.EUREF_BKG,
                        remotePrefix = dirUrl,
                        mirrorLabel = mirrorLabel
                    )
                    if (ranked.isNotEmpty()) {
                        return MirrorSearchResult(candidates = ranked, hostError = null)
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    lastHostError = e
                    if (host.isNotEmpty()) deadHosts.add(host)
                }
            }
        }

        return MirrorSearchResult(
            candidates = emptyList(),
            hostError = if (anyDirResponded) null else lastHostError
        )
    }

    private suspend fun fetchGnssBeApiCandidates(
        apiUrl: String,
        stationQuery: String,
        year: Int,
        doy: Int
    ): List<RinexRemoteCandidate> {
        val body = withHttpRetry(
            maxAttempts = MAX_PROBE_ATTEMPTS,
            failFastOnUnreachable = true
        ) {
            val conn = openCleanHttpConnection(
                urlStr = apiUrl,
                method = "GET",
                connectTimeoutMs = PROBE_CONNECT_TIMEOUT_MS,
                readTimeoutMs = PROBE_READ_TIMEOUT_MS
            ).apply {
                setRequestProperty("Accept", "application/json")
            }
            try {
                val code = conn.responseCode
                when {
                    code == HttpURLConnection.HTTP_NOT_FOUND || code == HttpURLConnection.HTTP_NO_CONTENT -> ""
                    code in 200..299 -> conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                    else -> throw IOException("EPN-HDC API svarade HTTP $code")
                }
            } finally {
                conn.disconnect()
            }
        }
        return parseGnssBeApiJson(body, stationQuery, year, doy)
    }

    private fun fetchHtmlDirectoryLinks(dirUrl: String, mirrorLabel: String): List<String> {
        val conn = openCleanHttpConnection(
            urlStr = dirUrl,
            method = "GET",
            connectTimeoutMs = PROBE_CONNECT_TIMEOUT_MS,
            readTimeoutMs = PROBE_READ_TIMEOUT_MS
        )
        return try {
            val code = conn.responseCode
            if (code == HttpURLConnection.HTTP_NOT_FOUND) {
                emptyList()
            } else if (code !in 200..299) {
                throw IOException("$mirrorLabel svarade HTTP $code för $dirUrl")
            } else {
                val html = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                parseHtmlDirectoryLinks(html)
            }
        } finally {
            conn.disconnect()
        }
    }

    /**
     * Kontrollerar om en exakt fil-URL finns på servern via HEAD (med fallback till Range-GET vid HTTP 405).
     * Skiljer tydligt mellan "filen saknas" (404/410) och "servern svarar inte" (ConnectException/timeout/5xx).
     */
    private suspend fun probeFileExists(urlStr: String): ProbeOutcome {
        return try {
            withHttpRetry(
                maxAttempts = MAX_PROBE_ATTEMPTS,
                failFastOnUnreachable = true
            ) {
                val conn = openCleanHttpConnection(
                    urlStr = urlStr,
                    method = "HEAD",
                    connectTimeoutMs = PROBE_CONNECT_TIMEOUT_MS,
                    readTimeoutMs = PROBE_READ_TIMEOUT_MS
                )
                try {
                    when (val code = conn.responseCode) {
                        in 200..299 -> ProbeOutcome.Found(conn.contentLengthLong)
                        HttpURLConnection.HTTP_NOT_FOUND, HttpURLConnection.HTTP_GONE -> ProbeOutcome.NotFound
                        HttpURLConnection.HTTP_BAD_METHOD -> probeFileExistsRangeGet(urlStr)
                        in 500..599 -> throw IOException("Serverfel HTTP $code")
                        else -> ProbeOutcome.NotFound
                    }
                } finally {
                    conn.disconnect()
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            ProbeOutcome.HostError(e)
        }
    }

    private fun probeFileExistsRangeGet(urlStr: String): ProbeOutcome {
        val conn = openCleanHttpConnection(
            urlStr = urlStr,
            method = "GET",
            connectTimeoutMs = PROBE_CONNECT_TIMEOUT_MS,
            readTimeoutMs = PROBE_READ_TIMEOUT_MS
        ).apply {
            setRequestProperty("Range", "bytes=0-0")
        }
        return try {
            val code = conn.responseCode
            when {
                code in 200..299 || code == HttpURLConnection.HTTP_PARTIAL -> {
                    val cr = conn.getHeaderField("Content-Range")
                    val totalFromRange = cr?.substringAfter('/', "")?.trim()?.toLongOrNull()
                    ProbeOutcome.Found(totalFromRange ?: conn.contentLengthLong)
                }
                code == HttpURLConnection.HTTP_NOT_FOUND || code == HttpURLConnection.HTTP_GONE -> {
                    ProbeOutcome.NotFound
                }
                code in 500..599 -> throw IOException("Serverfel HTTP $code")
                else -> ProbeOutcome.NotFound
            }
        } finally {
            conn.disconnect()
        }
    }

    private suspend fun downloadHttpFile(
        urlStr: String,
        destFile: File,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit
    ) {
        withHttpRetry(maxAttempts = MAX_HTTP_ATTEMPTS, failFastOnUnreachable = false) {
            val conn = openCleanHttpConnection(urlStr, "GET")
            try {
                val code = conn.responseCode
                if (code !in 200..299) {
                    throw IOException("Kunde inte ladda ner fil (HTTP $code).")
                }
                val total = conn.contentLengthLong
                val buf = ByteArray(32 * 1024)
                var downloaded = 0L
                conn.inputStream.use { input ->
                    BufferedOutputStream(FileOutputStream(destFile)).use { out ->
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val n = input.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                            downloaded += n
                            onProgress(downloaded, total)
                        }
                    }
                }
            } finally {
                conn.disconnect()
            }
        }
    }

    private fun sftpJoin(base: String, child: String): String {
        val cleanBase = base.trimEnd('/')
        val cleanChild = child.trimStart('/')
        return if (cleanBase.isEmpty()) "/$cleanChild" else "$cleanBase/$cleanChild"
    }

    private fun tryListSftpDir(
        channel: ChannelSftp,
        dirPath: String,
        restorePwd: String
    ): Pair<String, List<ChannelSftp.LsEntry>>? {
        return try {
            channel.cd(dirPath)
            val canonical = runCatching { channel.pwd() }.getOrDefault(dirPath)
            @Suppress("UNCHECKED_CAST")
            val raw = channel.ls(".") as? java.util.Vector<ChannelSftp.LsEntry>
            runCatching { channel.cd(restorePwd) }
            if (raw != null) Pair(canonical, raw.toList()) else null
        } catch (e: SftpException) {
            runCatching { channel.cd(restorePwd) }
            if (e.id == ChannelSftp.SSH_FX_NO_SUCH_FILE || e.id == ChannelSftp.SSH_FX_FAILURE) {
                null
            } else {
                throw e
            }
        }
    }

    private suspend fun findSweposSftpCandidates(
        stationQuery: String,
        dateUtc: LocalDate,
        username: String,
        password: String,
        sweposCatalog: SweposStationCatalog?,
        preferSweposStationList: Boolean,
        onStatus: ((String) -> Unit)?
    ): RinexSearchResult {
        val year = dateUtc.year
        val year2 = String.format(Locale.US, "%02d", year % 100)
        val doy = dateUtc.dayOfYear
        val doy3 = String.format(Locale.US, "%03d", doy)
        val relDir = buildSweposDirectoryPath(year, doy)

        onStatus?.invoke("Ansluter till Swepos SFTP ($SWEPOS_SFTP_HOST)…")

        val jsch = JSch()
        val session = jsch.getSession(username, SWEPOS_SFTP_HOST, SWEPOS_SFTP_PORT).apply {
            setPassword(password)
            val cfg = Properties()
            cfg["StrictHostKeyChecking"] = "no"
            cfg["PreferredAuthentications"] = "password,keyboard-interactive"
            setConfig(cfg)
            timeout = CONNECT_TIMEOUT_MS
        }

        var channel: ChannelSftp? = null
        try {
            currentCoroutineContext().ensureActive()
            session.connect(CONNECT_TIMEOUT_MS)
            channel = session.openChannel("sftp") as ChannelSftp
            channel.connect(CONNECT_TIMEOUT_MS)

            val startPwd = runCatching { channel.pwd() }.getOrDefault("/")
            onStatus?.invoke("Söker i $relDir på Swepos…")

            // 1. Snabb väg: prova direkt mot de vanligaste sökvägarna via cd + ls(".") (tål symlinks)
            val directPaths = linkedSetOf(
                relDir,
                "/$relDir",
                "RINEX3/$year/$doy3",
                "/RINEX3/$year/$doy3",
                "rinex3/$year2/$doy3",
                "/rinex3/$year2/$doy3"
            )
            var resolvedDir: String? = null
            var entries: List<ChannelSftp.LsEntry>? = null

            for (dir in directPaths) {
                currentCoroutineContext().ensureActive()
                val listed = tryListSftpDir(channel, dir, startPwd)
                if (listed != null) {
                    resolvedDir = listed.first
                    entries = listed.second
                    break
                }
            }

            // 2. Dynamisk sökning från SFTP-roten om standardsökvägen inte gav träff
            var diagnostic: String? = null
            if (resolvedDir == null || entries == null) {
                val rootListed = tryListSftpDir(channel, startPwd, startPwd)
                    ?: tryListSftpDir(channel, "/", startPwd)
                val rootEntries = rootListed?.second.orEmpty()
                    .filter { it.filename != null && it.filename != "." && it.filename != ".." }
                val rootBase = rootListed?.first ?: startPwd

                var rinex3Dir: String? = rootEntries
                    .firstOrNull { it.filename.equals("rinex3", ignoreCase = true) }
                    ?.let { sftpJoin(rootBase, it.filename) }

                // Kolla även en nivå ner i ev. underkataloger (t.ex. pub/rinex3, data/rinex3)
                if (rinex3Dir == null) {
                    for (entry in rootEntries.take(12)) {
                        currentCoroutineContext().ensureActive()
                        if (entry.attrs != null && !entry.attrs.isDir && !entry.attrs.isLink) continue
                        val subPath = sftpJoin(rootBase, entry.filename)
                        val subListed = tryListSftpDir(channel, subPath, startPwd) ?: continue
                        val match = subListed.second.firstOrNull {
                            it.filename.equals("rinex3", ignoreCase = true)
                        }
                        if (match != null) {
                            rinex3Dir = sftpJoin(subListed.first, match.filename)
                            break
                        }
                    }
                }

                if (rinex3Dir != null) {
                    val yearListed = tryListSftpDir(channel, rinex3Dir, startPwd)
                    val yearMatch = yearListed?.second.orEmpty().firstOrNull {
                        it.filename == "$year" || it.filename == year2
                    }
                    if (yearMatch != null) {
                        val yearPath = sftpJoin(yearListed!!.first, yearMatch.filename)
                        val doyListed = tryListSftpDir(channel, yearPath, startPwd)
                        val doyMatch = doyListed?.second.orEmpty().firstOrNull {
                            it.filename == doy3 || it.filename == "$doy"
                        }
                        if (doyMatch != null) {
                            val doyPath = sftpJoin(doyListed!!.first, doyMatch.filename)
                            val finalListed = tryListSftpDir(channel, doyPath, startPwd)
                            if (finalListed != null) {
                                resolvedDir = finalListed.first
                                entries = finalListed.second
                            }
                        } else {
                            diagnostic = "Katalogen $yearPath finns på Swepos, men dag $doy3 saknas ännu."
                        }
                    } else {
                        val availYears = yearListed?.second.orEmpty()
                            .mapNotNull { it.filename }
                            .filter { it != "." && it != ".." }
                            .sortedDescending()
                            .take(6)
                            .joinToString(", ")
                        diagnostic = "Katalogen $rinex3Dir finns på Swepos, men år $year saknas (tillgängliga: $availYears)."
                    }
                } else {
                    val rootNames = rootEntries.mapNotNull { it.filename }.take(10).joinToString(", ")
                    diagnostic = if (rootNames.isNotEmpty()) {
                        "Hittade inte katalogen $relDir på Swepos (rotkatalogen innehåller: $rootNames)."
                    } else {
                        "Kunde inte läsa några kataloger på Swepos SFTP (kontrollera behörighet på kontot)."
                    }
                }
            }

            if (resolvedDir == null || entries == null) {
                return RinexSearchResult(candidates = emptyList(), diagnosticMessage = diagnostic)
            }

            val names = mutableListOf<String>()
            val sizes = HashMap<String, Long>()
            val pathOverrides = HashMap<String, String>()
            val subDirs = mutableListOf<String>()

            for (e in entries) {
                val fname = e.filename ?: continue
                if (fname == "." || fname == "..") continue
                if (e.attrs != null && e.attrs.isDir) {
                    subDirs.add(fname)
                    continue
                }
                names.add(fname)
                sizes[fname] = e.attrs?.size ?: -1L
            }

            // Om dagskatalogen har underkataloger (t.ex. 30s/ eller obs/) och inga direkta _MO-filer:
            val hasDirectObs = names.any { isSupportedRinexObsFileName(it.uppercase(Locale.US)) }
            if (!hasDirectObs && subDirs.isNotEmpty()) {
                val qUpper = stationQuery.trim().uppercase(Locale.US)
                val prioritizedSubDirs = subDirs.sortedByDescending { d ->
                    val du = d.uppercase(Locale.US)
                    when {
                        du == qUpper || du == qUpper.take(4) -> 3
                        du == "30S" || du == "OBS" || du == "CRX" || du == "15S" -> 2
                        qUpper.length >= 3 && du.startsWith(qUpper.take(3)) -> 1
                        else -> 0
                    }
                }
                for (sub in prioritizedSubDirs.take(10)) {
                    currentCoroutineContext().ensureActive()
                    val subPath = sftpJoin(resolvedDir, sub)
                    val subListed = tryListSftpDir(channel, subPath, startPwd) ?: continue
                    for (se in subListed.second) {
                        val sfname = se.filename ?: continue
                        if (sfname == "." || sfname == "..") continue
                        if (se.attrs != null && se.attrs.isDir) continue
                        names.add(sfname)
                        sizes[sfname] = se.attrs?.size ?: -1L
                        pathOverrides[sfname] = sftpJoin(subListed.first, sfname)
                    }
                }
            }

            return filterSweposCandidatesWithFallback(
                fileNames = names,
                stationQuery = stationQuery,
                year = year,
                doy = doy,
                remotePrefix = resolvedDir,
                sizeLookup = sizes,
                remotePathOverride = pathOverrides,
                sweposCatalog = sweposCatalog,
                preferSweposStationList = preferSweposStationList
            )
        } finally {
            runCatching { channel?.disconnect() }
            runCatching { session.disconnect() }
        }
    }

    private suspend fun downloadSftpFile(
        remotePath: String,
        destFile: File,
        username: String,
        password: String,
        expectedSize: Long,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit
    ) {
        val jsch = JSch()
        val session = jsch.getSession(username, SWEPOS_SFTP_HOST, SWEPOS_SFTP_PORT).apply {
            setPassword(password)
            val cfg = Properties()
            cfg["StrictHostKeyChecking"] = "no"
            cfg["PreferredAuthentications"] = "password,keyboard-interactive"
            setConfig(cfg)
            timeout = CONNECT_TIMEOUT_MS
        }

        val ctx = currentCoroutineContext()
        var channel: ChannelSftp? = null
        try {
            ctx.ensureActive()
            session.connect(CONNECT_TIMEOUT_MS)
            channel = session.openChannel("sftp") as ChannelSftp
            channel.connect(CONNECT_TIMEOUT_MS)

            var downloaded = 0L
            var total = expectedSize
            var cancelled = false

            val monitor = object : SftpProgressMonitor {
                override fun init(op: Int, src: String?, dest: String?, max: Long) {
                    if (max > 0L) total = max
                    onProgress(0L, total)
                }

                override fun count(count: Long): Boolean {
                    downloaded += count
                    onProgress(downloaded, total)
                    return try {
                        ctx.ensureActive()
                        true
                    } catch (_: CancellationException) {
                        cancelled = true
                        false
                    }
                }

                override fun end() = Unit
            }

            BufferedOutputStream(FileOutputStream(destFile)).use { out ->
                channel.get(remotePath, out, monitor)
            }
            if (cancelled) {
                throw CancellationException("Nedladdningen avbröts.")
            }
        } finally {
            runCatching { channel?.disconnect() }
            runCatching { session.disconnect() }
        }
    }

    private fun pruneCacheDir(cacheDir: File) {
        val files = cacheDir.listFiles { f -> f.isFile && !f.name.endsWith(".part") } ?: return
        if (files.size <= MAX_CACHED_FILES) return
        files.sortedByDescending { it.lastModified() }
            .drop(MAX_CACHED_FILES)
            .forEach { it.delete() }
    }
}
