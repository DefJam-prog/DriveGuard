package com.astrovno.driveguard.domain
import com.astrovno.driveguard.core.L10n

import java.util.Locale
import kotlin.math.roundToInt

enum class SpeedUnit { KMH, MPH; val label: String get() = L10n.text(if(this == KMH) "км/ч" else "миль/ч") }
enum class GpsStatus { IDLE, SEARCHING, AVAILABLE, UNAVAILABLE, DENIED, DISABLED }
enum class EventType { HAZARD, ROADWORK, ACCIDENT, CAMERA, USER, BRIDGE_HEIGHT, WEIGHT_LIMIT, TRAFFIC_JAM }
enum class CameraKind { FIXED, MOBILE }
enum class TruckRestrictionKind { BRIDGE_HEIGHT, WEIGHT_LIMIT }
enum class OverlaySize { MINI, STANDARD, EXTENDED }
object StandardTruckProfile {
    const val HEIGHT_M = 4.0f
    const val WIDTH_M = 2.55f
    const val LENGTH_M = 16.0f
    const val GROSS_WEIGHT_T = 40.0f
}
data class SpeedCameraUiModel(
    val id: Long, val latitude: Double, val longitude: Double, val type: CameraKind,
    val directionDegrees: Int?, val createdAt: Long, val expiresAt: Long?, val speedLimitKmh: Int? = null,
    /** A shared fixed camera or an OSM camera whose existence other drivers are checking. */
    val underReview: Boolean = false,
    /** Separate limit for trucks (OSM maxspeed:hgv), km/h. */
    val truckSpeedLimitKmh: Int? = null
)
data class TruckRestrictionUiModel(
    val id: Long, val latitude: Double, val longitude: Double, val type: TruckRestrictionKind,
    val value: Double?, val createdAt: Long, val osmWayId: Long? = null, val tagKey: String? = null,
    val rawValue: String? = null, val roadName: String? = null
)
fun TruckRestrictionUiModel.blocks(settings: SettingsUiState): Boolean {
    val limit = value ?: return false
    return when (type) {
        TruckRestrictionKind.BRIDGE_HEIGHT -> StandardTruckProfile.HEIGHT_M > limit
        TruckRestrictionKind.WEIGHT_LIMIT -> StandardTruckProfile.GROSS_WEIGHT_T > limit
    }
}
data class RoadEventUiModel(
    val id: String, val type: EventType, val title: String, val meters: Double?, val source: String,
    val updatedAt: Long, val demo: Boolean = false, val latitude: Double? = null,
    val longitude: Double? = null, val details: String = "", val restrictionValue: Double? = null,
    /** Posted limit of a speed camera (km/h), when known. */
    val speedLimitKmh: Int? = null,
    /** Separate limit for trucks at the camera (OSM maxspeed:hgv), when known. */
    val truckSpeedLimitKmh: Int? = null
)
data class LocationQualityUiModel(val status: GpsStatus = GpsStatus.IDLE, val accuracy: Float? = null, val stale: Boolean = false)
data class Fix(val latitude: Double, val longitude: Double, val speedMps: Float?, val accuracy: Float, val bearing: Float?, val elapsedNanos: Long, val time: Long)
data class TripDashboardUiState(
    val active: Boolean = false, val demo: Boolean = false, val speedMps: Float? = null,
    val limitKmh: Int? = null, val elapsedSeconds: Long = 0, val distanceMeters: Double = 0.0,
    val maxSpeedMps: Float = 0f, val startedAt: Long = 0, val location: Fix? = null,
    val quality: LocationQualityUiModel = LocationQualityUiModel(), val event: RoadEventUiModel? = null,
    val nearbyEvents: List<RoadEventUiModel> = emptyList(),
    val cameraPromptId: Long? = null,
    /** Increases on every jam sound: odd/even does not matter, a change means "announce". */
    val trafficAnnouncement: Int = 0,
    /** What to announce on the last change of [trafficAnnouncement]: true = jam ahead, false = all clear. */
    val trafficAnnouncementJam: Boolean = true,
    val error: String? = null, val saving: Boolean = false
)
data class MapUiState(val trip: TripDashboardUiState = TripDashboardUiState(), val following: Boolean = true, val loading: Boolean = true, val error: String? = null)
data class OverlayUiState(val trip: TripDashboardUiState, val visible: Boolean = false, val size: OverlaySize = OverlaySize.STANDARD)
data class TripSummaryUiModel(val id: Long, val start: Long, val end: Long, val seconds: Long, val meters: Double, val maxMps: Float, val demo: Boolean = false)
data class HistoryUiState(val trips: List<TripSummaryUiModel> = emptyList(), val loading: Boolean = true, val error: String? = null)
data class SettingsUiState(
    val sound: Boolean = true, val voice: Boolean = false, val voiceLanguage: String = "ru",
    val vibration: Int = 0, val truck: Boolean = false, val unit: SpeedUnit = SpeedUnit.KMH,
    val speedThresholdKmh: Int = 0, val events: Boolean = true, val hazards: Boolean = true,
    val roadwork: Boolean = true, val accidents: Boolean = true, val userEvents: Boolean = true,
    val eventLog: Boolean = false, val follow: Boolean = true, val northUp: Boolean = true,
    val zoom: Int = 15, val history: Boolean = true, val track: Boolean = false,
    val retentionDays: Int = 30, val road: Boolean = true, val reduceMotion: Boolean = false,
    val lightTheme: Boolean = false,
    val overlayAuto: Boolean = false, val overlaySize: OverlaySize = OverlaySize.STANDARD,
    val overlayOpacity: Float = .95f, val overlayLimit: Boolean = true, val overlayEvents: Boolean = true,
    val overlayX: Int = 24, val overlayY: Int = 100, val language: String = "ru",
    val mapConsent: Boolean = false, val mapNightMode: Boolean = false, val roadDataConsent: Boolean = false,
    val cameraSync: Boolean = true,
    /** Traffic jam warnings (test mode): speed samples go to the DriveGuard server during a trip. */
    val trafficJams: Boolean = true,
    val autoStartOnLaunch: Boolean = true, val gpsReadyChime: Boolean = true,
    val germanyMode: Boolean = true,
    val truckHeightM: Float = StandardTruckProfile.HEIGHT_M,
    val truckWidthM: Float = StandardTruckProfile.WIDTH_M,
    val truckLengthM: Float = StandardTruckProfile.LENGTH_M,
    val truckActualWeightT: Float = StandardTruckProfile.GROSS_WEIGHT_T,
    val truckMaxWeightT: Float = StandardTruckProfile.GROSS_WEIGHT_T,
    val initialized: Boolean = false, val error: String? = null
)
object Format {
    fun speed(mps: Float?, unit: SpeedUnit): String = if (mps == null || !mps.isFinite() || mps < 0) "—" else
        (mps * if (unit == SpeedUnit.KMH) 3.6 else 2.236936).roundToInt().coerceIn(0, 999).toString()
    fun duration(seconds: Long): String = seconds.coerceAtLeast(0).let { String.format(Locale.ROOT, "%02d:%02d:%02d", it / 3600, it / 60 % 60, it % 60) }
    /** Camera distance in 50 m steps (never below 50 m) so the alert digits stay calm. */
    fun cameraDistance(meters: Double, unit: SpeedUnit = SpeedUnit.KMH): String {
        val stepped = if (meters < 975.0) (kotlin.math.round(meters / 50.0) * 50.0).coerceAtLeast(50.0) else meters
        return distance(stepped, unit)
    }
    fun distance(meters: Double, unit: SpeedUnit = SpeedUnit.KMH): String = if (unit == SpeedUnit.MPH)
        String.format(L10n.locale, L10n.text("%.1f мили"), meters / 1609.344)
        else if (meters < 1000) L10n.text("{0} м", meters.coerceAtLeast(0.0).roundToInt()) else String.format(L10n.locale, L10n.text("%.1f км"), meters / 1000)
}
/** Fail closed: camera alerts are disabled in every region until a verified jurisdiction provider exists. */
object AlertPolicy {
    fun allowed(event: RoadEventUiModel, settings: SettingsUiState): Boolean = settings.events && when(event.type) {
        EventType.CAMERA -> !settings.germanyMode
        EventType.HAZARD -> settings.hazards
        EventType.ROADWORK -> settings.roadwork
        EventType.ACCIDENT -> settings.accidents
        EventType.USER -> settings.userEvents
        EventType.BRIDGE_HEIGHT, EventType.WEIGHT_LIMIT -> settings.truck
        EventType.TRAFFIC_JAM -> settings.trafficJams
    }
}
object FakeRepository {
    val trip get() = TripDashboardUiState(active = true, demo = true, speedMps = 87f / 3.6f, limitKmh = 100,
        elapsedSeconds = 1107, distanceMeters = 22400.0, quality = LocationQualityUiModel(GpsStatus.AVAILABLE, 3f),
        event = RoadEventUiModel("demo", EventType.ROADWORK, L10n.text("Дорожные работы"), 750.0, L10n.text("Демонстрация"), 0, true))
}
object TrackingRules {
    fun reliable(fix: Fix, nowNanos: Long) = fix.accuracy in 0f..50f && nowNanos - fix.elapsedNanos in 0..10_000_000_000L
    fun acceptSegment(distance: Float, seconds: Float, accuracy: Float): Boolean = seconds in .2f..15f && distance >= maxOf(3f, accuracy * .5f) && distance / seconds < 85f
}
