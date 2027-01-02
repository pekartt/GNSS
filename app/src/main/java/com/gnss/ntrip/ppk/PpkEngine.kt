package com.gnss.ntrip.ppk

import android.content.Context
import com.gnss.ntrip.geodesy.AntennaPcoCatalog
import com.gnss.ntrip.geodesy.AntennaPcoMatch
import com.gnss.ntrip.geodesy.GeodeticCoordinate
import com.gnss.ntrip.geodesy.Swen17GeoidModel
import com.gnss.ntrip.geodesy.Sweref99TmConverter
import com.gnss.ntrip.geodesy.Sweref99TmPosition
import com.gnss.ntrip.gnss.UbxFrame
import com.gnss.ntrip.gnss.UbxStreamDemuxer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.util.Locale
import java.util.zip.GZIPInputStream
import java.util.zip.ZipInputStream

enum class PpkFilterType(val rtklibValue: String, val label: String) {
    COMBINED("combined", "Combined (framåt + bakåt)"),
    FORWARD("forward", "Forward (framåt)"),
    BACKWARD("backward", "Backward (bakåt)")
}

data class PpkNativeTools(
    val convbin: File,
    val rnx2rtkp: File,
    val crx2rnx: File
) {
    companion object {
        fun fromContext(context: Context): PpkNativeTools {
            val dir = File(context.applicationInfo.nativeLibraryDir)
            return PpkNativeTools(
                convbin = File(dir, "libconvbin.so"),
                rnx2rtkp = File(dir, "librnx2rtkp.so"),
                crx2rnx = File(dir, "libcrx2rnx.so")
            )
        }
    }
}

data class PpkConfig(
    val roverFile: File,
    val roverDisplayName: String,
    val baseFile: File,
    val baseDisplayName: String,
    val navFile: File? = null,
    val navDisplayName: String? = null,
    val roverAntennaHeightM: Double = 0.0,
    val applyBaseAntennaPco: Boolean = true,
    val baseCoordinatesAreSweref99: Boolean = true,
    val filterType: PpkFilterType = PpkFilterType.COMBINED,
    val elevationMaskDeg: Int = 15,
    val snrMaskDbHz: Int = 0,
    val useGps: Boolean = true,
    val useGlonass: Boolean = true,
    val useGalileo: Boolean = true,
    val useBeidou: Boolean = true
) {
    fun navSysBitmask(): Int {
        var mask = 0
        if (useGps) mask = mask or 1
        if (useGlonass) mask = mask or 4
        if (useGalileo) mask = mask or 8
        if (useBeidou) mask = mask or 32
        return if (mask == 0) 1 else mask
    }
}

data class PpkResult(
    val sweref99Position: Sweref99TmPosition,
    val rawGeodetic: GeodeticCoordinate,
    val posSummary: PpkPosSummary,
    val baseHeader: RinexHeaderInfo,
    val basePcoMatch: AntennaPcoMatch?,
    val appliedBasePcoUpM: Double,
    val appliedRoverHeightM: Double,
    val baseCoordinatesWereSweref99: Boolean,
    val elapsedMs: Long
)

/**
 * Inbyggd offline-efterberäkningsmotor (Statisk PPK) baserad på RTKLIB demo5
 * (convbin + rnx2rtkp) och Hatanaka CRX2RNX.
 */
object PpkEngine {

    private const val UBX_CLASS_NAV = 0x01
    private const val UBX_ID_NAV_POSECEF = 0x01
    private const val UBX_ID_NAV_POSLLH = 0x02
    private const val UBX_ID_NAV_PVT = 0x07
    private const val UBX_ID_RXM_SFRB = 0x11

    data class UbxRoverScanResult(
        val hasNavigationData: Boolean,
        val approxPosition: GeodeticCoordinate?
    )

    /**
     * Skannar snabbt en UBX-ström (även .ubx.gz) efter:
     * 1. Navigationsmeddelanden (UBX-RXM-SFRBX / UBX-RXM-SFRB)
     * 2. Ungefärlig roverposition från UBX-NAV-PVT, UBX-NAV-POSLLH eller UBX-NAV-POSECEF.
     */
    fun scanUbxRoverStream(stream: InputStream, maxScanBytes: Int = 2 * 1024 * 1024): UbxRoverScanResult {
        val buffered = BufferedInputStream(stream)
        buffered.mark(4)
        val b0 = buffered.read()
        val b1 = buffered.read()
        buffered.reset()
        val source: InputStream = if (b0 == 0x1F && b1 == 0x8B) {
            GZIPInputStream(buffered)
        } else {
            buffered
        }

        val demuxer = UbxStreamDemuxer()
        val chunk = ByteArray(32 * 1024)
        var scanned = 0
        var hasNav = false
        var approxPos: GeodeticCoordinate? = null

        while (scanned < maxScanBytes) {
            val toRead = minOf(chunk.size, maxScanBytes - scanned)
            val n = source.read(chunk, 0, toRead)
            if (n <= 0) break
            scanned += n
            val slice = if (n == chunk.size) chunk else chunk.copyOf(n)
            val res = demuxer.feed(slice)
            for (frame in res.ubxFrames) {
                if (!hasNav && (frame.isRxmSfrbx ||
                        (frame.msgClass == UbxFrame.CLASS_RXM && frame.msgId == UBX_ID_RXM_SFRB))
                ) {
                    hasNav = true
                }
                if (approxPos == null && frame.msgClass == UBX_CLASS_NAV) {
                    approxPos = parseNavFramePosition(frame)
                }
                if (hasNav && approxPos != null) {
                    return UbxRoverScanResult(hasNavigationData = true, approxPosition = approxPos)
                }
            }
        }
        return UbxRoverScanResult(hasNavigationData = hasNav, approxPosition = approxPos)
    }

    private fun parseNavFramePosition(frame: UbxFrame): GeodeticCoordinate? {
        val raw = frame.rawBytes
        val payloadOffset = 6
        val payloadLen = frame.payloadLength
        if (raw.size < payloadOffset + payloadLen + 2) return null

        fun leInt32(off: Int): Int {
            val i = payloadOffset + off
            return (raw[i].toInt() and 0xFF) or
                ((raw[i + 1].toInt() and 0xFF) shl 8) or
                ((raw[i + 2].toInt() and 0xFF) shl 16) or
                ((raw[i + 3].toInt() and 0xFF) shl 24)
        }

        return when (frame.msgId) {
            UBX_ID_NAV_PVT -> {
                if (payloadLen < 92) return null
                val fixType = raw[payloadOffset + 20].toInt() and 0xFF
                if (fixType < 2) return null
                val lonDeg = leInt32(24) * 1e-7
                val latDeg = leInt32(28) * 1e-7
                val hM = leInt32(32) * 1e-3
                if (latDeg in -90.0..90.0 && lonDeg in -180.0..180.0 && (latDeg != 0.0 || lonDeg != 0.0)) {
                    GeodeticCoordinate(latDeg, lonDeg, hM)
                } else {
                    null
                }
            }
            UBX_ID_NAV_POSLLH -> {
                if (payloadLen < 28) return null
                val lonDeg = leInt32(4) * 1e-7
                val latDeg = leInt32(8) * 1e-7
                val hM = leInt32(12) * 1e-3
                if (latDeg in -90.0..90.0 && lonDeg in -180.0..180.0 && (latDeg != 0.0 || lonDeg != 0.0)) {
                    GeodeticCoordinate(latDeg, lonDeg, hM)
                } else {
                    null
                }
            }
            UBX_ID_NAV_POSECEF -> {
                if (payloadLen < 20) return null
                val x = leInt32(4) * 0.01
                val y = leInt32(8) * 0.01
                val z = leInt32(12) * 0.01
                val r = kotlin.math.sqrt(x * x + y * y + z * z)
                if (r in 6_000_000.0..6_800_000.0) {
                    Sweref99TmConverter.ecefToGeodetic(com.gnss.ntrip.geodesy.EcefCoordinate(x, y, z))
                } else {
                    null
                }
            }
            else -> null
        }
    }

    /**
     * Skannar snabbt en UBX-ström (även .ubx.gz) efter giltiga navigationsmeddelanden
     * (UBX-RXM-SFRBX eller äldre UBX-RXM-SFRB). Avbryter direkt vid första träff.
     */
    fun ubxContainsNavigationData(stream: InputStream, maxScanBytes: Int = 2 * 1024 * 1024): Boolean {
        return scanUbxRoverStream(stream, maxScanBytes).hasNavigationData
    }

    /**
     * Beräknar snabbt ungefärlig position (Single Point Positioning) ur ett kort UBX-utdrag
     * med RAWX + SFRBX när filen saknar inbäddade UBX-NAV-PVT-paket.
     */
    suspend fun estimateApproxPositionFromUbxSpp(
        tools: PpkNativeTools,
        ubxSnippetFile: File,
        workDir: File
    ): GeodeticCoordinate? {
        if (!tools.convbin.exists() || !tools.rnx2rtkp.exists()) return null
        workDir.mkdirs()
        return try {
            val obsFile = File(workDir, "spp.obs")
            val navFile = File(workDir, "spp.nav")
            val posFile = File(workDir, "spp.pos")

            runProcess(
                command = listOf(
                    tools.convbin.absolutePath,
                    "-r", "ubx",
                    "-v", "3.04",
                    "-o", obsFile.absolutePath,
                    "-n", navFile.absolutePath,
                    ubxSnippetFile.absolutePath
                ),
                workDir = workDir,
                onLine = {}
            )
            if (!obsFile.exists() || obsFile.length() == 0L) return null

            // Kolla först om convbin redan skrev APPROX POSITION XYZ i obs-headern
            val headerXyz = runCatching { RinexHeaderParser.parseFile(obsFile)?.approxPositionXyz }.getOrNull()
            if (headerXyz != null) {
                val r = kotlin.math.sqrt(headerXyz.x * headerXyz.x + headerXyz.y * headerXyz.y + headerXyz.z * headerXyz.z)
                if (r in 6_000_000.0..6_800_000.0) {
                    return Sweref99TmConverter.ecefToGeodetic(headerXyz)
                }
            }

            if (!navFile.exists() || navFile.length() == 0L) return null
            runProcess(
                command = listOf(
                    tools.rnx2rtkp.absolutePath,
                    "-p", "0",
                    "-o", posFile.absolutePath,
                    obsFile.absolutePath,
                    navFile.absolutePath
                ),
                workDir = workDir,
                onLine = {}
            )
            if (!posFile.exists() || posFile.length() == 0L) return null
            val parsed = PpkPosParser.parseFile(posFile) ?: return null
            val best = parsed.bestEpoch
            GeodeticCoordinate(best.latitudeDeg, best.longitudeDeg, best.ellipsoidalHeightM)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            null
        } finally {
            runCatching { workDir.deleteRecursively() }
        }
    }

    suspend fun runStaticPpk(
        tools: PpkNativeTools,
        workDir: File,
        config: PpkConfig,
        geoidModel: Swen17GeoidModel?,
        pcoCatalog: AntennaPcoCatalog?,
        onProgress: (String) -> Unit
    ): PpkResult {
        val startMs = System.currentTimeMillis()
        require(tools.convbin.exists() && tools.rnx2rtkp.exists() && tools.crx2rnx.exists()) {
            "Inbyggda efterberäkningsbinärer saknas i appen (${tools.rnx2rtkp.parent})."
        }

        workDir.mkdirs()
        try {
            currentCoroutineContext().ensureActive()

            // 1. Förbered rover-fil (.ubx konverteras automatiskt till .obs + .nav)
            onProgress("Förbereder rover-fil (${config.roverDisplayName})…")
            val preparedRover = prepareObservationFile(
                inputFile = config.roverFile,
                displayName = config.roverDisplayName,
                prefix = "rover",
                tools = tools,
                workDir = workDir,
                allowUbxConversion = true,
                onProgress = onProgress
            )
            currentCoroutineContext().ensureActive()

            // 2. Förbered basstationens RINEX-fil (.gz / .zip / .crx / .rnx packas upp automatiskt)
            onProgress("Förbereder basfil (${config.baseDisplayName})…")
            val preparedBase = prepareObservationFile(
                inputFile = config.baseFile,
                displayName = config.baseDisplayName,
                prefix = "base",
                tools = tools,
                workDir = workDir,
                allowUbxConversion = false,
                onProgress = onProgress
            )
            currentCoroutineContext().ensureActive()

            // Läs basens RINEX-header (koordinater, DELTA H/E/N och antennmodell)
            val baseHeader = RinexHeaderParser.parseFile(preparedBase.obsFile)
            val baseXyz = baseHeader.approxPositionXyz
                ?: error("Basstationens RINEX-fil saknar 'APPROX POSITION XYZ' i filhuvudet.")

            val basePcoMatch = if (!baseHeader.antennaType.isNullOrBlank()) {
                pcoCatalog?.lookup(baseHeader.antennaType)
            } else {
                null
            }
            val pcoE = if (config.applyBaseAntennaPco && basePcoMatch != null) basePcoMatch.entry.eastMeters else 0.0
            val pcoN = if (config.applyBaseAntennaPco && basePcoMatch != null) basePcoMatch.entry.northMeters else 0.0
            val pcoU = if (config.applyBaseAntennaPco && basePcoMatch != null) basePcoMatch.entry.upMeters else 0.0

            // 3. Samla navigationsfiler (egen konverterad .nav + ev. användarvald/zippad nav-fil)
            val navFiles = mutableListOf<File>()
            if (config.navFile != null) {
                onProgress("Förbereder navigationsfil (${config.navDisplayName ?: config.navFile.name})…")
                val unpackedNav = unpackCompressedSingleFile(
                    inputFile = config.navFile,
                    displayName = config.navDisplayName ?: config.navFile.name,
                    outputFile = File(workDir, "user_nav.rnx")
                )
                navFiles.add(unpackedNav)
            }
            if (preparedRover.generatedNavFile != null && preparedRover.generatedNavFile.length() > 0L) {
                navFiles.add(preparedRover.generatedNavFile)
            }
            if (preparedBase.bundledNavFile != null && preparedBase.bundledNavFile.length() > 0L) {
                navFiles.add(preparedBase.bundledNavFile)
            }
            if (navFiles.isEmpty()) {
                error("Ingen navigationsfil hittades. Välj antingen en .ubx-fil med SFRBX eller en separat navigationsfil (t.ex. MN/.nav/.26p).")
            }

            // 4. Skriv RTKLIB demo5-konfiguration (motsvarande Emlid Studio Static)
            val confFile = File(workDir, "ppk_static.conf")
            confFile.writeText(
                buildRtklibConfig(
                    config = config,
                    baseX = baseXyz.x,
                    baseY = baseXyz.y,
                    baseZ = baseXyz.z,
                    baseDelE = baseHeader.antennaDeltaE + pcoE,
                    baseDelN = baseHeader.antennaDeltaN + pcoN,
                    baseDelU = baseHeader.antennaDeltaH + pcoU
                ),
                Charsets.UTF_8
            )

            // 5. Kör rnx2rtkp
            val outPosFile = File(workDir, "solution.pos")
            val cmd = mutableListOf(
                tools.rnx2rtkp.absolutePath,
                "-k", confFile.absolutePath,
                "-o", outPosFile.absolutePath,
                preparedRover.obsFile.absolutePath,
                preparedBase.obsFile.absolutePath
            )
            for (nf in navFiles) {
                cmd.add(nf.absolutePath)
            }

            onProgress("Beräknar statisk PPK-lösning (RTKLIB demo5)…")
            val runRes = runProcess(cmd, workDir) { line ->
                val trimmed = line.trim()
                if (trimmed.contains("processing", ignoreCase = true) || trimmed.contains("Q=")) {
                    onProgress("Beräknar: $trimmed")
                }
            }
            currentCoroutineContext().ensureActive()

            if (runRes.exitCode != 0 && (!outPosFile.exists() || outPosFile.length() == 0L)) {
                val errDetail = runRes.outputTail.ifBlank { "exitkod ${runRes.exitCode}" }
                error("rnx2rtkp misslyckades: $errDetail")
            }

            val summary = PpkPosParser.parseFile(outPosFile)
                ?: error("Ingen giltig lösning beräknades. Kontrollera att rover- och basfilen överlappar i tid och har giltig navigationsdata.")

            // 6. Konvertera till SWEREF 99 TM och RH 2000 (SWEN17_RH2000)
            onProgress("Omvandlar till SWEREF 99 TM & RH 2000…")
            val rawGeodetic = GeodeticCoordinate(
                latitudeDeg = summary.bestEpoch.latitudeDeg,
                longitudeDeg = summary.bestEpoch.longitudeDeg,
                ellipsoidalHeightM = summary.bestEpoch.ellipsoidalHeightM
            )
            val swerefPos = Sweref99TmConverter.toSweref99TmAndRh2000(
                input = rawGeodetic,
                isAlreadySweref99 = config.baseCoordinatesAreSweref99,
                geoidModel = geoidModel,
                fallbackMslHeight = null,
                hasEllipsoidalHeight = true
            )

            return PpkResult(
                sweref99Position = swerefPos,
                rawGeodetic = rawGeodetic,
                posSummary = summary,
                baseHeader = baseHeader,
                basePcoMatch = basePcoMatch,
                appliedBasePcoUpM = pcoU,
                appliedRoverHeightM = config.roverAntennaHeightM,
                baseCoordinatesWereSweref99 = config.baseCoordinatesAreSweref99,
                elapsedMs = System.currentTimeMillis() - startMs
            )
        } finally {
            runCatching { workDir.deleteRecursively() }
        }
    }

    private data class PreparedObs(
        val obsFile: File,
        val generatedNavFile: File? = null,
        val bundledNavFile: File? = null
    )

    private suspend fun prepareObservationFile(
        inputFile: File,
        displayName: String,
        prefix: String,
        tools: PpkNativeTools,
        workDir: File,
        allowUbxConversion: Boolean,
        onProgress: (String) -> Unit
    ): PreparedObs {
        // Packa upp .zip eller .gz först
        var workingFile = File(workDir, "${prefix}_raw")
        var bundledNav: File? = null

        if (isZipFile(inputFile)) {
            onProgress("Packar upp ZIP-arkiv ($displayName)…")
            val extracted = extractRinexFromZip(inputFile, workDir, prefix)
            workingFile = extracted.first
            bundledNav = extracted.second
        } else if (isGzipFile(inputFile)) {
            onProgress("Packar upp GZIP-fil ($displayName)…")
            gunzipToFile(inputFile, workingFile)
        } else {
            workingFile = inputFile
        }

        // Om filen är en .ubx-binärfil -> konvertera med convbin till RINEX 3.04 (.obs + .nav)
        if (allowUbxConversion && isUbxFile(workingFile, displayName)) {
            onProgress("Konverterar UBX → RINEX 3.04 (convbin)…")
            val obsOut = File(workDir, "${prefix}.obs")
            val navOut = File(workDir, "${prefix}.nav")
            val convCmd = listOf(
                tools.convbin.absolutePath,
                "-r", "ubx",
                "-v", "3.04",
                "-od", "-os", "-oi", "-ot",
                "-f", "4",
                "-d", workDir.absolutePath,
                "-o", obsOut.name,
                "-n", navOut.name,
                workingFile.absolutePath
            )
            val convRes = runProcess(convCmd, workDir) {}
            if (convRes.exitCode != 0 || !obsOut.exists() || obsOut.length() == 0L) {
                val detail = convRes.outputTail.ifBlank { "exitkod ${convRes.exitCode}" }
                error("Kunde inte konvertera .ubx-filen med convbin: $detail")
            }
            return PreparedObs(
                obsFile = obsOut,
                generatedNavFile = navOut.takeIf { it.exists() && it.length() > 0L },
                bundledNavFile = bundledNav
            )
        }

        // Om filen är Compact RINEX (.crx / .??d / CRINEX-header) -> packa upp med crx2rnx (stdin -> stdout)
        if (isCompactRinexFile(workingFile)) {
            onProgress("Packar upp Compact RINEX / Hatanaka (.crx → .rnx)…")
            val rnxOut = File(workDir, "${prefix}.rnx")
            runCrx2Rnx(tools.crx2rnx, workingFile, rnxOut, workDir)
            if (!rnxOut.exists() || rnxOut.length() == 0L) {
                error("Kunde inte packa upp Hatanaka (.crx)-filen '$displayName'.")
            }
            return PreparedObs(obsFile = rnxOut, bundledNavFile = bundledNav)
        }

        return PreparedObs(obsFile = workingFile, bundledNavFile = bundledNav)
    }

    private fun unpackCompressedSingleFile(
        inputFile: File,
        displayName: String,
        outputFile: File
    ): File {
        if (isGzipFile(inputFile)) {
            gunzipToFile(inputFile, outputFile)
            return outputFile
        }
        if (isZipFile(inputFile)) {
            ZipInputStream(BufferedInputStream(FileInputStream(inputFile))).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    if (!entry.isDirectory) {
                        FileOutputStream(outputFile).use { out -> zis.copyTo(out) }
                        return outputFile
                    }
                }
            }
            error("ZIP-filen '$displayName' var tom.")
        }
        return inputFile
    }

    private fun extractRinexFromZip(
        zipFile: File,
        workDir: File,
        prefix: String
    ): Pair<File, File?> {
        var obsFile: File? = null
        var navFile: File? = null
        var fallbackFile: File? = null
        var idx = 0

        ZipInputStream(BufferedInputStream(FileInputStream(zipFile))).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                if (entry.isDirectory) continue
                val baseName = File(entry.name).name
                val lower = baseName.lowercase(Locale.US)
                val dest = File(workDir, "${prefix}_zip_${idx++}_$baseName")
                FileOutputStream(dest).use { out -> zis.copyTo(out) }

                val unpacked = if (isGzipFile(dest)) {
                    val gzOut = File(workDir, "${dest.nameWithoutExtension}.unpacked")
                    gunzipToFile(dest, gzOut)
                    gzOut
                } else {
                    dest
                }

                if (fallbackFile == null) fallbackFile = unpacked

                val isNavName = lower.contains("_mn.") || lower.endsWith(".nav") ||
                    Regex("\\.\\d{2}[npgl]$").containsMatchIn(lower)
                val isObsName = lower.contains("_mo.") || lower.endsWith(".crx") ||
                    lower.endsWith(".obs") || Regex("\\.\\d{2}[od]$").containsMatchIn(lower)

                when {
                    isObsName && obsFile == null -> obsFile = unpacked
                    isNavName && navFile == null -> navFile = unpacked
                    obsFile == null && (isCompactRinexFile(unpacked) || RinexHeaderParser.parseFile(unpacked).isObservationFile) ->
                        obsFile = unpacked
                    navFile == null && RinexHeaderParser.parseFile(unpacked).isNavigationFile ->
                        navFile = unpacked
                }
            }
        }

        val chosenObs = obsFile ?: fallbackFile
            ?: error("Hittade ingen RINEX-fil i ZIP-arkivet '${zipFile.name}'.")
        return Pair(chosenObs, navFile)
    }

    private fun gunzipToFile(input: File, output: File) {
        GZIPInputStream(BufferedInputStream(FileInputStream(input))).use { gzipIn ->
            BufferedOutputStream(FileOutputStream(output)).use { out ->
                gzipIn.copyTo(out, bufferSize = 32 * 1024)
            }
        }
    }

    private fun isGzipFile(file: File): Boolean {
        if (!file.exists() || file.length() < 2L) return false
        FileInputStream(file).use { fis ->
            val b0 = fis.read()
            val b1 = fis.read()
            return b0 == 0x1F && b1 == 0x8B
        }
    }

    private fun isZipFile(file: File): Boolean {
        if (!file.exists() || file.length() < 4L) return false
        FileInputStream(file).use { fis ->
            val b = ByteArray(4)
            if (fis.read(b) < 4) return false
            return b[0] == 0x50.toByte() && b[1] == 0x4B.toByte() &&
                b[2] == 0x03.toByte() && b[3] == 0x04.toByte()
        }
    }

    private fun isUbxFile(file: File, displayName: String): Boolean {
        if (displayName.lowercase(Locale.US).endsWith(".ubx")) return true
        if (!file.exists() || file.length() < 8L) return false
        FileInputStream(file).use { fis ->
            val buf = ByteArray(minOf(4096, file.length().toInt()))
            val n = fis.read(buf)
            for (i in 0 until (n - 1)) {
                if ((buf[i].toInt() and 0xFF) == 0xB5 && (buf[i + 1].toInt() and 0xFF) == 0x62) {
                    return true
                }
            }
        }
        return false
    }

    private fun isCompactRinexFile(file: File): Boolean {
        if (!file.exists() || file.length() < 20L) return false
        BufferedReader(InputStreamReader(FileInputStream(file), Charsets.ISO_8859_1)).use { reader ->
            val firstLine = reader.readLine() ?: return false
            return firstLine.contains("CRINEX", ignoreCase = true)
        }
    }

    private suspend fun runCrx2Rnx(
        crx2rnxBin: File,
        inputCrx: File,
        outputRnx: File,
        workDir: File
    ) {
        val pb = ProcessBuilder(crx2rnxBin.absolutePath, "-s")
            .directory(workDir)
            .redirectInput(inputCrx)
            .redirectOutput(outputRnx)
            .redirectError(ProcessBuilder.Redirect.PIPE)

        val process = pb.start()
        try {
            val stderr = process.errorStream.bufferedReader().use { it.readText() }
            val exitCode = process.waitFor()
            currentCoroutineContext().ensureActive()
            // CRX2RNX returnerar 0 vid helt felfri uppackning och 2 vid varning (t.ex. enstaka hoppad epok med -s)
            if (exitCode != 0 && exitCode != 2) {
                error("CRX2RNX misslyckades (kod $exitCode): ${stderr.trim()}")
            }
        } catch (ce: CancellationException) {
            process.destroyForcibly()
            throw ce
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }

    private data class ProcessResult(
        val exitCode: Int,
        val outputTail: String
    )

    private suspend fun runProcess(
        command: List<String>,
        workDir: File,
        onLine: (String) -> Unit
    ): ProcessResult {
        val pb = ProcessBuilder(command)
            .directory(workDir)
            .redirectErrorStream(true)
        val process = pb.start()
        val tail = ArrayDeque<String>(25)
        try {
            BufferedReader(InputStreamReader(process.inputStream, Charsets.UTF_8)).use { reader ->
                val sb = StringBuilder()
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val ch = reader.read()
                    if (ch < 0) break
                    if (ch == '\n'.code || ch == '\r'.code) {
                        if (sb.isNotEmpty()) {
                            val line = sb.toString()
                            sb.setLength(0)
                            if (tail.size >= 20) tail.removeFirst()
                            tail.addLast(line)
                            onLine(line)
                        }
                    } else {
                        sb.append(ch.toChar())
                    }
                }
                if (sb.isNotEmpty()) {
                    val line = sb.toString()
                    if (tail.size >= 20) tail.removeFirst()
                    tail.addLast(line)
                    onLine(line)
                }
            }
            val code = process.waitFor()
            return ProcessResult(code, tail.joinToString("\n").trim())
        } catch (ce: CancellationException) {
            process.destroyForcibly()
            throw ce
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }

    internal fun buildRtklibConfig(
        config: PpkConfig,
        baseX: Double,
        baseY: Double,
        baseZ: Double,
        baseDelE: Double,
        baseDelN: Double,
        baseDelU: Double
    ): String {
        val snrEnabled = if (config.snrMaskDbHz > 0) "on" else "off"
        val snrMaskRow = List(9) { config.snrMaskDbHz.toString() }.joinToString(",")
        return buildString {
            appendLine("pos1-posmode       =static")
            appendLine("pos1-frequency     =l1+l2+l5")
            appendLine("pos1-soltype       =${config.filterType.rtklibValue}")
            appendLine("pos1-elmask        =${config.elevationMaskDeg}")
            appendLine("pos1-snrmask_r     =$snrEnabled")
            appendLine("pos1-snrmask_b     =off")
            appendLine("pos1-snrmask_L1    =$snrMaskRow")
            appendLine("pos1-snrmask_L2    =$snrMaskRow")
            appendLine("pos1-snrmask_L5    =$snrMaskRow")
            appendLine("pos1-dynamics      =off")
            appendLine("pos1-tidecorr      =off")
            appendLine("pos1-ionoopt       =brdc")
            appendLine("pos1-tropopt       =saas")
            appendLine("pos1-sateph        =brdc")
            appendLine("pos1-posopt1       =off")
            appendLine("pos1-posopt2       =off")
            appendLine("pos1-posopt3       =off")
            appendLine("pos1-posopt4       =off")
            appendLine("pos1-posopt5       =off")
            appendLine("pos1-navsys        =${config.navSysBitmask()}")
            appendLine("pos2-armode        =fix-and-hold")
            appendLine("pos2-gloarmode     =fix-and-hold")
            appendLine("pos2-bdsarmode     =on")
            appendLine("pos2-arfilter      =on")
            appendLine("pos2-arthres       =3.0")
            appendLine("pos2-arlockcnt     =0")
            appendLine("pos2-arelmask      =${config.elevationMaskDeg}")
            appendLine("pos2-arminfix      =20")
            appendLine("pos2-armaxiter     =1")
            appendLine("pos2-elmaskhold    =${config.elevationMaskDeg}")
            appendLine("pos2-aroutcnt      =20")
            appendLine("pos2-maxage        =30")
            appendLine("pos2-slipthres     =0.05")
            appendLine("pos2-rejionno      =30")
            appendLine("pos2-rejgdop       =30")
            appendLine("pos2-niter         =1")
            appendLine("out-solformat      =llh")
            appendLine("out-outhead        =on")
            appendLine("out-outopt         =off")
            appendLine("out-timesys        =gpst")
            appendLine("out-timeform       =hms")
            appendLine("out-timendec       =3")
            appendLine("out-degform        =deg")
            appendLine("out-height         =ellipsoidal")
            appendLine("out-solstatic      =all")
            appendLine("out-nmeaintv1      =0")
            appendLine("out-nmeaintv2      =0")
            appendLine("ant1-postype       =llh")
            appendLine("ant1-anttype       =")
            appendLine("ant1-antdele       =0.0000")
            appendLine("ant1-antdeln       =0.0000")
            appendLine(String.format(Locale.US, "ant1-antdelu       =%.4f", config.roverAntennaHeightM))
            appendLine("ant2-postype       =xyz")
            appendLine(String.format(Locale.US, "ant2-pos1          =%.4f", baseX))
            appendLine(String.format(Locale.US, "ant2-pos2          =%.4f", baseY))
            appendLine(String.format(Locale.US, "ant2-pos3          =%.4f", baseZ))
            appendLine("ant2-anttype       =")
            appendLine(String.format(Locale.US, "ant2-antdele       =%.4f", baseDelE))
            appendLine(String.format(Locale.US, "ant2-antdeln       =%.4f", baseDelN))
            appendLine(String.format(Locale.US, "ant2-antdelu       =%.4f", baseDelU))
        }
    }
}
