package com.astrovno.driveguard

import android.Manifest
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModelProvider
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import com.astrovno.driveguard.core.L10n
import com.astrovno.driveguard.data.SettingsRepository
import com.astrovno.driveguard.domain.*
import com.astrovno.driveguard.service.TripTrackingService
import com.astrovno.driveguard.ui.DriveGuardViewModel
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import java.io.File

/** Integration checks run only on the dedicated QA emulator; no release test hooks. */
class IntegrationTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private lateinit var vm: DriveGuardViewModel
    private lateinit var prefs: SettingsRepository
    private fun shell(command: String): String = instrumentation.uiAutomation.executeShellCommand(command).use { fd -> android.os.ParcelFileDescriptor.AutoCloseInputStream(fd).bufferedReader().readText() }
    private fun save(name: String) {
        val bitmap = instrumentation.uiAutomation.takeScreenshot() ?: error("Screenshot unavailable")
        File(ui.activity.getExternalFilesDir(null), name).outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG,100,it) }
    }
    @Before fun prepare() {
        ui.activityRule.scenario.onActivity { vm = ViewModelProvider(it)[DriveGuardViewModel::class.java] }
        prefs = SettingsRepository(ui.activity.applicationContext)
        runBlocking { prefs.set("language","ru"); prefs.set("unit","KMH"); prefs.set("history",false); prefs.set("sound",false); prefs.set("overlayAuto",false) }
        shell("pm grant com.astrovno.driveguard android.permission.ACCESS_COARSE_LOCATION")
        shell("pm grant com.astrovno.driveguard android.permission.ACCESS_FINE_LOCATION")
        if(android.os.Build.VERSION.SDK_INT >= 33) shell("pm grant com.astrovno.driveguard android.permission.POST_NOTIFICATIONS")
        ui.waitUntil(15000) { vm.settings.value.unit == SpeedUnit.KMH && !vm.settings.value.history }
    }
    @After fun cleanup() {
        instrumentation.runOnMainSync { ui.activity.overlay.hide(); vm.session.stop() }
        ui.activity.stopService(Intent(ui.activity,TripTrackingService::class.java))
        runBlocking { prefs.set("language","ru"); prefs.set("history",true); prefs.set("sound",true); prefs.set("unit","KMH"); prefs.set("overlaySize","STANDARD") }
        shell("appops set com.astrovno.driveguard SYSTEM_ALERT_WINDOW default")
    }
    private fun startDemo() {
        ui.activityRule.scenario.onActivity { ContextCompat.startForegroundService(it, Intent(it,TripTrackingService::class.java).putExtra("demo",true)) }
        ui.waitUntil(20000) { vm.trip.value.active }
    }
    @Test fun languageChangeAndActivityRecreationPreserveTrip() {
        startDemo()
        val startedAt = vm.trip.value.startedAt
        runBlocking { prefs.set("language","en") }
        ui.waitUntil(15000) { L10n.language == "en" }
        ui.onNodeWithContentDescription("Finish trip").assertExists()
        ui.onNodeWithText("DEMO MODE · not live road data").assertExists()
        save("dashboard-english.png")
        ui.activityRule.scenario.recreate()
        ui.waitUntil(15000) { ui.onAllNodesWithContentDescription("Finish trip").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(startedAt,vm.trip.value.startedAt)
        assertTrue(vm.trip.value.active)
        runBlocking { prefs.set("language","ru") }
        ui.waitUntil(10000) { L10n.language == "ru" }
        ui.onNodeWithContentDescription("Завершить поездку").assertExists()
        save("dashboard-russian.png")
    }
    @Test fun overlaySizesPermissionAndStopLifecycle() {
        startDemo()
        shell("appops set com.astrovno.driveguard SYSTEM_ALERT_WINDOW allow")
        ui.waitUntil(5000) { ui.activity.overlay.allowed() }
        instrumentation.runOnMainSync { ui.activity.overlay.show(vm.trip.value,vm.settings.value) }
        ui.waitUntil(5000) { ui.activity.overlay.visible.value }
        for(size in OverlaySize.entries) {
            runBlocking { prefs.set("overlaySize",size.name) }
            ui.waitUntil(5000) { vm.settings.value.overlaySize == size }
            instrumentation.waitForIdleSync()
            save("overlay-${size.name.lowercase()}.png")
            assertTrue(shell("dumpsys window windows").contains("DriveGuard overlay"))
        }
        shell("input keyevent KEYCODE_HOME")
        ui.waitUntil(5000) { ui.activity.overlay.visible.value }
        save("overlay-over-home.png")
        shell("appops set com.astrovno.driveguard SYSTEM_ALERT_WINDOW ignore")
        ui.waitUntil(10000) { !ui.activity.overlay.visible.value }
        assertTrue(vm.trip.value.active)
        shell("appops set com.astrovno.driveguard SYSTEM_ALERT_WINDOW allow")
        instrumentation.runOnMainSync { ui.activity.overlay.show(vm.trip.value,vm.settings.value); vm.session.stop() }
        ui.waitUntil(10000) { !vm.trip.value.active }
        // Service must close the overlay when the shared trip becomes inactive.
        ui.waitUntil(10000) { !ui.activity.overlay.visible.value }
    }
    @Test fun landscapeKeepsControlsReachable() {
        startDemo()
        ui.activityRule.scenario.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
        ui.waitUntil(15000) { ui.activity.resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE }
        ui.onNodeWithContentDescription("Завершить поездку").assertIsDisplayed()
        ui.onNodeWithContentDescription("Открыть карту").assertIsDisplayed()
        save("dashboard-landscape.png")
        ui.activityRule.scenario.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED }
    }
    @Test fun systemGpsUpdatesSpeedAndExpiresStaleFixes() {
        val manager = ui.activity.getSystemService(android.location.LocationManager::class.java)
        val provider = android.location.LocationManager.GPS_PROVIDER
        shell("appops set com.astrovno.driveguard android:mock_location allow")
        try {
            @Suppress("DEPRECATION")
            manager.addTestProvider(provider,false,true,false,false,true,true,true,android.location.Criteria.POWER_LOW,android.location.Criteria.ACCURACY_FINE)
            manager.setTestProviderEnabled(provider,true)
            ui.activityRule.scenario.onActivity { ContextCompat.startForegroundService(it,Intent(it,TripTrackingService::class.java)) }
            ui.waitUntil(20000) { vm.trip.value.active }
            fun fix(longitude: Double) {
                manager.setTestProviderLocation(provider,android.location.Location(provider).apply {
                    latitude = 52.5; this.longitude = longitude; accuracy = 3f; speed = 20f; bearing = 90f
                    speedAccuracyMetersPerSecond = 1f
                    elapsedRealtimeNanos = android.os.SystemClock.elapsedRealtimeNanos(); time = System.currentTimeMillis()
                })
            }
            fix(13.4)
            ui.waitUntil(10000) { vm.trip.value.speedMps == 20f }
            ui.onNodeWithText("72").assertExists()
            val tick = vm.trip.value.elapsedSeconds
            ui.waitUntil(5000) { vm.trip.value.elapsedSeconds >= tick + 2 }
            fix(13.4005)
            ui.waitUntil(10000) { vm.trip.value.distanceMeters > 0 }
            assertFalse(vm.trip.value.demo)
            assertNull(vm.trip.value.limitKmh)
            save("gps-live-provider.png")
            ui.waitUntil(15000) { vm.trip.value.quality.stale && vm.trip.value.speedMps == null }
            manager.setTestProviderEnabled(provider,false)
            ui.waitUntil(5000) { vm.trip.value.quality.status == GpsStatus.DISABLED }
            save("gps-disabled.png")
        } finally {
            runCatching { manager.removeTestProvider(provider) }
            shell("appops set com.astrovno.driveguard android:mock_location default")
        }
    }

}
