package net.belllap.vision.flag

import net.belllap.vision.core.Frame
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * The F35 flag model's tensor contract, byte for byte as `ml/flag/detect.py` (and so training) feeds it. Pure Kotlin:
 * the LiteRT wrapper in `:vision:android` only moves these arrays in and out of the interpreter.
 *
 * Input: [width] x [height] x 3 uint8, HWC. The luma frame is scaled by s = min(height/h, width/w) to
 * int(h*s) x int(w*s) with half-pixel bilinear sampling (tf.image.resize, no antialias), placed top-left, and the
 * rest padded with the value that dequantises to 0. Pixel p enters as (p - 127) / 128, quantised with the input
 * tensor's [scale] and [zeroPoint]; the three channels are equal.
 *
 * Output: the model's TFLite_Detection_PostProcess boxes (ymin, xmin, ymax, xmax), normalised to the letterboxed
 * input, mapped back to full-frame pixels by [detections].
 */
class FlagModelTensors(val width: Int, val height: Int, val scale: Float, val zeroPoint: Int) {
    init {
        require(width > 0 && height > 0) { "input must be at least 1x1, got ${width}x$height" }
        require(scale > 0f && zeroPoint in 0..MAX_BYTE) { "not uint8 quantisation: scale $scale, zero $zeroPoint" }
    }

    /** Bytes of one input tensor. */
    val inputBytes: Int = width * height * CHANNELS

    private val padByte = quantise(0f)

    /** Writes [frame] into [out] ([inputBytes] long) as the model's input. */
    fun prepare(frame: Frame, out: ByteArray) {
        require(out.size == inputBytes) { "input buffer holds ${out.size} bytes, the model takes $inputBytes" }
        val s = scaleOf(frame)
        val sh = (frame.height * s).toInt()
        val sw = (frame.width * s).toInt()
        val cols = Taps(sw, frame.width)
        val rows = Taps(sh, frame.height)
        out.fill(padByte)
        for (y in 0 until sh) {
            val top = rows.lo[y] * frame.stride
            val bottom = rows.hi[y] * frame.stride
            val fy = rows.frac[y]
            var o = y * width * CHANNELS
            for (x in 0 until sw) {
                val l = cols.lo[x]
                val r = cols.hi[x]
                val fx = cols.frac[x]
                // Same operations, in the same order and precision, as detect.py's resize_bilinear (float64), the
                // float32 canvas, and quantise (float32): so the rounding matches too.
                val t = px(frame, top + l) * (1 - fx) + px(frame, top + r) * fx
                val b = px(frame, bottom + l) * (1 - fx) + px(frame, bottom + r) * fx
                val normalised = ((t * (1 - fy) + b * fy - MEAN) / STD).toFloat()
                val q = quantise(normalised)
                out[o] = q
                out[o + 1] = q
                out[o + 2] = q
                o += CHANNELS
            }
        }
    }

    /**
     * The flag boxes of one model run on a [frameWidth] x [frameHeight] frame. [boxes] holds (ymin, xmin, ymax,
     * xmax) per detection as the model gives them, [classes] and [scores] one value each; the first [count] are
     * valid. Other classes and boxes that clip to nothing are dropped, as in detect.py.
     */
    fun detections(
        frameWidth: Int,
        frameHeight: Int,
        boxes: Array<FloatArray>,
        classes: FloatArray,
        scores: FloatArray,
        count: Int,
    ): List<ScoredBox> {
        val s = scaleOf(frameWidth, frameHeight)
        val fx = width / (s * frameWidth)
        val fy = height / (s * frameHeight)
        val n = minOf(count, boxes.size, classes.size, scores.size)
        return (0 until n).mapNotNull { i ->
            val b = boxes[i]
            val x0 = (b[XMIN] * fx).coerceIn(0.0, 1.0)
            val y0 = (b[YMIN] * fy).coerceIn(0.0, 1.0)
            val x1 = (b[XMAX] * fx).coerceIn(0.0, 1.0)
            val y1 = (b[YMAX] * fy).coerceIn(0.0, 1.0)
            val flag = classes[i].roundToInt() == FLAG_CLASS && x1 > x0 && y1 > y0
            if (flag) ScoredBox(pixels(x0, y0, x1, y1, frameWidth, frameHeight), scores[i]) else null
        }
    }

    private fun scaleOf(frame: Frame) = scaleOf(frame.width, frame.height)

    private fun scaleOf(w: Int, h: Int): Double = minOf(height.toDouble() / h, width.toDouble() / w)

    private fun quantise(normalised: Float): Byte =
        Math.rint((normalised / scale + zeroPoint).toDouble()).coerceIn(0.0, MAX_BYTE.toDouble()).toInt().toByte()

    /** Half-pixel bilinear taps of each of [n] output samples over [size] input pixels, as tf.image.resize. */
    private class Taps(n: Int, size: Int) {
        val lo = IntArray(n)
        val hi = IntArray(n)
        val frac = DoubleArray(n)

        init {
            for (i in 0 until n) {
                val at = ((i + 0.5) * size / n - 0.5).coerceIn(0.0, (size - 1).toDouble())
                lo[i] = floor(at).toInt()
                hi[i] = minOf(lo[i] + 1, size - 1)
                frac[i] = at - lo[i]
            }
        }
    }

    companion object {
        /** The model's only class. */
        const val FLAG_CLASS = 0
        private const val CHANNELS = 3
        private const val MAX_BYTE = 255
        private const val BYTE_MASK = 0xFF
        private const val MEAN = 127.0
        private const val STD = 128.0
        private const val YMIN = 0
        private const val XMIN = 1
        private const val YMAX = 2
        private const val XMAX = 3

        private fun px(frame: Frame, at: Int): Double = (frame.luma[at].toInt() and BYTE_MASK).toDouble()

        /** Fractions of the frame to pixels: corners rounded, at least 1 px wide and high, inside the frame. */
        private fun pixels(x0: Double, y0: Double, x1: Double, y1: Double, w: Int, h: Int): FlagBox {
            val left = (x0 * w).roundToInt().coerceAtMost(w - 1)
            val top = (y0 * h).roundToInt().coerceAtMost(h - 1)
            val right = (x1 * w).roundToInt().coerceAtMost(w)
            val bottom = (y1 * h).roundToInt().coerceAtMost(h)
            return FlagBox(left, top, maxOf(1, right - left), maxOf(1, bottom - top))
        }
    }
}
