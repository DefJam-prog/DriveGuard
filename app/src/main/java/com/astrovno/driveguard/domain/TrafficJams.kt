package com.astrovno.driveguard.domain

import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Traffic jams, TEST MODE. The phone sends a speed sample to the DriveGuard server every
 * [SAMPLE_INTERVAL_MS]; the server aggregates them (server/src/traffic.js) and answers with
 * warnings about jams ahead in the same direction, and "all clear" for jams that dissolved.
 * Only a master device configured on the server may load the heatmap.
 */
object TrafficRules {
    const val SAMPLE_INTERVAL_MS = 15_000L
    /** A phone standing still longer than this (parked with the trip running) stops sending. */
    const val STATIONARY_STOP_MS = 10 * 60_000L
    const val STATIONARY_SPEED_KMH = 3f
    const val STATIONARY_RADIUS_M = 50.0
    /** A GPS heading is trusted only while moving at least this fast. */
    const val HEADING_MIN_SPEED_KMH = 8f
    /** The last good heading is reused for this long, so a car stopped in a queue keeps its direction. */
    const val HEADING_MAX_AGE_MS = 5 * 60_000L
    /** A camera's posted limit is used for the road when the camera is this close and on the same direction. */
    const val CAMERA_LIMIT_RADIUS_M = 300.0
    const val CAMERA_LIMIT_DIRECTION_DEG = 45f
    /** How long the "all clear" message stays on screen. */
    const val ALL_CLEAR_SHOW_MS = 20_000L

    fun distanceM(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = Math.PI / 180
        val a = sin((lat2 - lat1) * r / 2).let { it * it } +
            cos(lat1 * r) * cos(lat2 * r) * sin((lon2 - lon1) * r / 2).let { it * it }
        return 2 * 6_371_000.0 * asin(min(1.0, sqrt(a)))
    }

    fun angleDiff(a: Float, b: Float): Float {
        val d = kotlin.math.abs(a - b) % 360f
        return minOf(d, 360f - d)
    }

    /**
     * Posted limit for the sample: the OSM maxspeed of the current road when road data is on,
     * otherwise the limit of the nearest camera within [CAMERA_LIMIT_RADIUS_M] that controls the
     * driver's direction. Null when unknown: the server then uses its explicit fallback threshold.
     */
    fun limitFor(osmLimitKmh: Int?, latitude: Double, longitude: Double, heading: Float?, cameras: List<CameraLimit>): Int? {
        if (osmLimitKmh != null && osmLimitKmh in 5..200) return osmLimitKmh
        return cameras.asSequence()
            .filter { it.speedLimitKmh != null && it.speedLimitKmh in 5..200 }
            .filter { c -> c.directionDegrees == null || (heading != null && angleDiff(heading, c.directionDegrees.toFloat()) <= CAMERA_LIMIT_DIRECTION_DEG) }
            .map { it to distanceM(latitude, longitude, it.latitude, it.longitude) }
            .filter { it.second <= CAMERA_LIMIT_RADIUS_M }
            .minByOrNull { it.second }?.first?.speedLimitKmh
    }

    data class CameraLimit(val latitude: Double, val longitude: Double, val directionDegrees: Int?, val speedLimitKmh: Int?)
}

/** Remembers the travel direction and whether the car has been parked, between samples. */
class TrafficSampler {
    private var heading: Float? = null
    private var headingAt = 0L
    private var stillSince: Long? = null
    private var stillLat = 0.0
    private var stillLon = 0.0
    private var lastSentAt: Long? = null

    /** Direction of travel: the current GPS bearing while moving, else the last good one. */
    fun heading(speedKmh: Float, bearing: Float?, now: Long): Int? {
        if (bearing != null && bearing.isFinite() && speedKmh >= TrafficRules.HEADING_MIN_SPEED_KMH) {
            heading = ((bearing % 360f) + 360f) % 360f
            headingAt = now
        }
        val h = heading ?: return null
        if (now - headingAt > TrafficRules.HEADING_MAX_AGE_MS) return null
        return (Math.round(h) % 360)
    }

    /** True when a sample is due now. Updates the parked-car state. */
    fun due(latitude: Double, longitude: Double, speedKmh: Float, now: Long): Boolean {
        val since = stillSince
        val stillHere = speedKmh < TrafficRules.STATIONARY_SPEED_KMH &&
            (since == null || TrafficRules.distanceM(stillLat, stillLon, latitude, longitude) <= TrafficRules.STATIONARY_RADIUS_M)
        if (!stillHere) stillSince = null
        else if (since == null) { stillSince = now; stillLat = latitude; stillLon = longitude }
        if (stillSince?.let { now - it > TrafficRules.STATIONARY_STOP_MS } == true) return false
        val last = lastSentAt
        if (last != null && now - last < TrafficRules.SAMPLE_INTERVAL_MS) return false
        lastSentAt = now
        return true
    }

    fun reset() { heading = null; headingAt = 0L; stillSince = null; lastSentAt = null }
}

data class TrafficWarning(
    val id: String, val latitude: Double, val longitude: Double, val heading: Int?, val distanceM: Double,
    val avgSpeedKmh: Int, val thresholdKmh: Int, val devices: Int
)

data class TrafficCell(
    val latitude: Double, val longitude: Double, val heading: Int?, val devices: Int, val slowDevices: Int,
    val avgSpeedKmh: Int, val thresholdKmh: Int, val status: String, val intensity: Double
)

/**
 * Turns server answers into what the driver sees and hears: one warning (the nearest jam ahead),
 * a sound when a jam first appears, and an "all clear" once every jam the driver was warned about
 * has dissolved.
 */
class TrafficJamTracker {
    enum class Announcement { NONE, JAM_AHEAD, ALL_CLEAR }

    /** Jams this driver was warned about -> when last seen in a warning. */
    private val warned = mutableMapOf<String, Long>()
    var current: TrafficWarning? = null; private set
    var allClearUntil = 0L; private set

    fun apply(warnings: List<TrafficWarning>, cleared: List<String>, now: Long): Announcement {
        // A jam passed without an all clear (the server forgets it beyond 2 km) is dropped after a while.
        warned.entries.removeAll { now - it.value > FORGET_MS }
        val hadAny = warned.isNotEmpty()
        var wasCleared = false
        for (id in cleared) if (warned.remove(id) != null) wasCleared = true
        val fresh = warnings.any { it.id !in warned }
        warnings.forEach { warned[it.id] = now }
        current = warnings.minByOrNull { it.distanceM }
        return when {
            // A jam ahead and the driver had no jam warning yet: one sound, not one per segment.
            fresh && !hadAny -> { allClearUntil = 0L; Announcement.JAM_AHEAD }
            wasCleared && warned.isEmpty() && current == null -> { allClearUntil = now + TrafficRules.ALL_CLEAR_SHOW_MS; Announcement.ALL_CLEAR }
            else -> Announcement.NONE
        }
    }

    fun showAllClear(now: Long) = now < allClearUntil

    fun reset() { warned.clear(); current = null; allClearUntil = 0L }

    private companion object { const val FORGET_MS = 10 * 60_000L }
}
