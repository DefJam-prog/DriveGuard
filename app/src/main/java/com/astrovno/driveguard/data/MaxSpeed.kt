package com.astrovno.driveguard.data

/**
 * Parses an OpenStreetMap `maxspeed` value into km/h.
 *
 * Handles plain numbers ("50"), units ("80 km/h", "80kmh", "30 mph"), several values
 * ("50;70", "70-90": the lower one) and country default codes ("RU:urban", "DE:rural").
 * Returns null for values without a fixed limit ("none", "signals", "variable") or outside 10..200.
 */
object MaxSpeed {
    private const val MPH = 1.609344

    /** Implicit limits of OSM country codes, km/h (https://wiki.openstreetmap.org/wiki/Default_speed_limits). */
    private val countryDefaults: Map<String, Int> = mapOf(
        "RU:urban" to 60, "RU:rural" to 90, "RU:motorway" to 110, "RU:living_street" to 20,
        "BY:urban" to 60, "BY:rural" to 90, "BY:motorway" to 110, "BY:living_street" to 20,
        "UA:urban" to 50, "UA:rural" to 90, "UA:motorway" to 130, "UA:living_street" to 20,
        "KZ:urban" to 60, "KZ:rural" to 90, "KZ:motorway" to 110,
        "DE:urban" to 50, "DE:rural" to 100, "DE:bicycle_road" to 30,
        "AT:urban" to 50, "AT:rural" to 100, "AT:motorway" to 130,
        "CH:urban" to 50, "CH:rural" to 80, "CH:motorway" to 120, "CH:trunk" to 100,
        "PL:urban" to 50, "PL:rural" to 90, "PL:motorway" to 140, "PL:expressway" to 120, "PL:living_street" to 20,
        "LT:urban" to 50, "LT:rural" to 90, "LT:motorway" to 130,
        "LV:urban" to 50, "LV:rural" to 90, "LV:living_street" to 20,
        "EE:urban" to 50, "EE:rural" to 90,
        "CZ:urban" to 50, "CZ:rural" to 90, "CZ:motorway" to 130, "CZ:trunk" to 110,
        "SK:urban" to 50, "SK:rural" to 90, "SK:motorway" to 130,
        "HU:urban" to 50, "HU:rural" to 90, "HU:motorway" to 130, "HU:trunk" to 110,
        "FR:urban" to 50, "FR:rural" to 80, "FR:motorway" to 130, "FR:zone30" to 30,
        "IT:urban" to 50, "IT:rural" to 90, "IT:motorway" to 130, "IT:trunk" to 110,
        "ES:urban" to 50, "ES:rural" to 90, "ES:motorway" to 120,
        "NL:urban" to 50, "NL:rural" to 80, "NL:motorway" to 130,
        "BE:urban" to 50, "BE:rural" to 90, "BE:motorway" to 120,
        "DK:urban" to 50, "DK:rural" to 80, "DK:motorway" to 130,
        "SE:urban" to 50, "SE:rural" to 70, "NO:urban" to 50, "NO:rural" to 80, "FI:urban" to 50, "FI:rural" to 80,
        "RO:urban" to 50, "RO:rural" to 90, "RO:motorway" to 130, "BG:urban" to 50, "BG:rural" to 90, "BG:motorway" to 140,
        "GB:nsl_single" to 97, "GB:nsl_dual" to 113, "GB:motorway" to 113,
    )

    fun parse(raw: String?): Int? {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty()) return null
        countryDefaults[value]?.let { return it }
        if (Regex("^[A-Z]{2}:").containsMatchIn(value)) {
            // Unknown code of a known zone type, e.g. "XX:zone30" or "XX:zone:30".
            Regex("zone:?(\\d+)$").find(value)?.groupValues?.get(1)?.toIntOrNull()?.let { return it.takeIf { v -> v in 10..200 } }
            return null
        }
        val speeds = value.split(';', '-', '|').mapNotNull(::single)
        return speeds.minOrNull()?.takeIf { it in 10..200 }
    }

    private fun single(part: String): Int? {
        val m = Regex("^\\s*(\\d+(?:[.,]\\d+)?)\\s*(km/h|kmh|kph|mph|knots)?\\s*$", RegexOption.IGNORE_CASE).find(part) ?: return null
        val number = m.groupValues[1].replace(',', '.').toDoubleOrNull() ?: return null
        val kmh = when (m.groupValues[2].lowercase()) {
            "mph" -> number * MPH
            "knots" -> number * 1.852
            else -> number
        }
        return Math.round(kmh).toInt()
    }
}
