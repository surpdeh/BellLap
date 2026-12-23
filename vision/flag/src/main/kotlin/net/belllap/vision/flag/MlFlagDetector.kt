package net.belllap.vision.flag

import net.belllap.vision.core.Frame
import kotlin.math.ceil

/**
 * Tunables of [MlFlagDetector]. Times are PTS durations, never wall-clock. Texture and hysteresis defaults follow
 * [FlagConfig], so the confirmer runs the same tile test as F16 and both detectors turn visible on the same terms.
 */
data class MlFlagConfig(
    /** The model runs on a frame once this long has passed since its last run (125 ms: about 8 Hz). */
    val modelIntervalNs: Long = 125_000_000L,
    /** Boxes scoring below this are ignored. */
    val minScore: Float = 0.3f,
    /** A box scoring at least this is a candidate on its own; between [minScore] and this it needs the texture. */
    val acceptScore: Float = 0.6f,
    /**
     * True: a box below [acceptScore] is a candidate only if the chequered tile test confirms it. False: every box
     * from [minScore] up is a candidate (model alone). The test still runs either way, for [FlagResult.textureBox].
     */
    val confirm: Boolean = true,
    /** At most this many boxes per model run are considered, best score first. */
    val maxCandidates: Int = 3,
    /** The confirmer looks at the box grown by this share of its size on each side (model boxes can be tight). */
    val confirmPad: Double = 0.1,
    /**
     * The crop is box-averaged by an integer factor only so far that its longer side stays at least this long.
     * A small far-off flag is tested at full resolution: the 320-wide downscale F16 uses blurs its cells away.
     */
    val confirmMaxSide: Int = 160,
    /** Chequered tiles needed in the crop for the texture to confirm the box. */
    val confirmMinTiles: Int = 2,
    /**
     * Also needed: this share of the crop's tiles must be chequered. A tree crown against the sky fills a large box
     * but has only a few chequered tiles; a flag has them throughout. 0 leaves it to [confirmMinTiles].
     */
    val confirmMinShare: Double = 0.0,
    val tile: Int = F16.tile,
    val cornerRadii: List<Int> = F16.cornerRadii,
    val cornerContrast: Int = F16.cornerContrast,
    val bimodalShare: Double = F16.bimodalShare,
    val onNs: Long = F16.onNs,
    val onGapNs: Long = F16.onGapNs,
    val offNs: Long = F16.offNs,
) {
    init {
        require(modelIntervalNs >= 0) { "modelIntervalNs must be >= 0" }
        require(minScore in 0f..1f && acceptScore in 0f..1f) { "scores must be within 0..1" }
        require(minScore <= acceptScore) { "minScore must not exceed acceptScore" }
        require(maxCandidates >= 1 && confirmMinTiles >= 1 && confirmMaxSide >= tile && tile >= 1)
        require(confirmPad >= 0.0)
        require(confirmMinShare in 0.0..1.0) { "confirmMinShare must be within 0..1" }
    }

    private companion object {
        val F16 = FlagConfig()
    }
}

/**
 * F35: a learned flag detector with the F16 chequered tile test as confirmer. Pure Kotlin, PTS time base, one
 * instance per session. Returns the same [FlagResult] as [ChequeredFlagDetector], so nothing downstream changes.
 *
 * The model runs at most every [MlFlagConfig.modelIntervalNs] of PTS; frames in between reuse the last verdict.
 * The candidate is the best box that scores [MlFlagConfig.acceptScore], or [MlFlagConfig.minScore] and passes the
 * texture test on its crop. [FlagResult.box] is that candidate; [FlagResult.textureBox] is the best box the texture
 * test confirmed. The same hysteresis as F16 turns the candidate into [FlagResult.visible].
 */
class MlFlagDetector(private val model: FlagBoxModel, private val config: MlFlagConfig = MlFlagConfig()) {
    private val hysteresis = Hysteresis(config.onNs, config.onGapNs, config.offNs)
    private var lastRunNs = Long.MIN_VALUE
    private var held = Verdict(null, null, null)

    fun accept(frame: Frame): FlagResult {
        if (isDue(frame.ptsNs)) {
            held = judge(frame, model.detect(frame))
            lastRunNs = frame.ptsNs
        }
        val visible = hysteresis.update(held.box != null, frame.ptsNs)
        return FlagResult(visible, held.box, held.textureBox, held.topScore)
    }

    /** First frame, a PTS that went backwards (a new replay), or [MlFlagConfig.modelIntervalNs] since the last run. */
    private fun isDue(ptsNs: Long): Boolean =
        lastRunNs == Long.MIN_VALUE || ptsNs < lastRunNs || ptsNs - lastRunNs >= config.modelIntervalNs

    private class Verdict(val box: FlagBox?, val textureBox: FlagBox?, val topScore: Float?)

    private fun judge(frame: Frame, detections: List<ScoredBox>): Verdict {
        var box: FlagBox? = null
        var texture: FlagBox? = null
        val ranked = detections.filter { it.score >= config.minScore }.sortedByDescending { it.score }
        for (d in ranked.take(config.maxCandidates)) {
            val textured = isChequered(frame, d.box)
            if (textured && texture == null) texture = d.box
            val candidate = textured || !config.confirm || d.score >= config.acceptScore
            if (box == null && candidate) box = d.box
            if (box != null && texture != null) break
        }
        return Verdict(box, texture, detections.maxOfOrNull { it.score })
    }

    /**
     * The F16 tile test on the padded crop of [box]: at least [MlFlagConfig.confirmMinTiles] chequered tiles, and at
     * least [MlFlagConfig.confirmMinShare] of all its tiles.
     */
    private fun isChequered(frame: Frame, box: FlagBox): Boolean {
        val img = crop(frame, box) ?: return false
        val t = config.tile
        val tiles = (img.w / t) * (img.h / t)
        val needed = maxOf(config.confirmMinTiles, ceil(config.confirmMinShare * tiles).toInt())
        return (0..img.h - t step t).asSequence()
            .flatMap { y -> (0..img.w - t step t).asSequence().map { x -> x to y } }
            .filter { (x, y) -> img.chequeredAt(x, y) }
            .take(needed)
            .count() >= needed
    }

    private fun Img.chequeredAt(x: Int, y: Int) =
        isChequered(x, y, config.tile, config.cornerRadii, config.cornerContrast, config.bimodalShare)

    /**
     * The padded crop of [box], box-averaged only as far as [MlFlagConfig.confirmMaxSide] allows, so a small flag's
     * cells still span pixels. Null if it is smaller than one tile.
     */
    private fun crop(frame: Frame, box: FlagBox): Img? {
        val padX = (box.width * config.confirmPad).toInt()
        val padY = (box.height * config.confirmPad).toInt()
        val x0 = (box.x - padX).coerceIn(0, frame.width)
        val y0 = (box.y - padY).coerceIn(0, frame.height)
        val x1 = (box.x + box.width + padX).coerceIn(0, frame.width)
        val y1 = (box.y + box.height + padY).coerceIn(0, frame.height)
        val k = maxOf(1, maxOf(x1 - x0, y1 - y0) / config.confirmMaxSide)
        val big = (x1 - x0) / k >= config.tile && (y1 - y0) / k >= config.tile
        return if (big) Img.crop(frame, x0, y0, x1 - x0, y1 - y0, k) else null
    }
}
