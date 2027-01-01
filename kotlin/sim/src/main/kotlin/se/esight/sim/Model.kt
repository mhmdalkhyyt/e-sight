package se.esight.sim

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.File
import java.nio.FloatBuffer

/**
 * YOLO11n on ONNX Runtime (CPU). The same weights as the phone's LiteRT file, exported by
 * kotlin/tools/export_onnx.py with the same Ultralytics version; only the file format differs.
 */
class OnnxModel(val file: File) : AutoCloseable {
    private val env = OrtEnvironment.getEnvironment()
    private val session: OrtSession
    val size: Int
    val numAnchors: Int
    private val inputName: String
    private val input: FloatArray
    val output: FloatArray

    init {
        val opts = OrtSession.SessionOptions().apply {
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            setIntraOpNumThreads(maxOf(1, Runtime.getRuntime().availableProcessors() / 2))
        }
        session = env.createSession(file.absolutePath, opts)
        val inInfo = session.inputInfo.values.first()
        inputName = inInfo.name
        val inShape = (inInfo.info as ai.onnxruntime.TensorInfo).shape // [1,3,S,S]
        require(inShape.size == 4 && inShape[1] == 3L) { "Expected an NCHW [1,3,S,S] input, got ${inShape.contentToString()}" }
        size = inShape[2].toInt()
        val outShape = (session.outputInfo.values.first().info as ai.onnxruntime.TensorInfo).shape // [1,84,N]
        require(outShape.size == 3 && outShape[1] < outShape[2]) { "Expected a [1,84,N] output, got ${outShape.contentToString()}" }
        numAnchors = outShape[2].toInt()
        input = FloatArray(3 * size * size)
        output = FloatArray(outShape[1].toInt() * numAnchors)
    }

    /** The buffer to fill (NCHW, 0..1) before [run]. */
    fun inputBuffer(): FloatArray = input

    /** Runs the model; the result is in [output]. */
    fun run() {
        OnnxTensor.createTensor(env, FloatBuffer.wrap(input), longArrayOf(1, 3, size.toLong(), size.toLong())).use { t ->
            session.run(mapOf(inputName to t)).use { r ->
                val o = r.get(0) as OnnxTensor
                o.floatBuffer.get(output)
            }
        }
    }

    override fun close() {
        session.close()
    }
}
