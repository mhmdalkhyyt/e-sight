package se.esight.core

/**
 * Turns a YOLO11 output of shape [1, 84, N] into person boxes, with NMS.
 *
 * Works for both model files: the phone's LiteRT model gives box coordinates in 0..1, the
 * PC's ONNX model gives them in input pixels; both come out in input pixels.
 */
object YoloDecoder {
    /** Row of the "person" class score (4 box rows, then 80 COCO classes; person is class 0). */
    private const val PERSON_ROW = 4

    /**
     * [out] holds the model output, channel-major (`out[c * numAnchors + i]`), [size] is the input side.
     */
    fun decode(out: FloatArray, numAnchors: Int, size: Int, conf: Float, iou: Float, maxDet: Int): List<Box> {
        val n = numAnchors
        val cand = ArrayList<Box>()
        val personRow = PERSON_ROW * n
        var normalized = true
        for (i in 0 until n) {
            val s = out[personRow + i]
            if (s < conf) continue
            val cx = out[i]; val cy = out[n + i]; val w = out[2 * n + i]; val h = out[3 * n + i]
            if (cx > 2f || cy > 2f) normalized = false
            cand.add(Box(cx - w / 2, cy - h / 2, cx + w / 2, cy + h / 2, s))
        }
        val k = if (normalized) size.toFloat() else 1f
        val scaled = if (k == 1f) cand else cand.map { Box(it.x1 * k, it.y1 * k, it.x2 * k, it.y2 * k, it.conf) }
        return nms(scaled.sortedByDescending { it.conf }, iou, maxDet)
    }

    /**
     * Every person box scoring at least [floor], before NMS, in input pixels. The brain applies
     * NMS and the thresholds, so it can also log near misses.
     */
    fun candidates(out: FloatArray, numAnchors: Int, size: Int, floor: Float): List<Box> {
        val n = numAnchors
        val cand = ArrayList<Box>()
        val personRow = PERSON_ROW * n
        var normalized = true
        for (i in 0 until n) {
            val s = out[personRow + i]
            if (s < floor) continue
            val cx = out[i]; val cy = out[n + i]; val w = out[2 * n + i]; val h = out[3 * n + i]
            if (cx > 2f || cy > 2f) normalized = false
            cand.add(Box(cx - w / 2, cy - h / 2, cx + w / 2, cy + h / 2, s))
        }
        val k = if (normalized) size.toFloat() else 1f
        return if (k == 1f) cand else cand.map { Box(it.x1 * k, it.y1 * k, it.x2 * k, it.y2 * k, it.conf) }
    }

    fun nms(sorted: List<Box>, iouThr: Float, maxDet: Int): List<Box> {
        val keep = ArrayList<Box>()
        for (b in sorted) {
            if (keep.size >= maxDet) break
            if (keep.none { iou(it, b) > iouThr }) keep.add(b)
        }
        return keep
    }

    fun iou(a: Box, b: Box): Float {
        val ix = maxOf(0f, minOf(a.x2, b.x2) - maxOf(a.x1, b.x1))
        val iy = maxOf(0f, minOf(a.y2, b.y2) - maxOf(a.y1, b.y1))
        val inter = ix * iy
        val union = (a.x2 - a.x1) * (a.y2 - a.y1) + (b.x2 - b.x1) * (b.y2 - b.y1) - inter
        return if (union <= 0f) 0f else inter / union
    }
}
