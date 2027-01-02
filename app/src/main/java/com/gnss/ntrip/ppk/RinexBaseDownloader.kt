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
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.time.LocalDate
import java.util.Locale
import java.util.Properties

data class RinexRemoteCandidate(
    val fileName: String,
    val remotePathOrUrl: String,
    val source: RinexDownloadSource,
    val isExactStationMatch: Boolean,
    val sizeBytes: Long = -1L
) {
    fun stationId9(): String = fileName.substringBefore('_').uppercase(Locale.US)
}

data class RinexDownloadResult(
    val localFile: File,
    val candidate: RinexRemoteCandidate,
    val fromCache: Boolean
)

/**
 * Hämtar dagliga RINEX 3-basfiler (*_MO.crx.gz / *_MO.rnx.gz) automatiskt från:
 * - EUREF / BKG (öppen HTTPS utan inloggning): https://igs.bkg.bund.de/root_ftp/EUREF/obs/<ÅR>/<DOY>/
 * - Swepos (krypterad SFTP med Swepos-konto):  sftp://swepos-open.lantmateriet.se/rinex3/<ÅR>/<DOY>/
 */
object RinexBaseDownloader {

    const val BKG_EUREF_OBS_BASE = "https://igs.bkg.bund.de/root_ftp/EUREF/obs"
    const val BKG_IGS_OBS_BASE = "https://igs.bkg.bund.de/root_ftp/IGS/obs"
    const val SWEPOS_SFTP_HOST = "swepos-open.lantmateriet.se"
    const val SWEPOS_SFTP_PORT = 22

    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 45_000
    private const val MAX_HTTP_ATTEMPTS = 3
    private const val MAX_CACHED_FILES = 20
    private const val HTTP_USER_AGENT = "Mozilla/5.0 (compatible; GnssNtripApp/1.31)"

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

    fun buildBkgDirectoryUrl(year: Int, doy: Int): String {
        val doy3 = String.format(Locale.US, "%03d", doy)
        return "$BKG_EUREF_OBS_BASE/$year/$doy3/"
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
        sizeLookup: Map<String, Long> = emptyMap()
    ): List<RinexRemoteCandidate> {
        val queryUpper = stationQuery.trim().uppercase(Locale.US)
        if (queryUpper.length < 4) return emptyList()
        val site4 = queryUpper.take(4)
        val doyTag = String.format(Locale.US, "%04d%03d", year, doy)

        val matched = fileNames.distinct().mapNotNull { name ->
            val upper = name.uppercase(Locale.US)
            val isMoObs = upper.endsWith("_MO.CRX.GZ") ||
                upper.endsWith("_MO.RNX.GZ") ||
                upper.endsWith("_MO.CRX") ||
                upper.endsWith("_MO.RNX")
            if (!isMoObs) return@mapNotNull null
            if (!upper.contains(doyTag)) return@mapNotNull null
            if (!upper.startsWith(site4)) return@mapNotNull null

            val stationPart = upper.substringBefore('_')
            val isExact = if (queryUpper.length >= 9) {
                stationPart == queryUpper
            } else {
                stationPart.startsWith(queryUpper)
            }

            val fullRemote = if (remotePrefix.endsWith("/")) {
                "$remotePrefix$name"
            } else {
                "$remotePrefix/$name"
            }
            RinexRemoteCandidate(
                fileName = name,
                remotePathOrUrl = fullRemote,
                source = source,
                isExactStationMatch = isExact,
                sizeBytes = sizeLookup[name] ?: -1L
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
     * Söker efter tillgängliga basfiler på vald server (EUREF/BKG HTTPS eller Swepos SFTP).
     */
    suspend fun findCandidates(
        source: RinexDownloadSource,
        stationQuery: String,
        dateUtc: LocalDate,
        sweposCredentials: Pair<String, String>? = null
    ): List<RinexRemoteCandidate> {
        currentCoroutineContext().ensureActive()
        return when (source) {
            RinexDownloadSource.EUREF_BKG -> findBkgCandidates(stationQuery, dateUtc)
            RinexDownloadSource.SWEPOS_SFTP -> {
                val creds = sweposCredentials
                    ?: error("Ange användarnamn och lösenord för Swepos under Inställningar.")
                findSweposSftpCandidates(stationQuery, dateUtc, creds.first, creds.second)
            }
        }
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

    private fun openCleanHttpConnection(urlStr: String, method: String): HttpURLConnection {
        return (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            instanceFollowRedirects = true
            useCaches = false
            // Förhindrar "unexpected end of stream" från Androids OkHttp keep-alive-pool mot BKG
            setRequestProperty("Connection", "close")
            setRequestProperty("Accept-Encoding", "identity")
            setRequestProperty("User-Agent", HTTP_USER_AGENT)
        }
    }

    private suspend fun <T> withHttpRetry(block: suspend () -> T): T {
        var lastError: Exception? = null
        for (attempt in 1..MAX_HTTP_ATTEMPTS) {
            currentCoroutineContext().ensureActive()
            try {
                return block()
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: java.io.IOException) {
                lastError = e
                if (attempt < MAX_HTTP_ATTEMPTS) {
                    kotlinx.coroutines.delay(500L * attempt)
                }
            }
        }
        throw lastError ?: java.io.IOException("Nätverksfel vid kontakt med servern.")
    }

    private suspend fun findBkgCandidates(
        stationQuery: String,
        dateUtc: LocalDate
    ): List<RinexRemoteCandidate> {
        val year = dateUtc.year
        val doy = dateUtc.dayOfYear
        val doy3 = String.format(Locale.US, "%03d", doy)
        val eurefDirUrl = buildBkgDirectoryUrl(year, doy)
        val igsDirUrl = "$BKG_IGS_OBS_BASE/$year/$doy3/"

        // 1. Snabb och stabil väg för 9-teckens stationsnamn (t.ex. XXXX00SWE):
        //    Prova direkt mot filens exakta URL utan att hämta den stora katalogsidan (tusentals filer).
        val q = stationQuery.trim().uppercase(Locale.US)
        if (q.length == 9) {
            val probeNames = buildDirectProbeNames(q, year, doy)
            for (baseDir in listOf(eurefDirUrl, igsDirUrl)) {
                for (name in probeNames) {
                    currentCoroutineContext().ensureActive()
                    val probeUrl = "$baseDir$name"
                    val size = probeFileExists(probeUrl)
                    if (size != null) {
                        return listOf(
                            RinexRemoteCandidate(
                                fileName = name,
                                remotePathOrUrl = probeUrl,
                                source = RinexDownloadSource.EUREF_BKG,
                                isExactStationMatch = true,
                                sizeBytes = size
                            )
                        )
                    }
                }
            }
        }

        // 2. Kataloglistning som fallback (t.ex. vid 4-teckens stationskod som "ONSA" eller annat filnamnsmönster)
        var lastDirError: Exception? = null
        for (dirUrl in listOf(eurefDirUrl, igsDirUrl)) {
            currentCoroutineContext().ensureActive()
            try {
                val links = withHttpRetry { fetchHtmlDirectoryLinks(dirUrl) }
                if (links.isEmpty()) continue
                val ranked = filterAndRankCandidates(
                    fileNames = links,
                    stationQuery = stationQuery,
                    year = year,
                    doy = doy,
                    source = RinexDownloadSource.EUREF_BKG,
                    remotePrefix = dirUrl
                )
                if (ranked.isNotEmpty()) return ranked
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                lastDirError = e
            }
        }

        if (lastDirError != null) {
            throw lastDirError
        }
        return emptyList()
    }

    private fun fetchHtmlDirectoryLinks(dirUrl: String): List<String> {
        val conn = openCleanHttpConnection(dirUrl, "GET")
        return try {
            val code = conn.responseCode
            if (code == HttpURLConnection.HTTP_NOT_FOUND) {
                emptyList()
            } else if (code !in 200..299) {
                error("EUREF/BKG svarade HTTP $code för $dirUrl")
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
     * Returnerar filstorlek i bytes (>= -1) om den finns, annars null.
     */
    private suspend fun probeFileExists(urlStr: String): Long? {
        return try {
            withHttpRetry {
                val conn = openCleanHttpConnection(urlStr, "HEAD")
                try {
                    when (val code = conn.responseCode) {
                        in 200..299 -> conn.contentLengthLong
                        HttpURLConnection.HTTP_NOT_FOUND, HttpURLConnection.HTTP_GONE -> null
                        HttpURLConnection.HTTP_BAD_METHOD -> probeFileExistsRangeGet(urlStr)
                        else -> null
                    }
                } finally {
                    conn.disconnect()
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            null
        }
    }

    private fun probeFileExistsRangeGet(urlStr: String): Long? {
        val conn = openCleanHttpConnection(urlStr, "GET").apply {
            setRequestProperty("Range", "bytes=0-0")
        }
        return try {
            val code = conn.responseCode
            if (code in 200..299 || code == HttpURLConnection.HTTP_PARTIAL) {
                val cr = conn.getHeaderField("Content-Range")
                val totalFromRange = cr?.substringAfter('/', "")?.trim()?.toLongOrNull()
                totalFromRange ?: conn.contentLengthLong
            } else {
                null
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
        withHttpRetry {
            val conn = openCleanHttpConnection(urlStr, "GET")
            try {
                val code = conn.responseCode
                if (code !in 200..299) {
                    error("Kunde inte ladda ner fil (HTTP $code).")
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

    private suspend fun findSweposSftpCandidates(
        stationQuery: String,
        dateUtc: LocalDate,
        username: String,
        password: String
    ): List<RinexRemoteCandidate> {
        val year = dateUtc.year
        val doy = dateUtc.dayOfYear
        val relDir = buildSweposDirectoryPath(year, doy)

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

            val candidatePaths = listOf(relDir, "/$relDir")
            var resolvedDir: String? = null
            var entries: List<ChannelSftp.LsEntry>? = null

            for (dir in candidatePaths) {
                currentCoroutineContext().ensureActive()
                try {
                    @Suppress("UNCHECKED_CAST")
                    val raw = channel.ls(dir) as? java.util.Vector<ChannelSftp.LsEntry>
                    if (raw != null) {
                        resolvedDir = dir
                        entries = raw.toList()
                        break
                    }
                } catch (e: SftpException) {
                    if (e.id == ChannelSftp.SSH_FX_NO_SUCH_FILE) {
                        continue
                    }
                    throw e
                }
            }

            if (resolvedDir == null || entries == null) {
                return emptyList()
            }

            val names = mutableListOf<String>()
            val sizes = HashMap<String, Long>()
            for (e in entries) {
                val fname = e.filename ?: continue
                if (fname == "." || fname == "..") continue
                if (e.attrs != null && e.attrs.isDir) continue
                names.add(fname)
                sizes[fname] = e.attrs?.size ?: -1L
            }

            return filterAndRankCandidates(
                fileNames = names,
                stationQuery = stationQuery,
                year = year,
                doy = doy,
                source = RinexDownloadSource.SWEPOS_SFTP,
                remotePrefix = resolvedDir,
                sizeLookup = sizes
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
