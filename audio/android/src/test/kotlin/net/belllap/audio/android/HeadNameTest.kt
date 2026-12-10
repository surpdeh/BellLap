package net.belllap.audio.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class HeadNameTest {
    @Test
    fun namesTheHeadByTheFirstEightHexOfItsSha256() {
        // sha256("abc") = ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad
        assertEquals("yamnet+head@ba7816bf", headName("abc".toByteArray()))
    }

    @Test
    fun aDifferentHeadGetsADifferentName() {
        assertNotEquals(headName("""{"a":1}""".toByteArray()), headName("""{"a":2}""".toByteArray()))
    }
}
