package net.belllap.vision.android

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import net.belllap.testing.fixtures.FlagModelFrames
import net.belllap.vision.core.Frame
import net.belllap.vision.flag.FlagBox
import net.belllap.vision.flag.FlagModelTensors
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.security.MessageDigest

/**
 * Tier 2: the F35 flag model through LiteRT on the emulator gives what `ml/flag/detect.py` gives on the host, on the
 * two [FlagModelFrames]. Expected values are printed by `ml/flag/parity.py`. Skipped when the build has no model
 * (it is fetched from the private bucket, so forks and local builds without it do not carry one).
 */
@RunWith(AndroidJUnit4::class)
class LiteRtFlagModelOnDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    private fun model(): LiteRtFlagBoxModel {
        assumeTrue(
            "No ${LiteRtFlagBoxModel.MODEL_ASSET} in this build: put it in vision/android/model/ " +
                "(scripts/flag/fetch-model.sh) to run the on-device model tests",
            LiteRtFlagBoxModel.bundled(context),
        )
        return LiteRtFlagBoxModel.load(context)
    }

    private fun sha256(t: FlagModelTensors, frame: Frame): String {
        val input = ByteArray(t.inputBytes).also { t.prepare(frame, it) }
        return MessageDigest.getInstance("SHA-256").digest(input).joinToString("") { "%02x".format(it) }
    }

    /** ART's float arithmetic must round as the JVM's and numpy's do; this part needs no model. */
    @Test
    fun theInputIsPreparedOnArtAsDetectPyPreparesIt() {
        val t = FlagModelTensors(640, 384, 0.0078125f, 127)
        assertEquals(PATTERN_SHA256, sha256(t, FlagModelFrames.pattern()))
        assertEquals(FLAG_SHA256, sha256(t, FlagModelFrames.flag()))
    }

    @Test
    fun theModelTakesTheInputItWasTrainedOn() {
        model().use {
            val t = it.tensors
            assertEquals(listOf(640, 384, 127), listOf(t.width, t.height, t.zeroPoint))
            assertEquals(0.0078125f, t.scale, 0f)
        }
    }

    @Test
    fun theSyntheticFlagIsFoundWhereAndAsSurelyAsOnTheHost() {
        val frame = FlagModelFrames.flag()
        val found = model().use { it.detect(frame) }.sortedByDescending { it.score }
        Log.i(TAG, "flag frame: $found")
        val best = found.first()
        assertEquals(0.5234f, best.score, SCORE_TOLERANCE)
        val expected = doubleArrayOf(0.53843, 0.25459, 0.53843 + 0.14317, 0.25459 + 0.18396)
        assertArrayEquals(expected, best.box.fractions(frame))
    }

    @Test
    fun theHighFrequencyPatternHasNoFlag() {
        val found = model().use { it.detect(FlagModelFrames.pattern()) }
        Log.i(TAG, "pattern frame: $found")
        // detect.py's best box on this frame scores 0.0195.
        assertTrue("$found", found.all { it.score < NO_FLAG_SCORE })
    }

    private fun FlagBox.fractions(f: Frame) = doubleArrayOf(
        x.toDouble() / f.width,
        y.toDouble() / f.height,
        (x + width).toDouble() / f.width,
        (y + height).toDouble() / f.height,
    )

    private fun assertArrayEquals(expected: DoubleArray, actual: DoubleArray) =
        org.junit.Assert.assertArrayEquals(
            "box corners ${actual.toList()}, host ${expected.toList()}",
            expected,
            actual,
            BOX_TOLERANCE,
        )

    private companion object {
        const val TAG = "BellLapFlagModel"
        const val PATTERN_SHA256 = "26effb00a694b90c551f3affbc8e4e82197d2766a3ac38da1e07c6c8ed5c3172"
        const val FLAG_SHA256 = "9fb9af605013b527eec64f0b8004daa3d37e3710197981f406c20b7a5c159fcc"

        /** About 8 quantisation steps of the score (1/256). */
        const val SCORE_TOLERANCE = 0.03f

        /** A share of the frame side: 1% is 13 px across, 7 px down a 1280x720 frame. */
        const val BOX_TOLERANCE = 0.01
        const val NO_FLAG_SCORE = 0.05f
    }
}
