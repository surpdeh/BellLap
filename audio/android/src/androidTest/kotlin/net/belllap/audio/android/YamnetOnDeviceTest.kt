package net.belllap.audio.android

import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import net.belllap.audio.bell.BellClassifier
import net.belllap.audio.bell.BellDetector
import net.belllap.audio.bell.BellDetectorConfig
import net.belllap.audio.bell.BellHead
import net.belllap.audio.bell.BellTrace
import net.belllap.audio.bell.YamnetClassMap
import net.belllap.audio.source.PcmChunk
import net.belllap.core.model.BellSensitivity
import net.belllap.testing.fixtures.Fixtures
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

/**
 * Tier 2: the real YAMNet model through LiteRT on the emulator, on the synthetic bell fixture. The base-model tests run
 * in both builds (in a head build the class scores come from output 0 of `yamnet_emb.tflite`). The head tests need
 * the bell head (`scripts/bell/fetch-model.sh`) and are skipped without it, so forks stay green.
 */
@RunWith(AndroidJUnit4::class)
class YamnetOnDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun modelLoadsAndScoresSilenceLowAndAllClassesAsProbabilities() {
        YamnetBellClassifier.load(context).use { yamnet ->
            assertEquals(521, yamnet.classMap.names.size)
            val scores = yamnet.scores(FloatArray(YamnetClassMap.WINDOW_SAMPLES))
            assertEquals(521, scores.size)
            assertTrue(scores.all { it in 0f..1f })
            val silence = yamnet.bellScore(FloatArray(YamnetClassMap.WINDOW_SAMPLES))
            Log.i(TAG, "silence bell score $silence, top=${yamnet.classMap.names[scores.indices.maxBy { scores[it] }]}")
            assertTrue("silence scored $silence as a bell", silence < 0.1f)
        }
    }

    @Test
    fun fullCascadeWithYamnetFindsBothBellLapsInTheFixture() {
        YamnetBellClassifier.load(context).use { yamnet ->
            val (detections, traces) = cascade(yamnet, BellDetectorConfig())
            assertEquals(Fixtures.BELL_RINGS_S.size, detections.size)
            assertTrue(traces.filterIsInstance<BellTrace.Detected>().any { it.reason == BellTrace.Reason.CLASSIFIER })
        }
    }

    @Test
    fun headScoresTheParityWindowAsTheJvmHeadDoes() {
        val headJson = assumeHead()
        val expected = Json.parseToJsonElement(asset("$PARITY/expected.json").decodeToString()).jsonObject
        val wantSha = expected.getValue("headSha256").jsonPrimitive.content
        assertEquals(
            "the packed head is not the one $PARITY was made from; rerun ml/bell/make_parity_fixture.py",
            wantSha,
            sha256(headJson),
        )
        val samples = ByteBuffer.wrap(asset("$PARITY/window.f32")).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        val window = FloatArray(samples.remaining()).also { samples.get(it) }
        val wantEmbedding = expected.getValue("embedding").jsonArray.map { it.jsonPrimitive.int.toFloat() }
        val wantScore = expected.getValue("headScore").jsonPrimitive.double
        YamnetBellClassifier.load(context).use { yamnet ->
            val embedding = yamnet.embedding(window)
            val diffs = embedding.indices.filter { embedding[it] != wantEmbedding[it] }
            val headOnJvmEmbedding = BellHead.parse(headJson.decodeToString()).score(wantEmbedding.toFloatArray())
            val score = YamnetBellClassifier.stage1(yamnet, headJson).bellScore(window)
            Log.i(
                TAG,
                "parity window head score device=$score jvm=$wantScore; device head on the jvm embedding=" +
                    "$headOnJvmEmbedding; embedding codes differing: ${diffs.size} of ${embedding.size}, max " +
                    "${diffs.maxOfOrNull { kotlin.math.abs(embedding[it] - wantEmbedding[it]) } ?: 0f}",
            )
            // int8 codes: the same quantized graph gives the same codes; allow one step for a kernel's rounding.
            assertArrayEquals(wantEmbedding.toFloatArray(), embedding, 1f)
            assertEquals(wantScore, score.toDouble(), 1e-4)
        }
    }

    /**
     * The full cascade with the head on the synthetic bell fixture, at the head's MEDIUM operating point. The pinned
     * head was trained on real bells and scores the synthetic sine-partial rings below that point (JVM replay:
     * at most 0.42 against MEDIUM 0.98), so both laps come from the strike-train rule; the scores are logged.
     */
    @Test
    fun fullCascadeWithTheHeadFindsBothBellLapsInTheFixture() {
        val headJson = assumeHead()
        YamnetBellClassifier.load(context).use { yamnet ->
            val stage1 = YamnetBellClassifier.stage1(yamnet, headJson)
            assertEquals(headName(headJson), stage1.name)
            val config = BellDetectorConfig.forSensitivity(BellSensitivity.MEDIUM, stage1)
            assertEquals(stage1.operatingPoints?.get(BellSensitivity.MEDIUM), config.scoreThreshold)
            val (detections, traces) = cascade(stage1, config)
            val reasons = traces.filterIsInstance<BellTrace.Detected>().map { it.reason }
            Log.i(TAG, "head cascade (${stage1.name}): detections at ${detections.map { it / 1_000_000 }} ms, $reasons")
            assertEquals(Fixtures.BELL_RINGS_S.size, detections.size)
        }
    }

    /**
     * Invoke time per window, base YAMNet (trunk) against the two-output model with the head. Both load up front.
     * Each of [ROUNDS] rounds times every path over all windows, in an order that rotates each round, and each path
     * keeps its best round (as scripts/bell/bench_invoke.py does), so emulator load spikes do not decide the ratio.
     * The two-output invoke and the head's forward pass are also timed alone, so a regression names its cause.
     */
    @Test
    fun headAddsAtMostTenPercentToInvokeTime() {
        val headJson = assumeHead()
        val audio = Fixtures.bell(10).audio!!
        val windows = List(TIMED_WINDOWS) {
            val start = it * (audio.samples.size - YamnetClassMap.WINDOW_SAMPLES) / (TIMED_WINDOWS - 1)
            FloatArray(YamnetClassMap.WINDOW_SAMPLES) { i -> audio.samples[start + i] / PCM_SCALE }
        }
        YamnetBellClassifier.load(context, BASE_FOR_TEST).use { base ->
            YamnetBellClassifier.load(context).use { emb ->
                val head = YamnetBellClassifier.stage1(emb, headJson)
                val bellHead = BellHead.parse(headJson.decodeToString())
                val embeddings = windows.map { emb.embedding(it) }
                val paths = listOf<Pair<String, (Int) -> Unit>>(
                    "base" to { i -> base.bellScore(windows[i]) },
                    "head" to { i -> head.bellScore(windows[i]) },
                    "embedding" to { i -> emb.embedding(windows[i]) },
                    "forward" to { i -> bellHead.score(embeddings[i]) },
                )
                paths.forEach { (_, run) -> repeat(WARM_UP) { run(it) } }
                repeat(HEAD_WARM_UP) { bellHead.score(embeddings[it % embeddings.size]) }
                val best = paths.associate { it.first to Long.MAX_VALUE }.toMutableMap()
                repeat(ROUNDS) { round ->
                    paths.indices.map { paths[(it + round) % paths.size] }.forEach { (name, run) ->
                        val ns = timeNs { windows.indices.forEach(run) }
                        best[name] = minOf(best.getValue(name), ns)
                    }
                }
                val ms = best.mapValues { it.value / 1e6 / windows.size }
                val baseMs = ms.getValue("base")
                val headMs = ms.getValue("head")
                Log.i(TAG, "invoke base yamnet (trunk): %.2f ms/window, best of $ROUNDS rounds".format(baseMs))
                Log.i(TAG, "invoke yamnet_emb+head: %.2f ms/window, best of $ROUNDS rounds".format(headMs))
                Log.i(
                    TAG,
                    "invoke parts: yamnet_emb embedding() %.2f ms, head forward %.3f ms".format(
                        ms.getValue("embedding"),
                        ms.getValue("forward"),
                    ),
                )
                val ratio = headMs / baseMs
                Log.i(TAG, "invoke ratio head/base: %.3f".format(ratio))
                assertTrue(
                    "head invoke %.2f ms is %.3fx base %.2f ms, limit $MAX_INVOKE_RATIO".format(headMs, ratio, baseMs),
                    ratio <= MAX_INVOKE_RATIO,
                )
            }
        }
    }

    /**
     * Diagnostic, no assertion: where the two-output model's extra time goes on the device. Raw interpreters, best of
     * [ROUNDS], native inference time (LiteRT's own clock) beside the wall time of the Java call, for base YAMNet, the
     * two-output model with only output 0 read, and the two-output model with both outputs read.
     */
    @Test
    fun logWhereTheTwoOutputModelSpendsItsTime() {
        assumeHead()
        val audio = Fixtures.bell(10).audio!!
        val windows = List(TIMED_WINDOWS) {
            val start = it * (audio.samples.size - YamnetClassMap.WINDOW_SAMPLES) / (TIMED_WINDOWS - 1)
            FloatArray(YamnetClassMap.WINDOW_SAMPLES) { i -> audio.samples[start + i] / PCM_SCALE }
        }
        val options = { org.tensorflow.lite.Interpreter.Options().setNumThreads(1) }
        val base = org.tensorflow.lite.Interpreter(mapAsset(BASE_FOR_TEST), options())
        val emb = org.tensorflow.lite.Interpreter(mapAsset(YamnetBellClassifier.EMB_MODEL_ASSET), options())
        val scores = Array(1) { FloatArray(SCORE_CLASSES) }
        val embedding = ByteBuffer.allocateDirect(BellHead.EMBEDDING_DIM).order(ByteOrder.nativeOrder())
        val both = mapOf<Int, Any>(0 to scores, 1 to embedding)
        val paths = listOf<Pair<String, (FloatArray) -> org.tensorflow.lite.Interpreter>>(
            "base, output 0" to { w -> base.run(w, scores); base },
            "two-output, output 0 only" to { w -> emb.run(w, scores); emb },
            "two-output, both outputs" to { w ->
                embedding.rewind()
                emb.runForMultipleInputsOutputs(arrayOf(w), both)
                emb
            },
        )
        paths.forEach { (_, run) -> repeat(WARM_UP) { val _ = run(windows[it]) } }
        val wall = paths.associate { it.first to Long.MAX_VALUE }.toMutableMap()
        val native = paths.associate { it.first to Long.MAX_VALUE }.toMutableMap()
        repeat(ROUNDS) { round ->
            paths.indices.map { paths[(it + round) % paths.size] }.forEach { (name, run) ->
                var nativeNs = 0L
                val ns = timeNs { windows.forEach { nativeNs += run(it).lastNativeInferenceDurationNanoseconds!! } }
                wall[name] = minOf(wall.getValue(name), ns)
                native[name] = minOf(native.getValue(name), nativeNs)
            }
        }
        paths.forEach { (name, _) ->
            Log.i(
                TAG,
                "invoke diag $name: wall %.2f ms, native %.2f ms per window".format(
                    wall.getValue(name) / 1e6 / windows.size,
                    native.getValue(name) / 1e6 / windows.size,
                ),
            )
        }
        base.close()
        emb.close()
    }

    private fun mapAsset(name: String): java.nio.MappedByteBuffer = context.assets.openFd(name).use { fd ->
        java.io.FileInputStream(fd.fileDescriptor).channel.use {
            it.map(java.nio.channels.FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength)
        }
    }

    private inline fun timeNs(block: () -> Unit): Long {
        val t0 = SystemClock.elapsedRealtimeNanos()
        block()
        return SystemClock.elapsedRealtimeNanos() - t0
    }

    private fun cascade(stage1: BellClassifier, config: BellDetectorConfig): Pair<List<Long>, List<BellTrace>> {
        val audio = Fixtures.bell(10).audio!!
        val traces = ArrayList<BellTrace>()
        val detector = BellDetector(audio.sampleRate, stage1, config) { traces += it }
        val out = (audio.samples.indices step CHUNK).flatMap {
            val end = minOf(audio.samples.size, it + CHUNK)
            val pts = it * 1_000_000_000L / audio.sampleRate
            detector.accept(PcmChunk(pts, audio.sampleRate, audio.samples.copyOfRange(it, end)))
        }
        traces.forEach { Log.i(TAG, it.toString()) }
        Log.i(TAG, "detections at ${out.map { it / 1_000_000 }} ms")
        return out to traces
    }

    private fun assumeHead(): ByteArray {
        val head = YamnetBellClassifier.headAsset(context)
        assumeTrue("no bell head packed (scripts/bell/fetch-model.sh had no bucket credentials)", head != null)
        BellHead.parse(head!!.decodeToString())
        return head
    }

    private fun asset(name: String) = InstrumentationRegistry.getInstrumentation().context.assets.open(name).use {
        it.readBytes()
    }

    private fun sha256(bytes: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private companion object {
        const val TAG = "BellLapYamnet"
        const val CHUNK = 320
        const val PARITY = "head_parity"
        const val BASE_FOR_TEST = "yamnet_base.tflite"
        const val TIMED_WINDOWS = 50
        const val WARM_UP = 3
        const val HEAD_WARM_UP = 2_000
        const val ROUNDS = 5
        const val SCORE_CLASSES = 521
        const val MAX_INVOKE_RATIO = 1.10
        const val PCM_SCALE = 32768f
    }
}
