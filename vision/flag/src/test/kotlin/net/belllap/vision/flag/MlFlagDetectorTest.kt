package net.belllap.vision.flag

import net.belllap.testing.fixtures.Fixtures
import net.belllap.testing.fixtures.SceneRenderer
import net.belllap.vision.core.Frame
import net.belllap.vision.core.ImageSequenceFrameSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MlFlagDetectorTest {
    private val ms = 1_000_000L
    private val ns = 1_000 * ms

    /** A grey frame with optional painted rectangles: each is (box, pixel function of the box-relative x, y). */
    private fun frame(i: Int, w: Int, h: Int, vararg paint: Pair<FlagBox, (Int, Int) -> Int>, fps: Double = 30.0) =
        IntArray(w * h) { GREY }.let { px ->
            for ((b, f) in paint) {
                for (y in 0 until b.height) for (x in 0 until b.width) px[(b.y + y) * w + b.x + x] = f(x, y)
            }
            Frame(ImageSequenceFrameSource.ptsOf(i, fps), w, h, w, ByteArray(px.size) { px[it].toByte() })
        }

    private fun chequer(cell: Int): (Int, Int) -> Int = { x, y -> if ((x / cell + y / cell) % 2 == 0) DARK else LIGHT }

    private fun stripes(cell: Int, vertical: Boolean): (Int, Int) -> Int =
        { x, y -> if ((if (vertical) x else y) / cell % 2 == 0) DARK else LIGHT }

    /** A model that always reports [boxes]. */
    private fun always(vararg boxes: ScoredBox) = FlagBoxModel { boxes.toList() }

    private fun run(model: FlagBoxModel, frames: List<Frame>, config: MlFlagConfig = MlFlagConfig()) =
        MlFlagDetector(model, config).let { d -> frames.map { it.ptsNs to d.accept(it) } }

    private fun blank(count: Int, fps: Double = 30.0) = List(count) { frame(it, 64, 48, fps = fps) }

    @Test
    fun modelRunsAboutEightTimesASecondOfPtsWhateverTheFrameRate() {
        for (fps in listOf(30.0, 60.0)) {
            var calls = 0
            run({
                calls++
                emptyList()
            }, blank((10 * fps).toInt(), fps))
            assertTrue("$calls model runs in 10 s at $fps fps", calls in 70..80)
        }
    }

    @Test
    fun framesBetweenRunsKeepTheLastVerdict() {
        val flag = FlagBox(4, 4, 20, 20)
        var calls = 0
        val r = run({ if (calls++ == 0) listOf(ScoredBox(flag, 0.9f)) else emptyList() }, blank(8))
        // Runs on frame 0 (box) and next at frame 4 (133 ms >= 125 ms, no box).
        assertEquals(listOf(flag, flag, flag, flag, null, null, null, null), r.map { it.second.box })
    }

    @Test
    fun aConfidentBoxIsTheFlagWithoutTexture() {
        val box = FlagBox(10, 10, 30, 20)
        val r = run(always(ScoredBox(box, 0.9f)), blank(60))
        val seen = r.first { it.second.visible }.first
        assertTrue("seen at $seen", seen in 500 * ms..700 * ms)
        assertEquals(box, r.last().second.box)
        assertNull("a plain box has no chequer", r.last().second.textureBox)
    }

    @Test
    fun theTopScoreOfTheLatestRunIsReportedEvenBelowTheThresholds() {
        var calls = 0
        val weak = listOf(ScoredBox(FlagBox(1, 1, 4, 4), 0.1f), ScoredBox(FlagBox(2, 2, 4, 4), 0.2f))
        val model = FlagBoxModel { if (calls++ == 0) weak else emptyList() }
        val r = run(model, blank(8))
        assertEquals(listOf(0.2f, 0.2f, 0.2f, 0.2f, null, null, null, null), r.map { it.second.topScore })
        assertTrue(r.none { it.second.box != null })
    }

    @Test
    fun anUnsureBoxNeedsTheTextureUnlessConfirmIsOff() {
        val unsure = always(ScoredBox(FlagBox(10, 10, 30, 20), 0.4f))
        assertTrue(run(unsure, blank(60)).none { it.second.visible || it.second.box != null })
        assertTrue(run(unsure, blank(60), MlFlagConfig(confirm = false)).last().second.visible)
        val weak = always(ScoredBox(FlagBox(10, 10, 30, 20), 0.2f))
        assertTrue(run(weak, blank(60), MlFlagConfig(confirm = false)).none { it.second.visible })
    }

    @Test
    fun theConfirmerSeesASmallChequerThatF16DownscalesAway() {
        val flag = FlagBox(900, 200, 48, 36)
        val frames = List(30) { frame(it, 1280, 720, flag to chequer(6)) }
        val r = run(always(ScoredBox(flag, 0.4f)), frames)
        assertTrue(r.last().second.visible)
        assertEquals(flag, r.last().second.box)
        assertEquals(flag, r.last().second.textureBox)
        val f16 = ChequeredFlagDetector()
        assertTrue("F16 at 320 wide cannot see it", frames.all { f16.accept(it).textureBox == null })
    }

    @Test
    fun plainAndStripedBoxesAreNotConfirmed() {
        val plain = FlagBox(100, 100, 48, 36)
        val vertical = FlagBox(300, 100, 48, 36)
        val horizontal = FlagBox(500, 100, 48, 36)
        val frames = List(30) {
            frame(it, 1280, 720, vertical to stripes(6, vertical = true), horizontal to stripes(6, vertical = false))
        }
        for (box in listOf(plain, vertical, horizontal)) {
            val r = run(always(ScoredBox(box, 0.4f)), frames)
            assertTrue("$box", r.none { it.second.visible || it.second.box != null || it.second.textureBox != null })
        }
    }

    @Test
    fun aFewChequeredTilesInALargeBoxAreNotEnoughWithAMinimumShare() {
        // Like a tree crown against the sky: a big box where only one corner looks chequered.
        val box = FlagBox(100, 100, 120, 80)
        val patch = FlagBox(100, 100, 16, 16)
        val sparse = List(30) { frame(it, 1280, 720, patch to chequer(4)) }
        val full = List(30) { frame(it, 1280, 720, box to chequer(6)) }
        val unsure = always(ScoredBox(box, 0.4f))
        val strict = MlFlagConfig(confirmMinShare = 0.1)
        assertTrue("the tile count alone confirms it", run(unsure, sparse).last().second.visible)
        assertTrue(run(unsure, sparse, strict).none { it.second.visible || it.second.textureBox != null })
        assertTrue("a flag fills its box", run(unsure, full, strict).last().second.visible)
    }

    @Test
    fun aConfirmedBoxBeatsAHigherScoredPlainOne() {
        val flag = FlagBox(900, 200, 48, 36)
        val plain = FlagBox(100, 100, 48, 36)
        val frames = List(30) { frame(it, 1280, 720, flag to chequer(6)) }
        val last = run(always(ScoredBox(plain, 0.5f), ScoredBox(flag, 0.4f)), frames).last().second
        assertEquals(flag, last.box)
        assertEquals(flag, last.textureBox)
        assertTrue(last.visible)
    }

    @Test
    fun onTheSyntheticFlagFixtureTheConfirmerTracksTheWavingFlag() {
        // A model that always points at the flag's place: only the frames that show the flag confirm it.
        val box = FlagBox(SceneRenderer.FLAG_X, SceneRenderer.FLAG_Y, SceneRenderer.FLAG_W, SceneRenderer.FLAG_H)
        val r = run(always(ScoredBox(box, 0.4f)), Fixtures.flag().frames!!)
        val onsets = r.zipWithNext().filter { (a, b) -> !a.second.visible && b.second.visible }.map { it.second.first }
        assertEquals(2, onsets.size)
        assertTrue("onsets $onsets", onsets[0] in 4 * ns..5 * ns && onsets[1] in 15 * ns..16 * ns)
        val lost = r.first { it.first > 9 * ns && !it.second.visible }.first
        assertTrue("lost at $lost", lost in 9 * ns..10 * ns)
    }

    private companion object {
        const val GREY = 128
        const val DARK = 25
        const val LIGHT = 235
    }
}
