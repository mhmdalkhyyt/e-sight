package se.esight.core

import java.util.Locale

/**
 * One frame's result as a JSON line, written the same way by the phone (video mode) and the
 * PC simulator, so the two can be compared with kotlin/tools/compare_runs.py.
 *
 * Boxes are in 0..1 picture coordinates so different video resolutions still line up.
 */
object FrameRecord {
    fun json(clip: String, frame: Int, ptsMs: Long, content: Content, d: Decision, inferMs: Float): String {
        val sb = StringBuilder(256)
        sb.append("{\"clip\":\"").append(clip.replace("\\", "/").replace("\"", "'")).append('"')
        sb.append(",\"frame\":").append(frame).append(",\"pts_ms\":").append(ptsMs)
        sb.append(",\"infer_ms\":").append(f(inferMs, 1))
        sb.append(",\"boxes\":[")
        d.boxes.forEachIndexed { i, b ->
            val n = content.normalize(b)
            if (i > 0) sb.append(',')
            sb.append('[').append(f(n.x1, 4)).append(',').append(f(n.y1, 4)).append(',')
                .append(f(n.x2, 4)).append(',').append(f(n.y2, 4)).append(',').append(f(n.conf, 3)).append(']')
        }
        sb.append("],\"bearings\":[").append(d.targets.joinToString(",") { f(it.bearingDeg, 1) })
        sb.append("],\"leds\":[").append(d.estimatedLeds.joinToString(",")).append("]}")
        return sb.toString()
    }

    private fun f(v: Float, digits: Int) = String.format(Locale.US, "%.${digits}f", v)
}
