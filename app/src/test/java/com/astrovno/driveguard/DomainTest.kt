package com.astrovno.driveguard
import com.astrovno.driveguard.domain.*
import org.junit.Assert.*
import org.junit.Test
class DomainTest {
    @Test fun speedUnitsAndUnknown() {
        assertEquals("87", Format.speed(87f/3.6f, SpeedUnit.KMH))
        assertEquals("60", Format.speed(26.8224f, SpeedUnit.MPH))
        assertEquals("—", Format.speed(null, SpeedUnit.KMH))
        assertEquals("—", Format.speed(Float.NaN, SpeedUnit.KMH))
        assertEquals("—", Format.speed(-1f, SpeedUnit.KMH))
        assertEquals("0", Format.speed(0f, SpeedUnit.KMH))
        assertEquals("999", Format.speed(1000f, SpeedUnit.KMH))
    }
    @Test fun distancesAndDurations() {
        assertEquals("750 м",Format.distance(750.0)); assertEquals("1,2 км",Format.distance(1200.0))
        assertEquals("1,0 мили",Format.distance(1609.344,SpeedUnit.MPH)); assertEquals("00:18:27",Format.duration(1107))
        assertEquals("27:00:00",Format.duration(97200)); assertEquals("00:00:00",Format.duration(-20))
    }
    @Test fun cameraPolicyCannotBeBypassed() {
        val camera = RoadEventUiModel("camera", EventType.CAMERA, "Камера", 50.0,"unknown",0)
        assertFalse(AlertPolicy.allowed(camera,SettingsUiState()))
        assertFalse(AlertPolicy.allowed(camera.copy(demo = true),SettingsUiState()))
        assertTrue(AlertPolicy.allowed(camera.copy(type = EventType.HAZARD),SettingsUiState()))
        assertFalse(AlertPolicy.allowed(camera.copy(type = EventType.HAZARD),SettingsUiState(hazards = false)))
        assertFalse(AlertPolicy.allowed(camera.copy(type = EventType.ROADWORK),SettingsUiState(events = false)))
    }
    @Test fun staleAndInaccurateFixesRejected() {
        val fix = Fix(52.0,13.0,10f,3f,0f,20_000_000_000,0)
        assertTrue(TrackingRules.reliable(fix,21_000_000_000))
        assertFalse(TrackingRules.reliable(fix,31_000_000_000))
        assertFalse(TrackingRules.reliable(fix.copy(accuracy = 100f),21_000_000_000))
        assertFalse(TrackingRules.reliable(fix,19_000_000_000))
    }
    @Test fun jumpsAndLongGpsGapsDoNotAddMileage() {
        assertTrue(TrackingRules.acceptSegment(24f,1f,3f))
        assertFalse(TrackingRules.acceptSegment(2400f,1f,3f))
        assertFalse(TrackingRules.acceptSegment(20f,60f,3f))
        assertFalse(TrackingRules.acceptSegment(1f,1f,3f))
    }
    @Test fun privacyAndProductionDefaults() {
        assertFalse(SettingsUiState().track); assertFalse(SettingsUiState().overlayAuto)
        assertFalse(SettingsUiState().mapConsent); assertNull(TripDashboardUiState().event)
        assertNull(TripDashboardUiState().limitKmh); assertNull(TripDashboardUiState().speedMps)
        assertFalse(TripDashboardUiState().demo)
    }
}
