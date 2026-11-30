package net.belllap.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import com.github.takahirom.roborazzi.captureRoboImage
import net.belllap.core.model.BellSensitivity
import net.belllap.core.statemachine.State
import net.belllap.session.BellStatus
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class StandbyScreenTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val listening = BellStatus(listening = true, classifier = "yamnet", sensitivity = BellSensitivity.MEDIUM)

    @Test
    fun standbyShowsTheBigBellNowButtonAndListeningStatus() {
        var bellNow = 0
        var stop = 0
        composeRule.setContent { StandbyScreen(State.Standby, listening, { bellNow++ }, { stop++ }) }
        composeRule.onNodeWithTag(TestTags.STATUS_MODE).assertTextContains("STANDBY")
        composeRule.onNodeWithTag(TestTags.BELL_STATUS)
            .assertTextContains("Listening for the bell (Medium sensitivity)")
        composeRule.onNodeWithTag(TestTags.BELL_NOW_BUTTON).assertIsDisplayed().performClick()
        composeRule.onNodeWithTag(TestTags.STOP_BUTTON).performClick()
        assertEquals(1, bellNow)
        assertEquals(1, stop)
    }

    @Test
    fun stopInArmedNeedsConfirmationAndDismissKeepsTheSession() {
        var stop = 0
        composeRule.setContent { StandbyScreen(State.Armed, listening, {}, { stop++ }) }
        composeRule.onNodeWithTag(TestTags.STOP_BUTTON).performClick()
        composeRule.onNodeWithTag(TestTags.STOP_DIALOG).assertIsDisplayed()
        assertEquals(0, stop)
        composeRule.onNodeWithTag(TestTags.STOP_DISMISS_BUTTON).performClick()
        composeRule.onNodeWithTag(TestTags.STOP_DIALOG).assertDoesNotExist()
        assertEquals(0, stop)
        composeRule.onNodeWithTag(TestTags.STOP_BUTTON).performClick()
        composeRule.onNodeWithTag(TestTags.STOP_CONFIRM_BUTTON).performClick()
        assertEquals(1, stop)
    }

    @Test
    fun acquisitionStopDialogSaysItEndsTheRecording() {
        composeRule.setContent { StandbyScreen(State.Acquisition(flagVisible = false), listening, {}, {}) }
        composeRule.onNodeWithTag(TestTags.STOP_BUTTON).performClick()
        composeRule.onNodeWithTag(TestTags.STOP_CONFIRM_BUTTON).assertTextContains("Stop recording")
        assertEquals("Stop the session?", stopDialogCopy(State.Armed).title)
        assertEquals("Stop recording?", stopDialogCopy(State.Acquisition(flagVisible = false)).title)
    }

    @Test
    fun stopInAcquisitionNeedsConfirmation() {
        var stop = 0
        composeRule.setContent { StandbyScreen(State.Acquisition(flagVisible = false), listening, {}, { stop++ }) }
        composeRule.onNodeWithTag(TestTags.STOP_BUTTON).performClick()
        assertEquals(0, stop)
        composeRule.onNodeWithTag(TestTags.STOP_CONFIRM_BUTTON).performClick()
        assertEquals(1, stop)
    }

    @Test
    fun stopInStandbyAndArmingActsAtOnce() {
        var stop = 0
        var state by mutableStateOf<State>(State.Standby)
        composeRule.setContent { StandbyScreen(state, listening, {}, { stop++ }) }
        composeRule.onNodeWithTag(TestTags.STOP_BUTTON).performClick()
        composeRule.onNodeWithTag(TestTags.STOP_DIALOG).assertDoesNotExist()
        assertEquals(1, stop)
        state = State.Arming
        composeRule.onNodeWithTag(TestTags.STOP_BUTTON).performClick()
        assertEquals(2, stop)
    }

    @Test
    fun modeChipTextHasAtLeast4Point5ToOneContrast() {
        listOf("STANDBY", "ARMING", "ARMED", "ACQUISITION").forEach { mode ->
            val c = modeChipColors(mode)
            val ratio = contrastRatio(c.container, c.content)
            assert(ratio >= 4.5) { "$mode contrast $ratio" }
        }
    }

    @Test
    fun bellNowIsOnlyInStandby() {
        composeRule.setContent { StandbyScreen(State.Arming, listening, {}, {}) }
        composeRule.onNodeWithTag(TestTags.BELL_NOW_BUTTON).assertDoesNotExist()
        composeRule.onNodeWithTag(TestTags.STATUS_MODE).assertTextContains("ARMING")
    }

    @Test
    fun recordNowIsOnlyInArmedAndShowsTheNotice() {
        var record = 0
        var state by mutableStateOf<State>(State.Armed)
        composeRule.setContent {
            StandbyScreen(state, listening, {}, {}, onRecordNow = { record++ }, notice = "Not enough free storage.")
        }
        composeRule.onNodeWithTag(TestTags.RECORD_NOW_BUTTON).assertIsDisplayed().performClick()
        composeRule.onNodeWithTag(TestTags.RECORD_NOTICE).assertTextContains("Not enough free storage.")
        assertEquals(1, record)
        composeRule.onNodeWithTag(TestTags.BELL_NOW_BUTTON).assertDoesNotExist()
        state = State.Standby
        composeRule.onNodeWithTag(TestTags.RECORD_NOW_BUTTON).assertDoesNotExist()
        state = State.Acquisition(flagVisible = false)
        composeRule.onNodeWithTag(TestTags.RECORD_NOW_BUTTON).assertDoesNotExist()
        composeRule.onNodeWithTag(TestTags.STOP_BUTTON).assertIsDisplayed()
    }

    @Test
    fun statusExplainsWhenDetectionIsOffBrokenOrModelless() {
        assertEquals("Bell detection is off. Use Bell now.", statusLine(State.Standby, BellStatus()))
        assertEquals(
            "Bell detection stopped: mic busy. Use Bell now.",
            statusLine(State.Standby, BellStatus(error = "mic busy")),
        )
        assertEquals(
            "Listening for the bell (High sensitivity, no model: spectral gate only)",
            statusLine(State.Standby, BellStatus(true, "stage0-only", BellSensitivity.HIGH)),
        )
        assertEquals("Armed. Waiting for the chequered flag.", statusLine(State.Armed, listening))
        assertEquals("Recording the finish.", statusLine(State.Acquisition(flagVisible = true), listening))
    }

    @Test
    fun standbyScreenshot() {
        composeRule.setContent { StandbyScreen(State.Standby, listening, {}, {}) }
        composeRule.onNodeWithTag(TestTags.STANDBY_SCREEN).captureRoboImage("src/test/screenshots/standby_screen.png")
    }

    @Test
    fun armingScreenshot() {
        composeRule.setContent { StandbyScreen(State.Arming, listening, {}, {}) }
        composeRule.onNodeWithTag(TestTags.STANDBY_SCREEN).captureRoboImage("src/test/screenshots/standby_arming.png")
    }

    @Test
    fun acquisitionStopConfirmScreenshot() {
        composeRule.setContent { StandbyScreen(State.Acquisition(flagVisible = false), listening, {}, {}) }
        composeRule.onNodeWithTag(TestTags.STOP_BUTTON).performClick()
        composeRule.onNodeWithTag(TestTags.STOP_DIALOG).assertIsDisplayed()
        composeRule.onRoot().captureRoboImage("src/test/screenshots/standby_stop_confirm_acquisition.png")
    }

    @Test
    fun acquisitionScreenshot() {
        composeRule.setContent { StandbyScreen(State.Acquisition(flagVisible = false), listening, {}, {}) }
        composeRule.onNodeWithTag(TestTags.STANDBY_SCREEN)
            .captureRoboImage("src/test/screenshots/standby_acquisition.png")
    }

    @Test
    fun stopConfirmationScreenshot() {
        composeRule.setContent { StandbyScreen(State.Armed, listening, {}, {}) }
        composeRule.onNodeWithTag(TestTags.STOP_BUTTON).performClick()
        composeRule.onNodeWithTag(TestTags.STOP_DIALOG).assertIsDisplayed()
        composeRule.onRoot().captureRoboImage("src/test/screenshots/standby_stop_confirm.png")
    }

    @Test
    fun armedScreenshot() {
        composeRule.setContent { StandbyScreen(State.Armed, listening, {}, {}) }
        composeRule.onNodeWithTag(TestTags.STANDBY_SCREEN).captureRoboImage("src/test/screenshots/standby_armed.png")
    }
}
