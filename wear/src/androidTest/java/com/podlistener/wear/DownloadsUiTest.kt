package com.podlistener.wear

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.Configuration
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import com.podlistener.wear.data.DownloadStatus
import com.podlistener.wear.ui.MainActivity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runner.RunWith
import org.junit.runners.model.Statement

/** Downloading from the Queue page and the watch's Settings screen. */
@RunWith(AndroidJUnit4::class)
class DownloadsUiTest {
    private lateinit var container: WatchContainer

    private val seed = object : TestRule {
        override fun apply(base: Statement, description: Description) = object : Statement() {
            override fun evaluate() {
                val context = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
                WorkManagerTestInitHelper.initializeTestWorkManager(
                    context, Configuration.Builder().setExecutor(SynchronousExecutor()).build(),
                )
                container = installTestContainer()
                runBlocking { container.repository.apply(snapshot()) }
                base.evaluate()
            }
        }
    }
    private val compose = createAndroidComposeRule<MainActivity>()

    @get:Rule
    val rules: RuleChain = RuleChain.outerRule(seed).around(compose)

    private fun openQueue() {
        compose.onNodeWithTag("player").performTouchInput { swipeLeft() }
        compose.waitForIdle()
    }

    @Test
    fun downloadFromTheQueuePage() {
        openQueue()
        compose.onNodeWithTag("queue_download_1").performClick()
        compose.waitUntil(3_000) { runBlocking { container.downloads.get("https://example.com/1.mp3") } != null }
        val row = runBlocking { container.downloads.get("https://example.com/1.mp3") }!!
        assertEquals(false, row.auto)
        assertEquals(DownloadStatus.QUEUED.name, row.status)
        // Tapping again cancels.
        compose.onNodeWithTag("queue_download_1").performClick()
        compose.waitUntil(3_000) { runBlocking { container.downloads.get("https://example.com/1.mp3") } == null }
    }

    @Test
    fun downloadFromEpisodeDetail() {
        openQueue()
        compose.onNodeWithTag("queue_item_2").performClick()
        compose.onNodeWithTag("episode").performScrollToNode(hasTestTag("episode_download"))
        compose.onNodeWithTag("episode_download").assertTextContains("Download")
        compose.onNodeWithTag("episode_download").performClick()
        compose.waitUntil(3_000) { runBlocking { container.downloads.get("https://example.com/2.mp3") } != null }
        compose.onNodeWithTag("episode_download").assertTextContains("Cancel download")
    }

    @Test
    fun settingsScreen() {
        openQueue()
        compose.onNodeWithTag("queue").performScrollToNode(hasTestTag("open_settings"))
        compose.onNodeWithTag("open_settings").performClick()
        compose.onNodeWithTag("settings_auto").assertIsDisplayed()
        compose.onNodeWithTag("settings_auto").performClick() // on
        compose.waitUntil(2_000) { container.settings.current.autoDownload }
        compose.onNodeWithTag("settings_count_up").performClick()
        compose.waitUntil(2_000) { container.settings.current.autoDownloadCount == 4 }
        compose.onNodeWithTag("settings_count").assertTextContains("4 episodes")
        compose.onNodeWithTag("settings").performScrollToNode(hasTestTag("settings_cap"))
        compose.onNodeWithTag("settings_cap").performClick()
        compose.waitUntil(2_000) { container.settings.current.storageCapMb == 4096 }
    }
}
