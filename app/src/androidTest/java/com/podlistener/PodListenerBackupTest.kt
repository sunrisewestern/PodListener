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
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.podlistener.data.SubscribeResult
import com.podlistener.data.backup.AutoBackupSettings
import com.podlistener.data.backup.BackupKind
import com.podlistener.data.backup.BackupManager
import com.podlistener.data.backup.BackupSource
import com.podlistener.data.backup.PodListenerBackup
import com.podlistener.data.backup.RestoreState
import com.podlistener.data.backup.WebDavClient
import com.podlistener.data.backup.WebDavSettings
import com.podlistener.data.backup.WrongPasswordException
import com.podlistener.data.db.AppDatabase
import com.podlistener.data.db.AppDatabase.Companion.DEFAULT_QUEUE_ID
import com.podlistener.data.db.EpisodeState
import com.podlistener.settings.AutoSleepMode
import com.podlistener.settings.SwipeAction
import com.podlistener.settings.SwipeConfig
import com.podlistener.settings.SwipeScreen
import com.podlistener.ui.PodListenerRoot
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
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
        context.getSharedPreferences(WebDavSettings.PREFS, android.content.Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences(AutoBackupSettings.PREFS, android.content.Context.MODE_PRIVATE).edit().clear().commit()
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
        context.getSharedPreferences(WebDavSettings.PREFS, android.content.Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences(AutoBackupSettings.PREFS, android.content.Context.MODE_PRIVATE).edit().clear().commit()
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
        container.feedRepository.setUpdatePrefs(b, keepUpdated = false, notifyNewEpisodes = false, autoAddToInbox = false)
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
        assertFalse(b.autoAddToInbox)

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

    private fun queueName(id: Long) = runBlocking { container.database.queueDao().getQueue(id)?.name }

    private fun pointInboxSwipeAt(queueId: Long) = container.settings.update {
        it.copy(swipes = it.swipes + (SwipeScreen.INBOX to SwipeConfig(SwipeAction.ADD_TO_QUEUE, SwipeAction.REMOVE, rightQueueId = queueId)))
    }

    @Test
    fun settingsRestoreFindsSwipeQueueByName() = runBlocking {
        val commute = container.queueRepository.createQueue("Commute")
        pointInboxSwipeAt(commute)
        val manager = BackupManager(context) { container }
        val file = File(context.cacheDir, "settings-swipe-test.zip")
        try {
            manager.create(BackupKind.SETTINGS, file, null)
            // Another device: different queues, so "Commute" has another id (or doesn't exist).
            container.queueRepository.deleteQueue(commute)
            val other = container.queueRepository.createQueue("Gym")
            container.settings.update { com.podlistener.settings.SettingsValues() }

            val opened = manager.open(file, null)
            try {
                manager.restore(opened)
            } finally {
                opened.cleanup()
            }
            val restored = container.settings.current.swipe(SwipeScreen.INBOX)
            assertEquals(SwipeAction.ADD_TO_QUEUE, restored.right)
            assertTrue(restored.rightQueueId != other)
            assertEquals("Commute", queueName(restored.rightQueueId))
        } finally {
            file.delete()
        }
    }

    @Test
    fun databaseRestoreKeepsQueueNamesAndSwipeTargets() = runBlocking {
        // "Gym" takes an id first, so "Commute" gets a different id when the wipe recreates it.
        val gym = container.queueRepository.createQueue("Gym")
        buildAndExport() // "Commute" queue
        container.queueRepository.deleteQueue(gym)
        container.queueRepository.renameQueue(DEFAULT_QUEUE_ID, "Morning")
        PodListenerBackup.export(container.database, context.cacheDir, backupFile.outputStream())
        val commute = container.queueRepository.findByName("Commute")!!
        pointInboxSwipeAt(commute)
        container.queueRepository.renameQueue(DEFAULT_QUEUE_ID, "Up next")

        val restorer = container.backupImporter
        restorer.load(backupFile.inputStream(), BackupSource.PODLISTENER)
        restorer.restoreLoaded(wipe = true)!!.join()
        assertTrue(restorer.state.value is RestoreState.Finished)

        assertEquals("Morning", queueName(DEFAULT_QUEUE_ID))
        assertTrue(container.queueRepository.findByName("Commute") != commute)
        val target = container.settings.current.swipe(SwipeScreen.INBOX).rightQueueId
        assertEquals("Commute", queueName(target))
        assertEquals(container.queueRepository.findByName("Commute"), target)
    }

    @Test
    fun settingsBackupAndRestoreEncryptedAndPlainRoundTrip() = runBlocking {
        container.settings.update {
            it.copy(
                deleteDownloadAfterPlayed = false,
                rewindSeconds = 15,
                fastForwardSeconds = 60,
                themeMode = com.podlistener.settings.ThemeMode.DARK,
                subscriptionSort = com.podlistener.settings.SubscriptionSort.RECENT_UPDATE,
                autoSleepMode = AutoSleepMode.ALWAYS,
                notificationControlButtons = setOf(
                    com.podlistener.settings.PlayerControlButton.SPEED,
                    com.podlistener.settings.PlayerControlButton.SKIP_EPISODE,
                ),
            )
        }
        container.playbackPrefs.speed = 1.75f
        val dav = WebDavSettings("https://dav.example.com/dav/", "poduser", "super-secret-pw")
        WebDavSettings.save(context, dav)

        val manager = BackupManager(context) { container }
        val encFile = File(context.cacheDir, "settings-test.plbackup")
        val plainFile = File(context.cacheDir, "settings-test.zip")
        try {
            val encManifest = manager.create(BackupKind.SETTINGS, encFile, "pass123".toCharArray())
            assertEquals(BackupKind.SETTINGS, encManifest.kind)
            manager.create(BackupKind.SETTINGS, plainFile, null)

            // Reset settings and WebDAV to verify restore actually populates them.
            container.settings.update { com.podlistener.settings.SettingsValues() }
            container.playbackPrefs.speed = 1.0f
            WebDavSettings.save(context, WebDavSettings())

            // Unencrypted backup keeps URL & username but omits the WebDAV password for safety.
            val openedPlain = manager.open(plainFile, null)
            try {
                manager.restore(openedPlain)
            } finally {
                openedPlain.cleanup()
            }
            assertFalse(container.settings.current.deleteDownloadAfterPlayed)
            assertEquals(15, container.settings.current.rewindSeconds)
            assertEquals(60, container.settings.current.fastForwardSeconds)
            assertEquals(com.podlistener.settings.ThemeMode.DARK, container.settings.current.themeMode)
            assertEquals(com.podlistener.settings.SubscriptionSort.RECENT_UPDATE, container.settings.current.subscriptionSort)
            assertEquals(AutoSleepMode.ALWAYS, container.settings.current.autoSleepMode)
            assertEquals(
                setOf(
                    com.podlistener.settings.PlayerControlButton.SPEED,
                    com.podlistener.settings.PlayerControlButton.SKIP_EPISODE,
                ),
                container.settings.current.notificationControlButtons,
            )
            assertEquals(1.75f, container.playbackPrefs.speed)
            val restoredPlainDav = WebDavSettings.load(context)
            assertEquals("https://dav.example.com/dav/", restoredPlainDav.url)
            assertEquals("poduser", restoredPlainDav.user)
            assertEquals("", restoredPlainDav.password)

            // Encrypted backup fails with wrong password and restores WebDAV password with right one.
            try {
                manager.open(encFile, "wrongpw".toCharArray())
                fail("Expected WrongPasswordException")
            } catch (_: WrongPasswordException) {
            }
            WebDavSettings.save(context, WebDavSettings())
            val openedEnc = manager.open(encFile, "pass123".toCharArray())
            try {
                manager.restore(openedEnc)
            } finally {
                openedEnc.cleanup()
            }
            assertEquals("super-secret-pw", WebDavSettings.load(context).password)
        } finally {
            encFile.delete()
            plainFile.delete()
        }
    }

    @Test
    fun databaseZipEncryptedAndLegacyDbRestorePreservePodcastSortAndFilter() = runBlocking {
        buildAndExport()
        val feedAId = id(container, urlA)
        container.feedRepository.updateListPreferences(feedAId, "TITLE_ASC", "played:UNPLAYED,queued")

        val manager = BackupManager(context) { container }
        val dbEnc = File(context.cacheDir, "db-test.plbackup")
        try {
            val manifest = manager.create(BackupKind.DATABASE, dbEnc, "dbpass!".toCharArray())
            assertEquals(BackupKind.DATABASE, manifest.kind)
            assertEquals(2, manifest.counts["podcasts"])

            // Also verify BackupManager.open recognizes legacy raw .db files.
            val legacyOpened = manager.open(backupFile, null)
            try {
                assertEquals(BackupKind.DATABASE, legacyOpened.manifest.kind)
                assertEquals(2, legacyOpened.manifest.counts["podcasts"])
            } finally {
                legacyOpened.cleanup()
            }

            // Wipe and restore from the encrypted .plbackup archive.
            val opened = manager.open(dbEnc, "dbpass!".toCharArray())
            try {
                manager.restore(opened, wipeDatabase = true)
            } finally {
                opened.cleanup()
            }
            val restoredA = container.feedRepository.getFeed(id(container, urlA))!!
            assertEquals("TITLE_ASC", restoredA.episodeSort)
            assertEquals("played:UNPLAYED,queued", restoredA.episodeFilter)
            assertEquals(EpisodeState.PLAYED, episode(container, urlA, "a1").state)
            assertEquals(42_000L, episode(container, urlA, "a2").position)
        } finally {
            dbEnc.delete()
        }
    }

    @Test
    fun webDavBackupListAndRestoreRoundTrip() = runBlocking {
        buildAndExport()
        val manager = BackupManager(context) { container }
        val outFile = File(context.cacheDir, "dav-upload.plbackup")
        val dlFile = File(context.cacheDir, "dav-download.plbackup")
        val server = MockWebServer()
        server.start()
        try {
            manager.create(BackupKind.DATABASE, outFile, "davsecret".toCharArray())
            val payloadBytes = outFile.readBytes()
            val remoteName = manager.fileName(BackupKind.DATABASE, encrypted = true)

            server.enqueue(MockResponse().setResponseCode(207)) // root PROPFIND
            server.enqueue(MockResponse().setResponseCode(207)) // PodListener/ PROPFIND
            server.enqueue(MockResponse().setResponseCode(201)) // PUT upload
            server.enqueue(
                MockResponse().setResponseCode(207).setBody(
                    """<?xml version="1.0"?>
                    <d:multistatus xmlns:d="DAV:">
                      <d:response><d:href>/dav/PodListener/$remoteName</d:href>
                        <d:propstat><d:prop><d:resourcetype/><d:getcontentlength>${payloadBytes.size}</d:getcontentlength>
                        <d:getlastmodified>Wed, 18 Nov 2026 21:00:00 GMT</d:getlastmodified></d:prop></d:propstat>
                      </d:response>
                    </d:multistatus>""",
                ),
            )
            server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(payloadBytes)))

            val client = WebDavClient(container.httpClient, server.url("/dav/").toString(), "u", "p")
            client.ensureFolder()
            client.upload(remoteName, outFile)

            val listed = client.list()
            assertEquals(1, listed.size)
            assertEquals(remoteName, listed[0].name)

            client.download(listed[0].name, dlFile)
            val opened = manager.open(dlFile, "davsecret".toCharArray())
            try {
                manager.restore(opened, wipeDatabase = true)
            } finally {
                opened.cleanup()
            }
            assertEquals(2, container.database.feedDao().getAll().size)
            assertEquals(EpisodeState.PLAYED, episode(container, urlA, "a1").state)
        } finally {
            server.shutdown()
            outFile.delete()
            dlFile.delete()
        }
    }

    @Test
    fun backupSettingsUiSwitchesDestinationsAndConfiguresWebDavAndAutoBackup() {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(MockResponse().setResponseCode(207)) // root PROPFIND
            server.enqueue(MockResponse().setResponseCode(404)) // PodListener/ missing
            server.enqueue(MockResponse().setResponseCode(201)) // MKCOL PodListener/

            compose.setContent { PodListenerRoot(container) }
            compose.onNodeWithTag("nav_settings").performClick()
            compose.waitUntilAtLeastOneExists(hasTestTag("settings_category_backup"), 5_000)
            compose.onNodeWithTag("settings_category_backup").performClick()
            compose.waitUntilAtLeastOneExists(hasTestTag("backup_dest_local"), 5_000)

            // Local destination shows settings/db backup buttons and restore trigger.
            compose.onNodeWithTag("backup_settings_button").assertExists()
            compose.onNodeWithTag("backup_db_button").assertExists()
            compose.onNodeWithTag("backup_restore_button").assertExists()

            // Switch to WebDAV tab, test & save URL against MockWebServer.
            compose.onNodeWithTag("backup_dest_webdav").performClick()
            compose.waitUntilAtLeastOneExists(hasTestTag("webdav_url_field"), 5_000)
            compose.onNodeWithTag("webdav_url_field").performScrollTo().performTextInput(server.url("/dav/").toString())
            compose.onNodeWithTag("webdav_user_field").performScrollTo().performTextInput("alice")
            compose.onNodeWithTag("webdav_password_field").performScrollTo().performTextInput("app-pw")
            compose.onNodeWithTag("webdav_save_button").performScrollTo().performClick()
            compose.waitUntilAtLeastOneExists(hasText("WebDAV connected and saved"), 5_000)

            val savedDav = WebDavSettings.load(context)
            assertEquals("alice", savedDav.user)
            assertEquals("app-pw", savedDav.password)

            // Configure automatic backup settings in the card below.
            compose.onNodeWithTag("auto_backup_interval").performScrollTo().performClick()
            compose.onNodeWithText("Daily").performClick()
            compose.waitUntil(5_000) {
                AutoBackupSettings.load(context).interval == com.podlistener.data.backup.AutoBackupInterval.DAILY
            }
            compose.onNodeWithTag("auto_backup_include_database").performScrollTo().performClick()
            compose.waitUntil(5_000) { !AutoBackupSettings.load(context).includeDatabase }

            // Open Settings backup password dialog (defaults to encrypted since WebDAV password exists).
            compose.onNodeWithTag("backup_settings_button").performScrollTo().performClick()
            compose.waitUntilAtLeastOneExists(hasTestTag("backup_encrypt_checkbox"), 5_000)
            compose.onNodeWithTag("backup_password_field").assertExists()
            compose.onNodeWithText("Cancel").performClick()
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun databaseZipAndRestorePreserveCustomTagOrder() = runBlocking {
        val feedAId = (container.feedRepository.subscribe(urlA) as SubscribeResult.Subscribed).feedId
        val feedBId = (container.feedRepository.subscribe(urlB) as SubscribeResult.Subscribed).feedId
        container.tagRepository.setTags(feedAId, listOf("Alpha", "News"))
        container.tagRepository.setTags(feedBId, listOf("Tech"))
        val orderedIds = container.tagRepository.observeTags().first()
            .let { all -> listOf("Tech", "Alpha", "News").map { name -> all.single { it.name == name }.id } }
        container.tagRepository.reorderTags(orderedIds)

        val manager = BackupManager(context) { container }
        val dbZip = File(context.cacheDir, "tag-order-test.zip")
        try {
            manager.create(BackupKind.DATABASE, dbZip, password = null)
            val opened = manager.open(dbZip, password = null)
            try {
                manager.restore(opened, wipeDatabase = true)
            } finally {
                opened.cleanup()
            }
            assertEquals(
                listOf("Tech", "Alpha", "News"),
                container.tagRepository.observeTags().first().map { it.name },
            )
            assertEquals(listOf("Alpha", "News"), container.tagRepository.tagNames(id(container, urlA)))
        } finally {
            dbZip.delete()
        }
    }
}
