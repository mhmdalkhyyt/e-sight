package se.esight.core

import kotlin.math.roundToInt

/** One detected person in model-input pixels (the letterboxed square), or wherever stated. */
data class Box(val x1: Float, val y1: Float, val x2: Float, val y2: Float, val conf: Float) {
    val cx: Float get() = (x1 + x2) / 2f
    val width: Float get() = x2 - x1
}

/**
 * Where the picture sits inside the square model input, in input pixels. The rest is grey padding.
 */
data class Content(val x0: Float, val y0: Float, val w: Float, val h: Float) {
    /** Box in 0..1 picture coordinates (for logs and drawing on the original frame). */
    fun normalize(b: Box): Box = Box((b.x1 - x0) / w, (b.y1 - y0) / h, (b.x2 - x0) / w, (b.y2 - y0) / h, b.conf)
}

/**
 * Letterbox geometry: an upright picture of [srcW] x [srcH] scaled to fit a [size] square, centred.
 *
 * Nearest-neighbour sampling, the same on the phone (YUV camera/video frames) and on the PC
 * (decoded RGB video), so both feed the model the same pixels for the same picture.
 */
class Letterbox(val srcW: Int, val srcH: Int, val size: Int) {
    val scale: Float = size.toFloat() / maxOf(srcW, srcH)
    val contentW: Int = (srcW * scale).roundToInt()
    val contentH: Int = (srcH * scale).roundToInt()
    val padX: Int = (size - contentW) / 2
    val padY: Int = (size - contentH) / 2
    val content = Content(padX.toFloat(), padY.toFloat(), contentW.toFloat(), contentH.toFloat())

    /** Source column for input column [ox], or -1 in the padding. */
    fun srcX(ox: Int): Int {
        if (ox < padX || ox >= padX + contentW) return -1
        val rx = ((ox - padX + 0.5f) / scale).toInt()
        return if (rx >= srcW) -1 else rx
    }

    /** Source row for input row [oy], or -1 in the padding. */
    fun srcY(oy: Int): Int {
        if (oy < padY || oy >= padY + contentH) return -1
        val ry = ((oy - padY + 0.5f) / scale).toInt()
        return if (ry >= srcH) -1 else ry
    }

    companion object {
        /** Value of the grey padding, as YOLO expects (114/255). */
        const val PAD = 114f / 255f
    }
}

/**
 * Fills an NCHW float input from packed 8-bit RGB or BGR pixels (the PC side; the phone fills from YUV).
 * [srcX]/[srcY] lookups are cached per geometry, so this allocates nothing per frame.
 */
class RgbLetterboxer(val size: Int) {
    private var lb: Letterbox? = null
    private var xs = IntArray(0)
    private var ys = IntArray(0)

    fun letterbox(w: Int, h: Int): Letterbox {
        val cur = lb
        if (cur != null && cur.srcW == w && cur.srcH == h) return cur
        val n = Letterbox(w, h, size)
        xs = IntArray(size) { n.srcX(it) }
        ys = IntArray(size) { n.srcY(it) }
        lb = n
        return n
    }

    /**
     * [px] holds [h] rows of [stride] bytes, 3 bytes per pixel; [bgr] says the order is B,G,R.
     * Writes [3 * size * size] floats (0..1) into [out], channel planes R, G, B.
     */
    fun fill(px: ByteArray, w: Int, h: Int, stride: Int, bgr: Boolean, out: FloatArray): Letterbox {
        val l = letterbox(w, h)
        val n = size * size
        val ri = if (bgr) 2 else 0
        val bi = if (bgr) 0 else 2
        for (oy in 0 until size) {
            val sy = ys[oy]
            val row = oy * size
            for (ox in 0 until size) {
                val p = row + ox
                val sx = xs[ox]
                if (sy < 0 || sx < 0) {
                    out[p] = Letterbox.PAD; out[n + p] = Letterbox.PAD; out[2 * n + p] = Letterbox.PAD
                } else {
                    val o = sy * stride + sx * 3
                    out[p] = (px[o + ri].toInt() and 0xFF) / 255f
                    out[n + p] = (px[o + 1].toInt() and 0xFF) / 255f
                    out[2 * n + p] = (px[o + bi].toInt() and 0xFF) / 255f
                }
            }
        }
        return l
    }
}
