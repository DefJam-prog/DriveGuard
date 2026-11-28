package com.astrovno.driveguard
import android.Manifest
import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.*
import java.io.File
class TripJourneyTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    @Test fun demoTripCanBeStartedStoppedAndReviewed() {
        kotlinx.coroutines.runBlocking { val prefs = com.astrovno.driveguard.data.SettingsRepository(ui.activity.applicationContext); prefs.set("unit", "KMH"); prefs.set("history", true); prefs.set("language", "ru") }
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        automation.grantRuntimePermission("com.astrovno.driveguard",Manifest.permission.ACCESS_FINE_LOCATION)
        automation.grantRuntimePermission("com.astrovno.driveguard",Manifest.permission.ACCESS_COARSE_LOCATION)
        if(android.os.Build.VERSION.SDK_INT >= 33) automation.grantRuntimePermission("com.astrovno.driveguard",Manifest.permission.POST_NOTIFICATIONS)
        ui.waitUntil(15000) { runCatching { ui.onAllNodesWithContentDescription("Настройки").fetchSemanticsNodes().isNotEmpty() }.getOrDefault(false) }
        ui.onNodeWithContentDescription("Настройки").performClick()
        ui.onNodeWithText("О приложении").performScrollTo().performClick()
        ui.onNodeWithText("Демонстрационная поездка").performScrollTo().performClick()
        ui.waitUntil(15000) { runCatching { ui.onAllNodesWithContentDescription("Завершить поездку").fetchSemanticsNodes().isNotEmpty() }.getOrDefault(false) }
        ui.onNodeWithText("87").assertExists()
        ui.onNodeWithText("ДЕМОРЕЖИМ · не дорожные данные").assertExists()
        val screenshot = File(ui.activity.getExternalFilesDir(null),"dashboard-demo.png")
        screenshot.outputStream().use { ui.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG,100,it) }
        ui.onNodeWithContentDescription("Завершить поездку").performClick()
        ui.onNodeWithText("Завершить",useUnmergedTree=true).performClick()
        ui.waitUntil(15000) { ui.onAllNodesWithContentDescription("Начать поездку").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithContentDescription("Меню").performClick()
        ui.onNodeWithText("История").performClick()
        ui.onNodeWithText("Демонстрационная поездка").assertExists().performClick()
        ui.onNodeWithText("Максимальная скорость").assertExists()
        ui.onNodeWithText("Удалить поездку").performScrollTo().performClick()
        ui.onNodeWithText("Удалить",useUnmergedTree=true).performClick()
        ui.waitUntil(10000) { ui.onAllNodesWithText("Пока нет поездок").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("Пока нет поездок").assertExists()
    }
}
