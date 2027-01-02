package net.belllap.session

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import net.belllap.audio.bell.AcceptAllClassifier
import net.belllap.audio.bell.BellClassifier
import net.belllap.audio.bell.BellTrace
import net.belllap.audio.bell.YamnetClassMap
import net.belllap.audio.source.AudioSource
import net.belllap.audio.source.PcmAudioSource
import net.belllap.audio.source.PcmChunk
import net.belllap.core.model.AcquisitionSink
import net.belllap.core.model.BellSensitivity
import net.belllap.core.model.CaptureSettings
import net.belllap.core.model.CrossingSource
import net.belllap.core.model.FinishLine
import net.belllap.core.model.FlagInterval
import net.belllap.core.model.NormPoint
import net.belllap.core.model.RecordingUnavailableException
import net.belllap.core.model.Sidecar
import net.belllap.core.model.SidecarCrossing
import net.belllap.core.model.SidecarDevice
import net.belllap.core.model.VolumeKey
import net.belllap.core.model.VolumeKeyAction
import net.belllap.core.statemachine.Cue
import net.belllap.core.statemachine.Event
import net.belllap.core.statemachine.FakeBeepSink
import net.belllap.core.statemachine.State
import net.belllap.testing.fixtures.Fixtures
import net.belllap.testing.fixtures.SceneRenderer
import net.belllap.testing.fixtures.SceneSpec
import net.belllap.vision.core.Frame
import net.belllap.vision.flag.FlagBox
import net.belllap.vision.flag.FlagResult
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalCoroutinesApi::class)
class SessionControllerTest {
    private val scope = CoroutineScope(Dispatchers.Default)
    private val transitions = Collections.synchronizedList(ArrayList<String>())
    private val traces = Collections.synchronizedList(ArrayList<BellTrace>())
    private var clockMs = 0L
    private var opened = 0
    private val beeps = FakeBeepSink()
    private val flagLog = Collections.synchronizedList(ArrayList<String>())
    private val stage1Log = Collections.synchronizedList(ArrayList<String>())

    private val log = object : SessionLog {
        override fun transition(from: State, to: State, trigger: String) {
            transitions += "$from->$to ($trigger)"
        }

        override fun bell(trace: BellTrace) {
            traces += trace
        }

        override fun bellClassifier(name: String) {
            stage1Log += name
        }

        override fun flagDetector(name: String) {
            flagLog += "detector $name"
        }

        override fun flag(event: Event, result: FlagResult, ptsNs: Long) {
            flagLog += "$event at $ptsNs: ${result.box} ${result.topScore}"
        }
    }

    private fun controller(
        audio: AudioSource,
        scope: CoroutineScope = this.scope,
        nowMs: () -> Long = { clockMs },
        flag: () -> LiveFlagDetector = { NO_FLAG },
        flagExecutor: Executor = Executor { it.run() },
        classifier: () -> BellClassifier = { AcceptAllClassifier },
    ) = SessionController(
        scope = scope,
        nowMs = nowMs,
        openAudio = {
            opened++
            audio
        },
        classifier = classifier,
        log = log,
        beeps = beeps,
        sink = sink,
        device = SidecarDevice("Acme", "Phone", 36),
        appVersion = "9.9",
        eventLabel = { "2026-11-28" },
        flagDetector = flag,
        flagExecutor = flagExecutor,
    )

    /** In-memory recorder: PTS is set by the test, and sidecars written by stop() become existing names. */
    private class FakeSink : AcquisitionSink {
        var free = Long.MAX_VALUE
        var pts: Long? = 1_000L
        var failStart: String? = null
        val calls = mutableListOf<String>()
        val sidecars = mutableListOf<Sidecar>()

        override fun freeBytes() = free

        override fun existingNames() = sidecars.map { it.name }

        override fun latestFramePtsUs() = pts

        override fun sensorRotationDegrees() = 90

        override fun start(id: String) {
            failStart?.let { throw RecordingUnavailableException(it) }
            calls += "start:$id"
        }

        override fun stop(id: String, sidecarJson: String) {
            calls += "stop:$id"
            sidecars += Sidecar.decode(sidecarJson)
        }
    }

    private val sink = FakeSink()

    private val silence = object : AudioSource {
        override val sampleRate = 16_000

        override fun chunks(): Flow<PcmChunk> = emptyFlow()
    }

    @After
    fun tearDown() = scope.cancel()

    @Test
    fun aBellInTheFixtureMovesStandbyToArming() = runBlocking {
        val audio = Fixtures.race().audio!!
        val c = controller(PcmAudioSource(audio.samples, audio.sampleRate, 20))
        c.updateSettings(CaptureSettings())
        c.standby()
        withTimeout(30_000) { c.state.first { it == State.Arming } }
        assertTrue(transitions.toString(), transitions.last().endsWith("(bell:BellDetected)"))
        assertTrue(traces.any { it is BellTrace.Detected })
        assertFalse("listening stops once armed", c.bell.value.listening)
        assertEquals("stage0-only", c.bell.value.classifier)
        assertEquals(listOf("stage0-only"), stage1Log.toList())
    }

    @Test
    fun standbyScoresAtTheClassifiersOwnOperatingPoint() = runBlocking {
        // 0.5 passes the base MEDIUM threshold (0.1); the head-like classifier's own MEDIUM point (0.6) rejects it.
        val headLike = object : BellClassifier {
            override val windowSamples = YamnetClassMap.WINDOW_SAMPLES
            override val name = "yamnet+head@test"
            override val operatingPoints = BellSensitivity.entries.associateWith { 0.6f }

            override fun bellScore(window: FloatArray) = 0.5f
        }
        val audio = Fixtures.race().audio!!
        val c = controller(PcmAudioSource(audio.samples, audio.sampleRate, 20), classifier = { headLike })
        c.updateSettings(CaptureSettings(bellSensitivity = BellSensitivity.MEDIUM))
        c.standby()
        val scored = withTimeout(30_000) {
            while (traces.none { it is BellTrace.Scored }) delay(10)
            traces.filterIsInstance<BellTrace.Scored>().first()
        }
        assertFalse("scored at the classifier's 0.6, not the base 0.1", scored.hit)
        assertEquals(listOf("yamnet+head@test"), stage1Log.toList())
    }

    @Test
    fun bellNowArmsByHandAndTheArmDelayEndsInArmed() = runTest {
        // The arm-delay timer's delay and the machine's clock both run on virtual time, so the test is not a race
        // between the timer coroutine reading the clock and the test advancing it.
        val c = controller(silence, scope = backgroundScope, nowMs = { testScheduler.currentTime })
        c.updateSettings(CaptureSettings(bellAutomation = false))
        c.standby()
        assertEquals(State.Standby, c.state.value)
        assertFalse(c.bell.value.listening)
        assertEquals(0, opened)
        c.bellNow()
        assertEquals(State.Arming, c.state.value)
        advanceTimeBy(ARM_DELAY_MS - 1)
        runCurrent()
        assertEquals("still arming just before the delay ends", State.Arming, c.state.value)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(State.Armed, c.state.value)
        c.stop()
        assertEquals(State.Setup, c.state.value)
        assertEquals(
            listOf(
                "Setup->Standby (user:StandbyRequested)",
                "Standby->Arming (user:BellNow)",
                "Arming->Armed (timer)",
                "Armed->Setup (user:Stop)",
            ),
            transitions,
        )
    }

    @Test
    fun turningBellDetectionOnInStandbyStartsListening() = runBlocking {
        val c = controller(silence)
        c.updateSettings(CaptureSettings(bellAutomation = false))
        c.standby()
        c.updateSettings(CaptureSettings(bellAutomation = true))
        assertTrue(c.bell.value.listening)
        withTimeout(5_000) { while (opened == 0) Thread.sleep(5) }
        assertEquals(1, opened)
    }

    @Test
    fun volumeKeysAreIgnoredInSetupAndWhenUnmapped() = runBlocking {
        val c = controller(silence)
        c.updateSettings(CaptureSettings(bellAutomation = false, volumeUpAction = VolumeKeyAction.ARM))
        assertFalse("SETUP leaves the key to the system", c.volumeKey(VolumeKey.UP))
        assertEquals(State.Setup, c.state.value)
        c.standby()
        assertFalse("unmapped key is not swallowed", c.volumeKey(VolumeKey.DOWN))
        assertEquals(State.Standby, c.state.value)
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun mappedVolumeKeysArmThenRecord() = runTest {
        val c = controller(silence, scope = backgroundScope, nowMs = { testScheduler.currentTime })
        c.updateSettings(
            CaptureSettings(
                bellAutomation = false,
                volumeUpAction = VolumeKeyAction.ARM,
                volumeDownAction = VolumeKeyAction.RECORD,
            ),
        )
        c.standby()
        assertTrue(c.volumeKey(VolumeKey.UP, repeat = true))
        assertEquals("a held key does nothing", State.Standby, c.state.value)
        assertTrue(c.volumeKey(VolumeKey.UP))
        assertEquals(State.Arming, c.state.value)
        assertTrue(transitions.last().endsWith("(volume_up:BellNow)"))
        assertTrue(c.volumeKey(VolumeKey.DOWN))
        assertEquals("record is ignored until armed", State.Arming, c.state.value)
        advanceTimeBy(ARM_DELAY_MS)
        runCurrent()
        assertTrue(c.volumeKey(VolumeKey.DOWN))
        assertEquals(State.Acquisition(flagVisible = false), c.state.value)
        assertTrue(transitions.last().endsWith("(volume_down:RecordNow)"))
    }

    /** Runs a full session on virtual time and returns the cues the sink heard. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun kotlinx.coroutines.test.TestScope.cuesForSession(settings: CaptureSettings): List<Cue> {
        val c = controller(silence, scope = backgroundScope, nowMs = { testScheduler.currentTime })
        c.updateSettings(settings.copy(bellAutomation = false))
        c.standby()
        c.bellNow()
        testScheduler.advanceTimeBy(ARM_DELAY_MS)
        testScheduler.runCurrent()
        c.dispatch(Event.FlagSeen, "test")
        testScheduler.advanceTimeBy(1_000)
        c.dispatch(Event.CrossingDetected, "test")
        c.stop()
        return beeps.played
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun allCuesPlayInOrderThroughTheSession() = runTest {
        assertEquals(
            listOf(Cue.ARMED_BEEPS, Cue.CROSSING_BEEP, Cue.STAND_DOWN_CHIME),
            cuesForSession(CaptureSettings()),
        )
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun armedBeepsWaitForTheArmDelay() = runTest {
        val c = controller(silence, scope = backgroundScope, nowMs = { testScheduler.currentTime })
        c.updateSettings(CaptureSettings(bellAutomation = false))
        c.standby()
        c.bellNow()
        advanceTimeBy(ARM_DELAY_MS - 1)
        runCurrent()
        assertEquals(emptyList<Cue>(), beeps.played)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf(Cue.ARMED_BEEPS), beeps.played)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun armedBeepsOffPlaysTheOtherTwo() = runTest {
        assertEquals(
            listOf(Cue.CROSSING_BEEP, Cue.STAND_DOWN_CHIME),
            cuesForSession(CaptureSettings(armedBeeps = false)),
        )
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun crossingBeepsOffPlaysTheOtherTwo() = runTest {
        assertEquals(
            listOf(Cue.ARMED_BEEPS, Cue.STAND_DOWN_CHIME),
            cuesForSession(CaptureSettings(crossingBeeps = false)),
        )
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun standDownChimeOffPlaysTheOtherTwo() = runTest {
        assertEquals(
            listOf(Cue.ARMED_BEEPS, Cue.CROSSING_BEEP),
            cuesForSession(CaptureSettings(standDownChime = false)),
        )
    }

    @Test
    fun settingsGateEveryCue() {
        val none = CaptureSettings(armedBeeps = false, crossingBeeps = false, standDownChime = false)
        assertTrue(Cue.entries.none { none.allows(it) })
        assertTrue(Cue.entries.all { CaptureSettings().allows(it) })
    }

    @Test
    fun alertVolumeDefaultsToMaximumAndFollowsTheCustomPercent() {
        val c = controller(silence)
        assertEquals(100, c.alertVolumePercent)
        c.updateSettings(CaptureSettings(alertVolumePercent = 40))
        assertEquals(40, c.alertVolumePercent)
    }

    /** An ARMED controller on virtual time: Standby, Bell now, then the arm delay elapses. */
    private suspend fun kotlinx.coroutines.test.TestScope.armed(
        flag: () -> LiveFlagDetector = { NO_FLAG },
        flagExecutor: Executor = Executor { it.run() },
    ): SessionController {
        val c = controller(
            silence,
            scope = backgroundScope,
            nowMs = { testScheduler.currentTime },
            flag = flag,
            flagExecutor = flagExecutor,
        )
        c.updateSettings(CaptureSettings(bellAutomation = false))
        c.standby()
        c.bellNow()
        advanceTimeBy(ARM_DELAY_MS)
        runCurrent()
        assertEquals(State.Armed, c.state.value)
        return c
    }

    @Test
    fun recordNowStartsAndStopStopsTheRecorderAndWritesTheSidecar() = runTest {
        val c = armed()
        assertTrue(sink.calls.isEmpty())
        c.recordNow()
        assertEquals(State.Acquisition(flagVisible = false), c.state.value)
        assertEquals(1, sink.calls.size)
        sink.pts = 5_000L
        c.stop()
        assertEquals(State.Armed, c.state.value)
        assertEquals(listOf("start", "stop"), sink.calls.map { it.substringBefore(':') })
        val sidecar = sink.sidecars.single()
        assertEquals("2026-11-28 Finish 1", sidecar.name)
        assertEquals(sink.calls[0].substringAfter(':'), sidecar.id)
        assertEquals("acq_${sidecar.id}.mp4", sidecar.videoFile)
        assertEquals(90, sidecar.sensorRotationDegrees)
        assertEquals(1_000L, sidecar.firstFramePtsUs)
        assertEquals(30, sidecar.fps)
        assertEquals("9.9", sidecar.appVersion)
        assertEquals(emptyList<FlagInterval>(), sidecar.flagIntervals)
        assertNull(c.notice.value)
    }

    @Test
    fun flagVisibilityIsRecordedAsPtsIntervalsAndFinishesAreNumbered() = runTest {
        val c = armed()
        sink.pts = 2_000L
        c.dispatch(Event.FlagSeen, "test")
        sink.pts = 3_000L
        c.dispatch(Event.FlagLost, "test")
        sink.pts = 4_000L
        c.dispatch(Event.FlagSeen, "test")
        sink.pts = 6_000L
        c.stop()
        assertEquals(listOf(FlagInterval(2_000, 3_000), FlagInterval(4_000, 6_000)), sink.sidecars[0].flagIntervals)
        c.recordNow()
        c.stop()
        assertEquals(listOf("2026-11-28 Finish 1", "2026-11-28 Finish 2"), sink.sidecars.map { it.name })
    }

    @Test
    fun theFlagAbsentTimeoutStopsTheRecording() = runTest {
        val c = armed()
        c.recordNow()
        advanceTimeBy(FLAG_ABSENT_MS)
        runCurrent()
        assertEquals(State.Armed, c.state.value)
        assertEquals(listOf("start", "stop"), sink.calls.map { it.substringBefore(':') })
    }

    @Test
    fun lowStorageRefusesTheRecordingWithAMessageAndReturnsToArmed() = runTest {
        val c = armed()
        sink.free = 1L
        c.recordNow()
        assertEquals(State.Armed, c.state.value)
        assertTrue(sink.calls.isEmpty())
        assertTrue(c.notice.value!!.startsWith("Not enough free storage"))
    }

    @Test
    fun aRecorderThatCannotStartIsSurfacedNotCrashed() = runTest {
        val c = armed()
        sink.failStart = "Camera is not ready."
        c.dispatch(Event.FlagSeen, "test")
        assertEquals(State.Armed, c.state.value)
        assertEquals("Camera is not ready.", c.notice.value)
        assertTrue(sink.sidecars.isEmpty())
    }

    /** The synthetic scene's finish line: vertical at the line column, from the road top to the frame bottom. */
    private val sceneLine = SceneRenderer.LINE_X.toFloat().div(SceneSpec.WIDTH).let { x ->
        FinishLine(NormPoint(x, SceneRenderer.ROAD_TOP.toFloat() / SceneSpec.HEIGHT), NormPoint(x, 1f))
    }

    private val riders = Fixtures.crossings()

    private fun crossingBeeps() = beeps.played.count { it == Cue.CROSSING_BEEP }

    private fun sceneSettings() = CaptureSettings(bellAutomation = false, finishLine = sceneLine)

    @Test
    fun crossingsAreNotBeepedOrRecordedOutsideAcquisition() = runTest {
        val c = armed()
        c.updateSettings(sceneSettings())
        riders.frames!!.forEach(c::onFrame)
        assertEquals(0, crossingBeeps())
        c.recordNow()
        c.stop()
        assertEquals(emptyList<SidecarCrossing>(), sink.sidecars.single().crossings)
    }

    @Test
    fun aCrossingInAcquisitionBeepsAndIsWrittenToTheSidecarWithItsFrameIndex() = runTest {
        val c = armed()
        c.updateSettings(sceneSettings())
        val frames = riders.frames!!
        val start = 25 // the camera has been running since Arming; recording starts at frame 25
        frames.take(start).forEach(c::onFrame)
        sink.pts = frames[start].ptsNs / NS_PER_US
        c.recordNow()
        frames.drop(start).forEach(c::onFrame)
        c.stop()
        val labels = riders.labels.crossings
        assertEquals(labels.size, crossingBeeps())
        val saved = sink.sidecars.single().crossings
        assertEquals(labels.map { it.frame - start }, saved.map { it.frameIndex })
        assertTrue(saved.all { it.source == CrossingSource.LIVE && it.confidence > 0f })
        assertEquals(frames[labels.first().frame].ptsNs / NS_PER_US, saved.first().ptsUs)
    }

    @Test
    fun withoutAFinishLineNothingIsDetected() = runTest {
        val c = armed()
        c.recordNow()
        riders.frames!!.forEach(c::onFrame)
        assertEquals(0, crossingBeeps())
    }

    /** A blank frame at [i] times 33 ms: the fake flag detectors below only look at the PTS. */
    private fun frame(i: Int) = Frame(i * FRAME_NS, 4, 4, 4, ByteArray(16))

    private val flagBox = FlagBox(10, 20, 30, 40)

    /** A flag detector that sees the flag while [out] holds, and counts the frames it is given. */
    private inner class FakeFlag(var out: Boolean = false) {
        var frames = 0
        var made = 0

        fun make() = LiveFlagDetector("fake") {
            frames++
            FlagResult(out, flagBox.takeIf { out }, null, if (out) 0.9f else 0.1f)
        }.also { made++ }
    }

    @Test
    fun aFlagSeenWhileArmedStartsTheRecordingAndItsLossIsTracked() = runTest {
        val flag = FakeFlag()
        val c = armed(flag = flag::make)
        c.onFrame(frame(1))
        assertEquals(State.Armed, c.state.value)
        flag.out = true
        sink.pts = 2_000L
        c.onFrame(frame(2))
        assertEquals("no finish line needed", State.Acquisition(flagVisible = true), c.state.value)
        assertEquals(listOf("start"), sink.calls.map { it.substringBefore(':') })
        assertTrue(transitions.last(), transitions.last().endsWith("(flag:FlagSeen)"))
        flag.out = false
        sink.pts = 3_000L
        c.onFrame(frame(3))
        assertEquals(State.Acquisition(flagVisible = false), c.state.value)
        assertTrue(transitions.last(), transitions.last().endsWith("(flag:FlagLost)"))
        sink.pts = 4_000L
        c.stop()
        assertEquals(listOf(FlagInterval(2_000, 3_000)), sink.sidecars.single().flagIntervals)
        assertEquals(
            listOf(
                "detector fake",
                "FlagSeen at ${2 * FRAME_NS}: $flagBox 0.9",
                "FlagLost at ${3 * FRAME_NS}: null 0.1",
            ),
            flagLog,
        )
    }

    @Test
    fun theFlagIsNotLookedForBeforeArmed() = runTest {
        val flag = FakeFlag(out = true)
        val c = controller(
            silence,
            scope = backgroundScope,
            nowMs = { testScheduler.currentTime },
            flag = flag::make,
        )
        c.updateSettings(CaptureSettings(bellAutomation = false))
        c.onFrame(frame(1))
        c.standby()
        c.onFrame(frame(2))
        c.bellNow()
        c.onFrame(frame(3))
        assertEquals(State.Arming, c.state.value)
        assertEquals(0, flag.frames)
        advanceTimeBy(ARM_DELAY_MS)
        runCurrent()
        assertEquals(State.Armed, c.state.value)
        c.onFrame(frame(4))
        assertEquals(State.Acquisition(flagVisible = true), c.state.value)
        assertEquals(1, flag.frames)
    }

    @Test
    fun aStopWhileTheFlagIsStillOutWaitsForTheNextFlag() = runTest {
        val flag = FakeFlag(out = true)
        val c = armed(flag = flag::make)
        c.onFrame(frame(1))
        c.stop()
        c.onFrame(frame(2))
        assertEquals("the same flag does not restart the recording", State.Armed, c.state.value)
        flag.out = false
        c.onFrame(frame(3))
        flag.out = true
        c.onFrame(frame(4))
        assertEquals(State.Acquisition(flagVisible = true), c.state.value)
        assertEquals(listOf("start", "stop", "start"), sink.calls.map { it.substringBefore(':') })
        assertEquals("one detector for the whole armed session", 1, flag.made)
    }

    @Test
    fun recordNowWithTheFlagOutCountsItAsSeen() = runTest {
        val flag = FakeFlag(out = true)
        val c = armed(flag = flag::make)
        c.onFrame(frame(1))
        c.stop()
        c.recordNow()
        assertEquals(State.Acquisition(flagVisible = false), c.state.value)
        c.onFrame(frame(2))
        assertEquals("the absence timer must not run while the flag is out", State.Acquisition(true), c.state.value)
    }

    @Test
    fun eachArmedSessionGetsAFreshDetectorAndAnEndedOneCannotDispatch() = runTest {
        val flag = FakeFlag(out = true)
        val queued = ArrayDeque<Runnable>()
        val c = armed(flag = flag::make, flagExecutor = { queued += it })
        c.onFrame(frame(1))
        queued.removeFirst().run()
        assertEquals(State.Acquisition(flagVisible = true), c.state.value)
        c.onFrame(frame(2))
        c.stop()
        c.stop()
        assertEquals(State.Setup, c.state.value)
        queued.removeFirst().run()
        assertEquals("a frame of an ended session changes nothing", State.Setup, c.state.value)
        c.standby()
        c.bellNow()
        advanceTimeBy(ARM_DELAY_MS)
        runCurrent()
        c.onFrame(frame(3))
        queued.removeFirst().run()
        assertEquals(State.Acquisition(flagVisible = true), c.state.value)
        assertEquals(2, flag.made)
        assertEquals(listOf("detector fake", "detector fake"), flagLog.filter { it.startsWith("detector") })
        assertTrue(queued.isEmpty())
    }

    @Test
    fun aSlowFlagDetectorNeitherHoldsUpCrossingsNorQueuesFrames() = runTest {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val seen = Collections.synchronizedList(ArrayList<Long>())
        val worker = Executors.newSingleThreadExecutor()
        val slow = LiveFlagDetector("slow") {
            seen += it.ptsNs
            started.countDown()
            release.await(LATCH_S, TimeUnit.SECONDS)
            FlagResult(false, null, null)
        }
        val c = armed(flag = { slow }, flagExecutor = worker)
        c.updateSettings(sceneSettings())
        val frames = riders.frames!!
        val start = 25 // as in the crossing test above: the slit-scan background warms up before the recording
        c.onFrame(frames.first())
        assertTrue(started.await(LATCH_S, TimeUnit.SECONDS))
        frames.subList(1, start).forEach(c::onFrame)
        c.recordNow()
        frames.drop(start).forEach(c::onFrame)
        assertEquals("crossings beep while the flag model is busy", riders.labels.crossings.size, crossingBeeps())
        release.countDown()
        worker.shutdown()
        assertTrue(worker.awaitTermination(LATCH_S, TimeUnit.SECONDS))
        val newest = listOf(frames.first(), frames.last()).map { it.ptsNs }
        assertEquals("the busy detector gets only the newest frame", newest, seen)
    }

    private companion object {
        const val NS_PER_US = 1000L
        const val FLAG_ABSENT_MS = 15_000L
        const val ARM_DELAY_MS = 10_000L
        const val FRAME_NS = 33_000_000L
        const val LATCH_S = 5L
        val NO_FLAG = LiveFlagDetector("none") { FlagResult(false, null, null) }
    }
}
