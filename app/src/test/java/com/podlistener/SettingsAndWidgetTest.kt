package com.podlistener

import com.podlistener.settings.AutoSleepMode
import com.podlistener.settings.SettingsValues
import com.podlistener.widget.PodListenerWidget
import com.podlistener.widget.WidgetShape
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalTime

class SettingsAndWidgetTest {

    @Test
    fun autoStartSleepTimerRespectsModeAndTimePeriod() {
        val off = SettingsValues(autoSleepMode = AutoSleepMode.OFF)
        assertFalse(off.shouldAutoStartSleepTimer(LocalTime.of(23, 0)))

        val always = SettingsValues(autoSleepMode = AutoSleepMode.ALWAYS)
        assertTrue(always.shouldAutoStartSleepTimer(LocalTime.of(12, 0)))

        val overnight = SettingsValues(
            autoSleepMode = AutoSleepMode.TIME_PERIOD,
            autoSleepStartHour = 22,
            autoSleepStartMinute = 30,
            autoSleepEndHour = 6,
            autoSleepEndMinute = 0,
        )
        assertFalse(overnight.shouldAutoStartSleepTimer(LocalTime.of(22, 29)))
        assertTrue(overnight.shouldAutoStartSleepTimer(LocalTime.of(22, 30)))
        assertTrue(overnight.shouldAutoStartSleepTimer(LocalTime.of(23, 45)))
        assertTrue(overnight.shouldAutoStartSleepTimer(LocalTime.of(2, 15)))
        assertTrue(overnight.shouldAutoStartSleepTimer(LocalTime.of(6, 0)))
        assertFalse(overnight.shouldAutoStartSleepTimer(LocalTime.of(6, 1)))

        val daytime = SettingsValues(
            autoSleepMode = AutoSleepMode.TIME_PERIOD,
            autoSleepStartHour = 13,
            autoSleepStartMinute = 0,
            autoSleepEndHour = 15,
            autoSleepEndMinute = 0,
        )
        assertFalse(daytime.shouldAutoStartSleepTimer(LocalTime.of(12, 59)))
        assertTrue(daytime.shouldAutoStartSleepTimer(LocalTime.of(14, 0)))
        assertFalse(daytime.shouldAutoStartSleepTimer(LocalTime.of(15, 1)))
    }

    @Test
    fun widgetReorganizesBySizeAndShape() {
        assertEquals(WidgetShape.BAR_4X1, PodListenerWidget.shapeForSize(280, 60))
        assertEquals(WidgetShape.BAR_4X1, PodListenerWidget.shapeForSize(0, 0))
        assertEquals(WidgetShape.EXPANDED_4X2, PodListenerWidget.shapeForSize(280, 130))
        assertEquals(WidgetShape.SQUARE_2X2, PodListenerWidget.shapeForSize(150, 130))
        assertEquals(WidgetShape.SQUARE_2X2, PodListenerWidget.shapeForSize(180, 90))
    }
}
