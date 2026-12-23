package net.belllap.testing.harness

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.floatOrNull
import net.belllap.vision.core.Frame
import net.belllap.vision.flag.FlagBox
import net.belllap.vision.flag.FlagBoxModel
import net.belllap.vision.flag.MlFlagConfig
import net.belllap.vision.flag.ScoredBox
import java.io.File
import kotlin.math.roundToInt

/**
 * One fixture's flag-model output, precomputed out of process (LiteRT has no desktop JVM runtime), as
 * `<dir>/<fixture>.json`: `{"model": name, "sha256": hex, "frames": [[{"x","y","width","height","score"}, ...]]}`.
 * `frames[i]` holds the detections on frame i as fractions (0..1) of the frame.
 */
class FlagDump(val model: String, val sha256: String, val frames: List<List<Detection>>) {
    class Detection(val x: Float, val y: Float, val width: Float, val height: Float, val score: Float)

    companion object {
        private val TOP_KEYS = setOf("model", "sha256", "frames")

        /** In [Detection]'s constructor order. */
        private val BOX_KEYS = listOf("x", "y", "width", "height", "score")
        private val SHA256 = Regex("[0-9a-fA-F]{64}")
        private const val EPS = 1e-4f

        fun load(file: File): FlagDump = parse(file.readText(), file.path)

        /** Strict: an unknown or missing key, a quoted number or a box outside the frame fails the whole file. */
        fun parse(text: String, source: String = "flag dump"): FlagDump {
            fun fail(why: String): Nothing = throw IllegalArgumentException("$source: $why")
            val root = try {
                Json.parseToJsonElement(text)
            } catch (e: SerializationException) {
                fail("not JSON (${e.message})")
            }
            if (root !is JsonObject) fail("the root must be an object")
            if (root.keys != TOP_KEYS) fail("keys must be exactly $TOP_KEYS, got ${root.keys}")
            val model = root.string("model") ?: fail("model must be a string")
            if (model.isBlank()) fail("model is blank")
            val sha = root.string("sha256")?.takeIf { SHA256.matches(it) } ?: fail("sha256 must be 64 hex digits")
            val frames = root["frames"] as? JsonArray ?: fail("frames must be an array")
            return FlagDump(
                model,
                sha,
                frames.mapIndexed { i, f ->
                    (f as? JsonArray ?: fail("frames[$i] must be an array")).mapIndexed { j, b ->
                        detection(b) ?: fail("frames[$i][$j] must be {x, y, width, height, score} inside the frame")
                    }
                },
            )
        }

        /** A finite JSON number; a quoted number, null or boolean is not one. */
        private fun number(e: JsonElement?): Float? =
            (e as? JsonPrimitive)?.takeIf { !it.isString }?.floatOrNull?.takeIf { it.isFinite() }

        private fun JsonObject.string(key: String): String? =
            (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

        private fun detection(e: JsonElement): Detection? {
            val n = (e as? JsonObject)?.takeIf { it.keys == BOX_KEYS.toSet() }?.let {
                    o ->
                BOX_KEYS.mapNotNull { number(o[it]) }
            }
            if (n == null || n.size != BOX_KEYS.size) return null
            val d = Detection(n[0], n[1], n[2], n[3], n[4])
            val inside = d.x >= 0f && d.y >= 0f && d.width > 0f && d.height > 0f &&
                d.x + d.width <= 1f + EPS && d.y + d.height <= 1f + EPS
            return d.takeIf { inside && d.score in 0f..1f }
        }
    }
}

/**
 * Replays a [FlagDump] as the model: each frame gets the detections of its index in [frames], found by PTS.
 * Fails fast if the dump and the fixture disagree on the frame count, or on a frame the fixture does not have.
 */
class PrecomputedFlagBoxModel(dump: FlagDump, frames: List<Frame>) : FlagBoxModel {
    private val indexByPts = frames.withIndex().associate { (i, f) -> f.ptsNs to i }
    private val boxes: List<List<ScoredBox>>

    init {
        require(dump.frames.size == frames.size) {
            "flag dump from ${dump.model} has ${dump.frames.size} frames, the fixture ${frames.size}"
        }
        require(indexByPts.size == frames.size) { "fixture frames must have distinct PTS" }
        boxes = frames.mapIndexed { i, f -> dump.frames[i].map { it.toScored(f.width, f.height) } }
    }

    override fun detect(frame: Frame): List<ScoredBox> =
        boxes[requireNotNull(indexByPts[frame.ptsNs]) { "no dumped frame at PTS ${frame.ptsNs}" }]

    private fun FlagDump.Detection.toScored(w: Int, h: Int): ScoredBox {
        val x0 = (x * w).roundToInt()
        val y0 = (y * h).roundToInt()
        val x1 = ((x + width) * w).roundToInt().coerceAtMost(w)
        val y1 = ((y + height) * h).roundToInt().coerceAtMost(h)
        return ScoredBox(FlagBox(x0, y0, maxOf(1, x1 - x0), maxOf(1, y1 - y0)), score)
    }
}

/**
 * `-Pflag.ml=<dir>`: also run [net.belllap.vision.flag.MlFlagDetector] on every flag fixture that has a dump in
 * [dir], beside F16. Overrides: `-Pflag.ml.confirm=false`, `-Pflag.ml.minScore=`, `-Pflag.ml.acceptScore=`,
 * `-Pflag.ml.confirmMinShare=`, `-Pflag.ml.intervalMs=`. Report only: the shipped defaults stay in [MlFlagConfig].
 */
class FlagMl(val dir: File, val config: MlFlagConfig = MlFlagConfig()) {
    init {
        require(dir.isDirectory) { "flag.ml: $dir is not a directory of detection dumps" }
    }

    fun dumpFor(fixture: String): File? = File(dir, "$fixture.json").takeIf { it.isFile }

    val label: String get() = "dumps in ${dir.path}; $config"

    companion object {
        private const val NS_PER_MS = 1_000_000L

        fun fromSystemProperties(): FlagMl? {
            fun prop(key: String) = System.getProperty("belllap.flag.$key")?.takeIf { it.isNotBlank() }
            val dir = prop("ml") ?: return null
            val d = MlFlagConfig()
            return FlagMl(
                File(dir),
                d.copy(
                    confirm = prop("ml.confirm")?.toBooleanStrict() ?: d.confirm,
                    minScore = prop("ml.minScore")?.toFloat() ?: d.minScore,
                    acceptScore = prop("ml.acceptScore")?.toFloat() ?: d.acceptScore,
                    confirmMinShare = prop("ml.confirmMinShare")?.toDouble() ?: d.confirmMinShare,
                    modelIntervalNs = prop("ml.intervalMs")?.toLong()?.times(NS_PER_MS) ?: d.modelIntervalNs,
                ),
            )
        }
    }
}

/** Wraps the model to record, for the trace, whether it ran on this frame and the best score it last gave. */
internal class RecordingModel(private val inner: FlagBoxModel) : FlagBoxModel {
    var ran = false
    var runs = 0
    var topScore: Float? = null

    override fun detect(frame: Frame): List<ScoredBox> = inner.detect(frame).also { d ->
        ran = true
        runs++
        topScore = d.maxOfOrNull { it.score }
    }
}
