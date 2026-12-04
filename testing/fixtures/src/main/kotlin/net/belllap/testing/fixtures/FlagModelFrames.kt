package net.belllap.testing.fixtures

import net.belllap.vision.core.Frame
import kotlin.math.abs

/**
 * Two frames for the flag model's parity tests (F35). Integer arithmetic only, so the JVM, ART and
 * `ml/flag/parity.py` (which builds the same pixels in numpy) agree on every byte. Change one side, change both.
 */
object FlagModelFrames {
    private const val PAD_BYTE: Byte = 0x55

    /**
     * 1000x700 with a stride of 1008 (the padding holds junk): a high-frequency pattern, so every bilinear weight
     * and the letterbox padding show up in the prepared input.
     */
    fun pattern(): Frame {
        val w = 1000
        val h = 700
        val stride = 1008
        val luma = ByteArray(stride * h) { PAD_BYTE }
        for (y in 0 until h) {
            for (x in 0 until w) luma[y * stride + x] = ((((x * 37) xor (y * 91)) + ((x * y) shr 5)) and 0xFF).toByte()
        }
        return Frame(0L, w, h, stride, luma)
    }

    /**
     * 1280x720: sky over road, a dark pole and a waved 9x6 chequered flag of 20 px cells. Every column of the flag is
     * shifted by a triangle wave, and its light cells darken where the wave bends.
     */
    fun flag(): Frame {
        val w = 1280
        val h = 720
        val luma = ByteArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) luma[y * w + x] = flagPixel(x, y).toByte()
        }
        return Frame(0L, w, h, w, luma)
    }

    private const val CELL = 20
    private const val COLS = 9
    private const val ROWS = 6
    private const val FLAG_X = 696
    private const val FLAG_Y = 190
    private const val POLE_WIDTH = 6
    private const val POLE_ABOVE = 10
    private const val POLE_LENGTH = 430
    private const val PERIOD = 104
    private const val AMPLITUDE = 12
    private const val HORIZON = 400
    private const val DARK = 30
    private const val LIGHT = 225
    private const val POLE = 40

    private fun flagPixel(x: Int, y: Int): Int {
        val t = x - FLAG_X
        val off = abs(Math.floorMod(t, PERIOD) - PERIOD / 2) * AMPLITUDE / (PERIOD / 2) - AMPLITUDE / 2
        val v = y - FLAG_Y - off
        val onFlag = t >= 0 && t < COLS * CELL && v >= 0 && v < ROWS * CELL
        val onPole = x >= FLAG_X - POLE_WIDTH && x < FLAG_X && y >= FLAG_Y - POLE_ABOVE && y < FLAG_Y + POLE_LENGTH
        return when {
            onFlag -> if ((t / CELL + v / CELL) % 2 == 0) DARK else LIGHT - abs(off) * 3
            onPole -> POLE
            y < HORIZON -> 170 + y / 20 + (x / 40) % 5
            else -> 95 + ((x + 2 * y) / 7) % 9
        }
    }
}
