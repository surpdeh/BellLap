package net.belllap.vision.finishline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Strips of [SAMPLES] samples at 30 fps, [LOW] road with [HIGH] foreground; each frame is a list of covered ranges. */
class StreakTrackerTest {
    private fun riders(vararg frames: List<IntRange>, spread: IntArray = IntArray(SAMPLES)): List<DetectedCrossing> {
        val tracker = StreakTracker(StreakConfig(), SAMPLES)
        val road = IntArray(SAMPLES) { LOW }
        frames.forEachIndexed { i, covered ->
            val strip = IntArray(SAMPLES) { s -> if (covered.any { s in it }) HIGH else LOW }
            tracker.process(i, i * FRAME_NS, strip, road, spread)
        }
        return tracker.finish()
    }

    private fun onsets(vararg frames: List<IntRange>) = riders(*frames).map { it.frameIndex }

    private val none = emptyList<IntRange>()

    /** Side-on: the tyre touches at two heights, the body fills the gap a frame later, then the rear wheel leaves. */
    private val sideOn = arrayOf(
        listOf(100..115, 170..199),
        listOf(20..60, 105..125, 160..199),
        listOf(0..199),
        listOf(90..110, 150..199),
    )

    @Test
    fun thePiecesOfOneRiderAreOneCrossingAtTheFirstFrame() {
        assertEquals(listOf(1), onsets(none, *sideOn, none, none))
    }

    @Test
    fun aRiderAfterOneEmptyFrameIsASecondRider() {
        assertEquals(listOf(0, 5), onsets(*sideOn, none, *sideOn, none))
    }

    @Test
    fun aHeadOnRiderDriftingAlongTheLineIsOneCrossing() {
        val frames = Array(15) { i -> listOf(180 - 10 * i..195 - 10 * i) }
        assertEquals(listOf(0), onsets(*frames))
    }

    @Test
    fun twoHeadOnRidersStayTwoWhenTheirStreaksMeet() {
        val apart = Array(8) { listOf(20..40, 80..100) }
        val touching = Array(4) { listOf(20..100) }
        assertEquals(listOf(0, 0), onsets(*apart, *touching))
    }

    @Test
    fun aLoosePieceThatNeverJoinsIsNotASecondRider() {
        val frames = Array(5) { listOf(0..9, 60..199) }
        assertEquals(listOf(0), onsets(*frames))
    }

    @Test
    fun aBlipOfOneOrTwoFramesIsNotARider() {
        assertEquals(emptyList<Int>(), onsets(none, listOf(50..99), listOf(50..99), none, none))
    }

    @Test
    fun foregroundWithinTheRoadsOwnFlickerIsIgnored() {
        val frames = Array(6) { listOf(20..80) }
        val flicker = IntArray(SAMPLES) { (HIGH - LOW) / 4 }
        assertEquals(1, riders(*frames).size)
        assertEquals(0, riders(*frames, spread = flicker).size)
    }

    /** The known limit: riders side by side who start together and overlap are one streak, so they count as one. */
    @Test
    fun ridersWhoOverlapFromTheStartCountAsOne() {
        val frames = Array(6) { listOf(20..100, 95..180) }
        assertEquals(listOf(0), onsets(*frames))
    }

    @Test
    fun theCrossingCarriesItsPlaceTimeAndConfidence() {
        val c = riders(none, *Array(4) { listOf(50..149) }).single()
        assertEquals(FRAME_NS, c.ptsNs)
        assertEquals(0.5f, c.centerFraction, 0.01f)
        assertTrue(c.confidence > 0f && c.confidence <= 1f)
    }

    private companion object {
        const val FRAME_NS = 33_333_333L
        const val SAMPLES = 200
        const val LOW = 100
        const val HIGH = 200
    }
}
