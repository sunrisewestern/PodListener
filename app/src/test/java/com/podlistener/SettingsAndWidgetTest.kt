package com.podlistener

import com.podlistener.data.db.AppDatabase
import com.podlistener.data.db.DownloadState
import com.podlistener.data.db.EpisodeState
import com.podlistener.data.db.QueueEntity
import com.podlistener.settings.AppSettings
import com.podlistener.settings.AutoSleepMode
import com.podlistener.settings.QueueLocation
import com.podlistener.settings.ThemeMode
import com.podlistener.settings.SubscriptionSort
import com.podlistener.settings.OrderedControlSlot
import com.podlistener.settings.PlayerControlButton
import com.podlistener.settings.SettingsValues
import com.podlistener.settings.SwipeAction
import com.podlistener.settings.SwipeConfig
import com.podlistener.settings.SwipeScreen
import com.podlistener.settings.remapQueues
import com.podlistener.settings.targetQueueIds
import com.podlistener.settings.CarLayout
import com.podlistener.settings.NotificationLayout
import com.podlistener.settings.carLayout
import com.podlistener.settings.notificationControlOrder
import com.podlistener.settings.notificationLayout
import com.podlistener.settings.orderedControlSlots
import com.podlistener.ui.common.queueNameFor
import com.podlistener.ui.common.swipeSides
import com.podlistener.widget.PodListenerExpandedWidget
import com.podlistener.widget.PodListenerSquareWidget
import com.podlistener.widget.PodListenerWidget
import com.podlistener.widget.WidgetPrefs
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
    fun widgetShapesDefaultsAndLimitsMatchProviders() {
        assertEquals(WidgetShape.BAR_4X1, PodListenerWidget.shapeForBarSize(280, 60))
        assertEquals(WidgetShape.BAR_4X1, PodListenerWidget.shapeForBarSize(0, 0))
        assertEquals(WidgetShape.BAR_4X1, PodListenerWidget.shapeForBarSize(150, 60))
        assertEquals(WidgetShape.EXPANDED_4X2, PodListenerWidget.shapeForBarSize(280, 130))

        assertEquals(WidgetShape.EXPANDED_4X2, PodListenerWidget.shapeForExpandedSize(280, 130))
        assertEquals(WidgetShape.EXPANDED_4X2, PodListenerWidget.shapeForExpandedSize(0, 0))

        assertEquals(WidgetShape.SQUARE_2X2, PodListenerWidget.shapeForSquareSize(150, 130))
        assertEquals(WidgetShape.SQUARE_2X2, PodListenerWidget.shapeForSquareSize(180, 60))
        assertEquals(WidgetShape.EXPANDED_4X2, PodListenerWidget.shapeForSquareSize(280, 130))

        assertEquals(WidgetShape.BAR_4X1, PodListenerWidget.defaultShapeForProvider(PodListenerWidget::class.java.name))
        assertEquals(WidgetShape.EXPANDED_4X2, PodListenerWidget.defaultShapeForProvider(PodListenerExpandedWidget::class.java.name))
        assertEquals(WidgetShape.SQUARE_2X2, PodListenerWidget.defaultShapeForProvider(PodListenerSquareWidget::class.java.name))

        assertEquals(
            setOf(PlayerControlButton.REWIND, PlayerControlButton.FAST_FORWARD),
            WidgetPrefs.defaultButtonsFor(WidgetShape.BAR_4X1),
        )
        assertEquals(
            setOf(
                PlayerControlButton.SLEEP_TIMER,
                PlayerControlButton.METRONOME,
                PlayerControlButton.REWIND,
                PlayerControlButton.FAST_FORWARD,
                PlayerControlButton.SKIP_EPISODE,
            ),
            WidgetPrefs.defaultButtonsFor(WidgetShape.EXPANDED_4X2),
        )
        assertEquals(
            setOf(
                PlayerControlButton.REWIND,
                PlayerControlButton.FAST_FORWARD,
                PlayerControlButton.SKIP_EPISODE,
                PlayerControlButton.METRONOME,
            ),
            WidgetPrefs.defaultButtonsFor(WidgetShape.SQUARE_2X2),
        )
        assertEquals(2, WidgetPrefs.maxExtraButtonsFor(WidgetShape.BAR_4X1))
        assertNull(WidgetPrefs.maxExtraButtonsFor(WidgetShape.EXPANDED_4X2))
        assertNull(WidgetPrefs.maxExtraButtonsFor(WidgetShape.SQUARE_2X2))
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
    fun notificationLayoutKeepsRewindAndFastForwardBesidePlay() {
        val R = PlayerControlButton.REWIND
        val F = PlayerControlButton.FAST_FORWARD
        val K = PlayerControlButton.SKIP_EPISODE
        val P = PlayerControlButton.SPEED
        val S = PlayerControlButton.SLEEP_TIMER
        assertEquals(NotificationLayout(), notificationLayout(emptySet()))
        val M = PlayerControlButton.METRONOME
        // Defaults: the metronome takes far left; rewind and fast-forward stay beside play.
        assertEquals(NotificationLayout(farLeft = M, left = R, right = F), notificationLayout(AppSettings.DEFAULT_NOTIFICATION_CONTROL_BUTTONS))
        assertEquals(NotificationLayout(farLeft = M, left = R, right = F, farRight = K), notificationLayout(setOf(R, F, K, M)))
        // After the sleep timer, the metronome comes before speed.
        assertEquals(NotificationLayout(farLeft = S, left = R, right = F, farRight = M), notificationLayout(setOf(R, F, S, M, P)))
        // Rewind, fast-forward, skip: rewind and fast-forward stay beside play (Samsung's lock-screen
        // pill shows only those), so an app-icon placeholder fills far left and skip goes far right.
        assertEquals(NotificationLayout(left = R, right = F, farRight = K, placeholderFarLeft = true), notificationLayout(setOf(R, F, K)))
        // With an extra, it fills far left and rewind stays next to play.
        assertEquals(NotificationLayout(farLeft = S, left = R, right = F, farRight = K), notificationLayout(setOf(R, F, K, S)))
        assertEquals(NotificationLayout(farLeft = S, left = R, right = F, farRight = K), notificationLayout(PlayerControlButton.entries.toSet()))
        // No fast-forward: skip goes right of play, and nothing further right.
        assertEquals(NotificationLayout(left = R, right = K), notificationLayout(setOf(R, K)))
        assertEquals(NotificationLayout(farLeft = P, left = R, right = K), notificationLayout(setOf(R, K, P)))
        assertEquals(NotificationLayout(left = F, right = K), notificationLayout(setOf(F, K)))
        assertEquals(NotificationLayout(right = K), notificationLayout(setOf(K)))
        assertEquals(NotificationLayout(left = S, right = K), notificationLayout(setOf(S, K)))
        assertEquals(NotificationLayout(left = S, right = P), notificationLayout(setOf(S, P)))
        for (mask in 0 until (1 shl PlayerControlButton.entries.size)) {
            val set = PlayerControlButton.entries.filterIndexed { i, _ -> mask and (1 shl i) != 0 }.toSet()
            val l = notificationLayout(set)
            // Rewind always left of play, fast-forward always right of it.
            if (R in set) assertEquals(set.toString(), R, l.left)
            if (F in set && R in set) assertEquals(set.toString(), F, l.right)
            // Skip is always last.
            if (K in set) assertEquals(set.toString(), K, notificationControlOrder(set).last())
            if (l.farRight != null) assertTrue("far right without far left: $set", l.farLeft != null || l.placeholderFarLeft)
        }
    }

    @Test
    fun carLayoutPutsRewindBackForwardAheadAndSkipLast() {
        val R = PlayerControlButton.REWIND
        val F = PlayerControlButton.FAST_FORWARD
        val K = PlayerControlButton.SKIP_EPISODE
        val P = PlayerControlButton.SPEED
        val S = PlayerControlButton.SLEEP_TIMER
        assertEquals(CarLayout(), carLayout(emptySet()))
        // The reported case: on the car screen fast-forward showed left of rewind and skip took "next".
        assertEquals(CarLayout(back = R, forward = F, extras = listOf(K)), carLayout(setOf(R, F, K)))
        assertEquals(
            CarLayout(back = R, forward = F, extras = listOf(P, S, PlayerControlButton.METRONOME, K)),
            carLayout(PlayerControlButton.entries.toSet()),
        )
        // A missing rewind or fast-forward leaves its slot empty: skip never moves into "next".
        assertEquals(CarLayout(back = R, extras = listOf(K)), carLayout(setOf(R, K)))
        assertEquals(CarLayout(forward = F, extras = listOf(S)), carLayout(setOf(F, S)))
        for (mask in 0 until (1 shl PlayerControlButton.entries.size)) {
            val set = PlayerControlButton.entries.filterIndexed { i, _ -> mask and (1 shl i) != 0 }.toSet()
            val l = carLayout(set)
            assertTrue(set.toString(), l.forward != K && l.back != K)
            if (K in set) assertEquals(set.toString(), K, l.extras.last())
            assertEquals(set, (listOfNotNull(l.back, l.forward) + l.extras).toSet())
        }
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

    @Test
    fun swipeQueueTargetsAreListedAndRemapped() {
        val swipes = mapOf(
            SwipeScreen.INBOX to SwipeConfig(SwipeAction.ADD_TO_QUEUE, SwipeAction.REMOVE, rightQueueId = 7L),
            SwipeScreen.QUEUE to SwipeConfig(SwipeAction.NONE, SwipeAction.NONE),
        )
        assertEquals(setOf(7L, AppDatabase.DEFAULT_QUEUE_ID), swipes.targetQueueIds())
        val remapped = swipes.remapQueues { id -> if (id == 7L) 12L else id }
        assertEquals(12L, remapped.getValue(SwipeScreen.INBOX).rightQueueId)
        assertEquals(AppDatabase.DEFAULT_QUEUE_ID, remapped.getValue(SwipeScreen.INBOX).leftQueueId)
        assertEquals(SwipeAction.ADD_TO_QUEUE, remapped.getValue(SwipeScreen.INBOX).right)
        assertEquals(swipes.getValue(SwipeScreen.QUEUE), remapped.getValue(SwipeScreen.QUEUE))
    }

    @Test
    fun newSettingsDefaults() {
        val d = SettingsValues()
        assertEquals(ThemeMode.SYSTEM, d.themeMode)
        assertEquals(SubscriptionSort.TITLE, d.subscriptionSort)
        assertEquals(emptyList<Int>(), d.refreshDailyTimes)
        assertEquals(QueueLocation.AFTER_CURRENT, QueueLocation.parse(null))
        assertEquals(QueueLocation.BOTTOM, QueueLocation.parse("BOTTOM"))
        assertEquals(QueueLocation.AFTER_CURRENT, QueueLocation.parse("NONSENSE"))
    }
}
