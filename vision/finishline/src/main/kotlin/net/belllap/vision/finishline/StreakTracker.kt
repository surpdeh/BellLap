package net.belllap.vision.finishline

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Tuning for [StreakTracker]. Sizes are fractions of the strip, so they hold at any line length.
 *
 * [threshold] is the smallest luma difference from the background that counts as foreground, and [noiseFactor]
 * raises it where the background itself flickers (leaves, an official moving): foreground must also exceed that many
 * median absolute deviations. [bridgeFraction] closes gaps inside a run (spokes, frame). [minRunFraction] is the
 * smallest run that starts or feeds a streak; it is small because a wheel seen head-on is thin. [joinMs] is how long
 * after its onset a streak may still absorb a separate piece of the same rider. [minFrames] and [minMassFraction]
 * are the evidence a streak needs to be a rider: frames seen, and foreground samples summed over them. A streak that
 * starts within [joinMs] of one more than 1 / [fragmentRatio] times its mass is a loose piece of that rider.
 */
data class StreakConfig(
    val threshold: Int = 24,
    val noiseFactor: Int = 4,
    val bridgeFraction: Float = 0.03f,
    val minRunFraction: Float = 0.02f,
    val dilateSamples: Int = 2,
    val joinMs: Long = 110L,
    val minFrames: Int = 3,
    val minMassFraction: Float = 0.15f,
    val fragmentRatio: Float = 0.5f,
    val medianWindow: Int = RunningMedianBackground.DEFAULT_WINDOW,
)

/**
 * Groups the foreground of a whole recording into one streak per rider, for the refinement pass (F18).
 *
 * On the slit-scan image a rider is one connected streak: a column a few frames wide seen side-on, a diagonal band
 * seen head-on. Within a single frame the same rider is often several separate runs (tyre, legs, shadow), which join
 * up a frame or two later. So a run continues the streak it touches in the previous frame, and two streaks that meet
 * become one if the later one is younger than [StreakConfig.joinMs]. Two older streaks that meet are two riders side
 * by side: they stay apart, and a run that covers both feeds both. Whether a streak is a rider is decided once it has
 * ended, on all of its evidence.
 *
 * Riders who reach the line within [StreakConfig.joinMs] of each other and overlap in the image count as one.
 */
internal class StreakTracker(private val config: StreakConfig, private val samples: Int) {
    private class Run(val start: Int, val end: Int, val mass: Int, val contrast: Long) {
        val center get() = (start + end) / 2f
    }

    private inner class Streak(val frameIndex: Int, val onsetNs: Long, first: Run) {
        val center = first.center
        var previous = emptyList<Run>()
        var current = ArrayList<Run>()
        var lo = first.start
        var hi = first.end
        var frames = 0
        var mass = 0
        var contrast = 0L

        /** Adds [run], whose foreground is split evenly between the [sharedBy] riders it covers. */
        fun add(run: Run, sharedBy: Int) {
            current += run
            lo = min(lo, run.start)
            hi = max(hi, run.end)
            mass += run.mass / sharedBy
            contrast += run.contrast / sharedBy
        }

        fun absorb(other: Streak) {
            previous = previous + other.previous
            current += other.current
            lo = min(lo, other.lo)
            hi = max(hi, other.hi)
            frames = max(frames, other.frames)
            mass += other.mass
            contrast += other.contrast
        }

        fun touches(run: Run, ptsNs: Long) =
            previous.any { near(it.start, it.end, run) } || (isYoung(ptsNs) && near(lo, hi, run))

        fun isYoung(ptsNs: Long) = ptsNs - onsetNs <= joinNs
    }

    private val joinNs = config.joinMs * NS_PER_MS
    private val bridge = max(MIN_SAMPLES, Math.round(config.bridgeFraction * samples))
    private val minRun = max(MIN_SAMPLES, Math.round(config.minRunFraction * samples))
    private val active = ArrayList<Streak>()
    private val ended = ArrayList<Streak>()

    /** Feeds one frame: its [strip], the [background] and the background's [spread] (median absolute deviation). */
    fun process(frameIndex: Int, ptsNs: Long, strip: IntArray, background: IntArray, spread: IntArray) {
        for (run in runs(strip, background, spread)) {
            val touching = active.filter { it.touches(run, ptsNs) }
            val streaks = if (touching.isEmpty()) {
                listOf(Streak(frameIndex, ptsNs, run)).also { active += it }
            } else {
                join(touching, ptsNs)
            }
            streaks.forEach { it.add(run, streaks.size) }
        }
        for (s in active) {
            if (s.current.isNotEmpty()) s.frames++
            s.previous = s.current
            s.current = ArrayList()
        }
        val over = active.filter { it.previous.isEmpty() && !it.isYoung(ptsNs) }
        active -= over.toSet()
        ended += over
    }

    /** Ends every open streak and returns the riders in onset order. Call once, after the last frame. */
    fun finish(): List<DetectedCrossing> {
        val candidates = (ended + active).filter {
            it.frames >= config.minFrames && it.mass >= config.minMassFraction * samples
        }
        return candidates.filter { s -> candidates.none { isFragment(s, it) } }
            .sortedBy { it.onsetNs }
            .map(::crossing)
    }

    private fun isFragment(s: Streak, of: Streak) =
        abs(s.onsetNs - of.onsetNs) <= joinNs && s.mass < config.fragmentRatio * of.mass

    /** Merges the young streaks of [touching] into the oldest one; returns the streaks that remain, oldest first. */
    private fun join(touching: List<Streak>, ptsNs: Long): List<Streak> {
        val byAge = touching.sortedBy { it.onsetNs }
        val (young, old) = byAge.drop(1).partition { it.isYoung(ptsNs) }
        young.forEach(byAge.first()::absorb)
        active -= young.toSet()
        return listOf(byAge.first()) + old
    }

    private fun near(start: Int, end: Int, run: Run) =
        start <= run.end + config.dilateSamples && run.start <= end + config.dilateSamples

    private fun runs(strip: IntArray, background: IntArray, spread: IntArray): List<Run> {
        val out = ArrayList<Run>()
        var start = -1
        var last = -1
        var mass = 0
        var contrast = 0L
        fun close() {
            val solid = mass >= MIN_FILL * minRun
            if (start >= 0 && last - start + 1 >= minRun && solid) out += Run(start, last, mass, contrast)
        }
        for (i in 0 until samples) {
            val diff = abs(strip[i] - background[i])
            if (diff <= max(config.threshold, config.noiseFactor * spread[i])) continue
            if (start < 0 || i - last - 1 > bridge) {
                close()
                start = i
                mass = 0
                contrast = 0L
            }
            last = i
            mass++
            contrast += diff
        }
        close()
        return out
    }

    /** Confidence is full for a rider whose foreground adds up to the whole strip at [FULL_CONTRAST]. */
    private fun crossing(s: Streak): DetectedCrossing {
        val size = min(1f, s.mass.toFloat() / samples)
        val contrast = min(1f, s.contrast.toFloat() / s.mass / FULL_CONTRAST)
        return DetectedCrossing(s.onsetNs, s.frameIndex, size * contrast, s.center / max(1, samples - 1))
    }

    private companion object {
        const val NS_PER_MS = 1_000_000L
        const val MIN_SAMPLES = 2
        const val MIN_FILL = 0.6f
        const val FULL_CONTRAST = 100f
    }
}
