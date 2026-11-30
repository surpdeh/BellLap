package net.belllap.ui

import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.SaverScope
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import com.github.takahirom.roborazzi.captureRoboImage
import net.belllap.core.model.BellSensitivity
import net.belllap.core.model.CameraCapabilities
import net.belllap.core.model.CameraFacing
import net.belllap.core.model.CaptureSettings
import net.belllap.core.model.FinishLine
import net.belllap.core.model.NormPoint
import net.belllap.core.model.OutputSize
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SetupScreenTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    // 30 fps only, 720p and 1080p only: the 60 fps and 2160p chips must be disabled.
    private val caps = CameraCapabilities(
        outputSizes = listOf(OutputSize(1280, 720), OutputSize(1920, 1080)),
        fpsRanges = listOf(15..30),
    )

    @Composable
    private fun Screen(
        permission: PermissionUi = PermissionUi.GRANTED,
        settingsOpen: Boolean = false,
        settings: CaptureSettings = CaptureSettings(),
        onChange: (CaptureSettings) -> Unit = {},
        onLine: (FinishLine?) -> Unit = {},
        onStandby: () -> Unit = {},
        facings: Set<CameraFacing>? = null,
        onDetect: suspend () -> DetectOutcome = { DetectOutcome(null, "") },
        onReview: (() -> Unit)? = null,
        onReport: (() -> Unit)? = null,
    ) = SetupScreen(
        settings = settings,
        capabilities = caps,
        facings = facings,
        permission = permission,
        settingsOpen = settingsOpen,
        onSettingsOpenChange = {},
        onSettingsChange = onChange,
        onFinishLineChange = onLine,
        onRequestPermissions = {},
        onOpenSystemSettings = {},
        onStandby = onStandby,
        onDetectLine = onDetect,
        onReview = onReview,
        onReportProblem = onReport,
        preview = { CameraPreviewPlaceholder() },
    )

    @Test
    fun showsSetupScreenWithPreviewAndNoModeChip() {
        composeRule.setContent { Screen() }

        composeRule.onNodeWithTag(TestTags.SETUP_SCREEN).assertIsDisplayed()
        composeRule.onNodeWithTag(TestTags.CAMERA_PREVIEW_PLACEHOLDER).assertIsDisplayed()
        // The SETUP chip did nothing, and Standby has its own chip.
        composeRule.onNodeWithTag(TestTags.STATUS_OVERLAY).assertDoesNotExist()
        composeRule.onNodeWithTag(TestTags.STATUS_MODE).assertDoesNotExist()
    }

    private fun bounds(tag: String) = composeRule.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot

    private val railTags = listOf(
        TestTags.SETTINGS_BUTTON,
        TestTags.LINE_BUTTON,
        TestTags.STANDBY_BUTTON,
        TestTags.REVIEW_BUTTON,
    )

    @Test
    @Config(qualifiers = LANDSCAPE)
    fun landscapeRailRunsDownTheRightEdgeInOrder() {
        composeRule.setContent { Screen(onReview = {}, onReport = {}) }
        val screen = bounds(TestTags.SETUP_SCREEN)
        val rail = railTags.map { bounds(it) }
        for (b in rail) assertTrue("$b is in the right-hand fifth of $screen", b.left > screen.right * 0.8f)
        assertEquals("one column", 1, rail.map { it.center.x.toInt() / 4 }.toSet().size)
        assertTrue("top to bottom", rail.zipWithNext().all { (a, b) -> a.bottom <= b.top })
        val standby = rail[2]
        assertEquals("round shutter", standby.width, standby.height, 1f)
        assertTrue("the shutter is large: $standby", standby.width >= 64f * density)
        // The report button sits in the opposite corner and the left of the preview stays free.
        val report = bounds(TestTags.REPORT_BUTTON)
        assertTopLeft(report, screen)
        composeRule.onNodeWithTag(TestTags.STANDBY_HINT).assertIsDisplayed()
        assertTrue("the hint stays left of the rail", bounds(TestTags.STANDBY_HINT).right <= rail.minOf { it.left })
    }

    @Test
    @Config(qualifiers = PORTRAIT)
    fun portraitRailRunsAlongTheBottomEdgeInOrder() {
        composeRule.setContent { Screen(onReview = {}, onReport = {}) }
        val screen = bounds(TestTags.SETUP_SCREEN)
        val rail = railTags.map { bounds(it) }
        for (b in rail) assertTrue("$b is in the bottom fifth of $screen", b.top > screen.bottom * 0.8f)
        assertEquals("one row", 1, rail.map { it.center.y.toInt() / 4 }.toSet().size)
        assertTrue("left to right", rail.zipWithNext().all { (a, b) -> a.right <= b.left })
        val standby = rail[2]
        assertEquals("round shutter", standby.width, standby.height, 1f)
        val report = bounds(TestTags.REPORT_BUTTON)
        assertTopLeft(report, screen)
        val hint = bounds(TestTags.STANDBY_HINT)
        assertTrue("the hint sits above the rail: $hint", hint.bottom <= rail.minOf { it.top })
    }

    @Test
    @Config(qualifiers = PORTRAIT)
    fun portraitEditingRailKeepsSetInTheShutterPosition() {
        composeRule.setContent { Screen(settings = CaptureSettings(finishLine = stored), onReview = {}, onReport = {}) }
        val shutter = bounds(TestTags.STANDBY_BUTTON)
        composeRule.onNodeWithTag(TestTags.LINE_BUTTON).performClick()
        assertEquals(shutter, bounds(TestTags.LINE_SET_BUTTON))
        val screen = bounds(TestTags.SETUP_SCREEN)
        val tip = bounds(TestTags.LINE_TIP)
        for (tag in listOf(TestTags.LINE_CANCEL_BUTTON, TestTags.DETECT_BUTTON, TestTags.LINE_CLEAR_BUTTON)) {
            val b = bounds(tag)
            assertTrue("$tag is in the bottom rail: $b", b.top > screen.bottom * 0.8f)
            assertTrue("$tag clears the tip $tip", b.top >= tip.bottom)
        }
    }

    @Test
    @Config(qualifiers = LANDSCAPE)
    fun landscapeEditingRailKeepsSetInTheShutterPosition() {
        composeRule.setContent { Screen(settings = CaptureSettings(finishLine = stored), onReview = {}) }
        val shutter = bounds(TestTags.STANDBY_BUTTON)
        composeRule.onNodeWithTag(TestTags.LINE_BUTTON).performClick()
        assertEquals(shutter, bounds(TestTags.LINE_SET_BUTTON))
        val tip = bounds(TestTags.LINE_TIP)
        for (tag in listOf(TestTags.LINE_CANCEL_BUTTON, TestTags.DETECT_BUTTON, TestTags.LINE_CLEAR_BUTTON)) {
            assertTrue("$tag does not touch the tip", !bounds(tag).overlaps(tip))
        }
    }

    @Test
    @Config(qualifiers = LANDSCAPE)
    fun clearAppearingDoesNotMoveSet() {
        composeRule.setContent { Screen(onReview = {}) }
        composeRule.onNodeWithTag(TestTags.LINE_BUTTON).performClick()
        val before = bounds(TestTags.LINE_SET_BUTTON)
        drawVerticalLine()
        composeRule.onNodeWithTag(TestTags.LINE_CLEAR_BUTTON).assertIsDisplayed()
        assertEquals(before, bounds(TestTags.LINE_SET_BUTTON))
    }

    @Test
    @Config(qualifiers = PORTRAIT)
    fun portraitSettingsPanelStaysAboveTheRail() {
        composeRule.setContent { Screen(settingsOpen = true, onReview = {}, onReport = {}) }
        val panel = bounds(TestTags.SETTINGS_OVERLAY)
        for (tag in railTags) assertTrue("panel $panel clears $tag", panel.bottom <= bounds(tag).top)
    }

    @Test
    @Config(qualifiers = LANDSCAPE)
    fun landscapeSettingsPanelStaysLeftOfTheRail() {
        composeRule.setContent { Screen(settingsOpen = true, onReview = {}, onReport = {}) }
        val panel = bounds(TestTags.SETTINGS_OVERLAY)
        for (tag in railTags) assertTrue("panel $panel clears $tag", panel.right <= bounds(tag).left)
    }

    @Test
    fun reviewSlotIsAbsentWithoutAHost() {
        composeRule.setContent { Screen() }
        composeRule.onNodeWithTag(TestTags.REVIEW_BUTTON).assertDoesNotExist()
        composeRule.onNodeWithTag(TestTags.REPORT_BUTTON).assertDoesNotExist()
    }

    @Test
    fun settingsOverlayDisablesUnsupportedOptions() {
        composeRule.setContent { Screen(settingsOpen = true) }

        composeRule.onNodeWithTag(TestTags.SETTINGS_OVERLAY).assertIsDisplayed()
        composeRule.onNodeWithTag("chip_60 fps").assertIsNotEnabled()
        composeRule.onNodeWithTag("chip_2160p").assertIsNotEnabled()
    }

    @Test
    fun settingsOverlayOffersOnlyCamerasTheDeviceHas() {
        composeRule.setContent { Screen(settingsOpen = true, facings = setOf(CameraFacing.BACK)) }

        composeRule.onNodeWithTag("chip_Back").assertIsEnabled()
        composeRule.onNodeWithTag("chip_Front").assertIsNotEnabled()
    }

    @Test
    fun settingsAreGroupedUnderFiveHeadingsInOrder() {
        composeRule.setContent { Screen(settingsOpen = true, settings = CaptureSettings(alertVolumePercent = 70)) }
        val groups = listOf(
            "Camera" to listOf("chip_Back", "chip_1080p", "chip_30 fps"),
            "Detection" to listOf(TestTags.TOGGLE_BELL, "chip_Low", TestTags.TOGGLE_FLAG, TestTags.FLAG_TIMEOUT_SLIDER),
            "Alerts" to listOf(
                TestTags.TOGGLE_ARMED_BEEPS, TestTags.TOGGLE_BEEPS, TestTags.TOGGLE_STAND_DOWN_CHIME,
                TestTags.TOGGLE_VOLUME, TestTags.VOLUME_SLIDER,
            ),
            "Volume keys" to listOf("chip_Up: Off", "chip_Down: Off"),
            "Advanced" to listOf(TestTags.TOGGLE_SCREEN_LOCK, TestTags.SELF_TEST_BUTTON),
        )
        // The whole column is composed, scrolled out of view or not, so layout positions compare directly.
        fun top(tag: String) =
            composeRule.onNodeWithTag(tag).fetchSemanticsNode().layoutInfo.coordinates.positionInRoot().y
        var previousLast = Float.NEGATIVE_INFINITY
        for ((title, tags) in groups) {
            val heading = TestTags.SETTINGS_SECTION_PREFIX + title
            composeRule.onNodeWithTag(heading).assertTextEquals(title)
            assertTrue("$title follows the previous group", top(heading) > previousLast)
            tags.forEach { assertTrue("$it sits under $title", top(it) > top(heading)) }
            previousLast = tags.maxOf(::top)
        }
    }

    @Test
    fun togglingAutomationEmitsUpdatedSettings() {
        var latest: CaptureSettings? = null
        composeRule.setContent { Screen(settingsOpen = true, onChange = { latest = it }) }

        composeRule.onNodeWithTag(TestTags.TOGGLE_BELL).performScrollTo().performClick()
        assertEquals(CaptureSettings(bellAutomation = false), latest)
        composeRule.onNodeWithTag(TestTags.TOGGLE_VOLUME).performScrollTo().performClick()
        assertEquals(80, latest?.alertVolumePercent)
    }

    @Test
    fun eachAlertToggleSwitchesOneCue() {
        var latest: CaptureSettings? = null
        composeRule.setContent { Screen(settingsOpen = true, onChange = { latest = it }) }

        composeRule.onNodeWithTag(TestTags.TOGGLE_ARMED_BEEPS).performScrollTo().performClick()
        assertEquals(CaptureSettings(armedBeeps = false), latest)
        composeRule.onNodeWithTag(TestTags.TOGGLE_STAND_DOWN_CHIME).performScrollTo().performClick()
        assertEquals(CaptureSettings(standDownChime = false), latest)
        composeRule.onNodeWithTag(TestTags.TOGGLE_BEEPS).performScrollTo().performClick()
        assertEquals(CaptureSettings(crossingBeeps = false), latest)
    }

    @Test
    fun bellSensitivityChipsSetTheSettingAndFollowTheBellToggle() {
        var latest: CaptureSettings? = null
        composeRule.setContent { Screen(settingsOpen = true, onChange = { latest = it }) }
        composeRule.onNodeWithTag("chip_High").performScrollTo().performClick()
        assertEquals(BellSensitivity.HIGH, latest?.bellSensitivity)
    }

    @Test
    fun sensitivityChipsAreDisabledWhenBellDetectionIsOff() {
        composeRule.setContent { Screen(settingsOpen = true, settings = CaptureSettings(bellAutomation = false)) }
        composeRule.onNodeWithTag("chip_Low").assertIsNotEnabled()
    }

    @Test
    fun standbyButtonStartsStandbyOnceALineIsSet() {
        var standby = 0
        composeRule.setContent { Screen(settings = CaptureSettings(finishLine = stored), onStandby = { standby++ }) }
        composeRule.onNodeWithTag(TestTags.STANDBY_BUTTON).assertIsDisplayed().assertIsEnabled().performClick()
        assertEquals(1, standby)
        composeRule.onNodeWithTag(TestTags.STANDBY_HINT).assertDoesNotExist()
    }

    @Test
    fun standbyIsDisabledWithoutALineAndTheHintPointsAtTheLineButton() {
        var standby = 0
        composeRule.setContent { Screen(onStandby = { standby++ }) }
        composeRule.onNodeWithTag(TestTags.STANDBY_BUTTON).assertIsDisplayed().assertIsNotEnabled().performClick()
        assertEquals(0, standby)
        composeRule.onNodeWithTag(TestTags.STANDBY_HINT).assertIsDisplayed()
            .assertTextEquals("Set the finish line to unlock standby")
        composeRule.onNodeWithTag(TestTags.LINE_BUTTON).assertIsEnabled()
    }

    @Test
    fun settingTheLineUnlocksStandby() {
        var settings by mutableStateOf(CaptureSettings())
        composeRule.setContent { Screen(settings = settings, onLine = { settings = settings.copy(finishLine = it) }) }
        composeRule.onNodeWithTag(TestTags.STANDBY_BUTTON).assertIsNotEnabled()
        composeRule.onNodeWithTag(TestTags.LINE_BUTTON).performClick()
        drawVerticalLine()
        composeRule.onNodeWithTag(TestTags.LINE_SET_BUTTON).performClick()
        composeRule.onNodeWithTag(TestTags.STANDBY_BUTTON).assertIsEnabled()
        composeRule.onNodeWithTag(TestTags.STANDBY_HINT).assertDoesNotExist()
    }

    @Test
    fun permissionRationaleReplacesPreviewUntilGranted() {
        composeRule.setContent { Screen(permission = PermissionUi.RATIONALE) }

        composeRule.onNodeWithTag(TestTags.PERMISSION_RATIONALE).assertIsDisplayed()
        composeRule.onNodeWithTag(TestTags.GRANT_BUTTON).assertIsDisplayed()
        composeRule.onNodeWithTag(TestTags.SETTINGS_BUTTON).assertDoesNotExist()
        composeRule.onNodeWithTag(TestTags.STANDBY_BUTTON).assertDoesNotExist()
    }

    @Test
    fun blockedPermissionOffersSystemSettings() {
        composeRule.setContent { Screen(permission = PermissionUi.BLOCKED) }

        composeRule.onNodeWithTag(TestTags.OPEN_SETTINGS_BUTTON).assertIsDisplayed()
    }

    @Test
    fun permissionUiMapping() {
        assertEquals(PermissionUi.GRANTED, permissionUi(true, true, false))
        assertEquals(PermissionUi.RATIONALE, permissionUi(false, false, false))
        assertEquals(PermissionUi.RATIONALE, permissionUi(false, true, true))
        assertEquals(PermissionUi.BLOCKED, permissionUi(false, true, false))
    }

    @Test
    fun setupScreenScreenshot() {
        composeRule.setContent { Screen() }
        composeRule.onNodeWithTag(TestTags.SETUP_SCREEN)
            .captureRoboImage("src/test/screenshots/setup_screen.png")
    }

    @Test
    fun settingsOverlayScreenshot() {
        composeRule.setContent { Screen(settingsOpen = true, settings = CaptureSettings(alertVolumePercent = 70)) }
        composeRule.onNodeWithTag(TestTags.SETUP_SCREEN)
            .captureRoboImage("src/test/screenshots/setup_settings_overlay.png")
    }

    @Test
    @Config(qualifiers = LANDSCAPE)
    fun landscapeIdleWithoutLineScreenshot() {
        composeRule.setContent { Screen(onReview = {}, onReport = {}) }
        composeRule.onNodeWithTag(TestTags.SETUP_SCREEN)
            .captureRoboImage("src/test/screenshots/setup_landscape_idle_no_line.png")
    }

    @Test
    @Config(qualifiers = LANDSCAPE)
    fun landscapeIdleWithLineScreenshot() {
        composeRule.setContent { Screen(settings = CaptureSettings(finishLine = stored), onReview = {}, onReport = {}) }
        composeRule.onNodeWithTag(TestTags.SETUP_SCREEN)
            .captureRoboImage("src/test/screenshots/setup_landscape_idle_with_line.png")
    }

    @Test
    @Config(qualifiers = LANDSCAPE)
    fun landscapeEditingScreenshot() {
        composeRule.setContent { Screen(settings = CaptureSettings(finishLine = stored), onReview = {}, onReport = {}) }
        composeRule.onNodeWithTag(TestTags.LINE_BUTTON).performClick()
        composeRule.onNodeWithTag(TestTags.SETUP_SCREEN)
            .captureRoboImage("src/test/screenshots/setup_landscape_editing.png")
    }

    @Test
    @Config(qualifiers = PORTRAIT)
    fun portraitIdleScreenshot() {
        composeRule.setContent { Screen(onReview = {}, onReport = {}) }
        composeRule.onNodeWithTag(TestTags.SETUP_SCREEN)
            .captureRoboImage("src/test/screenshots/setup_portrait_idle.png")
    }

    @Test
    @Config(qualifiers = PORTRAIT)
    fun portraitEditingScreenshot() {
        composeRule.setContent { Screen(settings = CaptureSettings(finishLine = stored), onReview = {}, onReport = {}) }
        composeRule.onNodeWithTag(TestTags.LINE_BUTTON).performClick()
        composeRule.onNodeWithTag(TestTags.SETUP_SCREEN)
            .captureRoboImage("src/test/screenshots/setup_portrait_editing.png")
    }

    @Test
    @Config(qualifiers = PORTRAIT)
    fun portraitSettingsOverlayScreenshot() {
        composeRule.setContent { Screen(settingsOpen = true, settings = withLine, onReview = {}, onReport = {}) }
        composeRule.onNodeWithTag(TestTags.SETUP_SCREEN)
            .captureRoboImage("src/test/screenshots/setup_portrait_settings.png")
    }

    @Test
    @Config(qualifiers = LANDSCAPE)
    fun landscapeSettingsOverlayScreenshot() {
        composeRule.setContent { Screen(settingsOpen = true, settings = withLine, onReview = {}, onReport = {}) }
        composeRule.onNodeWithTag(TestTags.SETUP_SCREEN)
            .captureRoboImage("src/test/screenshots/setup_landscape_settings.png")
    }

    @Test
    fun permissionRationaleScreenshot() {
        composeRule.setContent { Screen(permission = PermissionUi.RATIONALE) }
        composeRule.onNodeWithTag(TestTags.SETUP_SCREEN)
            .captureRoboImage("src/test/screenshots/setup_permission_rationale.png")
    }

    // The test window is 320x470 dp-ish; the 16:9 frame is letterboxed, so tests read the overlay size.
    private val stored = FinishLine(NormPoint(0.5f, 0.2f), NormPoint(0.5f, 0.8f))
    private val detected = FinishLine(NormPoint(0.3f, 0.1f), NormPoint(0.35f, 0.9f))

    private fun drawVerticalLine() = composeRule.onNodeWithTag(TestTags.LINE_EDITOR).performTouchInput {
        // Drag across the vertical middle of the frame; the frame fills the width.
        swipe(Offset(width * 0.5f, height * 0.3f), Offset(width * 0.5f, height * 0.7f), 200)
    }

    private fun dragStoredStartHandleTo(x: Float) = composeRule.onNodeWithTag(TestTags.LINE_EDITOR).performTouchInput {
        val frameH = width * 9f / 16f
        val top = (height - frameH) / 2f
        val handle = Offset(width * 0.5f, top + frameH * 0.2f)
        swipe(handle, Offset(width * x, handle.y), 200)
    }

    @Test
    fun drawingByDraggingEmitsNormalisedLineOnlyOnSet() {
        val saved = mutableListOf<FinishLine?>()
        composeRule.setContent { Screen(onLine = { saved += it }) }
        composeRule.onNodeWithTag(TestTags.LINE_BUTTON).performClick()

        drawVerticalLine()
        assertTrue("a drag alone must not save", saved.isEmpty())
        composeRule.onNodeWithTag(TestTags.LINE_SET_BUTTON).performClick()

        val line = saved.single()!!
        assertEquals(0.5f, line.start.x, 0.02f)
        assertEquals(0.5f, line.end.x, 0.02f)
        assertTrue(line.start.y < line.end.y)
        composeRule.onNodeWithTag(TestTags.LINE_EDITOR).assertDoesNotExist()
    }

    @Test
    fun draggingAnEndpointHandleMovesOnlyThatEndpoint() {
        val saved = mutableListOf<FinishLine?>()
        composeRule.setContent { Screen(settings = CaptureSettings(finishLine = stored), onLine = { saved += it }) }
        composeRule.onNodeWithTag(TestTags.LINE_BUTTON).performClick()

        dragStoredStartHandleTo(0.8f)
        composeRule.onNodeWithTag(TestTags.LINE_SET_BUTTON).performClick()

        val line = saved.single()!!
        assertEquals(0.8f, line.start.x, 0.03f)
        assertEquals(0.2f, line.start.y, 0.03f)
        assertEquals(stored.end, line.end)
    }

    @Test
    fun cancelRestoresTheSavedLine() {
        val saved = mutableListOf<FinishLine?>()
        composeRule.setContent { Screen(settings = CaptureSettings(finishLine = stored), onLine = { saved += it }) }
        composeRule.onNodeWithTag(TestTags.LINE_BUTTON).performClick()
        dragStoredStartHandleTo(0.8f)
        composeRule.onNodeWithTag(TestTags.LINE_CANCEL_BUTTON).performClick()

        assertTrue("cancel must not save", saved.isEmpty())
        composeRule.onNodeWithTag(TestTags.LINE_EDITOR).assertDoesNotExist()
        // Editing again starts from the saved line, not from the dropped draft.
        composeRule.onNodeWithTag(TestTags.LINE_BUTTON).performClick()
        composeRule.onNodeWithTag(TestTags.LINE_SET_BUTTON).performClick()
        assertEquals(stored, saved.single())
    }

    @Test
    fun backGestureCancelsEditing() {
        val saved = mutableListOf<FinishLine?>()
        composeRule.setContent { Screen(settings = CaptureSettings(finishLine = stored), onLine = { saved += it }) }
        composeRule.onNodeWithTag(TestTags.LINE_BUTTON).performClick()
        dragStoredStartHandleTo(0.8f)

        composeRule.runOnUiThread { composeRule.activity.onBackPressedDispatcher.onBackPressed() }
        composeRule.waitForIdle()

        assertTrue(saved.isEmpty())
        composeRule.onNodeWithTag(TestTags.LINE_EDITOR).assertDoesNotExist()
        composeRule.onNodeWithTag(TestTags.LINE_BUTTON).assertIsDisplayed()
    }

    @Test
    fun setIsDisabledWhileTheDraftIsEmpty() {
        val saved = mutableListOf<FinishLine?>()
        composeRule.setContent { Screen(onLine = { saved += it }) }
        composeRule.onNodeWithTag(TestTags.LINE_BUTTON).performClick()
        composeRule.onNodeWithTag(TestTags.LINE_SET_BUTTON).assertIsNotEnabled().performClick()
        assertTrue(saved.isEmpty())

        drawVerticalLine()
        composeRule.onNodeWithTag(TestTags.LINE_SET_BUTTON).assertIsEnabled()
    }

    @Test
    fun clearEmptiesTheDraftWithoutTouchingTheSavedLine() {
        val saved = mutableListOf<FinishLine?>()
        composeRule.setContent { Screen(settings = CaptureSettings(finishLine = stored), onLine = { saved += it }) }
        composeRule.onNodeWithTag(TestTags.LINE_BUTTON).performClick()
        composeRule.onNodeWithTag(TestTags.LINE_SET_BUTTON).assertIsEnabled()
        composeRule.onNodeWithTag(TestTags.LINE_CLEAR_BUTTON).performClick()

        composeRule.onNodeWithTag(TestTags.LINE_SET_BUTTON).assertIsNotEnabled()
        composeRule.onNodeWithTag(TestTags.LINE_CLEAR_BUTTON).assertDoesNotExist()
        assertTrue(saved.isEmpty())
    }

    @Test
    fun clearIsOfferedOnlyWhileADraftExists() {
        composeRule.setContent { Screen() }
        composeRule.onNodeWithTag(TestTags.LINE_BUTTON).performClick()
        composeRule.onNodeWithTag(TestTags.LINE_CLEAR_BUTTON).assertDoesNotExist()
        drawVerticalLine()
        composeRule.onNodeWithTag(TestTags.LINE_CLEAR_BUTTON).assertIsDisplayed()
    }

    @Test
    fun tinyDragIsDiscarded() {
        composeRule.setContent { Screen() }
        composeRule.onNodeWithTag(TestTags.LINE_BUTTON).performClick()
        composeRule.onNodeWithTag(TestTags.LINE_EDITOR).performTouchInput {
            swipe(Offset(width * 0.5f, height * 0.5f), Offset(width * 0.5f + 2f, height * 0.5f), 100)
        }
        composeRule.onNodeWithTag(TestTags.LINE_SET_BUTTON).assertIsNotEnabled()
    }

    @Test
    fun editingHidesEveryOtherControl() {
        composeRule.setContent { Screen(onReview = {}, onReport = {}) }
        val topLevel = listOf(
            TestTags.SETTINGS_BUTTON,
            TestTags.REVIEW_BUTTON,
            TestTags.REPORT_BUTTON,
            TestTags.STANDBY_BUTTON,
        )
        for (tag in topLevel) composeRule.onNodeWithTag(tag).assertIsDisplayed()
        composeRule.onNodeWithTag(TestTags.LINE_BUTTON).performClick()

        for (tag in listOf(
            TestTags.SETTINGS_BUTTON,
            TestTags.SETTINGS_OVERLAY,
            TestTags.REVIEW_BUTTON,
            TestTags.REPORT_BUTTON,
            TestTags.STANDBY_BUTTON,
            TestTags.LINE_BUTTON,
        )) {
            composeRule.onNodeWithTag(tag).assertDoesNotExist()
        }
        composeRule.onNodeWithTag(TestTags.LINE_CANCEL_BUTTON).assertIsDisplayed()
        composeRule.onNodeWithTag(TestTags.DETECT_BUTTON).assertIsDisplayed()
        composeRule.onNodeWithTag(TestTags.LINE_SET_BUTTON).assertIsDisplayed()
    }

    @Test
    fun setupOffersNoDetectButtonOutsideEditing() {
        composeRule.setContent { Screen() }
        composeRule.onNodeWithTag(TestTags.DETECT_BUTTON).assertDoesNotExist()
        composeRule.onNodeWithTag(TestTags.LINE_TIP).assertDoesNotExist()
    }

    @Test
    fun editingShowsTheDefaultTip() {
        composeRule.setContent { Screen() }
        composeRule.onNodeWithTag(TestTags.LINE_BUTTON).performClick()
        composeRule.onNodeWithTag(TestTags.LINE_TIP).assertTextEquals("Touch and drag to set the finish line")
    }

    @Test
    fun autoPutsTheDetectedLineInTheDraftWithoutSaving() {
        val saved = mutableListOf<FinishLine?>()
        val message = "Line suggested (84% sure). Drag the ends to adjust."
        composeRule.setContent {
            Screen(onLine = { saved += it }, onDetect = { DetectOutcome(detected, message) })
        }
        composeRule.onNodeWithTag(TestTags.LINE_BUTTON).performClick()
        composeRule.onNodeWithTag(TestTags.LINE_SET_BUTTON).assertIsNotEnabled()
        composeRule.onNodeWithTag(TestTags.DETECT_BUTTON).performClick()

        assertTrue("auto must not save", saved.isEmpty())
        composeRule.onNodeWithTag(TestTags.LINE_TIP).assertTextEquals(message)
        composeRule.onNodeWithTag(TestTags.LINE_EDITOR).assertIsDisplayed()
        composeRule.onNodeWithTag(TestTags.LINE_SET_BUTTON).assertIsEnabled().performClick()
        assertEquals(detected, saved.single())
    }

    @Test
    fun autoThatFindsNothingKeepsTheDraftAndShowsTheMessage() {
        val saved = mutableListOf<FinishLine?>()
        composeRule.setContent {
            Screen(
                settings = CaptureSettings(finishLine = stored),
                onLine = { saved += it },
                onDetect = { DetectOutcome(null, "No white line found. Draw it by hand.") },
            )
        }
        composeRule.onNodeWithTag(TestTags.LINE_BUTTON).performClick()
        composeRule.onNodeWithTag(TestTags.DETECT_BUTTON).performClick()

        composeRule.onNodeWithTag(TestTags.LINE_TIP).assertTextEquals("No white line found. Draw it by hand.")
        composeRule.onNodeWithTag(TestTags.LINE_SET_BUTTON).performClick()
        assertEquals(stored, saved.single())
    }

    @Test
    fun cancelAfterAutoDropsTheDetectedLine() {
        val saved = mutableListOf<FinishLine?>()
        composeRule.setContent {
            Screen(onLine = { saved += it }, onDetect = { DetectOutcome(detected, "found") })
        }
        composeRule.onNodeWithTag(TestTags.LINE_BUTTON).performClick()
        composeRule.onNodeWithTag(TestTags.DETECT_BUTTON).performClick()
        composeRule.onNodeWithTag(TestTags.LINE_CANCEL_BUTTON).performClick()

        assertTrue(saved.isEmpty())
        composeRule.onNodeWithTag(TestTags.LINE_BUTTON).performClick()
        composeRule.onNodeWithTag(TestTags.LINE_SET_BUTTON).assertIsNotEnabled()
    }

    @Test
    fun editStateRoundTripsThroughTheSaver() {
        val scope = SaverScope { true }
        for (edit in listOf(LineEdit.Off, LineEdit.Editing(null), LineEdit.Editing(detected, "found"))) {
            val saved = with(LineEditSaver) { scope.save(edit) }!!
            assertEquals(edit, LineEditSaver.restore(saved))
        }
    }

    @Test
    fun finishLineEditorScreenshot() {
        composeRule.setContent { Screen(settings = CaptureSettings(finishLine = stored)) }
        composeRule.onNodeWithTag(TestTags.LINE_BUTTON).performClick()
        composeRule.onNodeWithTag(TestTags.SETUP_SCREEN)
            .captureRoboImage("src/test/screenshots/setup_finish_line_editing.png")
    }

    @Test
    fun detectLineScreenshot() {
        composeRule.setContent {
            Screen(
                onDetect = { DetectOutcome(stored, "Line suggested (84% sure). Drag the ends to adjust.") },
            )
        }
        composeRule.onNodeWithTag(TestTags.LINE_BUTTON).performClick()
        composeRule.onNodeWithTag(TestTags.DETECT_BUTTON).performClick()
        composeRule.onNodeWithTag(TestTags.SETUP_SCREEN)
            .captureRoboImage("src/test/screenshots/setup_detect_line.png")
    }

    @Test
    fun detectMessagesCoverEveryOutcome() {
        assertTrue(detectMessageFor(false, null).startsWith("No camera frame"))
        assertTrue(detectMessageFor(true, null).startsWith("No white line"))
        val s = net.belllap.vision.finishline.LineSuggestion(stored, 0.84f)
        assertTrue(detectMessageFor(true, s).contains("84%"))
    }

    private fun assertTopLeft(b: Rect, screen: Rect) =
        assertTrue("$b is in the top left of $screen", b.left < screen.width * 0.2f && b.top < screen.height * 0.2f)

    private val withLine = CaptureSettings(finishLine = stored)

    private val density get() = composeRule.activity.resources.displayMetrics.density

    private fun Rect.overlaps(o: Rect) = left < o.right && o.left < right && top < o.bottom && o.top < bottom

    private companion object {
        const val LANDSCAPE = "w800dp-h360dp-land-xhdpi"
        const val PORTRAIT = "w411dp-h891dp-xhdpi"
    }
}
