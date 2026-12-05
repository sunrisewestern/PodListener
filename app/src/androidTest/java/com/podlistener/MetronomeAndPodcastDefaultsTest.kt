package com.podlistener

import android.content.Intent
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.podlistener.data.SubscribeResult
import com.podlistener.metronome.Metronome
import com.podlistener.playback.PlaybackService
import com.podlistener.settings.PlayerControlButton
import com.podlistener.ui.PodListenerRoot
import com.podlistener.widget.PodListenerWidget
import com.podlistener.widget.WidgetShape
import com.podlistener.widget.WidgetSnapshot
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

/** The running metronome (dialog, notification and widget buttons) and Settings → Podcast settings. */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class MetronomeAndPodcastDefaultsTest {

    @get:Rule val compose = createComposeRule()

    private val fetcher = FakeFeedFetcher()
    private lateinit var container: AppContainer
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Before
    fun setUp() {
        container = installTestContainer(fetcher)
    }

    @After
    fun tearDown() {
        container.metronome.stop()
        compose.waitForIdle()
        container.database.close()
    }

    private fun subscribe(url: String, title: String): Long = runBlocking {
        fetcher.feeds[url] = FakeFeedFetcher.rss(title, "${title}1" to "$title one")
        (container.feedRepository.subscribe(url) as SubscribeResult.Subscribed).feedId
    }

    @Test
    fun metronomeDialogSetsPaceAndStartsAndStops() {
        compose.setContent { PodListenerRoot(container) }
        compose.onNodeWithTag("nav_settings").performClick()
        compose.onNodeWithTag("settings_metronome").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("metronome_dialog"), 5_000)
        compose.onNodeWithTag("metronome_bpm").assertTextEquals("${Metronome.DEFAULT_BPM}")

        compose.onNodeWithTag("metronome_plus_5").performClick()
        compose.onNodeWithTag("metronome_plus_1").performClick()
        compose.waitUntil(5_000) { container.metronome.current.bpm == Metronome.DEFAULT_BPM + 6 }
        compose.onNodeWithTag("metronome_bpm").assertTextEquals("${Metronome.DEFAULT_BPM + 6}")
        compose.onNodeWithTag("metronome_preset_180").performClick()
        compose.waitUntil(5_000) { container.metronome.current.bpm == 180 }

        compose.onNodeWithTag("metronome_toggle").performClick()
        compose.waitUntil(5_000) { container.metronome.current.running }
        compose.onNodeWithTag("metronome_toggle").assertTextEquals("Stop")
        // Closing the dialog leaves it running; Settings says so.
        compose.onNodeWithTag("metronome_close").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithTagCount("metronome_dialog") == 0 }
        compose.onNodeWithText("180 steps/min · On").assertExists()
        assertTrue(container.metronome.current.running)

        compose.onNodeWithTag("settings_metronome").performClick()
        compose.onNodeWithTag("metronome_toggle").performClick()
        compose.waitUntil(5_000) { !container.metronome.current.running }
        // The pace is kept for next time.
        assertEquals(180, Metronome(context, "metronome-test").current.bpm)
    }

    @Test
    fun widgetAndNotificationButtonsToggleTheMetronome() {
        // Widget: the button shows the pace and its tap starts and stops the metronome.
        val snapshot = WidgetSnapshot(
            title = "T", podcast = "P", positionMs = 0, durationMs = 0, isPlaying = false, speed = 1f,
            sleepActive = false, sleepMinutes = 15, rewindSeconds = 10, fastForwardSeconds = 30,
            buttons = setOf(PlayerControlButton.METRONOME), opacityPercent = 80, useCoverBackground = false,
            coverBitmap = null, metronomeOn = true, metronomeBpm = 172,
        )
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            WidgetShape.entries.forEach { shape ->
                val view = PodListenerWidget.buildRemoteViews(context, shape, snapshot)
                    .apply(context, android.widget.FrameLayout(context))
                val button = view.findViewById<android.view.View>(R.id.widget_btn_metronome)
                assertEquals(shape.name, android.view.View.VISIBLE, button.visibility)
                assertEquals(shape.name, "Stop metronome, 172 steps a minute", button.contentDescription)
            }
        }
        PodListenerWidget().onReceive(context, Intent(PodListenerWidget.ACTION_METRONOME))
        assertTrue(container.metronome.current.running)
        PodListenerWidget().onReceive(context, Intent(PodListenerWidget.ACTION_METRONOME))
        assertFalse(container.metronome.current.running)

        // Notification / Now Bar: the button sends the toggle command, its look follows the state.
        fun metronomeButton(on: Boolean) = PlaybackService.buildNotificationMediaButtons(
            setOf(PlayerControlButton.REWIND, PlayerControlButton.FAST_FORWARD, PlayerControlButton.METRONOME),
            10, 30, 1f, false, 15, metronomeOn = on,
        ).single { it.sessionCommand?.customAction == PlaybackService.ACTION_TOGGLE_METRONOME }
        assertEquals("Start metronome", metronomeButton(false).displayName.toString())
        assertEquals("Stop metronome", metronomeButton(true).displayName.toString())
    }

    @Test
    fun podcastSettingsInSettingsApplyToAllAndToNewSubscriptions() {
        val a = subscribe(FakeFeedFetcher.URL, "Alpha")
        val b = subscribe("https://test.example/b.xml", "Beta")
        // Beta differs from Alpha in one setting.
        runBlocking {
            val dao = container.database.feedDao()
            dao.update(dao.get(b)!!.copy(keepUpdated = false))
        }
        compose.setContent { PodListenerRoot(container) }
        compose.onNodeWithTag("nav_settings").performClick()
        compose.onNodeWithTag("settings_all_podcasts").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("bulk_settings_note"), 5_000)
        compose.onNodeWithText("Applies to all 2 podcasts", substring = true).assertExists()
        compose.onNodeWithText("Differs between podcasts", substring = true).performScrollTo().assertExists()

        compose.onNodeWithTag("feed_auto_download").performScrollTo().performClick()
        compose.onNodeWithTag("feed_notify").performScrollTo().performClick()
        compose.onNodeWithText("Save").performClick()

        compose.waitUntil(5_000) {
            runBlocking { container.feedRepository.getFeeds(listOf(a, b)) }.all { it.autoDownload && !it.notifyNewEpisodes }
        }
        val defaults = container.settings.current.podcastDefaults
        assertTrue(defaults.autoDownload)
        assertFalse(defaults.notifyNewEpisodes)
        // Untouched settings keep their defaults, and a setting that differed stays as each podcast had it.
        assertNull(defaults.speed)
        assertTrue(defaults.keepUpdated)
        val (alpha, beta) = runBlocking { listOf(container.feedRepository.getFeed(a)!!, container.feedRepository.getFeed(b)!!) }
        assertTrue(alpha.keepUpdated)
        assertFalse(beta.keepUpdated)

        // A podcast subscribed afterwards starts with them.
        val c = subscribe("https://test.example/c.xml", "Gamma")
        val gamma = runBlocking { container.feedRepository.getFeed(c) }!!
        assertTrue(gamma.autoDownload)
        assertFalse(gamma.notifyNewEpisodes)
        assertTrue(gamma.autoAddToInbox)
    }

    private fun androidx.compose.ui.test.junit4.ComposeContentTestRule.onAllNodesWithTagCount(tag: String) =
        onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().size
}
