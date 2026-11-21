package com.podlistener.ui.podcast

import com.podlistener.data.db.DownloadState
import com.podlistener.data.db.EpisodeEntity
import com.podlistener.data.db.EpisodeState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EpisodeFilterSortTest {

    private fun ep(
        id: Long,
        title: String,
        pubDate: Long? = id * 1_000L,
        duration: Long = 60_000L,
        state: EpisodeState = EpisodeState.UNPLAYED,
        position: Long = 0L,
        downloadState: DownloadState = DownloadState.NONE,
    ) = EpisodeEntity(
        id = id,
        feedId = 1L,
        guid = "g$id",
        title = title,
        pubDate = pubDate,
        duration = duration,
        mediaUrl = "https://example.com/$id.mp3",
        state = state,
        position = position,
        downloadState = downloadState,
    )

    private val sample = listOf(
        ep(1, "zeta", pubDate = 1_000L, duration = 300_000L, state = EpisodeState.PLAYED),
        ep(2, "Alpha", pubDate = 3_000L, duration = 0L, state = EpisodeState.NEW, downloadState = DownloadState.DOWNLOADED),
        ep(3, "beta", pubDate = 2_000L, duration = 120_000L, state = EpisodeState.UNPLAYED, position = 45_000L),
        ep(4, "Gamma", pubDate = null, duration = 600_000L, state = EpisodeState.UNPLAYED, downloadState = DownloadState.DOWNLOADED),
    )

    @Test
    fun sortOrdersHandleNullDatesUnknownDurationsAndCaseInsensitiveTitles() {
        assertEquals(
            listOf(2L, 3L, 1L, 4L),
            filterAndSortEpisodes(sample, emptySet(), EpisodeFilter(), EpisodeSort.DATE_DESC).map { it.id },
        )
        assertEquals(
            listOf(1L, 3L, 2L, 4L),
            filterAndSortEpisodes(sample, emptySet(), EpisodeFilter(), EpisodeSort.DATE_ASC).map { it.id },
        )
        // Unknown duration (0L) always sorts last for both shortest and longest.
        assertEquals(
            listOf(3L, 1L, 4L, 2L),
            filterAndSortEpisodes(sample, emptySet(), EpisodeFilter(), EpisodeSort.DURATION_ASC).map { it.id },
        )
        assertEquals(
            listOf(4L, 1L, 3L, 2L),
            filterAndSortEpisodes(sample, emptySet(), EpisodeFilter(), EpisodeSort.DURATION_DESC).map { it.id },
        )
        assertEquals(
            listOf(2L, 3L, 4L, 1L),
            filterAndSortEpisodes(sample, emptySet(), EpisodeFilter(), EpisodeSort.TITLE_ASC).map { it.id },
        )
        assertEquals(
            listOf(1L, 4L, 3L, 2L),
            filterAndSortEpisodes(sample, emptySet(), EpisodeFilter(), EpisodeSort.TITLE_DESC).map { it.id },
        )
    }

    @Test
    fun filtersIndividuallyAndCombined() {
        val queued = setOf(2L, 3L)

        assertEquals(
            listOf(2L, 3L, 4L),
            filterAndSortEpisodes(sample, queued, EpisodeFilter(played = PlayedFilter.UNPLAYED), EpisodeSort.DATE_DESC).map { it.id },
        )
        assertEquals(
            listOf(3L),
            filterAndSortEpisodes(sample, queued, EpisodeFilter(played = PlayedFilter.IN_PROGRESS), EpisodeSort.DATE_DESC).map { it.id },
        )
        assertEquals(
            listOf(1L),
            filterAndSortEpisodes(sample, queued, EpisodeFilter(played = PlayedFilter.PLAYED), EpisodeSort.DATE_DESC).map { it.id },
        )
        assertEquals(
            listOf(2L, 4L),
            filterAndSortEpisodes(sample, queued, EpisodeFilter(downloadedOnly = true), EpisodeSort.DATE_DESC).map { it.id },
        )
        assertEquals(
            listOf(2L, 3L),
            filterAndSortEpisodes(sample, queued, EpisodeFilter(queuedOnly = true), EpisodeSort.DATE_DESC).map { it.id },
        )
        assertEquals(
            listOf(2L),
            filterAndSortEpisodes(
                sample,
                queued,
                EpisodeFilter(played = PlayedFilter.UNPLAYED, downloadedOnly = true, queuedOnly = true),
                EpisodeSort.DATE_DESC,
            ).map { it.id },
        )
    }

    @Test
    fun filterEncodeAndDecodeRoundTripsAndIgnoresUnknownTokens() {
        val empty = EpisodeFilter()
        assertFalse(empty.isActive)
        assertEquals("", empty.encode())
        assertEquals(empty, EpisodeFilter.decode(null))
        assertEquals(empty, EpisodeFilter.decode(""))
        assertEquals(empty, EpisodeFilter.decode("played:BOGUS,unknown_token"))

        val combo = EpisodeFilter(played = PlayedFilter.IN_PROGRESS, downloadedOnly = true, queuedOnly = true)
        assertTrue(combo.isActive)
        val encoded = combo.encode()
        assertEquals(combo, EpisodeFilter.decode(encoded))
        assertEquals(combo, EpisodeFilter.decode(" $encoded , extra "))
    }

    @Test
    fun sortFromNameFallsBackToDateDesc() {
        EpisodeSort.entries.forEach { assertEquals(it, EpisodeSort.fromName(it.name)) }
        assertEquals(EpisodeSort.DATE_DESC, EpisodeSort.fromName(null))
        assertEquals(EpisodeSort.DATE_DESC, EpisodeSort.fromName("NO_SUCH_SORT"))
    }
}
