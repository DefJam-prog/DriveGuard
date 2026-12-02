package com.astrovno.driveguard

import com.astrovno.driveguard.domain.CameraAlertRules
import com.astrovno.driveguard.domain.CameraAlertRules.Zone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraAlertRulesTest {
    private val lat = 55.0
    private val lon = 30.0
    private val metersPerDegree = 111_320.0
    private fun north(m: Double) = lat + m / metersPerDegree
    private fun east(m: Double) = lon + m / (metersPerDegree * Math.cos(Math.toRadians(lat)))
    private fun zoneOf(heading: Float, northM: Double, eastM: Double) =
        CameraAlertRules.zone(CameraAlertRules.offset(lat, lon, heading, north(northM), east(eastM)))

    @Test fun offsetAlongAndSideOfHeading() {
        val ahead = CameraAlertRules.offset(lat, lon, 0f, north(500.0), east(100.0))
        assertEquals(500.0, ahead.alongMeters, 1.0)
        assertEquals(100.0, ahead.sideMeters, 1.0) // east of a northbound car is to its right
        val headingEast = CameraAlertRules.offset(lat, lon, 90f, north(-50.0), east(300.0))
        assertEquals(300.0, headingEast.alongMeters, 1.0)
        assertEquals(50.0, headingEast.sideMeters, 1.0)
    }

    @Test fun corridorIsOneKilometreAheadAndTwoHundredMetresWide() {
        assertEquals(Zone.AHEAD, zoneOf(0f, 950.0, 0.0))
        assertEquals(Zone.AHEAD, zoneOf(0f, 600.0, -190.0))
        assertEquals(Zone.OUTSIDE, zoneOf(0f, 1_050.0, 0.0))
        // A camera on a parallel road 400 m away used to alert (the old cone was ±105° wide).
        assertEquals(Zone.OUTSIDE, zoneOf(0f, 300.0, 400.0))
        assertEquals(Zone.OUTSIDE, zoneOf(0f, 50.0, 250.0))
    }

    @Test fun camerasBehindDoNotAlertButStayKnownForTwoHundredMetres() {
        assertEquals(Zone.BEHIND, zoneOf(0f, -150.0, 10.0))
        assertEquals(Zone.OUTSIDE, zoneOf(0f, -250.0, 0.0))
        assertEquals(Zone.CLOSE, zoneOf(0f, -10.0, 5.0))
        assertEquals(Zone.CLOSE, zoneOf(180f, 15.0, 0.0))
    }

    @Test fun askOnlyAfterPassingWithinTwentyMetres() {
        fun at(northM: Double, eastM: Double) = CameraAlertRules.offset(lat, lon, 0f, north(northM), east(eastM))
        // 45 m between fixes (160 km/h, one fix a second): never reported within 20 m, but the car
        // crossed the camera's level 12 m beside it.
        assertTrue(CameraAlertRules.passedClose(at(20.0, 12.0), at(-25.0, 12.0)))
        // Passed 60 m to the side (another road or the far carriageway): no question.
        assertFalse(CameraAlertRules.passedClose(at(12.0, 60.0), at(-13.0, 60.0)))
        // Still approaching: no question yet, even 30 m away.
        assertFalse(CameraAlertRules.passedClose(at(55.0, 3.0), at(30.0, 3.0)))
        assertFalse(CameraAlertRules.passedClose(null, at(-30.0, 3.0)))
        assertTrue(CameraAlertRules.passedClose(null, at(5.0, 3.0)))
    }

    @Test fun driverCamerasDoNotAlertInTheOppositeDirection() {
        assertTrue(CameraAlertRules.directionMatches(90, 100f, eitherWay = false))
        assertTrue(CameraAlertRules.directionMatches(350, 20f, eitherWay = false))
        assertFalse(CameraAlertRules.directionMatches(90, 270f, eitherWay = false))
        assertFalse(CameraAlertRules.directionMatches(90, 0f, eitherWay = false))
    }

    @Test fun osmCamerasKeepBothWaysAndUnknownDirectionMatchesAll() {
        assertTrue(CameraAlertRules.directionMatches(90, 270f, eitherWay = true))
        assertFalse(CameraAlertRules.directionMatches(90, 0f, eitherWay = true))
        assertTrue(CameraAlertRules.directionMatches(null, 123f, eitherWay = false))
        assertTrue(CameraAlertRules.directionMatches(null, null, eitherWay = false))
        assertFalse(CameraAlertRules.directionMatches(90, null, eitherWay = true))
    }

    @Test fun duplicateDirections() {
        assertTrue(CameraAlertRules.sameDirection(null, 90))
        assertTrue(CameraAlertRules.sameDirection(10, 340))
        assertFalse(CameraAlertRules.sameDirection(90, 270))
        assertEquals(25.0, CameraAlertRules.distanceMeters(lat, lon, north(15.0), east(20.0)), 0.5)
    }
}
