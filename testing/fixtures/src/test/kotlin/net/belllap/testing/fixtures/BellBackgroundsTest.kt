package net.belllap.testing.fixtures

import net.belllap.audio.source.WavIo
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class BellBackgroundsTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun writesEveryClipTheIndexNamesAndRerunsAreIdentical() {
        val a = tmp.newFolder("a")
        val b = tmp.newFolder("b")
        val entries = BellBackgrounds.write(a)
        BellBackgrounds.write(b)
        val distractors = BellBackgrounds.DISTRACTOR_KINDS.size * BellBackgrounds.DISTRACTORS_PER_KIND
        assertEquals(BellBackgrounds.AMBIENCE_SEEDS.size + distractors, entries.size)
        for (e in entries) {
            val wav = WavIo.read(File(a, e.file))
            assertEquals(16000, wav.sampleRate)
            assertEquals((e.durationS * 16000).toInt(), wav.samples.size)
            assertArrayEquals(File(a, e.file).readBytes(), File(b, e.file).readBytes())
        }
        assertTrue(File(a, BellBackgrounds.INDEX).readText() == File(b, BellBackgrounds.INDEX).readText())
    }

    @Test
    fun aDistractorIsLouderThanItsFloorWhereTheEventSits() {
        for (kind in BellBackgrounds.DISTRACTOR_KINDS) {
            val x = BellBackgrounds.distractor(kind, 7)
            fun peak(from: Int, to: Int) = (from until to).maxOf { Math.abs(x[it].toInt()) }
            assertTrue("$kind event should stand above the floor", peak(9_600, 12_000) > peak(0, 4_000))
        }
    }
}
