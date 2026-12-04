package net.belllap.testing.harness

import net.belllap.testing.fixtures.BoxLabel
import net.belllap.testing.fixtures.Labels
import net.belllap.vision.core.Frame
import net.belllap.vision.flag.FlagBox
import net.belllap.vision.flag.FlagResult

/** Flag metrics, the same set for every flag detector, so F16 and F35 compare key for key. */
object FlagMetrics {
    private const val NS_PER_S = 1e9
    private const val NS_PER_MS = 1e6

    /** Interval and box metrics under [key], e.g. `fixture.flag` (F16) or `fixture.flag_ml` (F35). */
    fun score(
        frames: List<Frame>,
        run: FlagRun,
        labels: Labels,
        key: String,
        out: MutableMap<String, Double>,
    ) {
        val found = run.intervals
        val truth = labels.flagIntervals.map { it.startNs until it.endNs }
        out["$key.iou"] = Metrics.intervalIou(truth, found)
        out["$key.interval_count_error"] = Math.abs(found.size - truth.size).toDouble()
        out["$key.max_start_error_ms"] = truth.zip(found).maxOfOrNull {
                (t, f) ->
            Math.abs(f.first - t.first) / NS_PER_MS
        } ?: 0.0
        if (labels.flagBoxes.isNotEmpty()) boxes(frames, run, labels, key, out)
        if (truth.isEmpty()) {
            // A distractor-only fixture: any visible frame is a false positive. (With a real flag, hysteresis lag
            // at the edges is not one, and shows in iou and max_start_error_ms instead.)
            val frameMs = NS_PER_S / requireNotNull(labels.fps) / NS_PER_MS
            out["$key.false_visible_ms"] = run.visible.count { it } * frameMs
        }
    }

    /**
     * Localisation on the labelled keyframes. `box_recall`: share of keyframes where the reported flag box overlaps
     * the label. `box_precision`: of the keyframes with a reported box, the share that overlaps. `texture_recall`:
     * as `box_recall` for the texture-only box, so a miss can be blamed on texture or on motion (F16), or on the
     * texture confirmer (F35).
     */
    private fun boxes(
        frames: List<Frame>,
        run: FlagRun,
        labels: Labels,
        key: String,
        out: MutableMap<String, Double>,
    ) {
        val keys = labels.flagBoxes.filter { it.frame < frames.size }

        fun hits(pick: (FlagResult) -> FlagBox?) = keys.count { k ->
            val f = frames[k.frame]
            pick(run.results[k.frame])?.overlaps(k, f.width, f.height) == true
        }
        val reported = keys.count { run.results[it.frame].box != null }
        out["$key.box_recall"] = hits { it.box }.toDouble() / keys.size
        out["$key.box_precision"] = if (reported == 0) 0.0 else hits { it.box }.toDouble() / reported
        out["$key.texture_recall"] = hits { it.textureBox }.toDouble() / keys.size
    }

    private fun FlagBox.overlaps(k: BoxLabel, w: Int, h: Int): Boolean {
        val kx0 = k.x * w
        val ky0 = k.y * h
        return x < kx0 + k.width * w && kx0 < x + width && y < ky0 + k.height * h && ky0 < y + height
    }
}
