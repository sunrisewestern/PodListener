package com.podlistener

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.podlistener.data.SubscribeResult
import com.podlistener.data.backup.BackupSource
import com.podlistener.data.backup.PodListenerBackup
import com.podlistener.data.backup.RestoreState
import com.podlistener.data.db.AppDatabase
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
class PodListenerBackupTest {

    @get:Rule val compose = createComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val fetcher = FakeFeedFetcher()
    private lateinit var container: AppContainer
    private val urlA = "https://test.example/a.xml"
    private val urlB = "https://test.example/b.xml"
    private val dbName = "backup-test.db"
    private val backupFile get() = File(context.cacheDir, "podlistener-backup-test.db")

    @Before
    fun setUp() {
        context.deleteDatabase(dbName)
        // Export copies the database file, so this test needs a real one.
        container = installTestContainer(fetcher, AppDatabase.create(context, dbName))
        fetcher.feeds[urlA] = FakeFeedFetcher.rss("Alpha Cast", "a1" to "Alpha one", "a2" to "Alpha two", "a3" to "Alpha three")
        fetcher.feeds[urlB] = FakeFeedFetcher.rss("Beta Cast", "b1" to "Beta one")
    }

    @After
    fun tearDown() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync { container.playback.stop() }
        compose.waitForIdle()
        container.database.close()
        context.deleteDatabase(dbName)
        backupFile.delete()
    }

    private fun id(c: AppContainer, url: String) = runBlocking { c.database.feedDao().findByUrl(url)!!.id }
    private fun episode(c: AppContainer, url: String, guid: String) = runBlocking {
        c.database.episodeDao().getForFeed(id(c, url)).single { it.guid == guid }
    }

    /** A library with something of everything, exported to [backupFile]. */
    private fun buildAndExport() = runBlocking {
        val a = (container.feedRepository.subscribe(urlA) as SubscribeResult.Subscribed).feedId
        val b = (container.feedRepository.subscribe(urlB) as SubscribeResult.Subscribed).feedId
        container.feedRepository.rename(a, "My Alpha")
        container.feedRepository.updateFeedSettings(b, 1.25f, 15, 5, autoDownload = true)
        container.feedRepository.setUpdatePrefs(b, keepUpdated = false, notifyNewEpisodes = false)
        container.tagRepository.setTags(a, listOf("News", "Tech"))
        container.feedRepository.setPlayed(episode(container, urlA, "a1").id, true)
        container.feedRepository.savePosition(episode(container, urlA, "a2").id, 42_000, 0)
        val commute = container.queueRepository.createQueue("Commute")
        container.queueRepository.add(DEFAULT_QUEUE_ID, episode(container, urlA, "a3").id)
        container.queueRepository.add(DEFAULT_QUEUE_ID, episode(container, urlA, "a2").id)
        container.queueRepository.add(commute, episode(container, urlB, "b1").id)
        val n = PodListenerBackup.export(container.database, context.cacheDir, backupFile.outputStream())
        assertEquals(2, n)
    }

    @Test
    fun backupRestoresIntoAnEmptyLibraryWithoutTheNetwork() = runBlocking {
        buildAndExport()
        container.database.close()
        // A fresh install: empty library, and no feed reachable.
        val fresh = installTestContainer(FakeFeedFetcher())
        container = fresh
        val restorer = fresh.backupImporter
        assertTrue(restorer.load(backupFile.inputStream(), BackupSource.PODLISTENER))
        val ready = restorer.state.value as RestoreState.Ready
        assertEquals(BackupSource.PODLISTENER, ready.source)
        assertEquals(2, ready.podcasts)
        assertEquals(1, ready.played)
        assertEquals(1, ready.inProgress)
        assertEquals(3, ready.queued)
        restorer.restoreLoaded(wipe = false)!!.join()
        val done = restorer.state.value as RestoreState.Finished
        assertEquals(2, done.added)
        assertEquals(emptyList<String>(), done.failed)
        assertEquals(4, done.episodesRestored)

        val a = fresh.feedRepository.getFeed(id(fresh, urlA))!!
        assertEquals("My Alpha", a.title)
        assertEquals("My Alpha", a.customTitle)
        assertEquals("Alpha Cast", a.feedTitle)
        assertEquals(listOf("News", "Tech"), fresh.tagRepository.tagNames(a.id))
        val b = fresh.feedRepository.getFeed(id(fresh, urlB))!!
        assertEquals(1.25f, b.playbackSpeed)
        assertEquals(15, b.skipIntroSeconds)
        assertEquals(5, b.skipEndingSeconds)
        assertTrue(b.autoDownload)
        assertFalse(b.keepUpdated)
        assertFalse(b.notifyNewEpisodes)

        assertEquals(EpisodeState.PLAYED, episode(fresh, urlA, "a1").state)
        assertEquals(42_000L, episode(fresh, urlA, "a2").position)
        assertTrue(episode(fresh, urlA, "a2").lastPlayed > 0) // history comes back too
        assertEquals("Alpha three", episode(fresh, urlA, "a3").title)

        assertEquals(
            listOf(episode(fresh, urlA, "a3").id, episode(fresh, urlA, "a2").id),
            fresh.database.queueDao().episodeIds(DEFAULT_QUEUE_ID),
        )
        val commute = fresh.database.queueDao().findByName("Commute")!!
        assertEquals(listOf(episode(fresh, urlB, "b1").id), fresh.database.queueDao().episodeIds(commute.id))

        // Undoing the rename still works after a restore, offline.
        fresh.feedRepository.rename(a.id, null)
        assertEquals("Alpha Cast", fresh.feedRepository.getFeed(a.id)!!.title)
    }

    @Test
    fun mergeAndWipeIntoTheSameLibrary() = runBlocking {
        buildAndExport()
        // After the backup: a new podcast, and a1 is marked unplayed again.
        val other = "https://test.example/other.xml"
        fetcher.feeds[other] = FakeFeedFetcher.rss("Other Cast", "o1" to "Other one")
        container.feedRepository.subscribe(other)
        container.feedRepository.setPlayed(episode(container, urlA, "a1").id, false)
        val restorer = container.backupImporter

        restorer.load(backupFile.inputStream(), BackupSource.PODLISTENER)
        restorer.restoreLoaded(wipe = false)!!.join()
        var done = restorer.state.value as RestoreState.Finished
        assertEquals(0, done.added)
        assertEquals(2, done.alreadySubscribed)
        assertEquals(0, done.queued) // all already queued
        assertEquals(3, container.database.feedDao().getAll().size) // Other Cast stays
        assertEquals(EpisodeState.PLAYED, episode(container, urlA, "a1").state)
        assertEquals(2, container.database.queueDao().observeQueues().first().size) // no second "Commute"

        restorer.load(backupFile.inputStream(), BackupSource.PODLISTENER)
        restorer.restoreLoaded(wipe = true)!!.join()
        done = restorer.state.value as RestoreState.Finished
        assertEquals(2, done.added)
        assertEquals(3, done.queued)
        assertNull(container.database.feedDao().findByUrl(other))
        assertEquals(setOf(urlA, urlB), container.database.feedDao().getAll().map { it.url }.toSet())
    }

    @Test
    fun antennaPodFileIsNotAPodListenerBackup() = runBlocking {
        val file = File(context.cacheDir, "not-ours.db").apply { delete() }
        android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(file, null).use {
            it.execSQL("CREATE TABLE Feeds (id INTEGER PRIMARY KEY)")
        }
        assertFalse(container.backupImporter.load(file.inputStream(), BackupSource.PODLISTENER))
        assertEquals("That isn't a PodListener backup", (container.backupImporter.state.value as RestoreState.Error).message)
    }

    @Test
    fun restoreDialogOffersWipingFirst() {
        buildAndExport()
        runBlocking { container.backupImporter.load(backupFile.inputStream(), BackupSource.PODLISTENER) }
        compose.setContent { PodListenerRoot(container) }
        compose.onNodeWithTag("nav_settings").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("settings_category_backup"), 5_000)
        compose.onNodeWithTag("settings_category_backup").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("restore_summary"), 5_000)
        compose.onNodeWithText("Restore backup?").assertExists()
        compose.onNodeWithTag("restore_confirm").assertExists()
        compose.onNodeWithText("Restore").assertExists()
        compose.onNodeWithTag("restore_wipe").performScrollTo().performClick()
        compose.onNodeWithText("Replace and restore").assertExists()
        compose.onNodeWithTag("restore_wipe").performClick()
        compose.onNodeWithText("Restore").performClick()
        compose.waitUntilAtLeastOneExists(hasText("Restored 0 podcasts", substring = true), 10_000)
    }
}
