package com.gnss.ntrip.data

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.gnss.ntrip.gnss.AveragedPosition
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

data class CsvSaveResult(
    val displayPath: String,
    val dateUtc: String,
    val timeUtc: String,
    val appendedToExisting: Boolean
)

/**
 * Exporterar senaste beräknade medelvärden till en CSV-fil tillsammans med datum och UTC-tid.
 * Om CSV-filen redan existerar skrivs den aldrig över utan nya rader läggs till i slutet.
 */
object PositionCsvExporter {

    const val FILE_NAME = "gnss_positions.csv"
    private const val SUB_FOLDER = "GnssNtrip"

    const val CSV_HEADER =
        "Datum_UTC,Tid_UTC,Northing_SWEREF99TM,Easting_SWEREF99TM,Hojd_RH2000,Antal_Matningar,Losning,HDOP,VDOP,PDOP,GST_HRMS_m,GST_VRMS_m,Spridning_HRMS_m,Spridning_VRMS_m"

    private val dateFormatter: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.US).withZone(ZoneOffset.UTC)
    private val timeFormatter: DateTimeFormatter =
        DateTimeFormatter.ofPattern("HH:mm:ss", Locale.US).withZone(ZoneOffset.UTC)

    fun formatDateUtc(timestampUtc: Instant): String = dateFormatter.format(timestampUtc)

    fun formatTimeUtc(timestampUtc: Instant): String = timeFormatter.format(timestampUtc)

    fun formatCsvRow(
        timestampUtc: Instant,
        mean: AveragedPosition,
        fixLabel: String,
        hdop: Double?,
        vdop: Double?,
        pdop: Double?,
        gstHrmsM: Double? = null,
        gstVrmsM: Double? = null
    ): String {
        val dateStr = formatDateUtc(timestampUtc)
        val timeStr = formatTimeUtc(timestampUtc)
        val hdopStr = hdop?.let { String.format(Locale.US, "%.2f", it) }.orEmpty()
        val vdopStr = vdop?.let { String.format(Locale.US, "%.2f", it) }.orEmpty()
        val pdopStr = pdop?.let { String.format(Locale.US, "%.2f", it) }.orEmpty()
        val gstHrmsStr = gstHrmsM?.let { String.format(Locale.US, "%.4f", it) }.orEmpty()
        val gstVrmsStr = gstVrmsM?.let { String.format(Locale.US, "%.4f", it) }.orEmpty()
        val empHrmsStr = mean.hrmsMeters?.let { String.format(Locale.US, "%.4f", it) }.orEmpty()
        val empVrmsStr = mean.vrmsMeters?.let { String.format(Locale.US, "%.4f", it) }.orEmpty()

        return buildString {
            append(dateStr).append(',')
            append(timeStr).append(',')
            append(String.format(Locale.US, "%.3f", mean.meanNorthing)).append(',')
            append(String.format(Locale.US, "%.3f", mean.meanEasting)).append(',')
            append(String.format(Locale.US, "%.3f", mean.meanHeightRh2000)).append(',')
            append(mean.sampleCount).append(',')
            append(escapeCsvField(fixLabel)).append(',')
            append(hdopStr).append(',')
            append(vdopStr).append(',')
            append(pdopStr).append(',')
            append(gstHrmsStr).append(',')
            append(gstVrmsStr).append(',')
            append(empHrmsStr).append(',')
            append(empVrmsStr)
        }
    }

    private fun escapeCsvField(value: String): String {
        val needsQuoting = value.contains(',') || value.contains('"') ||
            value.contains('\n') || value.contains('\r')
        return if (needsQuoting) {
            "\"${value.replace("\"", "\"\"")}\""
        } else {
            value
        }
    }

    /**
     * Lägger till en CSV-rad till angiven lokal fil. Skapar filen med rubrikrad om den saknas
     * eller är tom, och skriver aldrig över befintligt innehåll.
     *
     * @return true om raden lades till i en redan befintlig fil, false om ny fil skapades.
     */
    fun appendToFile(file: File, csvRow: String): Boolean {
        file.parentFile?.let { parent ->
            if (!parent.exists()) {
                parent.mkdirs()
            }
        }
        val existedWithContent = file.exists() && file.length() > 0L
        val needsLeadingNewline = existedWithContent && !endsWithNewline(file)

        FileOutputStream(file, true).use { fos ->
            val payload = buildString {
                if (!existedWithContent) {
                    append(CSV_HEADER).append('\n')
                } else if (needsLeadingNewline) {
                    append('\n')
                }
                append(csvRow).append('\n')
            }
            fos.write(payload.toByteArray(Charsets.UTF_8))
            fos.flush()
        }
        return existedWithContent
    }

    private fun endsWithNewline(file: File): Boolean {
        return try {
            RandomAccessFile(file, "r").use { raf ->
                if (raf.length() == 0L) return true
                raf.seek(raf.length() - 1L)
                raf.readByte().toInt() == '\n'.code
            }
        } catch (_: Exception) {
            true
        }
    }

    /**
     * Sparar senaste medelvärdet till Documents/GnssNtrip/gnss_positions.csv (Android 10+ via MediaStore)
     * med fallback till appens egen Documents-mapp om MediaStore inte är tillgänglig.
     */
    fun saveMeanPosition(
        context: Context,
        mean: AveragedPosition,
        fixLabel: String,
        hdop: Double?,
        vdop: Double?,
        pdop: Double?,
        gstHrmsM: Double? = null,
        gstVrmsM: Double? = null,
        timestampUtc: Instant = Instant.now()
    ): CsvSaveResult {
        val row = formatCsvRow(
            timestampUtc = timestampUtc,
            mean = mean,
            fixLabel = fixLabel,
            hdop = hdop,
            vdop = vdop,
            pdop = pdop,
            gstHrmsM = gstHrmsM,
            gstVrmsM = gstVrmsM
        )
        val dateStr = formatDateUtc(timestampUtc)
        val timeStr = formatTimeUtc(timestampUtc)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val mediaStoreResult = runCatching {
                appendViaMediaStoreDocuments(context, row)
            }.getOrNull()
            if (mediaStoreResult != null) {
                return CsvSaveResult(
                    displayPath = "${Environment.DIRECTORY_DOCUMENTS}/$SUB_FOLDER/$FILE_NAME",
                    dateUtc = dateStr,
                    timeUtc = timeStr,
                    appendedToExisting = mediaStoreResult
                )
            }
        }

        val fallbackDir = context.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS) ?: context.filesDir
        val fallbackFile = File(fallbackDir, FILE_NAME)
        val appended = appendToFile(fallbackFile, row)
        return CsvSaveResult(
            displayPath = fallbackFile.absolutePath,
            dateUtc = dateStr,
            timeUtc = timeStr,
            appendedToExisting = appended
        )
    }

    private fun appendViaMediaStoreDocuments(context: Context, csvRow: String): Boolean {
        val resolver = context.contentResolver
        val collection = MediaStore.Files.getContentUri("external")
        val relativePath = "${Environment.DIRECTORY_DOCUMENTS}/$SUB_FOLDER/"

        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.SIZE
        )
        val selection =
            "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND ${MediaStore.MediaColumns.RELATIVE_PATH} = ?"
        val selectionArgs = arrayOf(FILE_NAME, relativePath)

        var existingId: Long? = null
        var existingSize = 0L

        resolver.query(collection, projection, selection, selectionArgs, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
                existingId = cursor.getLong(idCol)
                existingSize = cursor.getLong(sizeCol)
            }
        }

        if (existingId != null) {
            val uri = ContentUris.withAppendedId(collection, existingId!!)
            val existedWithContent = existingSize > 0L
            resolver.openOutputStream(uri, "wa")?.use { out ->
                val payload = if (existedWithContent) {
                    "$csvRow\n"
                } else {
                    "$CSV_HEADER\n$csvRow\n"
                }
                out.write(payload.toByteArray(Charsets.UTF_8))
                out.flush()
            } ?: error("Kunde inte öppna befintlig CSV-fil i MediaStore")
            return existedWithContent
        }

        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, FILE_NAME)
            put(MediaStore.MediaColumns.MIME_TYPE, "text/csv")
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
        }
        val newUri = resolver.insert(collection, values)
            ?: error("Kunde inte skapa CSV-fil i Documents/$SUB_FOLDER")
        resolver.openOutputStream(newUri, "w")?.use { out ->
            out.write("$CSV_HEADER\n$csvRow\n".toByteArray(Charsets.UTF_8))
            out.flush()
        } ?: error("Kunde inte skriva till ny CSV-fil i MediaStore")
        return false
    }
}
