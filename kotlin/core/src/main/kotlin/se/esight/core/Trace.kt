package se.esight.core

import java.util.Locale

/**
 * "esight-trace v1": one JSON object per line, written by the phone app (trace_<stamp>.jsonl in
 * its logs folder) and by the PC runner, and replayed on the PC (kotlin/sim, --replay).
 *
 * Lines: {"t":"run",...} once, {"t":"clip",...} per clip, {"t":"f",...} per processed frame,
 * {"t":"mark",...} for the phone's "Something's wrong here" button. Box coordinates are 0..1 of
 * the picture (letterbox removed), 3 decimals. This object writes the decision part of a frame
 * line, so both sides log decisions identically:
 *
 *   "det":[[x1,y1,x2,y2,score,"fate"],...]   every box after NMS down to log.floor, best first;
 *                                            fate is shown, low, max_det or policy:<reason>
 *   "led":[...]                              LED estimate of each shown target
 *   "tg":[[det,id,bearing_deg,width_deg,led],...]  shown targets, nearest to straight ahead first
 */
object Trace {
    const val VERSION = 1

    /** The decision fields of a frame line, without braces: `"det":[...],"led":[...],"tg":[...]`. */
    fun decisionFields(d: Decision, content: Content): String {
        val sb = StringBuilder(64 + 48 * d.detections.size)
        sb.append("\"det\":[")
        d.detections.forEachIndexed { i, det ->
            val n = content.normalize(det.box)
            if (i > 0) sb.append(',')
            sb.append('[').append(f3(n.x1)).append(',').append(f3(n.y1)).append(',').append(f3(n.x2)).append(',')
                .append(f3(n.y2)).append(',').append(f3(n.conf)).append(",\"").append(det.fate).append("\"]")
        }
        sb.append("],\"led\":[").append(d.estimatedLeds.joinToString(","))
        sb.append("],\"tg\":[")
        d.targets.forEachIndexed { i, t ->
            if (i > 0) sb.append(',')
            sb.append('[').append(t.det).append(',').append(t.trackId).append(',').append(f1(t.bearingDeg)).append(',')
                .append(f1(t.widthDeg)).append(',').append(d.estimatedLeds[i]).append(']')
        }
        return sb.append(']').toString()
    }

    /** Settings as trace "run" fields: conf, iou, floor, hfov, leds, imgsz and the full key list. */
    fun settingsFields(s: Settings): String =
        "\"imgsz\":${s.modelSize},\"conf\":${s.conf},\"iou\":${s.iou},\"floor\":${s.logFloor},\"hfov\":${s.hfovDeg},\"leds\":${s.ledCount}," +
            "\"settings\":{" + s.keys().joinToString(",") { "\"${esc(it)}\":\"${esc(s.get(it) ?: "")}\"" } + "}"

    fun esc(s: String): String {
        val sb = StringBuilder(s.length + 8)
        for (c in s) when {
            c == '"' -> sb.append("\\\"")
            c == '\\' -> sb.append("\\\\")
            c < ' ' -> sb.append(String.format(Locale.US, "\\u%04x", c.code))
            else -> sb.append(c)
        }
        return sb.toString()
    }

    fun f3(v: Float): String = String.format(Locale.US, "%.3f", v)
    fun f1(v: Float): String = String.format(Locale.US, "%.1f", v)
}
