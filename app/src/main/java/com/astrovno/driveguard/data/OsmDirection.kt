package com.astrovno.driveguard.data

import kotlin.math.roundToInt

/**
 * Parses an OpenStreetMap `direction` value of a speed camera into a compass bearing 0..359.
 *
 * Handles degrees ("90", "-20", "360", "123.5") and the 8- and 16-point compass ("NE", "WSW").
 * Returns null (both directions) for values that need the way geometry ("forward", "backward"),
 * several directions ("90;270", "both") and anything unknown.
 */
object OsmDirection {
    private val compass: Map<String, Int> = mapOf(
        "n" to 0, "north" to 0, "nne" to 23, "ne" to 45, "northeast" to 45, "ene" to 68,
        "e" to 90, "east" to 90, "ese" to 113, "se" to 135, "southeast" to 135, "sse" to 158,
        "s" to 180, "south" to 180, "ssw" to 203, "sw" to 225, "southwest" to 225, "wsw" to 248,
        "w" to 270, "west" to 270, "wnw" to 293, "nw" to 315, "northwest" to 315, "nnw" to 338
    )
    private val degrees = Regex("^-?\\d{1,4}(\\.\\d+)?$")

    fun parse(raw: String?): Int? {
        val value = raw?.trim()?.lowercase().orEmpty()
        if (value.isEmpty()) return null
        if (degrees.matches(value)) {
            val number = value.toDoubleOrNull() ?: return null
            if (number < -360.0 || number > 360.0) return null
            return ((number.roundToInt() % 360) + 360) % 360
        }
        return compass[value]
    }
}
