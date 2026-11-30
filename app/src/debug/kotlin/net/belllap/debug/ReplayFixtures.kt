package net.belllap.debug

import net.belllap.audio.bell.BellClassifier
import net.belllap.audio.bell.BellDetectorConfig
import net.belllap.audio.source.WavIo
import net.belllap.core.model.FinishLine
import net.belllap.core.model.NormPoint
import net.belllap.core.replay.BellDetector
import net.belllap.core.replay.CrossingDetector
import net.belllap.core.replay.Detectors
import net.belllap.core.replay.FlagDetector
import net.belllap.testing.fixtures.Fixtures
import net.belllap.testing.fixtures.SceneRenderer
import net.belllap.testing.fixtures.SceneSpec
import net.belllap.vision.finishline.SlitScanCrossingDetector
import net.belllap.vision.flag.ChequeredFlagDetector
import java.io.File
import net.belllap.audio.bell.BellDetector as BellCascade

/** A video and audio pair to replay, plus the detectors to run on it. */
class ReplayInput(val name: String, val video: File, val audio: File, val detectors: Detectors)

/** Builds replayable inputs on the device, so no media is committed to the repo. */
object ReplayFixtures {
    const val RACE_SYNTH = "race_synth"

    /** The synthetic scene's finish line: vertical at the line column, from the road top to the frame bottom. */
    private val SCENE_LINE = SceneRenderer.LINE_X.toFloat().div(SceneSpec.WIDTH).let { x ->
        FinishLine(NormPoint(x, SceneRenderer.ROAD_TOP.toFloat() / SceneSpec.HEIGHT), NormPoint(x, 1f))
    }

    /**
     * Generates the `race_synth` fixture, writes its WAV, and encodes its frames to MP4 (cached). When the MP4 is
     * already in [dir] (cached, or placed there by the emulator tests from host-encoded assets), only the labels
     * are generated. The bell is found by the real F14 cascade with [bellClassifier]; the flag by the real F16
     * texture detector; crossings by the real F18 slit-scan detector on the scene's finish line.
     */
    fun raceSynth(dir: File, bellClassifier: BellClassifier): ReplayInput {
        val wav = File(dir, "$RACE_SYNTH.wav")
        val mp4 = File(dir, "$RACE_SYNTH.mp4")
        val encoded = mp4.length() > 0L
        val fixture = Fixtures.race(withFrames = !encoded)
        val labels = fixture.labels
        val audio = checkNotNull(fixture.audio)
        if (!wav.exists()) WavIo.write(wav, audio.sampleRate, audio.samples)
        if (!encoded) Mp4Encoder.encode(checkNotNull(fixture.frames), checkNotNull(labels.fps).toInt(), mp4)
        val slitScan = SlitScanCrossingDetector(SCENE_LINE)
        val crossing = CrossingDetector { ReplayProfile.time(ReplayProfile.crossingNs) { slitScan.accept(it).isNotEmpty() } }
        val textureFlag = ChequeredFlagDetector()
        val flag = FlagDetector { ReplayProfile.time(ReplayProfile.flagNs) { textureFlag.accept(it).visible } }
        val cascade = BellCascade(audio.sampleRate, bellClassifier, BellDetectorConfig())
        val bell = BellDetector { chunk -> ReplayProfile.time(ReplayProfile.bellNs) { cascade.accept(chunk).isNotEmpty() } }
        return ReplayInput(RACE_SYNTH, mp4, wav, Detectors(bell, flag, crossing))
    }
}
