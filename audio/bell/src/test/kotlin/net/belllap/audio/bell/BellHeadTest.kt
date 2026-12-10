package net.belllap.audio.bell

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.float
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import net.belllap.core.model.BellSensitivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class BellHeadTest {
    private val doc: JsonObject = Json.parseToJsonElement(
        requireNotNull(javaClass.getResource("/bell_head_random.json")).readText(),
    ).jsonObject
    private val headJson = doc.getValue("head").jsonObject

    private fun parseWith(change: (MutableMap<String, kotlinx.serialization.json.JsonElement>) -> Unit): BellHead {
        val m = headJson.toMutableMap()
        change(m)
        return BellHead.parse(JsonObject(m).toString())
    }

    @Test
    fun forwardPassMatchesNumpy() {
        val head = BellHead.parse(headJson.toString())
        val embeddings = doc.getValue("embeddings").jsonArray
        val expected = doc.getValue("expected").jsonArray
        assertEquals(16, embeddings.size)
        embeddings.indices.forEach { i ->
            val x = embeddings[i].jsonArray.map { it.jsonPrimitive.float }.toFloatArray()
            assertEquals("embedding $i", expected[i].jsonPrimitive.double, head.score(x).toDouble(), 1e-5)
        }
    }

    /**
     * YAMNet's embedding reaches the head as int8 codes, up to 127 in size. A float32 running sum over 1024 such
     * products drifts by about 5e-4 in the score on the pinned head, so the head must sum in double. This head is one
     * sigmoid unit whose bias cancels the weighted sum of each input to a logit near 0, where the score moves most.
     */
    @Test
    fun forwardPassOnInt8CodesMatchesADoubleReference() {
        val rng = java.util.Random(SEED)
        val w = FloatArray(BellHead.EMBEDDING_DIM) { (rng.nextGaussian() * WEIGHT_SD).toFloat() }
        repeat(16) { n ->
            val codes = FloatArray(BellHead.EMBEDDING_DIM) { (rng.nextInt(CODES) - CODES / 2).toFloat() }
            val sum = codes.indices.sumOf { codes[it].toDouble() * w[it] }
            val bias = (-sum + (n - 8) * 0.1).toFloat()
            val head = BellHead.parse(oneUnitHead(w, bias))
            val want = 1.0 / (1.0 + kotlin.math.exp(-(sum + bias)))
            assertEquals("codes $n", want, head.score(codes).toDouble(), 1e-6)
        }
    }

    private fun oneUnitHead(w: FloatArray, bias: Float): String {
        val m = headJson.toMutableMap()
        m["layers"] = JsonArray(
            listOf(
                JsonObject(
                    mapOf(
                        "inputDim" to JsonPrimitive(BellHead.EMBEDDING_DIM),
                        "outputDim" to JsonPrimitive(1),
                        "activation" to JsonPrimitive("sigmoid"),
                        "weights" to JsonArray(w.map(::JsonPrimitive)),
                        "bias" to JsonArray(listOf(JsonPrimitive(bias))),
                    ),
                ),
            ),
        )
        return JsonObject(m).toString()
    }

    @Test
    fun operatingPointsAreRead() {
        val head = BellHead.parse(headJson.toString())
        assertEquals(0.9f, head.operatingPoints.getValue(BellSensitivity.LOW), 0f)
        assertEquals(0.3f, head.operatingPoints.getValue(BellSensitivity.HIGH), 0f)
    }

    @Test
    fun rejectsAWrongEmbeddingDim() {
        val e = assertThrows(IllegalArgumentException::class.java) {
            parseWith { it["embeddingDim"] = JsonPrimitive(512) }
        }
        assertEquals(true, e.message!!.contains("embeddingDim"))
    }

    @Test
    fun rejectsAMissingOperatingPoint() {
        val e = assertThrows(IllegalArgumentException::class.java) {
            parseWith {
                val points = it.getValue("operatingPoints").jsonObject.toMutableMap()
                points.remove("MEDIUM")
                it["operatingPoints"] = JsonObject(points)
            }
        }
        assertEquals(true, e.message!!.contains("MEDIUM"))
    }

    @Test
    fun rejectsAShapeMismatch() {
        val e = assertThrows(IllegalArgumentException::class.java) {
            parseWith {
                val layers = it.getValue("layers").jsonArray.toMutableList()
                val first = layers[0].jsonObject.toMutableMap()
                first["weights"] = JsonArray(first.getValue("weights").jsonArray.dropLast(1))
                layers[0] = JsonObject(first)
                it["layers"] = JsonArray(layers)
            }
        }
        assertEquals(true, e.message!!.contains("weights"))
    }

    @Test
    fun rejectsOperatingPointsThatRiseWithSensitivity() {
        assertThrows(IllegalArgumentException::class.java) {
            parseWith {
                it["operatingPoints"] = JsonObject(
                    mapOf("LOW" to JsonPrimitive(0.2), "MEDIUM" to JsonPrimitive(0.5), "HIGH" to JsonPrimitive(0.8)),
                )
            }
        }
    }

    @Test
    fun classifierScoresThroughTheEmbedAndSetsTheThreshold() {
        val head = BellHead.parse(headJson.toString())
        val x = doc.getValue("embeddings").jsonArray[0].jsonArray.map { it.jsonPrimitive.float }.toFloatArray()
        val c = HeadBellClassifier({ x }, head)
        assertEquals(head.score(x), c.bellScore(FloatArray(YamnetClassMap.WINDOW_SAMPLES)), 0f)
        assertEquals(0.6f, BellDetectorConfig.forSensitivity(BellSensitivity.MEDIUM, c).scoreThreshold, 0f)
        assertEquals(0.9f, BellDetectorConfig.forSensitivity(BellSensitivity.LOW, c).scoreThreshold, 0f)
        // A classifier with no operating points keeps the fixed thresholds.
        val fixed = BellDetectorConfig.forSensitivity(BellSensitivity.LOW, AcceptAllClassifier)
        assertEquals(0.3f, fixed.scoreThreshold, 0f)
    }

    private companion object {
        const val SEED = 20261210L
        const val CODES = 256
        const val WEIGHT_SD = 0.05
    }
}
