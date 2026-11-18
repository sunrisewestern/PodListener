package com.podlistener

import android.database.sqlite.SQLiteDatabase
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.podlistener.data.SubscribeResult
import com.podlistener.data.backup.AntennaPodBackupReader
import com.podlistener.data.backup.BackupSource
import com.podlistener.data.backup.RestoreState
import com.podlistener.data.db.AppDatabase.Companion.DEFAULT_QUEUE_ID
import com.podlistener.data.db.EpisodeState
import com.podlistener.ui.PodListenerRoot
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class AntennaPodImportTest {

    @get:Rule val compose = createComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val fetcher = FakeFeedFetcher()
    private lateinit var container: AppContainer

    private val urlA = "https://test.example/a.xml"
    private val urlB = "https://test.example/b.xml"
    private val urlArchived = "https://test.example/archived.xml"

    @Before
    fun setUp() {
        container = installTestContainer(fetcher)
        fetcher.feeds[urlA] = FakeFeedFetcher.rss("Alpha Cast", "a1" to "Alpha one", "a2" to "Alpha two", "a3" to "Alpha three")
        fetcher.feeds[urlB] = FakeFeedFetcher.rss("Beta Cast", "b1" to "Beta one", "b2" to "Beta two")
        fetcher.feeds[urlArchived] = FakeFeedFetcher.rss("Archived Cast", "z1" to "Z")
    }

    @After
    fun tearDown() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync { container.playback.stop() }
        compose.waitForIdle()
        container.database.close()
    }

    /** A minimal export with AntennaPod's table and column names. */
    private fun writeExport(): File {
        val file = File(context.cacheDir, "ap-test.db").apply { delete() }
        val db = SQLiteDatabase.openOrCreateDatabase(file, null)
        db.execSQL(
            """CREATE TABLE Feeds (id INTEGER PRIMARY KEY, title TEXT, custom_title TEXT, download_url TEXT,
                keep_updated INTEGER DEFAULT 1, feed_playback_speed REAL DEFAULT -1.0, tags TEXT,
                feed_skip_intro INTEGER DEFAULT 0, feed_skip_ending INTEGER DEFAULT 0,
                episode_notification INTEGER DEFAULT 0, state INTEGER DEFAULT 0)""",
        )
        db.execSQL("CREATE TABLE FeedItems (id INTEGER PRIMARY KEY, title TEXT, read INTEGER, feed INTEGER, item_identifier TEXT)")
        db.execSQL(
            """CREATE TABLE FeedMedia (id INTEGER PRIMARY KEY, download_url TEXT, position INTEGER,
                playback_completion_date INTEGER, feeditem INTEGER, last_played_time INTEGER)""",
        )
        db.execSQL("CREATE TABLE Queue (id INTEGER PRIMARY KEY, feeditem INTEGER, feed INTEGER)")
        db.execSQL(
            "INSERT INTO Feeds VALUES (1, 'Alpha Cast', 'My Alpha', ?, 0, 1.5, ?, 20, 10, 1, 0)",
            arrayOf(urlA, "#root\u001eNews\u001eTech"),
        )
        db.execSQL("INSERT INTO Feeds VALUES (2, 'Beta Cast', '', ?, 1, -1.0, '#root', 0, 0, 0, 0)", arrayOf(urlB))
        db.execSQL("INSERT INTO Feeds VALUES (3, 'Archived Cast', NULL, ?, 1, -1.0, '#root', 0, 0, 0, 2)", arrayOf(urlArchived))
        db.execSQL("INSERT INTO Feeds VALUES (4, 'Local', NULL, 'antennapod_local:content://x', 1, -1.0, '#root', 0, 0, 0, 0)")
        // a1 played, a2 started, a3 unplayed (out of the inbox), b1 matched by enclosure URL, gone = not in the feed anymore.
        db.execSQL("INSERT INTO FeedItems VALUES (11, 'Alpha one', 1, 1, 'a1')")
        db.execSQL("INSERT INTO FeedItems VALUES (12, 'Alpha two', 0, 1, 'a2')")
        db.execSQL("INSERT INTO FeedItems VALUES (13, 'Alpha three', 0, 1, 'a3')")
        db.execSQL("INSERT INTO FeedItems VALUES (14, 'Old', 1, 1, 'gone')")
        db.execSQL("INSERT INTO FeedItems VALUES (21, 'Beta one?', 0, 2, 'different-guid')")
        db.execSQL("INSERT INTO FeedItems VALUES (22, 'Beta two', -1, 2, 'b2')")
        db.execSQL("INSERT INTO FeedMedia VALUES (1, 'https://test.example/a1.mp3', 900, 1700000000000, 11, 1700000000000)")
        db.execSQL("INSERT INTO FeedMedia VALUES (2, 'https://test.example/a2.mp3', 65000, 0, 12, 1700000500000)")
        db.execSQL("INSERT INTO FeedMedia VALUES (3, 'https://test.example/a3.mp3', 0, 0, 13, 0)")
        db.execSQL("INSERT INTO FeedMedia VALUES (4, 'https://old/x.mp3', 0, 1600000000000, 14, 0)")
        db.execSQL("INSERT INTO FeedMedia VALUES (5, 'https://test.example/b1.mp3', 30000, 0, 21, 0)")
        db.execSQL("INSERT INTO Queue VALUES (1, 21, 2)")
        db.execSQL("INSERT INTO Queue VALUES (2, 12, 1)")
        db.close()
        return file
    }

    private fun episode(feedId: Long, guid: String) = runBlocking {
        container.database.episodeDao().getForFeed(feedId).single { it.guid == guid }
    }

    @Test
    fun restoresSubscriptionsSettingsStatesAndQueue() = runBlocking {
        val importer = container.backupImporter
        assertTrue(importer.load(writeExport().inputStream(), BackupSource.ANTENNAPOD))
        val ready = importer.state.value as RestoreState.Ready
        assertEquals(2, ready.podcasts)
        assertEquals(2, ready.skipped)
        assertEquals(2, ready.queued)

        importer.restoreLoaded(wipe = false)!!.join()
        val done = importer.state.value as RestoreState.Finished
        assertEquals(2, done.added)
        assertEquals(1, done.episodesNotFound)
        assertEquals(2, done.queued)

        val feeds = container.database.feedDao().getAll().associateBy { it.url }
        assertNull(feeds[urlArchived])
        val a = feeds.getValue(urlA)
        assertEquals("My Alpha", a.title)
        assertEquals("My Alpha", a.customTitle)
        assertEquals(1.5f, a.playbackSpeed)
        assertEquals(20, a.skipIntroSeconds)
        assertEquals(10, a.skipEndingSeconds)
        assertFalse(a.keepUpdated)
        assertTrue(a.notifyNewEpisodes)
        assertEquals(listOf("News", "Tech"), container.tagRepository.tagNames(a.id))
        val b = feeds.getValue(urlB)
        assertEquals("Beta Cast", b.title)
        assertNull(b.customTitle)
        assertNull(b.playbackSpeed)
        assertTrue(b.keepUpdated)
        assertFalse(b.notifyNewEpisodes)
        assertEquals(emptyList<String>(), container.tagRepository.tagNames(b.id))

        assertEquals(EpisodeState.PLAYED, episode(a.id, "a1").state)
        assertEquals(1700000000000, episode(a.id, "a1").lastPlayed)
        assertEquals(65000L, episode(a.id, "a2").position)
        assertEquals(EpisodeState.UNPLAYED, episode(a.id, "a3").state)
        assertEquals(30000L, episode(b.id, "b1").position)
        assertEquals(EpisodeState.NEW, episode(b.id, "b2").state)

        // Queue order kept; queuing takes b1 out of the inbox, not that it was in it.
        assertEquals(
            listOf(episode(b.id, "b1").id, episode(a.id, "a2").id),
            container.database.queueDao().episodeIds(DEFAULT_QUEUE_ID),
        )

        // Keep updated off: "refresh all" skips Alpha.
        fetcher.feeds[urlA] = FakeFeedFetcher.rss("Alpha Cast", "a0" to "Brand new", "a1" to "Alpha one")
        fetcher.feeds[urlB] = FakeFeedFetcher.rss("Beta Cast", "b0" to "Beta new", "b1" to "Beta one", "b2" to "Beta two")
        val summary = container.feedRepository.refreshAll()
        assertEquals(listOf("Beta new"), summary.newEpisodeTitles)
        assertEquals(emptyList<String>(), summary.notifyEpisodeTitles) // Beta has notifications off
    }

    @Test
    fun restoreReplacesTheExistingLibrary() = runBlocking {
        val other = "https://test.example/other.xml"
        fetcher.feeds[other] = FakeFeedFetcher.rss("Other Cast", "o1" to "Other one")
        val otherId = (container.feedRepository.subscribe(other) as SubscribeResult.Subscribed).feedId
        container.tagRepository.setTags(otherId, listOf("Old tag"))
        val extraQueue = container.queueRepository.createQueue("Commute")
        val o1 = container.database.episodeDao().getForFeed(otherId).single().id
        container.queueRepository.add(DEFAULT_QUEUE_ID, o1)
        container.queueRepository.add(extraQueue, o1)
        container.playbackPrefs.activeQueueId = extraQueue

        val importer = container.backupImporter
        val export = writeExport()
        importer.load(export.inputStream(), BackupSource.ANTENNAPOD); importer.restoreLoaded(wipe = true)!!.join()
        // A second restore replaces the first instead of adding to it.
        importer.load(export.inputStream(), BackupSource.ANTENNAPOD); importer.restoreLoaded(wipe = true)!!.join()
        val done = importer.state.value as RestoreState.Finished
        assertEquals(2, done.added)
        assertEquals(0, done.alreadySubscribed)
        assertEquals(2, done.queued)

        assertEquals(setOf(urlA, urlB), container.database.feedDao().getAll().map { it.url }.toSet())
        assertEquals(listOf(DEFAULT_QUEUE_ID), container.database.queueDao().observeQueues().first().map { it.id })
        assertEquals(2, container.database.queueDao().episodeIds(DEFAULT_QUEUE_ID).size)
        assertEquals(DEFAULT_QUEUE_ID, container.playbackPrefs.activeQueueId)
        assertEquals(listOf("News", "Tech"), container.database.tagDao().observeTags().first().map { it.name })
    }

    @Test
    fun mergeKeepsTheExistingLibrary() = runBlocking {
        val other = "https://test.example/other.xml"
        fetcher.feeds[other] = FakeFeedFetcher.rss("Other Cast", "o1" to "Other one")
        container.feedRepository.subscribe(other)
        // Alpha is already here, with a1 started here and a2 already played here.
        val alphaId = (container.feedRepository.subscribe(urlA) as SubscribeResult.Subscribed).feedId
        container.feedRepository.savePosition(episode(alphaId, "a3").id, 5_000, 0)
        container.feedRepository.setPlayed(episode(alphaId, "a2").id, true)

        val importer = container.backupImporter
        importer.load(writeExport().inputStream(), BackupSource.ANTENNAPOD)
        importer.restoreLoaded(wipe = false)!!.join()
        val done = importer.state.value as RestoreState.Finished
        assertEquals(1, done.added)
        assertEquals(1, done.alreadySubscribed)

        assertEquals(setOf(other, urlA, urlB), container.database.feedDao().getAll().map { it.url }.toSet())
        assertEquals(EpisodeState.PLAYED, episode(alphaId, "a2").state) // not undone by AntennaPod's "started"
        assertEquals(5_000L, episode(alphaId, "a3").position) // AntennaPod never started it
        assertEquals(EpisodeState.PLAYED, episode(alphaId, "a1").state)
        assertEquals("My Alpha", container.feedRepository.getFeed(alphaId)!!.title)
    }

    /** Reads a real export when one was pushed to <external files>/antennapod-real.db; skipped otherwise. */
    @Test
    fun readsARealExport() {
        val file = File(context.getExternalFilesDir(null), "antennapod-real.db")
        org.junit.Assume.assumeTrue(file.exists())
        val backup = AntennaPodBackupReader.read(file)
        assertEquals(76, backup.feeds.size)
        assertEquals(22, backup.queues.single().episodeKeys.size)
        assertEquals(7, backup.skippedFeeds)
        assertEquals(21974, backup.feeds.sumOf { it.episodes.size })
        val withTags = backup.feeds.filter { it.tags.isNotEmpty() }
        assertTrue(withTags.isNotEmpty())
        assertTrue(withTags.flatMap { it.tags }.none { it.startsWith("#root") })
        assertTrue(backup.feeds.any { it.playbackSpeed == 1.2f })
        assertEquals(3, backup.feeds.count { !it.keepUpdated })
    }

    @Test
    fun notAnExportIsAnError() = runBlocking {
        val file = File(context.cacheDir, "not-ap.db").apply { writeText("hello") }
        assertFalse(container.backupImporter.load(file.inputStream(), BackupSource.ANTENNAPOD))
        assertTrue(container.backupImporter.state.value is RestoreState.Error)
    }

    @Test
    fun podcastSettingsRenameKeepUpdatedAndNotifications() {
        val feedId = runBlocking { (container.feedRepository.subscribe(urlA) as SubscribeResult.Subscribed).feedId }
        compose.setContent { PodListenerRoot(container) }
        compose.waitUntilAtLeastOneExists(hasText("Alpha Cast"), 5_000)
        compose.onNodeWithText("Alpha Cast").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("podcast_title"), 5_000)
        compose.onNodeWithContentDescription("More options").performClick()
        compose.onNodeWithText("Podcast settings").performClick()
        compose.onNodeWithTag("feed_name_field").performTextReplacement("Renamed Alpha")
        compose.onNodeWithTag("feed_keep_updated").performScrollTo().performClick()
        compose.onNodeWithTag("feed_notify").performScrollTo().performClick().assertIsOff()
        compose.onNodeWithText("Save").performClick()
        compose.waitUntil(5_000) { runBlocking { container.feedRepository.getFeed(feedId)!!.customTitle != null } }
        val feed = runBlocking { container.feedRepository.getFeed(feedId)!! }
        assertEquals("Renamed Alpha", feed.title)
        assertFalse(feed.keepUpdated)
        assertFalse(feed.notifyNewEpisodes)
        compose.waitUntilAtLeastOneExists(hasText("Renamed Alpha"), 5_000)

        // A refresh keeps the new name; clearing it goes back to the feed's title.
        runBlocking {
            container.feedRepository.refresh(feedId)
            assertEquals("Renamed Alpha", container.feedRepository.getFeed(feedId)!!.title)
            // Undoing a rename needs no network.
            fetcher.feeds.remove(urlA)
            container.feedRepository.rename(feedId, "")
            assertEquals("Alpha Cast", container.feedRepository.getFeed(feedId)!!.title)
            assertNull(container.feedRepository.observeFeed(feedId).first()!!.customTitle)
        }
    }
}
