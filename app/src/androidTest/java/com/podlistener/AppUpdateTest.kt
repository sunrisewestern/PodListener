package com.podlistener

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.podlistener.ui.PodListenerRoot
import com.podlistener.update.ReleaseInfo
import com.podlistener.update.UpdateState
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Settings → App updates, against a local stand-in for GitHub's releases API. Nothing is installed. */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class AppUpdateTest {

    @get:Rule val compose = createComposeRule()

    private val server = MockWebServer()
    private lateinit var container: AppContainer

    @Before
    fun setUp() {
        server.start()
        container = installTestContainer(FakeFeedFetcher(), latestReleaseUrl = server.url("/releases/latest").toString())
        container.appUpdater.setAutoCheck(true)
    }

    @After
    fun tearDown() {
        container.appUpdater.dismiss()
        container.appUpdater.setAutoCheck(true)
        compose.waitForIdle()
        server.shutdown()
        container.database.close()
    }

    private fun releaseJson(version: String) = """
        {"tag_name": "v$version", "draft": false, "prerelease": false,
         "body": "### New\n- **Put back** from History",
         "assets": [
           {"name": "PodListener-Wear-$version.apk", "size": 3, "browser_download_url": "${server.url("/wear.apk")}"},
           {"name": "PodListener-$version.apk", "size": 4, "browser_download_url": "${server.url("/phone.apk")}"},
           {"name": "SHA256SUMS.txt", "size": 10, "browser_download_url": "${server.url("/sums.txt")}"}
         ]}
    """

    private fun openUpdates() {
        compose.setContent { PodListenerRoot(container) }
        compose.waitUntilAtLeastOneExists(hasTestTag("nav_settings"), 5_000)
        compose.onNodeWithTag("nav_settings").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("settings_app_updates"), 5_000)
        compose.onNodeWithTag("settings_app_updates").performScrollTo().performClick()
    }

    @Test
    fun checkOffersANewerReleaseWithItsNotes() {
        server.enqueue(MockResponse().setBody(releaseJson("9.0.0")))
        openUpdates()
        compose.waitUntilAtLeastOneExists(hasText("PodListener 9.0.0"), 5_000)
        assertEquals("/releases/latest", server.takeRequest().path)
        compose.onNodeWithTag("update_notes").assertTextContains("• Put back from History", substring = true)
        compose.onNodeWithTag("update_install").assertExists()
        compose.onNodeWithText("Version 9.0.0 is available").assertExists() // the settings row

        compose.onNodeWithTag("update_later").performClick()
        compose.waitUntil(5_000) { container.appUpdater.state.value == UpdateState.Idle }
        compose.onNodeWithTag("update_dialog").assertDoesNotExist()
    }

    @Test
    fun checkSaysUpToDateAndTheDailyCheckCanBeTurnedOff() {
        server.enqueue(MockResponse().setBody(releaseJson(container.appUpdater.currentVersion)))
        openUpdates()
        compose.waitUntilAtLeastOneExists(hasText("is the latest", substring = true), 5_000)
        assertTrue(container.appUpdater.autoCheck.value)
        compose.onNodeWithTag("update_auto_check").performClick()
        compose.waitUntil(2_000) { !container.appUpdater.autoCheck.value }
        compose.onNodeWithTag("update_ok").performClick()
        compose.onNodeWithTag("update_dialog").assertDoesNotExist()
    }

    @Test
    fun aDamagedDownloadIsNotInstalled() {
        val release = ReleaseInfo.parse(releaseJson("9.0.0"))!!
        server.enqueue(MockResponse().setBody("${"0".repeat(64)}  PodListener-9.0.0.apk\n"))
        server.enqueue(MockResponse().setBody("fake"))
        compose.setContent { PodListenerRoot(container) }
        container.appUpdater.install(release)
        compose.waitUntilAtLeastOneExists(hasText("damaged", substring = true), 10_000)
        compose.onNodeWithText("Update failed").assertExists()
        assertEquals("/sums.txt", server.takeRequest().path)
        assertEquals("/phone.apk", server.takeRequest().path)
        compose.onNodeWithText("Close").performClick()
        compose.waitUntil(5_000) { container.appUpdater.state.value == UpdateState.Idle }
    }
}
