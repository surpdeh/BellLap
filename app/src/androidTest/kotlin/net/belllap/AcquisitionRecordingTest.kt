package net.belllap

import android.os.SystemClock
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import kotlinx.coroutines.runBlocking
import net.belllap.capture.MediaCodecVideoDecoder
import net.belllap.capture.PreviewSession
import net.belllap.core.model.Sidecar
import net.belllap.core.statemachine.SessionConfig
import net.belllap.core.statemachine.State
import net.belllap.ui.TestTags
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.io.IOException

/**
 * F17 on a real OS: Standby, Bell now, wait for ARMED, Record now, then Stop. Asserts the acquisition MP4 and its
 * `acq_<id>.json` are in app storage and the sidecar validates. Needs a camera, so it runs on the CI emulator.
 */
class AcquisitionRecordingTest {
    @get:Rule(order = 0)
    val permissions: GrantPermissionRule =
        GrantPermissionRule.grant(android.Manifest.permission.CAMERA, android.Manifest.permission.RECORD_AUDIO)

    @get:Rule(order = 1)
    val composeRule = createAndroidComposeRule<MainActivity>()

    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as BellLapApp

    @After
    fun backToSetup() {
        if (app.session.state.value != State.Setup) app.session.stop()
        if (app.session.state.value != State.Setup) app.session.stop()
        if (app.session.state.value == State.Setup) app.session.overrideConfigForTest(SessionConfig())
    }

    @Test
    fun recordNowWritesAnMp4AndAValidSidecar() {
        val dir = File(app.filesDir, "acquisitions").also { it.deleteRecursively() }
        // A 1 s arm delay instead of 10 s; the 10 s value is covered on the JVM by SessionMachineTest and ReplaySessionTest.
        app.session.overrideConfigForTest(SessionConfig(armDelayMs = ARM_DELAY_MS))
        var mark = SystemClock.elapsedRealtime()
        composeRule.seedFinishLine()
        mark = logTiming("seed", mark)
        composeRule.onNodeWithTag(TestTags.STANDBY_BUTTON).performClick()
        composeRule.onNodeWithTag(TestTags.BELL_NOW_BUTTON).performClick()
        mark = logTiming("standby_click", mark)
        composeRule.waitUntil(ARM_TIMEOUT_MS) { app.session.state.value == State.Armed }
        mark = logTiming("arming", mark)
        composeRule.waitForIdle()
        Thread.sleep(CAMERA_WARMUP_MS)
        mark = logTiming("warmup", mark)
        composeRule.onNodeWithTag(TestTags.RECORD_NOW_BUTTON).performClick()
        composeRule.waitUntil(ARM_TIMEOUT_MS) { app.session.state.value is State.Acquisition }
        mark = logTiming("acquisition_start", mark)
        Thread.sleep(RECORD_MS)
        mark = logTiming("recording", mark)
        composeRule.onNodeWithTag(TestTags.STOP_BUTTON).performClick()
        composeRule.onNodeWithTag(TestTags.STOP_CONFIRM_BUTTON).performClick()
        composeRule.waitUntil(ARM_TIMEOUT_MS) { app.session.state.value == State.Armed }
        mark = logTiming("stop", mark)
        val live = checkNotNull(runBlocking { PreviewSession.grabFrame() }) { "no analysis frame" }

        val sidecarFile = dir.listFiles { f -> f.name.startsWith("acq_") && f.extension == "json" }.orEmpty().single()
        val sidecar = Sidecar.decode(sidecarFile.readText())
        assertEquals("acq_${sidecar.id}.json", sidecarFile.name)
        assertTrue(sidecar.name, sidecar.name.endsWith(" Finish 1"))
        val mp4 = File(dir, sidecar.videoFile)
        // The recorder finalizes asynchronously: the file has bytes before it has a readable video track.
        composeRule.waitUntil(ARM_TIMEOUT_MS) { decodes(mp4) }
        logTiming("finalize", mark)
        composeRule.waitUntil(ARM_TIMEOUT_MS) { app.refining.value.isEmpty() }
        assertVideoMatchesAnalysis(sidecar, mp4, live.width to live.height)
    }

    private fun decodes(mp4: File): Boolean = try {
        MediaCodecVideoDecoder().decode(mp4).any()
    } catch (_: IOException) {
        false
    } catch (_: NoSuchElementException) {
        false // no video track yet
    }

    /**
     * The line is drawn in the analysis frame and refined in the video, so the two must show the same picture: the
     * same shape once the turn the sidecar records, less the part left to the container, is applied.
     */
    private fun assertVideoMatchesAnalysis(sidecar: Sidecar, mp4: File, analysis: Pair<Int, Int>) {
        val decoder = MediaCodecVideoDecoder()
        val frame = decoder.decode(mp4).first()
        val turn = checkNotNull(sidecar.sensorRotationDegrees) - decoder.rotationDegrees(mp4)
        val (w, h) = if (turn % 180 == 0) analysis else analysis.second to analysis.first
        val seen = "video ${frame.width}x${frame.height}, analysis $analysis, turn $turn"
        assertEquals(seen, w.toFloat() / h, frame.width.toFloat() / frame.height, 0.02f)
    }

    /** Logs `BellLapTiming: acquisition <phase> <ms>ms` for scripts/ci/test-timings.py; returns the new mark. */
    private fun logTiming(phase: String, sinceElapsedMs: Long): Long {
        val now = SystemClock.elapsedRealtime()
        android.util.Log.i("BellLapTiming", "acquisition $phase ${now - sinceElapsedMs}ms")
        return now
    }

    private companion object {
        const val ARM_TIMEOUT_MS = 20_000L
        const val CAMERA_WARMUP_MS = 1_500L
        const val RECORD_MS = 2_000L
        const val ARM_DELAY_MS = 1_000L
    }
}
