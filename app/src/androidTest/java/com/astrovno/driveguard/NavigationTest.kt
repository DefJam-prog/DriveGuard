package com.astrovno.driveguard
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
@RunWith(AndroidJUnit4::class)
class NavigationTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    @Before fun ready() {
        kotlinx.coroutines.runBlocking { val prefs = com.astrovno.driveguard.data.SettingsRepository(ui.activity.applicationContext); prefs.set("unit", "KMH"); prefs.set("sound", true); prefs.set("language", "ru"); prefs.set("mapConsent", false) }
        ui.waitUntil(15000) { runCatching { ui.onAllNodesWithContentDescription("Начать поездку").fetchSemanticsNodes().isNotEmpty() }.getOrDefault(false) }
    }
    @Test fun mainMapHistoryAndSettings() {
        ui.onNodeWithContentDescription("Начать поездку").assertExists()
        ui.onNodeWithContentDescription("Открыть карту").performClick()
        ui.onNodeWithText("Разрешить загрузку карты").assertExists()
        ui.onNodeWithText("История").performClick()
        ui.onNodeWithText("Пока нет поездок").assertExists()
        ui.onNodeWithContentDescription("Настройки").performClick()
        ui.onNodeWithText("Профиль транспорта").performClick()
        ui.onNodeWithText("Единицы скорости").performClick()
        ui.onNodeWithText("миль/ч").performClick()
        ui.waitUntil(10000) { ui.onAllNodesWithText("миль/ч").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("миль/ч").assertExists()
        ui.onNodeWithText("Единицы скорости").performClick()
        ui.onNodeWithText("км/ч").performClick()
    }
    @Test fun soundToggleHasAccessibleState() {
        val enabled=ui.onAllNodesWithContentDescription("Выключить звук").fetchSemanticsNodes().isNotEmpty()
        ui.onNodeWithContentDescription(if(enabled) "Выключить звук" else "Включить звук").performClick()
        ui.waitUntil(10000) { ui.onAllNodesWithContentDescription(if(enabled) "Включить звук" else "Выключить звук").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithContentDescription(if(enabled) "Включить звук" else "Выключить звук").assertExists().performClick()
    }
}
