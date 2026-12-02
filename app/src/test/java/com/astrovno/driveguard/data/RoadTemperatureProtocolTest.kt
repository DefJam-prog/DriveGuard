package com.astrovno.driveguard.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RoadTemperatureProtocolTest {
    @Test fun cellMatchesServerGrid() {
        // Same values as server/test/roadtemp.test.js.
        assertEquals("55.15,30.25", RoadTemperatureProtocol.cell(55.1912, 30.2049).key)
        assertEquals(RoadTemperatureProtocol.cell(55.11, 30.21), RoadTemperatureProtocol.cell(55.19, 30.29))
        assertEquals("-33.85,-151.25", RoadTemperatureProtocol.cell(-33.87, -151.21).key)
    }

    @Test fun hourlyValuesAreInterpolated() {
        val t0 = 1_796_191_200L // 2026-12-02 06:00 UTC
        val times = longArrayOf(t0, t0 + 3600, t0 + 7200)
        val surface = doubleArrayOf(-2.0, 0.0, 1.5)
        assertEquals(-1.0, RoadTemperatureProtocol.interpolate(times, surface, (t0 + 1800) * 1000)!!, 1e-9)
        assertEquals(0.75, RoadTemperatureProtocol.interpolate(times, surface, (t0 + 5400) * 1000)!!, 0.051)
        assertNull(RoadTemperatureProtocol.interpolate(times, surface, (t0 - 1) * 1000))
        assertNull(RoadTemperatureProtocol.interpolate(times, doubleArrayOf(Double.NaN, 1.0, 2.0), (t0 + 10) * 1000))
    }

    @Test fun labelUsesRealMinusAndSign() {
        assertEquals("−3°", RoadTemperatureProtocol.label(-2.6))
        assertEquals("+2°", RoadTemperatureProtocol.label(1.5))
        assertEquals("0°", RoadTemperatureProtocol.label(-0.4))
        assertEquals("32°", RoadTemperatureProtocol.label(0.0, fahrenheit = true))
        assertEquals("27°", RoadTemperatureProtocol.label(-2.6, fahrenheit = true))
    }

    @Test fun oldValuesAreHidden() {
        val now = 10_000_000L
        assertTrue(RoadTemperatureProtocol.isFresh(RoadTemperature(1.0, null, now - 60_000), now))
        assertFalse(RoadTemperatureProtocol.isFresh(RoadTemperature(1.0, null, now - RoadTemperatureProtocol.MAX_AGE_MS - 1), now))
        assertFalse(RoadTemperatureProtocol.isFresh(null, now))
    }
}
