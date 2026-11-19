package com.podlistener

import com.podlistener.data.db.AppDatabase
import com.podlistener.data.db.DownloadState
import com.podlistener.data.db.EpisodeState
import com.podlistener.data.db.QueueEntity
import com.podlistener.settings.AppSettings
import com.podlistener.settings.AutoSleepMode
import com.podlistener.settings.OrderedControlSlot
import com.podlistener.settings.PlayerControlButton
import com.podlistener.settings.SettingsValues
import com.podlistener.settings.SwipeAction
import com.podlistener.settings.SwipeConfig
import com.podlistener.settings.orderedControlSlots
import com.podlistener.ui.common.queueNameFor
import com.podlistener.ui.common.swipeSides
import com.podlistener.widget.PodListenerWidget
import com.podlistener.widget.WidgetShape
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
    fun widgetReorganizesBySizeAndDisallowsTwoByOne() {
        assertEquals(WidgetShape.BAR_4X1, PodListenerWidget.shapeForBarSize(280, 60))
        assertEquals(WidgetShape.BAR_4X1, PodListenerWidget.shapeForBarSize(0, 0))
        assertEquals(WidgetShape.BAR_4X1, PodListenerWidget.shapeForBarSize(150, 60))
        assertEquals(WidgetShape.EXPANDED_4X2, PodListenerWidget.shapeForBarSize(280, 130))

        assertEquals(WidgetShape.SQUARE_2X2, PodListenerWidget.shapeForSquareSize(150, 130))
        assertEquals(WidgetShape.SQUARE_2X2, PodListenerWidget.shapeForSquareSize(180, 60))
        assertEquals(WidgetShape.EXPANDED_4X2, PodListenerWidget.shapeForSquareSize(280, 130))
    }

    @Test
    fun orderedControlSlotsFollowFixedLeftToRightOrder() {
        assertEquals(listOf(OrderedControlSlot.PLAY_PAUSE), orderedControlSlots(emptySet()))

        assertEquals(
            listOf(
                OrderedControlSlot.SLEEP_TIMER,
                OrderedControlSlot.SPEED,
                OrderedControlSlot.REWIND,
                OrderedControlSlot.PLAY_PAUSE,
                OrderedControlSlot.FAST_FORWARD,
                OrderedControlSlot.SKIP_EPISODE,
            ),
            orderedControlSlots(PlayerControlButton.entries.toSet()),
        )

        assertEquals(
            listOf(
                OrderedControlSlot.SLEEP_TIMER,
                OrderedControlSlot.PLAY_PAUSE,
                OrderedControlSlot.SKIP_EPISODE,
            ),
            orderedControlSlots(setOf(PlayerControlButton.SKIP_EPISODE, PlayerControlButton.SLEEP_TIMER)),
        )
    }

    @Test
    fun customSpeedSanitizesAndParsesOneDecimalPlace() {
        assertEquals("1.3", AppSettings.sanitizeSpeedInput("1.35"))
        assertEquals("1.2", AppSettings.sanitizeSpeedInput("1a.2b3"))
        assertEquals("12.4", AppSettings.sanitizeSpeedInput("123.45"))
        assertEquals(".8", AppSettings.sanitizeSpeedInput(".85"))

        assertEquals(1.3f, AppSettings.parseCustomSpeed("1.3"))
        assertEquals(2.0f, AppSettings.parseCustomSpeed("2"))
        assertEquals(0.8f, AppSettings.parseCustomSpeed(".8"))
        assertEquals(5.0f, AppSettings.parseCustomSpeed("5.0"))

        assertNull(AppSettings.parseCustomSpeed("1.25"))
        assertNull(AppSettings.parseCustomSpeed("0.3"))
        assertNull(AppSettings.parseCustomSpeed("6.0"))
        assertNull(AppSettings.parseCustomSpeed("."))
        assertNull(AppSettings.parseCustomSpeed("1."))
        assertNull(AppSettings.parseCustomSpeed(""))
    }

    @Test
    fun swipeSidesIncludeTargetQueueNameWithFallbacks() {
        val queues = listOf(
            QueueEntity(id = AppDatabase.DEFAULT_QUEUE_ID, name = "Up next"),
            QueueEntity(id = 42L, name = "Commute"),
        )
        val (rightDefault, leftCustom) = swipeSides(
            config = SwipeConfig(
                right = SwipeAction.ADD_TO_QUEUE,
                left = SwipeAction.ADD_TO_QUEUE,
                rightQueueId = AppDatabase.DEFAULT_QUEUE_ID,
                leftQueueId = 42L,
            ),
            state = EpisodeState.NEW,
            downloadState = DownloadState.NONE,
            queues = queues,
            removesRow = { true },
            handle = { _, _ -> },
        )
        assertEquals("Add to Up next", rightDefault?.label)
        assertEquals("Add to Commute", leftCustom?.label)

        val renamedQueues = listOf(
            QueueEntity(id = AppDatabase.DEFAULT_QUEUE_ID, name = "Morning"),
        )
        assertEquals("Morning", queueNameFor(renamedQueues, AppDatabase.DEFAULT_QUEUE_ID))
        assertEquals("Morning", queueNameFor(renamedQueues, 999L))
        assertEquals(AppDatabase.DEFAULT_QUEUE_NAME, queueNameFor(emptyList(), 999L))
    }
}
