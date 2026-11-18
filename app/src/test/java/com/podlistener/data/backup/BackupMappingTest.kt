package com.podlistener.data.backup

import com.podlistener.data.db.EpisodeEntity
import com.podlistener.data.db.EpisodeState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BackupMappingTest {
    @Test
    fun parsesTagsDroppingTheRootMarker() {
        assertEquals(emptyList<String>(), BackupMapping.parseAntennaPodTags("#root"))
        assertEquals(listOf("bili"), BackupMapping.parseAntennaPodTags("#root\u001ebili"))
        assertEquals(listOf("rsshub"), BackupMapping.parseAntennaPodTags("rsshub\u001e#root"))
        assertEquals(listOf("粤语", "eng"), BackupMapping.parseAntennaPodTags(" 粤语 \u001eeng\u001e\u001eeng"))
        assertEquals(emptyList<String>(), BackupMapping.parseAntennaPodTags(null))
    }

    @Test
    fun roundsSpeedsAndTreatsNegativeAsGlobal() {
        assertNull(BackupMapping.speed(-1.0))
        assertNull(BackupMapping.speed(null))
        assertEquals(1.2f, BackupMapping.speed(1.20000004768372))
        assertEquals(1.55f, BackupMapping.speed(1.54999995231628))
    }

    private fun ours(id: Long, guid: String, title: String, media: String = "https://x/$guid.mp3") =
        EpisodeEntity(id = id, feedId = 1, guid = guid, title = title, mediaUrl = media)

    private fun theirs(id: Long, guid: String?, title: String?, media: String?, read: Int = 1, position: Long = 0) =
        BackupEpisode(
            id, guid, title, media,
            state = when (read) { -1 -> EpisodeState.NEW; 1 -> EpisodeState.PLAYED; else -> EpisodeState.UNPLAYED },
            position = position,
            lastPlayed = 0,
        )

    @Test
    fun selfContainedEpisodeBecomesARow() {
        val details = EpisodeDetails("notes", 1_000L, 60_000, "audio/mpeg", 123, null, null)
        val b = BackupEpisode(1, null, "T", "https://x/a.mp3", EpisodeState.PLAYED, 500, 9, details)
        val e = b.toEntity(feedId = 7)!!
        assertEquals("https://x/a.mp3", e.guid) // no guid: the media URL stands in, like the parser does
        assertEquals(7L, e.feedId)
        assertEquals(EpisodeState.PLAYED, e.state)
        assertEquals(0L, e.position)
        assertEquals(60_000L, e.duration)
        assertNull(b.copy(details = null).toEntity(7))
    }

    @Test
    fun matchesByGuidThenMediaThenUniqueTitle() {
        val a = ours(1, "g1", "One")
        val b = ours(2, "g2", "Two", media = "https://cdn/two.mp3")
        val c = ours(3, "g3", "Three")
        val d1 = ours(4, "g4", "Dup")
        val d2 = ours(5, "g5", "Dup")
        val byGuid = theirs(10, "g1", "Renamed", null)
        val byMedia = theirs(11, "other", "Two", "https://cdn/two.mp3")
        val byTitle = theirs(12, null, "  three ", null)
        val ambiguous = theirs(13, null, "Dup", null)
        val missing = theirs(14, "nope", "Gone", null)
        val m = BackupMapping.match(listOf(a, b, c, d1, d2), listOf(byGuid, byMedia, byTitle, ambiguous, missing))
        assertEquals(mapOf(byGuid to a, byMedia to b, byTitle to c), m)
    }

    @Test
    fun guidMatchWinsOverAnEarlierFuzzyMatch() {
        val a = ours(1, "g1", "Same")
        val fuzzy = theirs(10, null, "Same", null)
        val exact = theirs(11, "g1", "Other", null)
        assertEquals(mapOf(exact to a), BackupMapping.match(listOf(a), listOf(fuzzy, exact)))
    }

    @Test
    fun appliesStateAndPosition() {
        val e = ours(1, "g", "T").copy(state = EpisodeState.NEW, position = 99)
        assertEquals(EpisodeState.PLAYED, theirs(1, "g", null, null, read = 1, position = 500).applyTo(e).state)
        assertEquals(0L, theirs(1, "g", null, null, read = 1, position = 500).applyTo(e).position)
        val started = theirs(1, "g", null, null, read = 0, position = 1234).applyTo(e)
        assertEquals(EpisodeState.UNPLAYED, started.state)
        assertEquals(1234L, started.position)
        assertEquals(EpisodeState.NEW, theirs(1, "g", null, null, read = -1).applyTo(e.copy(position = 0)).state)
    }

    @Test
    fun keepsListeningDoneHere() {
        val playedHere = ours(1, "g", "T").copy(state = EpisodeState.PLAYED, lastPlayed = 5)
        assertEquals(EpisodeState.PLAYED, theirs(1, "g", null, null, read = 0, position = 700).applyTo(playedHere).state)
        val startedHere = ours(1, "g", "T").copy(state = EpisodeState.UNPLAYED, position = 4000)
        val merged = theirs(1, "g", null, null, read = -1).applyTo(startedHere)
        assertEquals(EpisodeState.UNPLAYED, merged.state)
        assertEquals(4000L, merged.position)
    }

    @Test
    fun mergeDoesNotRewindOrReInbox() {
        // Taken out of the inbox here: a backup saying "new" doesn't put it back, unless just subscribed.
        val dismissed = ours(1, "g", "T").copy(state = EpisodeState.UNPLAYED)
        assertEquals(EpisodeState.UNPLAYED, theirs(1, "g", null, null, read = -1).applyTo(dismissed).state)
        assertEquals(EpisodeState.NEW, theirs(1, "g", null, null, read = -1).applyTo(dismissed, justAdded = true).state)
        // Played more recently here: our position wins.
        val recent = ours(1, "g", "T").copy(position = 9_000, lastPlayed = 2_000)
        val older = BackupEpisode(1, "g", null, null, EpisodeState.UNPLAYED, position = 3_000, lastPlayed = 1_000)
        assertEquals(9_000L, older.applyTo(recent).position)
        assertEquals(3_000L, older.copy(lastPlayed = 5_000).applyTo(recent).position)
    }

    @Test
    fun clampsOddSpeeds() {
        assertEquals(0.25f, BackupMapping.speed(0.001))
        assertNull(BackupMapping.speed(Double.NaN))
        assertNull(BackupMapping.speed(Double.POSITIVE_INFINITY))
    }
}
