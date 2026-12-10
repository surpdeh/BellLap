package net.belllap.audio.bell

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.float
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import net.belllap.core.model.BellSensitivity
import kotlin.math.exp

/**
 * The trained bell head (F50): dense layers over a 1024-wide YAMNet embedding, ending in one sigmoid unit.
 * [parse] checks the whole file once, so [score] trusts the shapes. `ml/bell/train.py` writes the format.
 * [operatingPoints] are score thresholds picked on validation data; a higher sensitivity takes a lower one.
 */
class BellHead private constructor(
    private val layers: List<Layer>,
    val operatingPoints: Map<BellSensitivity, Float>,
) {
    private enum class Activation { RELU, SIGMOID }

    private class Layer(
        val inputDim: Int,
        val outputDim: Int,
        val activation: Activation,
        val w: FloatArray,
        val b: FloatArray,
    )

    /**
     * Bell probability 0..1 for one embedding. Sums run in double: the embedding is YAMNet's int8 codes (up to 127),
     * and a float32 running sum over 1024 of them drifts by about 5e-4 in the score from the model as trained.
     */
    fun score(embedding: FloatArray): Float {
        require(embedding.size == EMBEDDING_DIM) { "expected $EMBEDDING_DIM embedding values, got ${embedding.size}" }
        var h = DoubleArray(embedding.size) { embedding[it].toDouble() }
        for (l in layers) {
            val out = DoubleArray(l.outputDim)
            for (o in 0 until l.outputDim) {
                var acc = 0.0
                val base = o * l.inputDim
                for (i in 0 until l.inputDim) acc += h[i] * l.w[base + i]
                acc += l.b[o]
                out[o] = when (l.activation) {
                    Activation.RELU -> maxOf(acc, 0.0)
                    Activation.SIGMOID -> 1.0 / (1.0 + exp(-acc))
                }
            }
            h = out
        }
        return h[0].toFloat()
    }

    companion object {
        const val EMBEDDING_DIM = 1024
        private const val SCHEMA_VERSION = 1

        /** Parses `bell_head.json`; throws [IllegalArgumentException] naming the first thing wrong. */
        fun parse(text: String): BellHead {
            val doc = try {
                Json.parseToJsonElement(text).jsonObject
            } catch (e: SerializationException) {
                throw IllegalArgumentException("bell head is not a JSON object: ${e.message}", e)
            }
            val version = doc.int("schemaVersion")
            require(version == SCHEMA_VERSION) { "unsupported bell head schemaVersion $version" }
            val dim = doc.int("embeddingDim")
            require(dim == EMBEDDING_DIM) { "bell head embeddingDim is $dim, expected $EMBEDDING_DIM" }
            val rawLayers = (doc["layers"] as? JsonArray)?.map { it.jsonObject }.orEmpty()
            require(rawLayers.isNotEmpty()) { "bell head has no layers" }
            var width = dim
            val layers = rawLayers.mapIndexed { n, raw ->
                val inDim = raw.int("inputDim")
                val outDim = raw.int("outputDim")
                require(inDim == width) { "layer $n inputDim $inDim does not follow the previous width $width" }
                val activation = when (val a = raw["activation"]?.jsonPrimitive?.content) {
                    "relu" -> Activation.RELU
                    "sigmoid" -> Activation.SIGMOID
                    else -> throw IllegalArgumentException("layer $n has unknown activation $a")
                }
                val w = raw.floats("weights")
                val b = raw.floats("bias")
                require(w.size == inDim * outDim) {
                    "layer $n weights hold ${w.size} values, expected ${inDim * outDim}"
                }
                require(b.size == outDim) { "layer $n bias holds ${b.size} values, expected $outDim" }
                width = outDim
                Layer(inDim, outDim, activation, w, b)
            }
            require(width == 1 && layers.last().activation == Activation.SIGMOID) {
                "the last layer must be one sigmoid unit"
            }
            val points = doc["operatingPoints"] as? JsonObject
            val thresholds = BellSensitivity.entries.associateWith { s ->
                val p = points?.get(s.name)
                requireNotNull(p) { "bell head has no operating point for ${s.name}" }
                p.jsonPrimitive.float.also { require(it > 0f && it < 1f) { "operating point ${s.name} not in (0, 1)" } }
            }
            require(
                thresholds.getValue(BellSensitivity.LOW) >= thresholds.getValue(BellSensitivity.MEDIUM) &&
                    thresholds.getValue(BellSensitivity.MEDIUM) >= thresholds.getValue(BellSensitivity.HIGH),
            ) { "operating points must not rise with sensitivity: LOW >= MEDIUM >= HIGH" }
            return BellHead(layers, thresholds)
        }

        private fun JsonObject.int(key: String): Int =
            requireNotNull(this[key]) { "missing $key" }.jsonPrimitive.int

        private fun JsonObject.floats(key: String): FloatArray =
            requireNotNull(this[key]?.jsonArray) { "missing $key" }.map { (it as JsonPrimitive).float }.toFloatArray()
    }
}

/**
 * Stage 1 with the trained head: [embed] turns one window into YAMNet's 1024-wide embedding (LiteRT on the device,
 * the precomputed dump in the replay harness) and [head] scores it. Its [operatingPoints] set the detector thresholds.
 */
class HeadBellClassifier(
    private val embed: (FloatArray) -> FloatArray,
    private val head: BellHead,
    override val name: String = "yamnet+head",
) : BellClassifier {
    override val windowSamples: Int = YamnetClassMap.WINDOW_SAMPLES
    override val operatingPoints: Map<BellSensitivity, Float> get() = head.operatingPoints

    override fun bellScore(window: FloatArray): Float = head.score(embed(window))
}
