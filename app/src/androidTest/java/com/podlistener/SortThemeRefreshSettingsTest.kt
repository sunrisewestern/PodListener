package com.podlistener

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.podlistener.data.SubscribeResult
import com.podlistener.refresh.RefreshWorker
import com.podlistener.settings.SubscriptionSort
import com.podlistener.settings.ThemeMode
import com.podlistener.ui.PodListenerRoot
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Subscriptions sort, theme, daily refresh time and playback settings. */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class SortThemeRefreshSettingsTest {

    @get:Rule val compose = createComposeRule()

    private val fetcher = FakeFeedFetcher()
    private lateinit var container: AppContainer
    private val feedIds = mutableMapOf<String, Long>()

    @Before
    fun setUp() {
        container = installTestContainer(fetcher)
    }

    @After
    fun tearDown() {
        // Put the emulator's refresh schedule back to the default interval.
        RefreshWorker.schedule(InstrumentationRegistry.getInstrumentation().targetContext, 6, replace = true)
        compose.waitForIdle()
        container.database.close()
    }

    private fun subscribe(name: String, url: String, xml: String) = runBlocking {
        fetcher.feeds[url] = xml
        feedIds[name] = (container.feedRepository.subscribe(url) as SubscribeResult.Subscribed).feedId
    }

    private fun tileLeft(name: String) =
        compose.onNodeWithTag("feed_tile_${feedIds.getValue(name)}").getUnclippedBoundsInRoot().left

    @Test
    fun subscriptionsSortByRecentUpdate() {
        subscribe("alpha", FakeFeedFetcher.URL, FakeFeedFetcher.rss("Alpha Cast", "a1" to "Alpha one"))
        subscribe("zulu", "https://test.example/z.xml", FakeFeedFetcher.rss("Zulu Cast", "z1" to "Zulu one"))
        // Zulu has the newest episode.
        container.database.openHelper.writableDatabase.execSQL(
            "UPDATE episode SET pubDate = 1900000000000 WHERE feedId = ${feedIds.getValue("zulu")}",
        )
        compose.setContent { PodListenerRoot(container) }
        compose.onNodeWithTag("nav_subscriptions").performClick()
        compose.waitUntilAtLeastOneExists(hasText("Zulu Cast"), 5_000)
        // By title: Alpha first.
        assertTrue(tileLeft("alpha") < tileLeft("zulu"))

        compose.onNodeWithTag("subscriptions_sort").performClick()
        compose.onNodeWithTag("subscriptions_sort_RECENT_UPDATE").performClick()
        compose.waitUntil(5_000) { container.settings.current.subscriptionSort == SubscriptionSort.RECENT_UPDATE }
        compose.waitUntil(5_000) { tileLeft("zulu") < tileLeft("alpha") }

        compose.onNodeWithTag("subscriptions_sort").performClick()
        compose.onNodeWithTag("subscriptions_sort_TITLE").performClick()
        compose.waitUntil(5_000) { tileLeft("alpha") < tileLeft("zulu") }
    }

    @Test
    fun themeSetting() {
        compose.setContent { PodListenerRoot(container) }
        compose.onNodeWithTag("nav_settings").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("settings_category_interface"), 5_000)
        compose.onNodeWithTag("settings_category_interface").performClick()

        compose.waitUntilAtLeastOneExists(hasTestTag("setting_theme"), 5_000)
        compose.onNodeWithText("Follow system").assertExists()
        compose.onNodeWithTag("setting_theme").performClick()
        compose.onNodeWithTag("setting_theme_DARK").performClick()
        compose.waitUntil(5_000) { container.settings.current.themeMode == ThemeMode.DARK }
        compose.onNodeWithTag("setting_theme").performClick()
        compose.onNodeWithTag("setting_theme_LIGHT").performClick()
        compose.waitUntil(5_000) { container.settings.current.themeMode == ThemeMode.LIGHT }
    }

    @Test
    fun refreshDailyAtSeveralTimes() {
        compose.setContent { PodListenerRoot(container) }
        compose.onNodeWithTag("nav_settings").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("settings_category_downloads"), 5_000)
        compose.onNodeWithTag("settings_category_downloads").performClick()

        compose.waitUntilAtLeastOneExists(hasTestTag("setting_refresh_interval"), 5_000)
        compose.onNodeWithTag("setting_refresh_interval").performClick()
        compose.onNodeWithTag("setting_refresh_daily").performClick()
        // With no times yet, the time picker opens straight away.
        compose.onNodeWithTag("auto_sleep_hour_field").performTextReplacement("7")
        compose.onNodeWithTag("auto_sleep_minute_field").performTextReplacement("30")
        compose.onNodeWithTag("auto_sleep_time_save").performClick()
        compose.onNodeWithTag("refresh_time_add").performClick()
        compose.onNodeWithTag("auto_sleep_hour_field").performTextReplacement("18")
        compose.onNodeWithTag("auto_sleep_minute_field").performTextReplacement("05")
        compose.onNodeWithTag("auto_sleep_time_save").performClick()
        compose.onNodeWithTag("refresh_time_add").performClick()
        compose.onNodeWithTag("auto_sleep_hour_field").performTextReplacement("12")
        compose.onNodeWithTag("auto_sleep_minute_field").performTextReplacement("00")
        compose.onNodeWithTag("auto_sleep_time_save").performClick()
        compose.onNodeWithTag("refresh_times_save").performClick()
        compose.waitUntil(5_000) { container.settings.current.refreshDailyTimes == listOf(7 * 60 + 30, 12 * 60, 18 * 60 + 5) }
        compose.waitUntilAtLeastOneExists(hasText("Every day at 7:30, 12:00, 18:05"), 5_000)

        // Remove one.
        compose.onNodeWithTag("setting_refresh_interval").performClick()
        compose.onNodeWithTag("setting_refresh_daily").performClick()
        compose.onNodeWithTag("refresh_time_remove_720").performClick()
        compose.onNodeWithTag("refresh_times_save").performClick()
        compose.waitUntil(5_000) { container.settings.current.refreshDailyTimes == listOf(7 * 60 + 30, 18 * 60 + 5) }
        compose.waitUntilAtLeastOneExists(hasText("Every day at 7:30, 18:05"), 5_000)

        // Picking an interval again turns the daily times off.
        compose.onNodeWithTag("setting_refresh_interval").performClick()
        compose.onNodeWithTag("setting_refresh_interval_12").performClick()
        compose.waitUntil(5_000) {
            container.settings.current.refreshDailyTimes.isEmpty() && container.settings.current.refreshIntervalHours == 12
        }
    }

    @Test
    fun twentySecondRewindAndFastForward() {
        compose.setContent { PodListenerRoot(container) }
        compose.onNodeWithTag("nav_settings").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("settings_category_playback"), 5_000)
        compose.onNodeWithTag("settings_category_playback").performClick()

        compose.waitUntilAtLeastOneExists(hasTestTag("setting_rewind_seconds"), 5_000)
        compose.onNodeWithTag("setting_rewind_seconds").performScrollTo().performClick()
        compose.onNodeWithTag("setting_rewind_seconds_20").performClick()
        compose.waitUntil(5_000) { container.settings.current.rewindSeconds == 20 }
        compose.onNodeWithTag("setting_fast_forward_seconds").performScrollTo().performClick()
        compose.onNodeWithTag("setting_fast_forward_seconds_20").performClick()
        compose.waitUntil(5_000) { container.settings.current.fastForwardSeconds == 20 }
    }

    @Test
    fun volumeNormalizationSwitch() {
        compose.setContent { PodListenerRoot(container) }
        compose.onNodeWithTag("nav_settings").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("settings_category_playback"), 5_000)
        compose.onNodeWithTag("settings_category_playback").performClick()

        compose.waitUntilAtLeastOneExists(hasTestTag("setting_volume_normalization"), 5_000)
        val before = container.settings.current.volumeNormalization
        compose.onNodeWithTag("setting_volume_normalization").performScrollTo().performClick()
        compose.waitUntil(5_000) { container.settings.current.volumeNormalization == !before }
        compose.onNodeWithTag("setting_volume_normalization").performClick()
        compose.waitUntil(5_000) { container.settings.current.volumeNormalization == before }
    }

    @Test
    fun captionEngineAndLanguageChoicesShowWithLiveCaptions() {
        container.settings.update { it.copy(liveCaptions = false, captionEngine = "android", captionLanguage = "auto") }
        compose.setContent { PodListenerRoot(container) }
        compose.onNodeWithTag("nav_settings").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("settings_category_playback"), 5_000)
        compose.onNodeWithTag("settings_category_playback").performClick()

        compose.waitUntilAtLeastOneExists(hasTestTag("setting_live_captions"), 5_000)
        compose.onNodeWithTag("setting_live_captions").performScrollTo()
        assertTrue(compose.onAllNodes(hasTestTag("setting_caption_language")).fetchSemanticsNodes().isEmpty())
        assertTrue(compose.onAllNodes(hasTestTag("setting_caption_engine")).fetchSemanticsNodes().isEmpty())

        compose.onNodeWithTag("setting_live_captions").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("setting_caption_language"), 5_000)
        compose.onNodeWithTag("setting_caption_language").performScrollTo().assertTextContains("Auto (English, Mandarin or Cantonese online)")
        compose.onNodeWithTag("setting_caption_language").performClick()
        compose.onNodeWithTag("setting_caption_language_zh").performClick()
        compose.waitUntil(5_000) { container.settings.current.captionLanguage == "zh" }
        compose.onNodeWithTag("setting_caption_language").assertTextContains("Chinese (Mandarin)")
        compose.onNodeWithTag("setting_caption_language").performClick()
        compose.onNodeWithTag("setting_caption_language_yue").performClick()
        compose.waitUntil(5_000) { container.settings.current.captionLanguage == "yue" }
        compose.onNodeWithTag("setting_caption_language").assertTextContains("Cantonese (online via Google)")

        compose.onNodeWithTag("setting_caption_engine").performScrollTo().assertTextContains("Android speech recognizer")
        compose.onNodeWithTag("setting_caption_engine").performClick()
        compose.onNodeWithTag("setting_caption_engine_mlkit_advanced").performClick()
        compose.waitUntil(5_000) { container.settings.current.captionEngine == "mlkit_advanced" }
        compose.onNodeWithTag("setting_caption_engine").assertTextContains("ML Kit advanced (Gemini Nano)")
        container.settings.update { it.copy(liveCaptions = false, captionEngine = "android", captionLanguage = "auto") }
    }
}
