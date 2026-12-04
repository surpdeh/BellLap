package net.belllap.testing.harness

import net.belllap.vision.core.Frame
import net.belllap.vision.flag.ChequeredFlagDetector
import net.belllap.vision.flag.FlagConfig
import net.belllap.vision.flag.FlagResult

/** A flag detector run over a frame list: per-frame results and the visible intervals they add up to. */
class FlagRun(val results: List<FlagResult>, val intervals: List<LongRange>) {
    val visible: List<Boolean> get() = results.map { it.visible }

    companion object {
        /** The F16 detector. */
        fun over(frames: List<Frame>, config: FlagConfig = FlagConfig()): FlagRun =
            over(frames, ChequeredFlagDetector(config)::accept)

        fun over(frames: List<Frame>, accept: (Frame) -> FlagResult): FlagRun {
            val results = frames.map(accept)
            val intervals = ArrayList<LongRange>()
            var start = -1L
            frames.forEachIndexed { i, f ->
                if (results[i].visible && start < 0) start = f.ptsNs
                if (!results[i].visible && start >= 0) {
                    intervals += start..frames[i - 1].ptsNs
                    start = -1
                }
            }
            if (start >= 0) intervals += start..frames.last().ptsNs
            return FlagRun(results, intervals)
        }
    }
}
