package com.podlistener.wear

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.podlistener.metronome.Metronome
import com.podlistener.wear.ui.MainActivity
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runner.RunWith
import org.junit.runners.model.Statement

/** The watch's running metronome works on its own: no phone, nothing synced. */
@RunWith(AndroidJUnit4::class)
class MetronomeUiTest {
    private lateinit var container: WatchContainer

    private val setup = object : TestRule {
        override fun apply(base: Statement, description: Description) = object : Statement() {
            override fun evaluate() {
                container = installTestContainer()
                base.evaluate()
            }
        }
    }
    private val compose = createAndroidComposeRule<MainActivity>()

    @get:Rule
    val rules: RuleChain = RuleChain.outerRule(setup).around(compose)

    @After
    fun tearDown() {
        container.metronome.stop()
    }

    private fun openMetronomePage() {
        compose.onNodeWithTag("player").performTouchInput { swipeLeft() }
        compose.waitForIdle()
        compose.onNodeWithTag("queue").performTouchInput { swipeLeft() }
        compose.waitUntil(5_000) { compose.onAllNodes(hasTestTag("metronome_bpm")).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test
    fun startsAloneSetsPaceAndStops() {
        openMetronomePage()
        compose.onNodeWithTag("metronome_bpm").assertTextEquals("${Metronome.DEFAULT_BPM}")
        compose.onNodeWithTag("metronome_faster").performClick()
        compose.onNodeWithTag("metronome_faster").performClick()
        compose.onNodeWithTag("metronome_slower").performClick()
        compose.waitUntil(5_000) { container.metronome.current.bpm == Metronome.DEFAULT_BPM + 1 }
        compose.onNodeWithTag("metronome_bpm").assertTextEquals("${Metronome.DEFAULT_BPM + 1}")

        compose.onNodeWithTag("metronome_toggle").performClick()
        compose.waitUntil(5_000) { container.metronome.current.running }
        compose.onNodeWithTag("metronome_toggle").performClick()
        compose.waitUntil(5_000) { !container.metronome.current.running }
    }

    @Test
    fun vibrationOnlyAndNothingToStartWithBothOff() {
        openMetronomePage()
        compose.onNodeWithTag("metronome_vibrate").performClick()
        compose.onNodeWithTag("metronome_sound").performClick()
        compose.waitUntil(5_000) { container.metronome.current.vibrate && !container.metronome.current.sound }
        compose.onNodeWithTag("metronome_toggle").performClick()
        compose.waitUntil(5_000) { container.metronome.current.running }
        compose.onNodeWithTag("metronome_toggle").performClick()
        compose.waitUntil(5_000) { !container.metronome.current.running }

        // Turning off the only output while it runs stops it.
        compose.onNodeWithTag("metronome_toggle").performClick()
        compose.waitUntil(5_000) { container.metronome.current.running }
        compose.onNodeWithTag("metronome_vibrate").performClick()
        compose.waitUntil(5_000) { !container.metronome.current.vibrate && !container.metronome.current.running }

        // Neither sound nor vibration: the start button is off.
        compose.onNodeWithTag("metronome_toggle").performClick()
        compose.waitForIdle()
        assertFalse(container.metronome.current.running)
        compose.onNodeWithTag("metronome_sound").performClick()
        compose.waitUntil(5_000) { container.metronome.current.sound }
        assertTrue(!container.metronome.current.running)
        compose.onNodeWithTag("metronome").assertIsDisplayed()
    }
}
