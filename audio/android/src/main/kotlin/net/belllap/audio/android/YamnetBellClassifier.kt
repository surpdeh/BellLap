package net.belllap.audio.android

import android.content.Context
import net.belllap.audio.bell.AcceptAllClassifier
import net.belllap.audio.bell.BellClassifier
import net.belllap.audio.bell.BellHead
import net.belllap.audio.bell.HeadBellClassifier
import net.belllap.audio.bell.YamnetClassMap
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import timber.log.Timber
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import java.security.MessageDigest

/**
 * Stage 1 of the bell cascade on the device: YAMNet through LiteRT, on one window of 15 600 samples.
 * The model and its label list are build-time assets (`:audio:android:stageYamnet`). In a head build the model is the
 * two-output `yamnet_emb.tflite`: output 0 holds the 521 class scores, output 1 the 1024-wide embedding the bell head
 * scores (F50e). Output 1 is int8, and the head was trained on those raw codes as floats (not dequantized), as
 * `scripts/bell/yamnet_score.py` reads them. Not thread safe: one detector owns one instance and calls it from its
 * audio coroutine.
 */
class YamnetBellClassifier(model: MappedByteBuffer, val classMap: YamnetClassMap) : BellClassifier, AutoCloseable {
    private val interpreter = Interpreter(model, Interpreter.Options().setNumThreads(1))
    private val classScores = Array(1) { FloatArray(classMap.names.size) }
    private val embeddingOut: ByteBuffer? = if (interpreter.outputTensorCount > 1) {
        ByteBuffer.allocateDirect(BellHead.EMBEDDING_DIM).order(ByteOrder.nativeOrder())
    } else {
        null
    }
    private val outputs: Map<Int, Any> = listOfNotNull(0 to classScores, embeddingOut?.let { 1 to it }).toMap()

    init {
        val outShape = interpreter.getOutputTensor(0).shape()
        check(outShape.last() == classMap.names.size) {
            "model has ${outShape.last()} classes, labels ${classMap.names.size}"
        }
        if (embeddingOut != null) {
            val emb = interpreter.getOutputTensor(1)
            check(emb.dataType() == DataType.INT8 && emb.numElements() == BellHead.EMBEDDING_DIM) {
                "model embedding is ${emb.dataType()} x ${emb.numElements()}, expected INT8 x ${BellHead.EMBEDDING_DIM}"
            }
        }
    }

    override val windowSamples: Int = YamnetClassMap.WINDOW_SAMPLES
    override val name: String = "yamnet"

    /** Whether the model has the embedding output the bell head needs. */
    val hasEmbedding: Boolean get() = embeddingOut != null

    /** All 521 class scores for one window, for diagnostics and the instrumented test. */
    fun scores(window: FloatArray): FloatArray {
        invoke(window)
        return classScores[0].copyOf()
    }

    /** YAMNet's 1024-wide embedding for one window, as int8 codes; only the two-output model has it. */
    fun embedding(window: FloatArray): FloatArray {
        val out = checkNotNull(embeddingOut) { "this YAMNet has no embedding output" }
        invoke(window)
        return FloatArray(BellHead.EMBEDDING_DIM) { out.get(it).toFloat() }
    }

    /** One invoke fills every output the model has. */
    private fun invoke(window: FloatArray) {
        require(window.size == windowSamples) { "YAMNet takes $windowSamples samples, got ${window.size}" }
        embeddingOut?.rewind()
        interpreter.runForMultipleInputsOutputs(arrayOf(window), outputs)
    }

    override fun bellScore(window: FloatArray): Float = classMap.bellScore(scores(window))

    override fun close() = interpreter.close()

    companion object {
        const val MODEL_ASSET = "yamnet.tflite"
        const val EMB_MODEL_ASSET = "yamnet_emb.tflite"
        const val HEAD_ASSET = "bell_head.json"
        const val LABELS_ASSET = "yamnet_labels.txt"

        /** The packed YAMNet: the two-output model in a head build, the base model in a fallback build. */
        fun load(context: Context): YamnetBellClassifier {
            val asset = if (EMB_MODEL_ASSET in context.assets.list("").orEmpty()) EMB_MODEL_ASSET else MODEL_ASSET
            return load(context, asset)
        }

        /** [asset] as a YAMNet model, with the packed label list. */
        fun load(context: Context, asset: String): YamnetBellClassifier {
            val labels = context.assets.open(LABELS_ASSET).bufferedReader().use { YamnetClassMap.parse(it.readText()) }
            val model = context.assets.openFd(asset).use { fd ->
                FileInputStream(fd.fileDescriptor).channel.use {
                    it.map(FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength)
                }
            }
            return YamnetBellClassifier(model, labels)
        }

        /** The packed `bell_head.json`, or null in a fallback build. */
        fun headAsset(context: Context): ByteArray? =
            if (HEAD_ASSET in context.assets.list("").orEmpty()) context.assets.open(HEAD_ASSET).use { it.readBytes() } else null

        /** Stage 1 over [yamnet]: the trained head when [headJson] is packed, else base YAMNet's bell-family rule. */
        fun stage1(yamnet: YamnetBellClassifier, headJson: ByteArray?): BellClassifier = when (headJson) {
            null -> yamnet
            else -> HeadBellClassifier(yamnet::embedding, BellHead.parse(headJson.decodeToString()), headName(headJson))
        }

        /** Stage 1 as packed, or stage 0 + persistence alone if the model cannot load (logged, never fatal). */
        fun loadOrFallback(context: Context): BellClassifier = runCatching { stage1(load(context), headAsset(context)) }
            .onSuccess { Timber.i("Bell stage 1: %s", it.name) }
            .onFailure { Timber.e(it, "YAMNet did not load; bell detection runs on the spectral gate alone") }
            .getOrDefault(AcceptAllClassifier)
    }
}

/**
 * The head classifier's name, `yamnet+head@<sha8>`, from the first 8 hex of the SHA-256 of the packed head's bytes.
 * Computed at load, so traces and bug reports name the head that actually ran.
 */
fun headName(headJson: ByteArray): String {
    val sha = MessageDigest.getInstance("SHA-256").digest(headJson).joinToString("") { "%02x".format(it) }
    return "yamnet+head@${sha.take(SHA8)}"
}

private const val SHA8 = 8
