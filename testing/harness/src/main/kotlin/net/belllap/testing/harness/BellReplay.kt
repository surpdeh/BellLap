package net.belllap.testing.harness

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.float
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import net.belllap.audio.bell.AcceptAllClassifier
import net.belllap.audio.bell.BellClassifier
import net.belllap.audio.bell.BellDetector
import net.belllap.audio.bell.BellDetectorConfig
import net.belllap.audio.bell.BellHead
import net.belllap.audio.bell.BellTrace
import net.belllap.audio.bell.HeadBellClassifier
import net.belllap.audio.bell.YamnetClassMap
import net.belllap.audio.source.PcmChunk
import net.belllap.core.model.BellSensitivity
import net.belllap.testing.fixtures.AmbienceStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/** Bell metrics are per bell lap ("episode"), not per strike: the app needs one BellDetected per bell lap. */
object BellMetrics {
    /** A detection counts for an episode if it lands within this long after the first strike. */
    const val MATCH_WINDOW_NS = 5_000_000_000L

    /** Strikes closer than this belong to the same bell lap. */
    const val EPISODE_GAP_NS = 3_000_000_000L

    class Result(val episodes: Int, val matched: Int, val falseAlarms: Int, val latenciesNs: List<Long>)

    fun episodes(strikesNs: List<Long>): List<Long> {
        val out = ArrayList<Long>()
        var last = Long.MIN_VALUE
        for (s in strikesNs.sorted()) {
            if (out.isEmpty() || s - last > EPISODE_GAP_NS) out += s
            last = s
        }
        return out
    }

    /** Each episode takes the first unused detection in `[start, start + MATCH_WINDOW_NS]`. */
    fun score(strikesNs: List<Long>, detectionsNs: List<Long>): Result {
        val episodes = episodes(strikesNs)
        val used = BooleanArray(detectionsNs.size)
        val latencies = ArrayList<Long>()
        for (e in episodes) {
            val i = detectionsNs.indices.firstOrNull { !used[it] && detectionsNs[it] in e..e + MATCH_WINDOW_NS }
            if (i != null) {
                used[i] = true
                latencies += detectionsNs[i] - e
            }
        }
        return Result(episodes.size, latencies.size, used.count { !it }, latencies)
    }
}

/**
 * How stage 1 runs in the harness. LiteRT has no desktop JVM runtime, so YAMNet runs out of process
 * (`scripts/bell/replay-yamnet.sh`): one pass [dumping][Dump] every window stage 0 would hand to YAMNet, a Python
 * pass scoring them with the real model, and a pass replaying with those [precomputed][Precomputed] scores.
 */
sealed interface Stage1 {
    fun classifier(): BellClassifier

    val label: String

    /** Stage 0 and persistence only: an upper bound on false alarms (stage 1 can only remove candidates). */
    data object Off : Stage1 {
        override fun classifier() = AcceptAllClassifier

        override val label = "stage 1 off (stage 0 + persistence)"
    }

    /** Scores 0 so persistence never fires and every candidate window gets written to [dir]. */
    class Dump(val dir: File) : Stage1 {
        override val label = "dumping candidate windows"

        override fun classifier() = object : BellClassifier {
            override val windowSamples = YamnetClassMap.WINDOW_SAMPLES
            override val name = "dump"

            override fun bellScore(window: FloatArray): Float {
                dir.mkdirs()
                val bytes = ByteBuffer.allocate(window.size * Float.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN)
                window.forEach { bytes.putFloat(it) }
                File(dir, "${windowKey(window)}.f32").writeBytes(bytes.array())
                return 0f
            }
        }
    }

    /**
     * Scores from `yamnet_score.py`:
     * `{"labels": [...521], "scores": {key: [521 floats]}, "embeddings": {key: [1024 floats]}}`.
     * Without [headFile] the score is YAMNet's bell-family maximum. With it (`-Pbell.head=FILE`, a `bell_head.json`)
     * the head scores the window's embedding and its operating points set the detector thresholds.
     */
    class Precomputed(private val file: File, private val headFile: File? = null) : Stage1 {
        private val map: YamnetClassMap
        private val scores: Map<String, Float>
        private val embeddings: Map<String, FloatArray>
        private val head: BellHead? = headFile?.let { BellHead.parse(it.readText()) }

        init {
            val doc = Json.parseToJsonElement(file.readText()) as JsonObject
            map = YamnetClassMap(requireNotNull(doc["labels"]).jsonArray.map { it.jsonPrimitive.content })
            scores = (requireNotNull(doc["scores"]) as JsonObject).mapValues { (_, v) ->
                map.bellScore((v as JsonArray).map { it.jsonPrimitive.float }.toFloatArray())
            }
            val raw = doc["embeddings"] as? JsonObject
            require(head == null || raw != null) {
                "${file.path} has no embeddings; rerun scripts/bell/replay-yamnet.sh with the two-output model"
            }
            embeddings = if (head == null) emptyMap() else raw!!.mapValues { (_, v) ->
                (v as JsonArray).map { it.jsonPrimitive.float }.toFloatArray()
            }
        }

        val hasHead get() = head != null

        override val label = if (head == null) {
            "YAMNet (precomputed by scripts/bell/yamnet_score.py)"
        } else {
            "YAMNet + head ${headFile!!.name} (embeddings precomputed by scripts/bell/yamnet_score.py)"
        }

        /** The same scores without the head: the baseline of a side-by-side run. */
        fun withoutHead() = if (head == null) this else Precomputed(file)

        override fun classifier(): BellClassifier = if (head == null) {
            object : BellClassifier {
                override val windowSamples = YamnetClassMap.WINDOW_SAMPLES
                override val name = "yamnet-precomputed"

                override fun bellScore(window: FloatArray): Float = scores[windowKey(window)] ?: missing(window)
            }
        } else {
            HeadBellClassifier(
                embed = { w -> embeddings[windowKey(w)] ?: missing(w) },
                head = head,
                name = "yamnet-precomputed+head",
            )
        }

        private fun missing(window: FloatArray): Nothing =
            error("no YAMNet score for window ${windowKey(window)}; rerun scripts/bell/replay-yamnet.sh")
    }

    companion object {
        /** 64-bit FNV-1a over the float bits: names a window identically in Kotlin and in the score file. */
        fun windowKey(window: FloatArray): String {
            var h = -0x340d631b7bdddcdbL
            for (f in window) {
                val bits = f.toRawBits()
                for (shift in 0 until Int.SIZE_BITS step Byte.SIZE_BITS) {
                    h = (h xor ((bits ushr shift) and BYTE_MASK).toLong()) * FNV_PRIME
                }
            }
            return java.lang.Long.toHexString(h).padStart(HEX_DIGITS, '0')
        }

        private const val FNV_PRIME = 0x100000001b3L
        private const val BYTE_MASK = 0xFF
        private const val HEX_DIGITS = 16

        /** From system properties set by the Gradle `replay` task (`-Pbell.dump=dir` or `-Pbell.scores=file`). */
        fun fromSystemProperties(): Stage1 {
            val scores = System.getProperty("belllap.bell.scores")?.takeIf { it.isNotBlank() }
            val head = System.getProperty("belllap.bell.head")?.takeIf { it.isNotBlank() }
            val dump = System.getProperty("belllap.bell.dump")?.takeIf { it.isNotBlank() }
            return when {
                scores != null -> Precomputed(File(scores), head?.let(::File))
                dump != null -> Dump(File(dump))
                else -> Off
            }
        }
    }
}

/** Runs the bell cascade over audio and records what it did. */
class BellRun(stage1: Stage1, config: BellDetectorConfig? = null, sampleRate: Int = 16_000) {
    val detectionsNs = ArrayList<Long>()

    /** One CSV row per stage event: `kind,pts_ms,detail`. */
    val trace = ArrayList<String>()
    var candidates = 0
        private set
    var scored = 0
        private set
    var samples = 0L
        private set
    private val classifier = stage1.classifier()

    // MEDIUM is the default config; a classifier with operating points (the head) sets its own threshold.
    private val detector = BellDetector(
        sampleRate,
        classifier,
        config ?: BellDetectorConfig.forSensitivity(BellSensitivity.MEDIUM, classifier),
    ) {
        when (it) {
            is BellTrace.Candidate -> {
                candidates++
                val c = it.candidate
                trace += "${c.kind.name.lowercase()},${ms(c.onsetNs)},window_end=${ms(c.windowEndNs)} " +
                    "hz=${c.peakHz} partials=${c.partials} decay_db_s=${"%.1f".format(c.decayDbPerS)}"
            }
            is BellTrace.Scored -> {
                scored++
                trace += "scored,${ms(it.ptsNs)},score=${"%.3f".format(it.score)} hit=${it.hit}"
            }
            is BellTrace.Detected ->
                trace += "detected,${ms(it.ptsNs)},reason=${it.reason} hits=${it.hits} first=${ms(it.firstHitNs)}"
        }
    }

    fun accept(chunk: PcmChunk) {
        detectionsNs += detector.accept(chunk)
        samples += chunk.samples.size
    }
}

private fun ms(ns: Long) = "%.0f".format(ns / 1e6)

/** The stage 1 passes one replay reports: the base YAMNet scores and, with `-Pbell.head`, the head beside them. */
fun Stage1.passes(): List<Pair<String, Stage1>> = when {
    this is Stage1.Precomputed && hasHead -> listOf("-yamnet" to withoutHead(), "-head" to this)
    this is Stage1.Precomputed -> listOf("-yamnet" to this)
    else -> listOf("" to this)
}

/** Prints the `bell.*` metrics of a base and a head pass side by side, one row per metric. */
fun printBellComparison(base: Map<String, Double>, head: Map<String, Double>) {
    println("%-48s %10s %10s".format("bell metric", "yamnet", "head"))
    base.keys.filter { ".bell." in it }.sorted().forEach { k ->
        println("%-48s %10.3f %10.3f".format(k, base.getValue(k), head[k] ?: Double.NaN))
    }
}

/** Long no-bell runs over [AmbienceStream], one stream per hour, in parallel. */
object AmbienceReplay {
    private const val CHUNK = 320
    private const val SAMPLES_PER_HOUR = 16_000L * 3600

    class Result(val hours: Int, val falseAlarms: Int, val candidates: Int, val distractors: Map<String, Int>)

    fun run(hours: Int, stage1: Stage1, seed: Long): Result {
        val distractors = ConcurrentHashMap<String, Int>()
        val pool = Executors.newFixedThreadPool(maxOf(1, Runtime.getRuntime().availableProcessors() - 1))
        try {
            val runs = (0 until hours).map { h ->
                pool.submit<BellRun> {
                    val stream = AmbienceStream(seed + h)
                    val run = BellRun(stage1)
                    repeat((SAMPLES_PER_HOUR / CHUNK).toInt()) { run.accept(stream.next(CHUNK)) }
                    stream.distractorCounts.forEach { (k, v) -> distractors.merge(k, v, Int::plus) }
                    run
                }
            }.map { it.get() }
            val falseAlarms = runs.sumOf { it.detectionsNs.size }
            return Result(hours, falseAlarms, runs.sumOf { it.candidates }, distractors.toSortedMap())
        } finally {
            pool.shutdown()
        }
    }
}
