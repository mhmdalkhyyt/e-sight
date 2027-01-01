package se.esight.probe

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.media.Image
import android.util.Log
import com.qualcomm.qti.QnnDelegate
import org.tensorflow.lite.Delegate
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.gpu.GpuDelegate
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import se.esight.core.Content
import se.esight.core.Letterbox
import se.esight.core.YoloDecoder

/**
 * YOLO11n person detector on LiteRT (TensorFlow Lite).
 *
 * Takes a YUV_420_888 [Image] (camera or video decoder), letterboxes it straight into the model
 * input (no intermediate bitmap), runs the model on the requested [Backend] and returns person
 * boxes in model-input pixels. Works with NCHW or NHWC float inputs and a [1, 84, N] output whose
 * box coordinates are normalised (0..1) or in pixels.
 *
 * Letterbox geometry and decoding come from the shared core (kotlin/core), so the PC runner feeds
 * and reads its copy of the model the same way.
 */
class YoloDetector(context: Context, val model: ModelChoice, requested: Backend, private val log: (String) -> Unit) {

    val size: Int
    val backend: Backend
    private val interpreter: Interpreter
    private var delegate: Delegate? = null
    private val nchw: Boolean
    private val input: ByteBuffer
    private val output: ByteBuffer
    val numAnchors: Int
    private val numChannels: Int
    private val outFloats: FloatArray

    // Letterbox lookup tables, rebuilt only when the source geometry changes.
    private var lutKey = ""
    private lateinit var yIdx: IntArray
    private lateinit var uvIdx: IntArray

    private val previewPixels: IntArray

    /** Left edge and width of the picture inside the letterboxed input, in input pixels. */
    @Volatile var contentX0 = 0f; private set
    @Volatile var contentW = 1f; private set
    @Volatile var contentY0 = 0f; private set
    @Volatile var contentH = 1f; private set

    /** The picture inside the letterboxed input, for the shared core. */
    val content: Content get() = Content(contentX0, contentY0, contentW, contentH)

    init {
        val modelBuf = loadAsset(context, model.asset)
        var built: Pair<Interpreter, Backend>? = null
        val order = Backend.entries.dropWhile { it != requested }
        for (b in order) {
            try {
                built = Pair(build(context, modelBuf, b), b)
                break
            } catch (t: Throwable) {
                log("Backend $b failed to load: ${t.javaClass.simpleName}: ${t.message}")
                closeDelegate()
            }
        }
        val (interp, b) = built ?: throw IllegalStateException("No backend could load ${model.asset}")
        interpreter = interp
        backend = b

        val inShape = interpreter.getInputTensor(0).shape() // [1,3,S,S] or [1,S,S,3]
        nchw = inShape[1] == 3
        size = if (nchw) inShape[2] else inShape[1]
        input = ByteBuffer.allocateDirect(4 * 3 * size * size).order(ByteOrder.nativeOrder())

        val outShape = interpreter.getOutputTensor(0).shape() // [1,84,N] (or [1,N,84])
        if (outShape[1] < outShape[2]) {
            numChannels = outShape[1]; numAnchors = outShape[2]
        } else {
            numChannels = outShape[2]; numAnchors = outShape[1]
        }
        require(outShape[1] < outShape[2]) { "Only [1,84,N] outputs are supported, got ${outShape.contentToString()}" }
        output = ByteBuffer.allocateDirect(4 * numChannels * numAnchors).order(ByteOrder.nativeOrder())
        outFloats = FloatArray(numChannels * numAnchors)
        previewPixels = IntArray(size * size)

        // Warm-up run, also catches delegates that load but fail at run time.
        interpreter.run(input, output)
        output.rewind()
        log("Model ${model.asset} on $backend, input ${inShape.contentToString()}, output ${outShape.contentToString()}")
    }

    private fun build(context: Context, modelBuf: MappedByteBuffer, b: Backend): Interpreter {
        val opts = Interpreter.Options()
        when (b) {
            Backend.NPU -> {
                val qo = QnnDelegate.Options().apply {
                    setBackendType(QnnDelegate.Options.BackendType.HTP_BACKEND)
                    setSkelLibraryDir(context.applicationInfo.nativeLibraryDir)
                    setHtpPerformanceMode(QnnDelegate.Options.HtpPerformanceMode.HTP_PERFORMANCE_SUSTAINED_HIGH_PERFORMANCE)
                    setHtpPrecision(QnnDelegate.Options.HtpPrecision.HTP_PRECISION_FP16)
                    setCacheDir(context.cacheDir.absolutePath)
                    setModelToken(model.name)
                }
                val d = QnnDelegate(qo)
                delegate = d
                opts.addDelegate(d)
            }
            Backend.GPU -> {
                val d = GpuDelegate(GpuDelegate.Options().setPrecisionLossAllowed(true))
                delegate = d
                opts.addDelegate(d)
            }
            Backend.CPU -> {
                opts.setNumThreads(4)
                opts.setUseXNNPACK(true)
            }
        }
        return Interpreter(modelBuf, opts)
    }

    private fun closeDelegate() {
        try { (delegate as? AutoCloseable)?.close() } catch (_: Throwable) {}
        delegate = null
    }

    fun close() {
        try { interpreter.close() } catch (_: Throwable) {}
        closeDelegate()
    }

    /**
     * Letterbox [image] (only its [crop] area, rotated by [rotation] degrees clockwise to upright)
     * into the model input. When [preview] is not null, also writes the model's view into it.
     */
    fun preprocess(image: Image, crop: Rect, rotation: Int, preview: Bitmap?) {
        val planes = image.planes
        val yPlane = planes[0]; val uPlane = planes[1]; val vPlane = planes[2]
        val key = "${crop.flattenToString()}|$rotation|${yPlane.rowStride}|${uPlane.rowStride}|${uPlane.pixelStride}|${vPlane.rowStride}|${vPlane.pixelStride}"
        if (key != lutKey) {
            buildLut(crop, rotation, yPlane.rowStride, yPlane.pixelStride, uPlane.rowStride, uPlane.pixelStride)
            require(vPlane.rowStride == uPlane.rowStride && vPlane.pixelStride == uPlane.pixelStride) { "U and V planes differ in layout" }
            lutKey = key
        }
        val yb = yPlane.buffer; val ub = uPlane.buffer; val vb = vPlane.buffer
        val n = size * size
        val fb = input.asFloatBuffer()
        val wantPreview = preview != null
        val pad = 114f / 255f
        for (p in 0 until n) {
            val yi = yIdx[p]
            var r: Float; var g: Float; var bl: Float
            if (yi < 0) {
                r = pad; g = pad; bl = pad
            } else {
                val y = (yb.get(yi).toInt() and 0xFF).toFloat()
                val ci = uvIdx[p]
                val u = (ub.get(ci).toInt() and 0xFF) - 128f
                val v = (vb.get(ci).toInt() and 0xFF) - 128f
                r = (y + 1.402f * v) / 255f
                g = (y - 0.344136f * u - 0.714136f * v) / 255f
                bl = (y + 1.772f * u) / 255f
                if (r < 0f) r = 0f else if (r > 1f) r = 1f
                if (g < 0f) g = 0f else if (g > 1f) g = 1f
                if (bl < 0f) bl = 0f else if (bl > 1f) bl = 1f
            }
            if (nchw) {
                fb.put(p, r); fb.put(n + p, g); fb.put(2 * n + p, bl)
            } else {
                val o = 3 * p
                fb.put(o, r); fb.put(o + 1, g); fb.put(o + 2, bl)
            }
            if (wantPreview) {
                previewPixels[p] = (0xFF shl 24) or ((r * 255f).toInt() shl 16) or ((g * 255f).toInt() shl 8) or (bl * 255f).toInt()
            }
        }
        if (preview != null) preview.setPixels(previewPixels, 0, size, 0, 0, size, size)
    }

    private fun buildLut(crop: Rect, rotation: Int, yRow: Int, yPix: Int, uvRow: Int, uvPix: Int) {
        val w = crop.width(); val h = crop.height()
        val upW = if (rotation % 180 == 0) w else h
        val upH = if (rotation % 180 == 0) h else w
        val lb = Letterbox(upW, upH, size) // shared geometry: same pixels as the PC runner picks
        contentX0 = lb.padX.toFloat(); contentW = lb.contentW.toFloat()
        contentY0 = lb.padY.toFloat(); contentH = lb.contentH.toFloat()
        yIdx = IntArray(size * size) { -1 }
        uvIdx = IntArray(size * size)
        val xs = IntArray(size) { lb.srcX(it) }
        for (oy in 0 until size) {
            val ry = lb.srcY(oy)
            if (ry < 0) continue
            for (ox in 0 until size) {
                val rx = xs[ox]
                if (rx < 0) continue
                // Upright (rx, ry) back to the stored (sx, sy) for a clockwise rotation.
                val sx: Int; val sy: Int
                when (rotation) {
                    90 -> { sx = ry; sy = h - 1 - rx }
                    180 -> { sx = w - 1 - rx; sy = h - 1 - ry }
                    270 -> { sx = w - 1 - ry; sy = rx }
                    else -> { sx = rx; sy = ry }
                }
                val ax = sx + crop.left; val ay = sy + crop.top
                val p = oy * size + ox
                yIdx[p] = ay * yRow + ax * yPix
                uvIdx[p] = (ay / 2) * uvRow + (ax / 2) * uvPix
            }
        }
    }

    /** Run the model on the last preprocessed input. */
    fun infer() {
        input.rewind(); output.rewind()
        interpreter.run(input, output)
    }

    /** The last raw output ([1, 84, N], channel-major), for the shared core's Brain. Valid until the next [infer]. */
    fun rawOutput(): FloatArray {
        output.rewind()
        output.asFloatBuffer().get(outFloats)
        return outFloats
    }

    /** Decode person boxes (class 0) above [conf], with NMS (shared core decoder). Coordinates in model-input pixels. */
    fun postprocess(conf: Float, iou: Float = 0.45f, maxDet: Int = 50): List<Box> =
        YoloDecoder.decode(rawOutput(), numAnchors, size, conf, iou, maxDet)

    companion object {
        fun loadAsset(context: Context, name: String): MappedByteBuffer {
            context.assets.openFd(name).use { fd ->
                FileInputStream(fd.fileDescriptor).use { fis ->
                    return fis.channel.map(FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength)
                }
            }
        }

        @Suppress("unused")
        private const val TAG = "YoloDetector"
        @Suppress("unused")
        private fun d(msg: String) = Log.d(TAG, msg)
    }
}
