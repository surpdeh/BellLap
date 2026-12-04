package net.belllap.vision.android

import android.content.Context
import net.belllap.vision.core.Frame
import net.belllap.vision.flag.FlagBoxModel
import net.belllap.vision.flag.FlagModelTensors
import net.belllap.vision.flag.ScoredBox
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import timber.log.Timber
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/**
 * The F35 flag model on the device: EfficientDet-Lite0 int8 through LiteRT. [tensors] prepares the input and maps the
 * boxes back, exactly as `ml/flag/detect.py`. The four post-processed outputs are found by tensor name and shape when
 * the model loads, so a model exported another way fails there rather than giving wrong boxes later.
 *
 * Not thread safe, and it reuses its buffers: one worker thread calls [detect].
 */
class LiteRtFlagBoxModel(model: ByteBuffer, threads: Int = DEFAULT_THREADS) : FlagBoxModel, AutoCloseable {
    private val interpreter = Interpreter(model, Interpreter.Options().setNumThreads(threads))

    /** The input size and quantisation this model takes. */
    val tensors: FlagModelTensors

    private val input: ByteArray
    private val inputBuffer: ByteBuffer
    private val inputs: Array<Any>
    private val boxes: Array<Array<FloatArray>>
    private val classes: Array<FloatArray>
    private val scores: Array<FloatArray>
    private val count = FloatArray(1)
    private val outputs: Map<Int, Any>

    init {
        val image = interpreter.getInputTensor(0)
        val shape = image.shape()
        val nhwc = shape.size == INPUT_RANK && shape[0] == 1 && shape.last() == CHANNELS
        check(image.dataType() == DataType.UINT8 && nhwc) {
            "expected a [1, h, w, 3] uint8 input, got ${shape.toList()} ${image.dataType()}"
        }
        val q = image.quantizationParams()
        tensors = FlagModelTensors(width = shape[2], height = shape[1], scale = q.scale, zeroPoint = q.zeroPoint)
        input = ByteArray(tensors.inputBytes)
        inputBuffer = ByteBuffer.wrap(input)
        inputs = arrayOf<Any>(inputBuffer)
        val byName = (0 until interpreter.outputTensorCount).associateBy { interpreter.getOutputTensor(it).name() }
        val at = OUTPUT_NAMES.map { checkNotNull(byName[it]) { "no output $it; the model has ${byName.keys}" } }
        val shapes = at.map { interpreter.getOutputTensor(it).shape().toList() }
        val n = shapes[0].getOrElse(1) { 0 }
        check(shapes == listOf(listOf(1, n, BOX_SIDES), listOf(1, n), listOf(1, n), listOf(1))) {
            "outputs ${OUTPUT_NAMES.zip(shapes)} are not boxes [1, n, 4], classes [1, n], scores [1, n], count [1]"
        }
        boxes = Array(1) { Array(n) { FloatArray(BOX_SIDES) } }
        classes = Array(1) { FloatArray(n) }
        scores = Array(1) { FloatArray(n) }
        outputs = at.zip(listOf<Any>(boxes, classes, scores, count)).toMap()
    }

    override fun detect(frame: Frame): List<ScoredBox> {
        tensors.prepare(frame, input)
        inputBuffer.rewind()
        interpreter.runForMultipleInputsOutputs(inputs, outputs)
        return tensors.detections(frame.width, frame.height, boxes[0], classes[0], scores[0], count[0].toInt())
    }

    override fun close() = interpreter.close()

    companion object {
        /** Staged by `:vision:android:stageFlagModel` when the build has the model; absent otherwise. */
        const val MODEL_ASSET = "flag_lite0_int8.tflite"
        private const val DEFAULT_THREADS = 2
        private const val BOX_SIDES = 4
        private const val CHANNELS = 3
        private const val INPUT_RANK = 4

        /**
         * TFLite_Detection_PostProcess's boxes, classes, scores and count, by tensor name: the Java API cannot list
         * ops, and classes and scores share a shape. `ml/flag/parity.py` prints them from the op itself.
         */
        private val OUTPUT_NAMES = listOf(
            "StatefulPartitionedCall:3",
            "StatefulPartitionedCall:2",
            "StatefulPartitionedCall:1",
            "StatefulPartitionedCall:0",
        )

        /** Whether this build carries the model. */
        fun bundled(context: Context): Boolean = context.assets.list("")?.contains(MODEL_ASSET) == true

        fun load(context: Context): LiteRtFlagBoxModel {
            val model = context.assets.openFd(MODEL_ASSET).use { fd ->
                FileInputStream(fd.fileDescriptor).channel.use {
                    it.map(FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength)
                }
            }
            return LiteRtFlagBoxModel(model)
        }

        /** The model, or null (logged, never fatal) when this build has none or it does not load. */
        fun loadOrNull(context: Context): LiteRtFlagBoxModel? {
            if (!bundled(context)) {
                Timber.i("No flag model in this build (%s)", MODEL_ASSET)
                return null
            }
            return runCatching { load(context) }
                .onFailure { Timber.e(it, "The flag model did not load") }
                .getOrNull()
        }
    }
}
