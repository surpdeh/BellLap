package net.belllap.vision.flag

import net.belllap.vision.core.Frame

/** One detection of a learned flag model: a box in full-frame pixels and its confidence (0..1). */
data class ScoredBox(val box: FlagBox, val score: Float)

/**
 * A learned single-class flag detector (F35: EfficientDet-Lite0, int8 on LiteRT). The app wraps the LiteRT
 * interpreter; JVM tests and the harness replay detections precomputed out of process, as the bell path does with
 * YAMNet scores. Boxes are in full-frame pixels of [Frame], in any order.
 */
fun interface FlagBoxModel {
    fun detect(frame: Frame): List<ScoredBox>
}
