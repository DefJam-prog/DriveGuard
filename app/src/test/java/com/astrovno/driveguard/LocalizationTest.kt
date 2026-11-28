package com.astrovno.driveguard
import com.astrovno.driveguard.core.L10n
import com.astrovno.driveguard.domain.*
import org.junit.*
import org.junit.Assert.*
class LocalizationTest {
    @After fun reset() { L10n.language = "ru" }
    @Test fun changingLanguageUpdatesUnitsAndPlaceholders() {
        L10n.language = "ru"
        assertEquals("км/ч",SpeedUnit.KMH.label)
        L10n.language = "en"
        assertEquals("km/h",SpeedUnit.KMH.label)
        assertEquals("mph",SpeedUnit.MPH.label)
        assertEquals("in 750 m",L10n.text("через {0}", Format.distance(750.0)))
        assertEquals("1.2 km",Format.distance(1200.0))
        assertEquals("Speed limit 100 km/h",L10n.text("Ограничение {0} {1}",100,SpeedUnit.KMH.label))
        L10n.language = "ru"
        assertEquals("Ограничение 100 км/ч",L10n.text("Ограничение {0} {1}",100,SpeedUnit.KMH.label))
    }
    @Test fun translationDoesNotTreatUserArgumentsAsPatterns() {
        L10n.language="en"
        assertEquals("in {1}",L10n.text("через {0}","{1}"))
    }
}
