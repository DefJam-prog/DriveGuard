package com.astrovno.driveguard.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TrafficJamsTest {
    private fun warning(id: String, meters: Double) = TrafficWarning(id, 52.52, 13.405, 90, meters, 7, 20, 2)

    @Test fun osmLimitWinsOverCameraLimit() {
        val cams = listOf(TrafficRules.CameraLimit(52.5201, 13.405, 90, 70))
        assertEquals(50, TrafficRules.limitFor(50, 52.52, 13.405, 90f, cams))
        assertEquals(70, TrafficRules.limitFor(null, 52.52, 13.405, 90f, cams))
    }

    @Test fun cameraLimitNeedsSameDirectionAndProximity() {
        val oncoming = listOf(TrafficRules.CameraLimit(52.5201, 13.405, 270, 70))
        assertNull(TrafficRules.limitFor(null, 52.52, 13.405, 90f, oncoming))
        val far = listOf(TrafficRules.CameraLimit(52.53, 13.405, 90, 70)) // ~1.1 km
        assertNull(TrafficRules.limitFor(null, 52.52, 13.405, 90f, far))
        val bothWays = listOf(TrafficRules.CameraLimit(52.5201, 13.405, null, 30))
        assertEquals(30, TrafficRules.limitFor(null, 52.52, 13.405, null, bothWays))
    }

    @Test fun headingIsKeptWhileStoppedInAQueue() {
        val s = TrafficSampler()
        assertNull(s.heading(0f, null, 0))
        assertEquals(92, s.heading(40f, 92f, 1_000))
        assertEquals("unreliable bearing when stopped is ignored", 92, s.heading(0f, 250f, 60_000))
        assertNull(s.heading(0f, null, 1_000 + TrafficRules.HEADING_MAX_AGE_MS + 1))
    }

    @Test fun samplesEvery15sAndStopsWhenParked() {
        val s = TrafficSampler()
        assertTrue(s.due(52.52, 13.405, 50f, 0))
        assertFalse(s.due(52.52, 13.406, 50f, 10_000))
        assertTrue(s.due(52.52, 13.407, 50f, 15_000))
        // Standing at a traffic light: still sent.
        var t = 30_000L
        assertTrue(s.due(52.52, 13.408, 0f, t))
        // Parked for more than 10 minutes: silent.
        t += TrafficRules.STATIONARY_STOP_MS + 1
        assertFalse(s.due(52.52, 13.408, 0f, t))
        // Driving again: sends at once.
        assertTrue(s.due(52.521, 13.408, 30f, t + 1_000))
    }

    @Test fun announcesJamOnceAndAllClearWhenEveryJamIsGone() {
        val t = TrafficJamTracker()
        assertEquals(TrafficJamTracker.Announcement.JAM_AHEAD, t.apply(listOf(warning("a", 800.0)), emptyList(), 0))
        // The next segment of the same queue does not beep again.
        assertEquals(TrafficJamTracker.Announcement.NONE, t.apply(listOf(warning("a", 600.0), warning("b", 750.0)), emptyList(), 15_000))
        assertEquals("a", t.current?.id)
        // One segment cleared, the other still jammed: no all clear yet.
        assertEquals(TrafficJamTracker.Announcement.NONE, t.apply(listOf(warning("b", 500.0)), listOf("a"), 30_000))
        assertEquals(TrafficJamTracker.Announcement.ALL_CLEAR, t.apply(emptyList(), listOf("b"), 45_000))
        assertNull(t.current)
        assertTrue(t.showAllClear(50_000))
        assertFalse(t.showAllClear(45_000 + TrafficRules.ALL_CLEAR_SHOW_MS))
    }

    @Test fun clearOfAJamNeverWarnedAboutIsIgnored() {
        val t = TrafficJamTracker()
        assertEquals(TrafficJamTracker.Announcement.NONE, t.apply(emptyList(), listOf("x"), 0))
        assertFalse(t.showAllClear(1))
    }

}
