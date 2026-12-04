package net.belllap.vision.flag

/**
 * Turns a per-frame flag candidate into a steady `visible`, on the PTS time base. Shared by
 * [ChequeredFlagDetector] and [MlFlagDetector] so both report onsets and losses the same way.
 *
 * On: the candidate has held for [onNs], where gaps up to [onGapNs] do not restart the timer.
 * Off: the candidate has been absent for [offNs]; shorter gaps keep it visible.
 */
internal class Hysteresis(private val onNs: Long, private val onGapNs: Long, private val offNs: Long) {
    private var candidateSinceNs = NONE
    private var lastCandidateNs = NONE
    private var lostSinceNs = NONE

    var visible = false
        private set

    /** Feeds one frame's verdict and returns [visible] after it. */
    fun update(candidate: Boolean, ptsNs: Long): Boolean {
        if (candidate) {
            if (candidateSinceNs == NONE || ptsNs - lastCandidateNs > onGapNs) candidateSinceNs = ptsNs
            lastCandidateNs = ptsNs
            lostSinceNs = NONE
            if (!visible && ptsNs - candidateSinceNs >= onNs) visible = true
        } else if (visible) {
            if (lostSinceNs == NONE) lostSinceNs = ptsNs
            if (ptsNs - lostSinceNs >= offNs) {
                visible = false
                candidateSinceNs = NONE
            }
        } else if (candidateSinceNs != NONE && ptsNs - lastCandidateNs > onGapNs) {
            candidateSinceNs = NONE
        }
        return visible
    }

    private companion object {
        const val NONE = Long.MIN_VALUE
    }
}
