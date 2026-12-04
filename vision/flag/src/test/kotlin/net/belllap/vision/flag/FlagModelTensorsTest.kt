package net.belllap.vision.flag

import net.belllap.testing.fixtures.FlagModelFrames
import net.belllap.vision.core.Frame
import org.junit.Assert.assertEquals
import org.junit.Test
import java.security.MessageDigest

/**
 * The model's input bytes must be detect.py's exactly, or the phone runs a different model from the one scored.
 * Expected hashes and samples come from `ml/flag/parity.py` on the shipped model's input (640x384, scale 1/128,
 * zero point 127); rerun it after changing the frames or the model's input.
 */
class FlagModelTensorsTest {
    private val tensors = FlagModelTensors(WIDTH, HEIGHT, 0.0078125f, 127)

    private fun prepared(frame: Frame) = ByteArray(tensors.inputBytes).also { tensors.prepare(frame, it) }

    private fun sha256(bytes: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /** The byte at ([row], [col], [channel]) of the HWC input. */
    private fun ByteArray.at(row: Int, col: Int, channel: Int) =
        this[(row * WIDTH + col) * 3 + channel].toInt() and 0xFF

    @Test
    fun theStridedPatternFrameIsPreparedByteForByteAsDetectPy() {
        val input = prepared(FlagModelFrames.pattern())
        // Scale 0.5486: 548x384 of image, then 92 columns of padding.
        assertEquals(listOf(52, 59, 193, 101, 127), SAMPLES.map { (r, c, ch) -> input.at(r, c, ch) })
        assertEquals("26effb00a694b90c551f3affbc8e4e82197d2766a3ac38da1e07c6c8ed5c3172", sha256(input))
    }

    @Test
    fun theFlagFrameIsPreparedByteForByteAsDetectPy() {
        val input = prepared(FlagModelFrames.flag())
        // Scale 0.5: 640x360 of image, then 24 rows of padding.
        assertEquals(listOf(170, 170, 98, 127, 127), SAMPLES.map { (r, c, ch) -> input.at(r, c, ch) })
        assertEquals("9fb9af605013b527eec64f0b8004daa3d37e3710197981f406c20b7a5c159fcc", sha256(input))
    }

    @Test
    fun aReusedBufferHoldsOnlyTheLatestFrame() {
        val buffer = prepared(FlagModelFrames.pattern())
        tensors.prepare(FlagModelFrames.flag(), buffer)
        assertEquals(sha256(prepared(FlagModelFrames.flag())), sha256(buffer))
    }

    @Test
    fun boxesAreMappedFromTheLetterboxToFramePixels() {
        // 1280x720 at scale 0.5 fills 640x360 of the 640x384 input: x is a share of 640 either way, y of 384 vs 360.
        val box = floatArrayOf(90f / HEIGHT, 0.5f, 180f / HEIGHT, 0.75f)
        val found = tensors.detections(1280, 720, arrayOf(box), floatArrayOf(0f), floatArrayOf(0.8f), 1)
        assertEquals(listOf(ScoredBox(FlagBox(640, 180, 320, 180), 0.8f)), found)
    }

    @Test
    fun boxesAreClippedToTheFrameAndPaddingOnlyBoxesDropped() {
        // The first box runs into the padding and off the right edge; the second is all padding.
        val boxes = arrayOf(
            floatArrayOf(350f / HEIGHT, 0.9f, 370f / HEIGHT, 1.1f),
            floatArrayOf(365f / HEIGHT, 0.1f, 380f / HEIGHT, 0.2f),
        )
        val found = tensors.detections(1280, 720, boxes, floatArrayOf(0f, 0f), floatArrayOf(0.7f, 0.6f), 2)
        assertEquals(listOf(ScoredBox(FlagBox(1152, 700, 128, 20), 0.7f)), found)
    }

    @Test
    fun otherClassesAndSlotsBeyondTheCountAreIgnored() {
        val box = floatArrayOf(0.1f, 0.1f, 0.2f, 0.2f)
        val found = tensors.detections(
            1280,
            720,
            arrayOf(box, box, box),
            floatArrayOf(1f, 0f, 0f),
            floatArrayOf(0.9f, 0.5f, 0.4f),
            2,
        )
        assertEquals(listOf(0.5f), found.map { it.score })
    }

    private companion object {
        const val WIDTH = 640
        const val HEIGHT = 384

        /** (row, column, channel), as `ml/flag/parity.py` prints them. */
        val SAMPLES = listOf(
            Triple(0, 0, 0),
            Triple(0, 1, 2),
            Triple(200, 303, 1),
            Triple(383, 547, 0),
            Triple(383, 548, 0),
        )
    }
}
