package com.gnss.ntrip.data

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.gnss.ntrip.gnss.UbxFrame
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

data class UbxLogStats(
    val isLogging: Boolean,
    val fileName: String,
    val displayPath: String,
    val startedAtMs: Long,
    val totalFrames: Long,
    val rawxFrames: Long,
    val sfrbxFrames: Long,
    val totalBytes: Long
)

/**
 * Skriver rena, kontrollsummeverifierade u-blox UBX-paket (t.ex. UBX-RXM-RAWX och UBX-RXM-SFRBX)
 * till en binär .ubx-fil namngiven efter UTC-datum och UTC-tid i Documents/GnssNtrip/.
 */
class UbxRawLogger {

    private val lock = Any()
    private var outputStream: BufferedOutputStream? = null
    private var activeFileName: String = ""
    private var activeDisplayPath: String = ""
    private var startedAtMs: Long = 0L
    private var totalFrames: Long = 0L
    private var rawxFrames: Long = 0L
    private var sfrbxFrames: Long = 0L
    private var totalBytes: Long = 0L
    private var lastFlushMs: Long = 0L

    val isLogging: Boolean
        get() = synchronized(lock) { outputStream != null }

    fun currentStats(): UbxLogStats = synchronized(lock) { snapshotLocked() }

    /**
     * Startar en ny .ubx-loggfil i Documents/GnssNtrip/ (Android 10+ via MediaStore)
     * med fallback till appens egen Documents-mapp.
     */
    fun start(context: Context, timestampUtc: Instant = Instant.now()): UbxLogStats {
        synchronized(lock) {
            if (outputStream != null) {
                return snapshotLocked()
            }

            val fileName = formatFileNameUtc(timestampUtc)
            var rawOut: OutputStream? = null
            var displayPath = ""

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val mediaOut = runCatching {
                    openMediaStoreStream(context, fileName)
                }.getOrNull()
                if (mediaOut != null) {
                    rawOut = mediaOut
                    displayPath = "${Environment.DIRECTORY_DOCUMENTS}/$SUB_FOLDER/$fileName"
                }
            }

            if (rawOut == null) {
                val fallbackDir = context.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS)
                    ?: context.filesDir
                if (!fallbackDir.exists()) {
                    fallbackDir.mkdirs()
                }
                val file = File(fallbackDir, fileName)
                rawOut = FileOutputStream(file)
                displayPath = file.absolutePath
            }

            return initSessionLocked(rawOut, fileName, displayPath)
        }
    }

    /**
     * Startar loggning direkt till en lokal fil (användbar bl.a. i JVM-enhetstester).
     */
    fun startToFile(file: File): UbxLogStats {
        synchronized(lock) {
            if (outputStream != null) {
                return snapshotLocked()
            }
            file.parentFile?.let { parent ->
                if (!parent.exists()) parent.mkdirs()
            }
            return initSessionLocked(
                rawOut = FileOutputStream(file),
                fileName = file.name,
                displayPath = file.absolutePath
            )
        }
    }

    /**
     * Skriver en verifierad UBX-ram till aktiv loggfil. Returnerar uppdaterad statistik
     * om loggning pågår, annars null.
     */
    fun writeFrame(frame: UbxFrame, nowMs: Long = System.currentTimeMillis()): UbxLogStats? {
        synchronized(lock) {
            val out = outputStream ?: return null
            out.write(frame.rawBytes)
            totalFrames++
            if (frame.isRxmRawx) rawxFrames++
            if (frame.isRxmSfrbx) sfrbxFrames++
            totalBytes += frame.rawBytes.size

            if (nowMs - lastFlushMs >= FLUSH_INTERVAL_MS) {
                out.flush()
                lastFlushMs = nowMs
            }
            return snapshotLocked()
        }
    }

    /**
     * Tömmer bufferten till disk utan att stänga filen (t.ex. när appen läggs i bakgrunden).
     */
    fun flush() {
        synchronized(lock) {
            val out = outputStream ?: return
            runCatching { out.flush() }
            lastFlushMs = System.currentTimeMillis()
        }
    }

    /**
     * Avslutar och stänger aktiv .ubx-fil på ett säkert sätt. Returnerar slutstatistik
     * om en loggning var aktiv, annars null.
     */
    fun stop(): UbxLogStats? {
        synchronized(lock) {
            val out = outputStream ?: return null
            outputStream = null
            runCatching { out.flush() }
            runCatching { out.close() }
            return UbxLogStats(
                isLogging = false,
                fileName = activeFileName,
                displayPath = activeDisplayPath,
                startedAtMs = startedAtMs,
                totalFrames = totalFrames,
                rawxFrames = rawxFrames,
                sfrbxFrames = sfrbxFrames,
                totalBytes = totalBytes
            )
        }
    }

    private fun initSessionLocked(
        rawOut: OutputStream,
        fileName: String,
        displayPath: String
    ): UbxLogStats {
        val now = System.currentTimeMillis()
        outputStream = BufferedOutputStream(rawOut, BUFFER_SIZE_BYTES)
        activeFileName = fileName
        activeDisplayPath = displayPath
        startedAtMs = now
        totalFrames = 0L
        rawxFrames = 0L
        sfrbxFrames = 0L
        totalBytes = 0L
        lastFlushMs = now
        return snapshotLocked()
    }

    private fun snapshotLocked(): UbxLogStats = UbxLogStats(
        isLogging = outputStream != null,
        fileName = activeFileName,
        displayPath = activeDisplayPath,
        startedAtMs = startedAtMs,
        totalFrames = totalFrames,
        rawxFrames = rawxFrames,
        sfrbxFrames = sfrbxFrames,
        totalBytes = totalBytes
    )

    private fun openMediaStoreStream(context: Context, fileName: String): OutputStream {
        val resolver = context.contentResolver
        val collection = MediaStore.Files.getContentUri("external")
        val relativePath = "${Environment.DIRECTORY_DOCUMENTS}/$SUB_FOLDER/"
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
            put(MediaStore.MediaColumns.MIME_TYPE, "application/octet-stream")
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
        }
        val uri = resolver.insert(collection, values)
            ?: error("Kunde inte skapa .ubx-fil i Documents/$SUB_FOLDER")
        return resolver.openOutputStream(uri, "w")
            ?: error("Kunde inte öppna .ubx-fil för skrivning i MediaStore")
    }

    companion object {
        private const val SUB_FOLDER = "GnssNtrip"
        private const val BUFFER_SIZE_BYTES = 16 * 1024
        private const val FLUSH_INTERVAL_MS = 1_000L

        private val fileNameFormatter: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss", Locale.US).withZone(ZoneOffset.UTC)

        /**
         * Skapar filnamn i UTC-tid, t.ex. "20261229_185530.ubx".
         */
        fun formatFileNameUtc(timestampUtc: Instant): String {
            return "${fileNameFormatter.format(timestampUtc)}.ubx"
        }

        fun formatByteCount(bytes: Long): String = when {
            bytes < 1024L -> "$bytes B"
            bytes < 1024L * 1024L -> String.format(Locale.US, "%.1f kB", bytes / 1024.0)
            else -> String.format(Locale.US, "%.2f MB", bytes / (1024.0 * 1024.0))
        }
    }
}
