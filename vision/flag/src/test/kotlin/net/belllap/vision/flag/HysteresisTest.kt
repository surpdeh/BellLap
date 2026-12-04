package net.belllap.vision.flag

import org.junit.Assert.assertEquals
import org.junit.Test

class HysteresisTest {
    private val ms = 1_000_000L

    /** Feeds a candidate pattern at 100 ms steps and returns the visible flags. */
    private fun feed(pattern: String): String {
        val h = Hysteresis(onNs = 300 * ms, onGapNs = 250 * ms, offNs = 300 * ms)
        return pattern.mapIndexed { i, c -> if (h.update(c == '#', i * 100 * ms)) 'V' else '.' }.joinToString("")
    }

    @Test
    fun turnsOnAfterTheOnsetAndOffAfterTheHold() {
        assertEquals("...VVVVVVV....", feed("#######......."))
    }

    @Test
    fun aShortGapDoesNotRestartTheOnsetButALongOneDoes() {
        assertEquals("...VV", feed("##.##"))
        assertEquals(".....", feed("#..##"))
    }

    @Test
    fun aShortDropoutKeepsItVisible() {
        assertEquals("...VVVVVVV", feed("####..####"))
    }
}
