package net.belllap.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class PlacingsTest {
    private fun crossing(frame: Int, note: String = "") =
        SidecarCrossing(frame * 1_000_000L / 30, frame, 0.9f, CrossingSource.REFINED, note)

    private val sidecar = Sidecar(
        id = "a",
        name = "A grade",
        videoFile = "acq_a.mp4",
        device = SidecarDevice("G", "P", 36),
        fps = 30,
        width = 1920,
        height = 1080,
        firstFramePtsUs = 1_000_000,
        crossings = listOf(crossing(30), crossing(90), crossing(150)).map { it.copy(ptsUs = it.ptsUs + 1_000_000) },
        appVersion = "t",
    )

    @Test
    fun noteIsTrimmedAndSetOnOneMark() {
        val edited = sidecar.withCrossingNote(1, "  Red 12 ")
        assertEquals(listOf("", "Red 12", ""), edited.crossings.map { it.note })
    }

    @Test
    fun noteOutOfRangeChangesNothing() {
        assertSame(sidecar, sidecar.withCrossingNote(3, "x"))
        assertSame(sidecar, sidecar.withCrossingNote(-1, "x"))
    }

    @Test
    fun movedMarkKeepsItsNote() {
        val noted = sidecar.withCrossingNote(0, "Blue 3")
        val moved = noted.withCrossingMoved(0, 7_000_000, 180)
        assertEquals("Blue 3", moved.crossings.last().note)
    }

    @Test
    fun placingsAreOrderedByCrossingWithTimeSinceFirstFrame() {
        val p = sidecar.withCrossingNote(0, "Blue 3").placings()
        assertEquals(listOf(1, 2, 3), p.map { it.place })
        assertEquals(listOf(0, 1, 2), p.map { it.markIndex })
        assertEquals(listOf(1_000_000L, 3_000_000L, 5_000_000L), p.map { it.timeUs })
        assertEquals("Blue 3", p[0].note)
    }

    @Test
    fun textListsEachFinisherAndNamesTheUnnoted() {
        val text = sidecar.withCrossingNote(0, "Blue 3").placingsText()
        assertEquals(
            """
            A grade
            1. Blue 3 (1.000 s)
            2. Unknown (3.000 s)
            3. Unknown (5.000 s)
            """.trimIndent(),
            text,
        )
    }

    @Test
    fun textForNoFinishers() {
        assertEquals("A grade\nNo finishers marked", sidecar.copy(crossings = emptyList()).placingsText())
    }

    @Test
    fun sidecarWithoutNotesStillDecodes() {
        val json = sidecar.encode().replace(Regex(""",\s*"note"\s*:\s*"[^"]*""""), "")
        assertEquals(sidecar.crossings.map { it.copy(note = "") }, Sidecar.decode(json).crossings)
    }

    @Test
    fun noteRoundTripsThroughTheSidecarFile() {
        val noted = sidecar.withCrossingNote(2, "Green 7, \"Sam\"")
        assertEquals(noted, Sidecar.decode(noted.encode()))
    }
}
