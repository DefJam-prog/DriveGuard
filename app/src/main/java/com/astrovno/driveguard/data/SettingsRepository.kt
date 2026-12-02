package com.astrovno.driveguard.data
import com.astrovno.driveguard.core.L10n

import android.content.Context
import androidx.datastore.preferences.core.*
import androidx.datastore.preferences.preferencesDataStore
import com.astrovno.driveguard.domain.*
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.*

private val Context.preferences by preferencesDataStore("driveguard_settings")
@Singleton class SettingsRepository @Inject constructor(@ApplicationContext private val context: Context) {
    val settings = context.preferences.data.map { p ->
        fun b(k: String, default: Boolean) = p[booleanPreferencesKey(k)] ?: default
        fun i(k: String, default: Int) = p[intPreferencesKey(k)] ?: default
        fun s(k: String, default: String) = p[stringPreferencesKey(k)] ?: default
        SettingsUiState(sound = b("sound", true), voice = b("voice", false), voiceLanguage = s("voiceLanguage", "ru"),
            vibration = i("vibration", 0), truck = b("truck", false), unit = runCatching { SpeedUnit.valueOf(s("unit", "KMH")) }.getOrDefault(SpeedUnit.KMH),
            speedThresholdKmh = i("threshold", 0), events = b("events", true), hazards = b("hazards", true), roadwork = b("roadwork", true),
            accidents = b("accidents", true), userEvents = b("userEvents", true), eventLog = b("eventLog", false),
            follow = b("follow", true), northUp = b("northUp", true), zoom = i("zoom", 15), history = b("history", true), track = b("track", false),
            retentionDays = i("retention", 30), road = b("road", true), reduceMotion = b("reduceMotion", false),
            lightTheme = b("lightTheme", false),
            overlayAuto = b("overlayAuto", false), overlaySize = runCatching { OverlaySize.valueOf(s("overlaySize", "STANDARD")) }.getOrDefault(OverlaySize.STANDARD),
            overlayOpacity = (p[floatPreferencesKey("overlayOpacity")] ?: .95f).coerceIn(.35f, 1f), overlayLimit = b("overlayLimit", true),
            overlayEvents = b("overlayEvents", true), overlayX = i("overlayX", 24), overlayY = i("overlayY", 100), language = s("language", "ru"),
            mapConsent = b("mapConsent", false), mapNightMode = b("mapNightMode", false), roadDataConsent = b("roadDataConsent", false),
            cameraSync = b("cameraSync", true), trafficJams = b("trafficJams", true),
            autoStartOnLaunch = b("autoStartOnLaunch", true), gpsReadyChime = b("gpsReadyChime", true),
            germanyMode = b("germanyMode", true),
            truckHeightM = StandardTruckProfile.HEIGHT_M,
            truckWidthM = StandardTruckProfile.WIDTH_M,
            truckLengthM = StandardTruckProfile.LENGTH_M,
            truckActualWeightT = StandardTruckProfile.GROSS_WEIGHT_T,
            truckMaxWeightT = StandardTruckProfile.GROSS_WEIGHT_T,
            initialized = true)
    }.catch { emit(SettingsUiState(error = L10n.text("Не удалось прочитать настройки: {0}", it.localizedMessage))) }
    suspend fun set(key: String, value: Boolean) { context.preferences.edit { it[booleanPreferencesKey(key)] = value } }
    suspend fun set(key: String, value: Int) { context.preferences.edit { it[intPreferencesKey(key)] = value } }
    suspend fun set(key: String, value: Float) { context.preferences.edit { it[floatPreferencesKey(key)] = value } }
    suspend fun set(key: String, value: String) { context.preferences.edit { it[stringPreferencesKey(key)] = value } }
    suspend fun position(x: Int, y: Int) { context.preferences.edit { it[intPreferencesKey("overlayX")] = x; it[intPreferencesKey("overlayY")] = y } }
}
