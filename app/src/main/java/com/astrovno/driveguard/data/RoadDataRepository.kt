package com.astrovno.driveguard.data

import android.location.Location
import com.astrovno.driveguard.domain.EventType
import com.astrovno.driveguard.domain.Fix
import com.astrovno.driveguard.domain.RoadEventUiModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.*

data class RoadDataSnapshot(
    val limitKmh: Int? = null,
    val events: List<RoadEventUiModel> = emptyList(),
    val roadRef: String? = null,
    val sourceUpdatedAt: Long = 0L
)

/**
 * Free, best-effort road data for the MVP. OSM lookup is deliberately rate-limited and only
 * starts after the user enables the separate road-data consent setting. Never used for cameras.
 */
@Singleton
class RoadDataRepository @Inject constructor() {
    private val client = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(18, TimeUnit.SECONDS)
        .callTimeout(22, TimeUnit.SECONDS)
        .build()

    private var lastLookupAt = 0L
    private var lastLat = Double.NaN
    private var lastLon = Double.NaN
    private var lastSnapshot = RoadDataSnapshot()
    private var lastEventFetchAt = 0L
    private var lastEventRoad: String? = null

    fun reset() {
        lastLookupAt = 0L
        lastLat = Double.NaN
        lastLon = Double.NaN
        lastSnapshot = RoadDataSnapshot()
        lastEventFetchAt = 0L
        lastEventRoad = null
    }

    suspend fun lookup(fix: Fix): RoadDataSnapshot = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val moved = if (lastLat.isNaN()) Double.POSITIVE_INFINITY else distanceMeters(lastLat, lastLon, fix.latitude, fix.longitude)
        if (lastLookupAt > 0L && (now - lastLookupAt < MIN_LOOKUP_INTERVAL_MS || moved < MIN_LOOKUP_DISTANCE_M)) {
            val freshEvents = lastSnapshot.events.mapNotNull { event ->
                val lat = event.latitude ?: return@mapNotNull null
                val lon = event.longitude ?: return@mapNotNull null
                val distance = distanceMeters(fix.latitude, fix.longitude, lat, lon)
                event.copy(meters = distance).takeIf { distance <= EVENT_RADIUS_M && now - event.updatedAt < EVENT_MAX_AGE_MS }
            }
            return@withContext lastSnapshot.copy(
                // Never present an old limit as current after meaningful movement or age.
                limitKmh = lastSnapshot.limitKmh.takeIf { moved <= LIMIT_REUSE_DISTANCE_M && now - lastLookupAt <= LIMIT_MAX_AGE_MS },
                events = freshEvents
            )
        }
        lastLookupAt = now
        lastLat = fix.latitude
        lastLon = fix.longitude

        val matched = runCatching { queryNearbyRoad(fix) }.getOrNull()
        if (matched == null) {
            lastSnapshot = RoadDataSnapshot(sourceUpdatedAt = now)
            return@withContext lastSnapshot
        }

        var events = lastSnapshot.events.filter { now - it.updatedAt < EVENT_MAX_AGE_MS }
        val motorway = matched.ref?.let(::normalizeAutobahnRef)
        if (motorway != null && (motorway != lastEventRoad || now - lastEventFetchAt >= EVENT_REFRESH_MS)) {
            val changedRoad = motorway != lastEventRoad
            if (changedRoad) events = emptyList()
            // Refresh road events only after a new motorway reference or at a modest interval.
            runCatching { fetchAutobahnEvents(motorway, fix) }.onSuccess {
                events = it
                lastEventRoad = motorway
                lastEventFetchAt = now
            }
        } else if (motorway == null && lastEventRoad != null) {
            events = emptyList()
            lastEventRoad = null
        }
        val result = RoadDataSnapshot(matched.limitKmh, events, matched.ref, now)
        lastSnapshot = result
        result
    }

    private fun queryNearbyRoad(fix: Fix): RoadMatch? {
        val query = """[out:json][timeout:15];way(around:90,${fix.latitude},${fix.longitude})[highway];out tags geom;"""
        val request = Request.Builder()
            .url(OVERPASS_URL)
            .header("User-Agent", USER_AGENT)
            .post(FormBody.Builder().add("data", query).build())
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("OSM lookup HTTP ${response.code}")
            val body = response.body?.string() ?: return null
            val elements = JSONObject(body).optJSONArray("elements") ?: return null
            var best: RoadMatch? = null
            var bestDistance = Double.POSITIVE_INFINITY
            for (index in 0 until elements.length()) {
                val way = elements.optJSONObject(index) ?: continue
                val tags = way.optJSONObject("tags") ?: continue
                val points = way.optJSONArray("geometry") ?: continue
                if (points.length() < 2) continue
                var wayDistance = Double.POSITIVE_INFINITY
                for (i in 0 until points.length() - 1) {
                    val a = points.optJSONObject(i) ?: continue
                    val b = points.optJSONObject(i + 1) ?: continue
                    val distance = pointToSegmentMeters(
                        fix.latitude, fix.longitude,
                        a.optDouble("lat", Double.NaN), a.optDouble("lon", Double.NaN),
                        b.optDouble("lat", Double.NaN), b.optDouble("lon", Double.NaN)
                    )
                    if (distance < wayDistance) wayDistance = distance
                }
                if (wayDistance < bestDistance) {
                    val limit = parseExplicitLimit(tags.optString("maxspeed", ""))
                    val ref = tags.optString("ref", "").takeIf { it.isNotBlank() }
                    // A closer road without a tagged speed is useful for road identity, but does
                    // not erase a limit from an almost equally close, explicitly tagged segment.
                    if (limit != null || best == null || wayDistance < bestDistance - 12.0) {
                        bestDistance = wayDistance
                        best = RoadMatch(limit, ref)
                    }
                }
            }
            return best?.takeIf { bestDistance <= MAX_MATCH_DISTANCE_M }
        }
    }

    private fun fetchAutobahnEvents(road: String, fix: Fix): List<RoadEventUiModel> {
        val paths = listOf("warning", "roadworks", "closure")
        val now = System.currentTimeMillis()
        val result = mutableListOf<RoadEventUiModel>()
        for (path in paths) {
            val request = Request.Builder()
                .url("$AUTOBAHN_URL/$road/services/$path")
                .header("User-Agent", USER_AGENT)
                .get()
                .build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw IOException("Autobahn API HTTP ${response.code}")
                val json = JSONObject(response.body?.string() ?: "{}")
                val key = when (path) { "warning" -> "warning"; "roadworks" -> "roadworks"; else -> "closure" }
                val rows = json.optJSONArray(key) ?: return@use
                for (index in 0 until rows.length()) {
                    val row = rows.optJSONObject(index) ?: continue
                    val coordinate = row.optJSONObject("coordinate")
                    val location = coordinate?.let { it.optDouble("lat", Double.NaN) to it.optDouble("long", Double.NaN) }
                        ?: parsePoint(row.optString("point", ""))
                        ?: continue
                    if (!location.first.isFinite() || !location.second.isFinite()) continue
                    val distance = distanceMeters(fix.latitude, fix.longitude, location.first, location.second)
                    if (distance > EVENT_RADIUS_M) continue
                    val title = row.optString("title", "").ifBlank { row.optString("subtitle", "") }.ifBlank { "Дорожное событие" }
                    val details = row.optJSONArray("description")?.let { descriptions ->
                        (0 until descriptions.length()).mapNotNull { descriptions.optString(it).takeIf(String::isNotBlank) }.joinToString("\n")
                    }.orEmpty()
                    val type = classifyEvent(path, title, details)
                    val id = row.optString("identifier", "${road}_${path}_$index")
                    result += RoadEventUiModel(
                        id = id,
                        type = type,
                        title = title,
                        meters = distance,
                        source = "Die Autobahn GmbH des Bundes",
                        updatedAt = now,
                        latitude = location.first,
                        longitude = location.second,
                        details = details
                    )
                }
            }
        }
        return result.sortedBy { it.meters }.take(MAX_EVENTS)
    }

    private fun classifyEvent(path: String, title: String, details: String): EventType {
        val text = "$title $details".lowercase()
        return when {
            "blitzer" in text || "radarkontrolle" in text || "speed camera" in text -> EventType.CAMERA
            path == "roadworks" || "baustelle" in text || "fahrbahn" in text && "arbeitsstelle" in text -> EventType.ROADWORK
            "unfall" in text || "accident" in text || "panne" in text -> EventType.ACCIDENT
            else -> EventType.HAZARD
        }
    }

    private fun parsePoint(raw: String): Pair<Double, Double>? {
        val values = raw.split(',').mapNotNull(String::toDoubleOrNull)
        return if (values.size >= 2) values[0] to values[1] else null
    }

    private fun parseExplicitLimit(raw: String): Int? {
        val value = raw.trim().lowercase().replace(',', '.')
        val match = Regex("^(\\d{1,3})(?:\\s*(km/?h|kmh|mph))?$").matchEntire(value) ?: return null
        val speed = match.groupValues[1].toIntOrNull() ?: return null
        val mph = match.groupValues[2] == "mph"
        val kmh = if (mph) (speed * 1.609344).roundToInt() else speed
        return kmh.takeIf { it in 5..250 }
    }

    private fun normalizeAutobahnRef(ref: String): String? =
        Regex("(?i)^\\s*A\\s*(\\d{1,3}[a-z]?)\\s*$").matchEntire(ref)?.groupValues?.get(1)?.let { "A${it.uppercase()}" }

    private fun distanceMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val result = FloatArray(1)
        Location.distanceBetween(lat1, lon1, lat2, lon2, result)
        return result[0].toDouble()
    }

    private fun pointToSegmentMeters(lat: Double, lon: Double, lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        if (!lat1.isFinite() || !lon1.isFinite() || !lat2.isFinite() || !lon2.isFinite()) return Double.POSITIVE_INFINITY
        val scaleX = cos(Math.toRadians(lat)) * METERS_PER_DEGREE
        val ax = (lon1 - lon) * scaleX
        val ay = (lat1 - lat) * METERS_PER_DEGREE
        val bx = (lon2 - lon) * scaleX
        val by = (lat2 - lat) * METERS_PER_DEGREE
        val dx = bx - ax
        val dy = by - ay
        val lengthSquared = dx * dx + dy * dy
        val t = if (lengthSquared == 0.0) 0.0 else (-(ax * dx + ay * dy) / lengthSquared).coerceIn(0.0, 1.0)
        return hypot(ax + t * dx, ay + t * dy)
    }

    private data class RoadMatch(val limitKmh: Int?, val ref: String?)

    private companion object {
        const val OVERPASS_URL = "https://overpass-api.de/api/interpreter"
        const val AUTOBAHN_URL = "https://verkehr.autobahn.de/o/autobahn"
        const val USER_AGENT = "DriveGuard/1.0 (Android; com.astrovno.driveguard)"
        const val MIN_LOOKUP_INTERVAL_MS = 5 * 60_000L
        const val MIN_LOOKUP_DISTANCE_M = 250.0
        const val EVENT_REFRESH_MS = 3 * 60_000L
        const val EVENT_MAX_AGE_MS = 10 * 60_000L
        const val MAX_MATCH_DISTANCE_M = 40.0
        const val LIMIT_REUSE_DISTANCE_M = 60.0
        const val LIMIT_MAX_AGE_MS = 120_000L
        const val EVENT_RADIUS_M = 5_000.0
        const val MAX_EVENTS = 20
        const val METERS_PER_DEGREE = 111_320.0
    }
}
