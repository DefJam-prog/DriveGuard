package com.astrovno.driveguard.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MaxSpeedTest {
    @Test fun plainAndUnits() {
        assertEquals(50, MaxSpeed.parse("50"))
        assertEquals(80, MaxSpeed.parse("80 km/h"))
        assertEquals(80, MaxSpeed.parse("80kmh"))
        assertEquals(48, MaxSpeed.parse("30 mph"))
        assertEquals(80, MaxSpeed.parse("50mph"))
    }

    @Test fun countryCodes() {
        assertEquals(60, MaxSpeed.parse("RU:urban"))
        assertEquals(90, MaxSpeed.parse("RU:rural"))
        assertEquals(110, MaxSpeed.parse("RU:motorway"))
        assertEquals(30, MaxSpeed.parse("DE:zone30"))
        assertNull(MaxSpeed.parse("DE:motorway")) // no general limit
    }

    @Test fun severalValuesTakeTheLowest() {
        assertEquals(50, MaxSpeed.parse("50;70"))
        assertEquals(70, MaxSpeed.parse("70-90"))
    }

    @Test fun noFixedLimit() {
        assertNull(MaxSpeed.parse("none"))
        assertNull(MaxSpeed.parse("signals"))
        assertNull(MaxSpeed.parse("variable"))
        assertNull(MaxSpeed.parse("0"))
        assertNull(MaxSpeed.parse("5 mph"))
        assertNull(MaxSpeed.parse(null))
    }
}
