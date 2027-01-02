package com.gnss.ntrip.data

import android.content.Context
import android.content.pm.ActivityInfo

enum class ScreenOrientationMode(
    val key: String,
    val label: String,
    val activityInfoMode: Int
) {
    AUTO("auto", "Automatisk (följ enheten)", ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED),
    PORTRAIT("portrait", "Stående (Porträtt)", ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT),
    LANDSCAPE("landscape", "Liggande (Landskap)", ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);

    companion object {
        fun fromKey(key: String?): ScreenOrientationMode {
            return values().firstOrNull { it.key == key } ?: AUTO
        }
    }
}

data class NtripSettings(
    val casterHost: String = "nrtk-swepos.lm.se",
    val port: Int = 80,
    val username: String = "",
    val password: String = "",
    val mountpoint: String = "",
    val applyBaseAntennaPco: Boolean = true
)

data class GeotorgetSettings(
    val stacUrl: String = DEFAULT_STAC_URL,
    val username: String = "",
    val password: String = ""
) {
    val hasCredentials: Boolean
        get() = stacUrl.isNotBlank() && username.isNotBlank() && password.isNotBlank()

    companion object {
        const val DEFAULT_STAC_URL = "https://api.lantmateriet.se/stac-bild/v1"
    }
}

enum class RinexDownloadSource(val key: String, val label: String, val shortLabel: String) {
    EUREF_BKG("euref_bkg", "EUREF (Belgien, Österrike & Tyskland – HTTPS)", "EUREF"),
    SWEPOS_SFTP("swepos_sftp", "Swepos (SFTP – Swepos-konto)", "Swepos");

    companion object {
        fun fromKey(key: String?): RinexDownloadSource {
            return values().firstOrNull { it.key == key } ?: EUREF_BKG
        }
    }
}

data class RinexDownloadSettings(
    val source: RinexDownloadSource = RinexDownloadSource.EUREF_BKG,
    val stationOverride: String = "",
    val sweposUsername: String = "",
    val sweposPassword: String = ""
) {
    val hasOwnSweposCredentials: Boolean
        get() = sweposUsername.isNotBlank() && sweposPassword.isNotBlank()
}

class SettingsRepository(context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    init {
        migrateLegacyPasswordsIfNeeded()
    }

    private fun migrateLegacyPasswordsIfNeeded() {
        readSecret(KEY_PASSWORD)
        readSecret(KEY_GT_PASSWORD)
        readSecret(KEY_RINEX_SWEPOS_PASSWORD)
    }

    private fun readSecret(key: String): String {
        val stored = prefs.getString(key, "").orEmpty()
        if (stored.isEmpty()) return ""
        val result = SecretBox.decrypt(stored)
        if (result.wasPlaintext && result.plaintext.isNotEmpty()) {
            // Migrera befintligt klartextlösenord automatiskt till krypterat format
            runCatching { SecretBox.encrypt(result.plaintext) }.getOrNull()?.let { encrypted ->
                prefs.edit().putString(key, encrypted).apply()
            }
        }
        return result.plaintext
    }

    private fun encryptForStorage(plaintext: String): String {
        if (plaintext.isEmpty()) return ""
        return SecretBox.encrypt(plaintext)
    }

    fun load(): NtripSettings {
        return NtripSettings(
            casterHost = prefs.getString(KEY_HOST, "nrtk-swepos.lm.se").orEmpty(),
            port = prefs.getInt(KEY_PORT, 80),
            username = prefs.getString(KEY_USERNAME, "").orEmpty(),
            password = readSecret(KEY_PASSWORD),
            mountpoint = prefs.getString(KEY_MOUNTPOINT, "").orEmpty(),
            applyBaseAntennaPco = prefs.getBoolean(KEY_APPLY_BASE_PCO, true)
        )
    }

    fun save(settings: NtripSettings) {
        prefs.edit()
            .putString(KEY_HOST, settings.casterHost.trim())
            .putInt(KEY_PORT, settings.port)
            .putString(KEY_USERNAME, settings.username.trim())
            .putString(KEY_PASSWORD, encryptForStorage(settings.password))
            .putString(KEY_MOUNTPOINT, settings.mountpoint.trim())
            .putBoolean(KEY_APPLY_BASE_PCO, settings.applyBaseAntennaPco)
            .apply()
    }

    fun loadGeotorget(): GeotorgetSettings {
        return GeotorgetSettings(
            stacUrl = prefs.getString(KEY_GT_STAC_URL, GeotorgetSettings.DEFAULT_STAC_URL)
                .orEmpty()
                .ifBlank { GeotorgetSettings.DEFAULT_STAC_URL },
            username = prefs.getString(KEY_GT_USERNAME, "").orEmpty(),
            password = readSecret(KEY_GT_PASSWORD)
        )
    }

    fun saveGeotorget(settings: GeotorgetSettings) {
        prefs.edit()
            .putString(KEY_GT_STAC_URL, settings.stacUrl.trim())
            .putString(KEY_GT_USERNAME, settings.username.trim())
            .putString(KEY_GT_PASSWORD, encryptForStorage(settings.password))
            .apply()
    }

    fun loadRinexDownload(): RinexDownloadSettings {
        return RinexDownloadSettings(
            source = RinexDownloadSource.fromKey(prefs.getString(KEY_RINEX_SOURCE, null)),
            stationOverride = prefs.getString(KEY_RINEX_STATION_OVERRIDE, "").orEmpty(),
            sweposUsername = prefs.getString(KEY_RINEX_SWEPOS_USERNAME, "").orEmpty(),
            sweposPassword = readSecret(KEY_RINEX_SWEPOS_PASSWORD)
        )
    }

    fun saveRinexDownload(settings: RinexDownloadSettings) {
        prefs.edit()
            .putString(KEY_RINEX_SOURCE, settings.source.key)
            .putString(KEY_RINEX_STATION_OVERRIDE, settings.stationOverride.trim().uppercase())
            .putString(KEY_RINEX_SWEPOS_USERNAME, settings.sweposUsername.trim())
            .putString(KEY_RINEX_SWEPOS_PASSWORD, encryptForStorage(settings.sweposPassword))
            .apply()
    }

    fun loadScreenOrientation(): ScreenOrientationMode {
        return ScreenOrientationMode.fromKey(prefs.getString(KEY_SCREEN_ORIENTATION, null))
    }

    fun saveScreenOrientation(mode: ScreenOrientationMode) {
        prefs.edit()
            .putString(KEY_SCREEN_ORIENTATION, mode.key)
            .apply()
    }

    fun loadTargetCoordinates(): Pair<String, String> {
        val n = prefs.getString(KEY_TARGET_NORTHING, "").orEmpty()
        val e = prefs.getString(KEY_TARGET_EASTING, "").orEmpty()
        return Pair(n, e)
    }

    fun saveTargetCoordinates(northingRaw: String, eastingRaw: String) {
        prefs.edit()
            .putString(KEY_TARGET_NORTHING, northingRaw.trim())
            .putString(KEY_TARGET_EASTING, eastingRaw.trim())
            .apply()
    }

    fun loadTargetHeight(): String {
        return prefs.getString(KEY_TARGET_HEIGHT, "").orEmpty()
    }

    fun saveTargetHeight(heightRaw: String) {
        prefs.edit()
            .putString(KEY_TARGET_HEIGHT, heightRaw.trim())
            .apply()
    }

    fun loadRoverAntennaHeightRaw(): String {
        return prefs.getString(KEY_ROVER_ANTENNA_HEIGHT_M, "").orEmpty()
    }

    fun loadRoverAntennaHeightMeters(): Double {
        return parseAntennaHeightMeters(loadRoverAntennaHeightRaw()) ?: 0.0
    }

    fun saveRoverAntennaHeight(rawInput: String) {
        val trimmed = rawInput.trim()
        val parsed = parseAntennaHeightMeters(trimmed)
        val toStore = if (trimmed.isEmpty() || parsed == null || parsed == 0.0) "" else trimmed
        prefs.edit()
            .putString(KEY_ROVER_ANTENNA_HEIGHT_M, toStore)
            .apply()
    }

    fun saveCachedMountpoints(mountpoints: List<String>) {
        prefs.edit()
            .putString(KEY_CACHED_MOUNTPOINTS, mountpoints.joinToString("\n"))
            .apply()
    }

    fun loadCachedMountpoints(): List<String> {
        val raw = prefs.getString(KEY_CACHED_MOUNTPOINTS, "").orEmpty()
        return raw.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
    }

    companion object {
        private const val PREFS_NAME = "gnss_ntrip_settings"
        private const val KEY_HOST = "caster_host"
        private const val KEY_PORT = "caster_port"
        private const val KEY_USERNAME = "username"
        private const val KEY_PASSWORD = "password"
        private const val KEY_MOUNTPOINT = "mountpoint"
        private const val KEY_APPLY_BASE_PCO = "apply_base_antenna_pco"
        private const val KEY_ROVER_ANTENNA_HEIGHT_M = "rover_antenna_height_m"
        private const val KEY_CACHED_MOUNTPOINTS = "cached_mountpoints"

        private const val KEY_GT_STAC_URL = "geotorget_stac_url"
        private const val KEY_GT_USERNAME = "geotorget_username"
        private const val KEY_GT_PASSWORD = "geotorget_password"

        private const val KEY_RINEX_SOURCE = "rinex_download_source"
        private const val KEY_RINEX_STATION_OVERRIDE = "rinex_station_override"
        private const val KEY_RINEX_SWEPOS_USERNAME = "rinex_swepos_username"
        private const val KEY_RINEX_SWEPOS_PASSWORD = "rinex_swepos_password"

        private const val KEY_SCREEN_ORIENTATION = "screen_orientation"

        private const val KEY_TARGET_NORTHING = "target_northing"
        private const val KEY_TARGET_EASTING = "target_easting"
        private const val KEY_TARGET_HEIGHT = "target_height"

        /**
         * Tolkar antennens fashöjd i meter (accepterar både punkt och kommatecken).
         * Tom sträng ger 0.0 (ingen korrigering). Negativa eller ogiltiga värden ger null.
         */
        fun parseAntennaHeightMeters(raw: String): Double? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return 0.0
            val normalized = trimmed
                .removeSuffix("m")
                .removeSuffix("M")
                .trim()
                .replace(',', '.')
            val value = normalized.toDoubleOrNull() ?: return null
            if (!value.isFinite() || value < 0.0) return null
            return value
        }
    }
}
