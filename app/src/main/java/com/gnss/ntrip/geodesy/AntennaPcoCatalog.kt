package com.gnss.ntrip.geodesy

import android.content.Context
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.util.Locale
import kotlin.math.abs

/**
 * Kalibrerad antennpost ur IGS20/EPN20 ANTEX (epn_20.atx) med fascentrum-offset (PCO)
 * i millimeter (North, East, Up) från ARP för GPS L1 (G01) och GPS L2 (G02).
 */
data class AntennaPcoEntry(
    val normalizedName: String,
    val g01NorthMm: Double,
    val g01EastMm: Double,
    val g01UpMm: Double,
    val g02NorthMm: Double,
    val g02EastMm: Double,
    val g02UpMm: Double
) {
    /** Medel-PCO (L1/L2) i meter för tvåfrekvens-RTK. */
    val northMeters: Double
        get() = (g01NorthMm + g02NorthMm) * 0.5 * 1e-3

    val eastMeters: Double
        get() = (g01EastMm + g02EastMm) * 0.5 * 1e-3

    val upMeters: Double
        get() = (g01UpMm + g02UpMm) * 0.5 * 1e-3

    val isZeroAntenna: Boolean
        get() = abs(northMeters) < 1e-5 && abs(eastMeters) < 1e-5 && abs(upMeters) < 1e-5
}

data class AntennaPcoMatch(
    val requestedDescriptor: String,
    val matchedKey: String,
    val entry: AntennaPcoEntry,
    val usedNoneRadomeFallback: Boolean
)

/**
 * Uppslagstabell för basstationers antenn-PCO baserad på officiell EPN20/IGS20 ANTEX (epn_20.atx).
 *
 * Följer IGS/EPN:s officiella regel:
 * 1. Exakt träff på "<MODELL> <RADOM>" (t.ex. "LEIAR25.R3 LEIT").
 * 2. Saknas kalibrering för just radomen (t.ex. SWEPOS "OSOD"), används "<MODELL> NONE".
 * 3. "ADVNULLANTENNA" (t.ex. Swepos nätverks-RTK) har exakt 0 mm offset.
 */
class AntennaPcoCatalog private constructor(
    private val entries: Map<String, AntennaPcoEntry>
) {
    val size: Int
        get() = entries.size

    fun lookup(rawDescriptor: String?): AntennaPcoMatch? {
        if (rawDescriptor.isNullOrBlank()) return null
        val cleaned = normalizeDescriptor(rawDescriptor)
        if (cleaned.isEmpty()) return null

        // Nollantenn (t.ex. virtuella VRS-referensstationer som Swepos nätverks-RTK)
        if (cleaned == "NONE" || cleaned.startsWith("ADVNULLANTENNA")) {
            val zero = entries[ZERO_ANTENNA_KEY] ?: ZERO_ENTRY
            return AntennaPcoMatch(
                requestedDescriptor = cleaned,
                matchedKey = ZERO_ANTENNA_KEY,
                entry = zero,
                usedNoneRadomeFallback = false
            )
        }

        // 1. Exakt träff (modell + radom)
        entries[cleaned]?.let { exact ->
            return AntennaPcoMatch(
                requestedDescriptor = cleaned,
                matchedKey = cleaned,
                entry = exact,
                usedNoneRadomeFallback = false
            )
        }

        // 2. Fallback till radom "NONE" enligt IGS/EPN:s standardregel
        val parts = cleaned.split(' ')
        val model = parts[0]
        val noneKey = "$model NONE"
        entries[noneKey]?.let { noneEntry ->
            return AntennaPcoMatch(
                requestedDescriptor = cleaned,
                matchedKey = noneKey,
                entry = noneEntry,
                usedNoneRadomeFallback = parts.size >= 2 && parts[1] != "NONE"
            )
        }

        return null
    }

    companion object {
        const val ASSET_FILE_NAME = "antenna_pco_epn20.tsv"
        private const val ZERO_ANTENNA_KEY = "ADVNULLANTENNA NONE"
        private val ZERO_ENTRY = AntennaPcoEntry(ZERO_ANTENNA_KEY, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0)

        fun normalizeDescriptor(raw: String): String {
            return raw.trim().replace(Regex("\\s+"), " ").uppercase(Locale.US)
        }

        fun loadFromAssets(context: Context): AntennaPcoCatalog {
            context.assets.open(ASSET_FILE_NAME).use { stream ->
                return loadFromStream(stream)
            }
        }

        fun loadFromStream(stream: InputStream): AntennaPcoCatalog {
            val map = LinkedHashMap<String, AntennaPcoEntry>(600)
            BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).useLines { lines ->
                for (rawLine in lines) {
                    val line = rawLine.trim()
                    if (line.isEmpty() || line.startsWith("#")) continue
                    val parts = line.split('\t')
                    if (parts.size < 7) continue
                    val name = normalizeDescriptor(parts[0])
                    val g1N = parts[1].toDoubleOrNull() ?: continue
                    val g1E = parts[2].toDoubleOrNull() ?: continue
                    val g1U = parts[3].toDoubleOrNull() ?: continue
                    val g2N = parts[4].toDoubleOrNull() ?: continue
                    val g2E = parts[5].toDoubleOrNull() ?: continue
                    val g2U = parts[6].toDoubleOrNull() ?: continue
                    map[name] = AntennaPcoEntry(name, g1N, g1E, g1U, g2N, g2E, g2U)
                }
            }
            if (!map.containsKey(ZERO_ANTENNA_KEY)) {
                map[ZERO_ANTENNA_KEY] = ZERO_ENTRY
            }
            return AntennaPcoCatalog(map)
        }
    }
}
