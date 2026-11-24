package com.podlistener

import com.podlistener.data.db.FeedWithCounts
import com.podlistener.refresh.RefreshWorker
import com.podlistener.settings.SubscriptionSort
import com.podlistener.ui.subscriptions.sortFeeds
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Duration
import java.time.LocalDateTime

class TodoFeaturesUnitTest {

    @Test
    fun dailyRefreshDelayIsLaterTodayOrTomorrow() {
        val now = LocalDateTime.of(2026, 11, 23, 8, 0)
        assertEquals(Duration.ofMinutes(90), RefreshWorker.delayUntil(9 * 60 + 30, now))
        assertEquals(Duration.ofHours(23), RefreshWorker.delayUntil(7 * 60, now))
        // Exactly now (a run that fires on time) books tomorrow, not now again.
        assertEquals(Duration.ofHours(24), RefreshWorker.delayUntil(8 * 60, now))
    }

    @Test
    fun severalDailyRefreshTimesBookTheSoonest() {
        val now = LocalDateTime.of(2026, 11, 23, 8, 0)
        val times = listOf(7 * 60, 12 * 60, 19 * 60)
        assertEquals(Duration.ofHours(4), RefreshWorker.delayUntilNext(times, now))
        // After the last time of the day: tomorrow's first.
        assertEquals(Duration.ofHours(12), RefreshWorker.delayUntilNext(times, LocalDateTime.of(2026, 11, 23, 19, 0)))
        assertEquals(listOf(60, 600), com.podlistener.settings.AppSettings.cleanDailyTimes(listOf(600, 60, 600, -1, 1440)))
    }

    private fun feed(id: Long, title: String, latest: Long?) =
        FeedWithCounts(id, title, null, unplayedCount = 0, newCount = 0, latestEpisodeAt = latest)

    @Test
    fun recentUpdateSortPutsNewestFirstAndUndatedLast() {
        val byTitle = listOf(feed(1, "Alpha", 100), feed(2, "Beta", null), feed(3, "Gamma", 300), feed(4, "Delta", 100))
        assertEquals(listOf(1L, 2L, 3L, 4L), sortFeeds(byTitle, SubscriptionSort.TITLE).map { it.id })
        // Ties keep title order (stable sort).
        assertEquals(listOf(3L, 1L, 4L, 2L), sortFeeds(byTitle, SubscriptionSort.RECENT_UPDATE).map { it.id })
    }

    @Test
    fun twentySecondSkipsAreOfferedWithNumberedIcons() {
        assertEquals(true, 20 in com.podlistener.settings.AppSettings.SKIP_CHOICES)
        assertEquals(R.drawable.ic_skip_forward_20, com.podlistener.playback.PlaybackService.customSkipIconRes(20, forward = true))
        assertEquals(R.drawable.ic_skip_back_20, com.podlistener.playback.PlaybackService.customSkipIconRes(20, forward = false))
    }
}
