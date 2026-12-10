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
}
