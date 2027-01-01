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

    // Per-frame scratch, allocated once: plane copies, the float input, colour tables.
    private var yBytes = ByteArray(0)
    private var uBytes = ByteArray(0)
    private var vBytes = ByteArray(0)
    private val inFloats = FloatArray(3 * size0())
    /** Input positions that show the picture (the rest is the constant grey letterbox pad). */
    private var contentIdx = IntArray(0)
    private val yT = FloatArray(256) { it / 255f }
    private val rV = FloatArray(256) { 1.402f * (it - 128) / 255f }
    private val gU = FloatArray(256) { 0.344136f * (it - 128) / 255f }
    private val gV = FloatArray(256) { 0.714136f * (it - 128) / 255f }
    private val bU = FloatArray(256) { 1.772f * (it - 128) / 255f }

    private fun size0(): Int = size * size

    private fun copyPlane(buf: java.nio.ByteBuffer, dst: ByteArray): ByteArray {
        val n = buf.remaining()
        val a = if (dst.size >= n) dst else ByteArray(n)
        buf.get(a, 0, n); buf.rewind()
        return a
    }

    /**
     * Letterbox [image] (only its [crop] area, rotated by [rotation] degrees clockwise to upright)
     * into the model input. When [preview] is not null, also writes the model's view into it.
     *
     * Speed: the planes are bulk-copied into arrays, only picture pixels are converted (the pad is
     * written once per geometry), colour maths uses tables, and the input is one bulk copy.
     */
    fun preprocess(image: Image, crop: Rect, rotation: Int, preview: Bitmap?) {
        val planes = image.planes
        val yPlane = planes[0]; val uPlane = planes[1]; val vPlane = planes[2]
        val key = "${crop.flattenToString()}|$rotation|${yPlane.rowStride}|${uPlane.rowStride}|${uPlane.pixelStride}|${vPlane.rowStride}|${vPlane.pixelStride}"
        val n = size * size
        if (key != lutKey) {
            buildLut(crop, rotation, yPlane.rowStride, yPlane.pixelStride, uPlane.rowStride, uPlane.pixelStride)
            require(vPlane.rowStride == uPlane.rowStride && vPlane.pixelStride == uPlane.pixelStride) { "U and V planes differ in layout" }
            lutKey = key
            var c = 0
            for (p in 0 until n) if (yIdx[p] >= 0) c++
            contentIdx = IntArray(c)
            c = 0
            val pad = 114f / 255f
            val padPx = (0xFF shl 24) or (114 shl 16) or (114 shl 8) or 114
            for (p in 0 until n) {
                if (yIdx[p] >= 0) contentIdx[c++] = p
                else {
                    if (nchw) { inFloats[p] = pad; inFloats[n + p] = pad; inFloats[2 * n + p] = pad }
                    else { inFloats[3 * p] = pad; inFloats[3 * p + 1] = pad; inFloats[3 * p + 2] = pad }
                    previewPixels[p] = padPx
                }
            }
        }
        yBytes = copyPlane(yPlane.buffer, yBytes)
        uBytes = copyPlane(uPlane.buffer, uBytes)
        vBytes = copyPlane(vPlane.buffer, vBytes)
        val yb = yBytes; val ub = uBytes; val vb = vBytes
        val yI = yIdx; val uvI = uvIdx; val f = inFloats; val px = previewPixels
        val wantPreview = preview != null
        val n2 = 2 * n
        for (p in contentIdx) {
            val y = yT[yb[yI[p]].toInt() and 0xFF]
            val ci = uvI[p]
            val u = ub[ci].toInt() and 0xFF
            val v = vb[ci].toInt() and 0xFF
            var r = y + rV[v]
            var g = y - gU[u] - gV[v]
            var bl = y + bU[u]
            if (r < 0f) r = 0f else if (r > 1f) r = 1f
            if (g < 0f) g = 0f else if (g > 1f) g = 1f
            if (bl < 0f) bl = 0f else if (bl > 1f) bl = 1f
            if (nchw) { f[p] = r; f[n + p] = g; f[n2 + p] = bl }
            else { val o = 3 * p; f[o] = r; f[o + 1] = g; f[o + 2] = bl }
            if (wantPreview) {
                px[p] = (0xFF shl 24) or ((r * 255f).toInt() shl 16) or ((g * 255f).toInt() shl 8) or (bl * 255f).toInt()
            }
        }
        val fb = input.asFloatBuffer()
        fb.put(f, 0, 3 * n)
        if (preview != null) preview.setPixels(px, 0, size, 0, 0, size, size)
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
        // Only rows 0..4 (box + person score) are read by the decoder; skip the other 79 class rows.
        output.rewind()
        output.asFloatBuffer().get(outFloats, 0, DECODED_ROWS * numAnchors)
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

        /** Rows of the [1, 84, N] output the person decoder reads: cx, cy, w, h, person score. */
        private const val DECODED_ROWS = 5

        @Suppress("unused")
        private const val TAG = "YoloDetector"
        @Suppress("unused")
        private fun d(msg: String) = Log.d(TAG, msg)
    }
}
