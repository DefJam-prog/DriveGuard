package com.astrovno.driveguard.domain

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Where a camera is relative to the car and its heading, and whether it should alert.
 *
 * Visibility is a corridor along the heading: up to [AHEAD_M] ahead, at most [SIDE_M] to either
 * side, and [BEHIND_M] behind (only to keep the "is the camera still there?" question after
 * passing; cameras behind never alert). Pure math so it can be unit tested without Android.
 */
object CameraAlertRules {
    const val AHEAD_M = 1_000.0
    const val SIDE_M = 200.0
    const val BEHIND_M = 200.0
    /** Within this distance a camera counts as being passed right now, whatever the heading. */
    const val CLOSE_M = 20.0
    /** Ask whether a camera is still there only when the car passed it this close (sideways). */
    const val ASK_PASS_M = 20.0
    /** Two cameras this close with compatible directions are one camera (duplicates in the data). */
    const val DUPLICATE_M = 30.0
    const val DIRECTION_TOLERANCE_DEGREES = 65f

    private const val METERS_PER_DEGREE = 111_320.0

    /** [alongMeters] > 0 ahead, < 0 behind; [sideMeters] > 0 to the right of the heading. */
    data class Offset(val alongMeters: Double, val sideMeters: Double) {
        val distanceMeters: Double get() = hypot(alongMeters, sideMeters)
    }

    enum class Zone { CLOSE, AHEAD, BEHIND, OUTSIDE }

    fun offset(carLat: Double, carLon: Double, headingDegrees: Float, cameraLat: Double, cameraLon: Double): Offset {
        val r = Math.PI / 180.0
        val east = (cameraLon - carLon) * METERS_PER_DEGREE * cos(carLat * r)
        val north = (cameraLat - carLat) * METERS_PER_DEGREE
        val h = headingDegrees * r
        return Offset(alongMeters = east * sin(h) + north * cos(h), sideMeters = east * cos(h) - north * sin(h))
    }

    fun zone(offset: Offset): Zone = when {
        offset.distanceMeters <= CLOSE_M -> Zone.CLOSE
        abs(offset.sideMeters) > SIDE_M -> Zone.OUTSIDE
        offset.alongMeters > 0 && offset.alongMeters <= AHEAD_M -> Zone.AHEAD
        offset.alongMeters <= 0 && offset.alongMeters >= -BEHIND_M -> Zone.BEHIND
        else -> Zone.OUTSIDE
    }

    /**
     * True when the car went from in front of the camera to behind it between two fixes and passed
     * within [ASK_PASS_M] sideways, or is within [ASK_PASS_M] now. Checking the crossing, not only
     * the distance, matters: at 90 km/h with one fix per second the car moves 25 m between fixes
     * and may never be reported within 20 m.
     */
    fun passedClose(previous: Offset?, current: Offset): Boolean {
        if (current.distanceMeters <= ASK_PASS_M) return true
        if (previous == null || previous.alongMeters <= 0 || current.alongMeters > 0) return false
        // Side offset where the straight line between the two fixes crosses the camera's level.
        val t = previous.alongMeters / (previous.alongMeters - current.alongMeters)
        val side = previous.sideMeters + (current.sideMeters - previous.sideMeters) * t
        return abs(side) <= ASK_PASS_M
    }

    fun angleBetween(a: Float, b: Float): Float {
        val d = abs(normalize(a) - normalize(b))
        return minOf(d, 360f - d)
    }

    /**
     * Whether a camera watching [cameraDirection] applies to a car heading [heading].
     * A camera without direction applies to both. Cameras added by drivers store the heading of the
     * car that reported them, so the opposite direction is a different camera. OpenStreetMap
     * directions are used inconsistently (the way the traffic goes or the way the camera looks), so
     * for those ([eitherWay]) the opposite direction is accepted too.
     */
    fun directionMatches(cameraDirection: Int?, heading: Float?, eitherWay: Boolean): Boolean {
        if (cameraDirection == null) return true
        val h = heading?.takeIf { it.isFinite() } ?: return false
        val angle = angleBetween(h, cameraDirection.toFloat())
        return angle <= DIRECTION_TOLERANCE_DEGREES || (eitherWay && angle >= 180f - DIRECTION_TOLERANCE_DEGREES)
    }

    /** Whether two cameras' directions could describe the same camera (unknown matches anything). */
    fun sameDirection(a: Int?, b: Int?): Boolean =
        a == null || b == null || angleBetween(a.toFloat(), b.toFloat()) <= 45f

    /** Distance in metres between two nearby points (equirectangular, fine below a few km). */
    fun distanceMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val east = (lon2 - lon1) * METERS_PER_DEGREE * cos((lat1 + lat2) / 2 * Math.PI / 180.0)
        val north = (lat2 - lat1) * METERS_PER_DEGREE
        return hypot(east, north)
    }

    private fun normalize(degrees: Float): Float = ((degrees % 360f) + 360f) % 360f
}
