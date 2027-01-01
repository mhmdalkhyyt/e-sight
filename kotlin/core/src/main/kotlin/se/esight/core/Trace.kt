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
 *   "tg":[[det,id,bearing_deg,width_deg,led,level],...]  shown targets, nearest to straight ahead first;
 *                                            det -1 = coasting track (no box this frame); level 0 dim, 1 bright
 *   "trk":[[id,det,state,d_h,d_f,d,ttc,x,corr,level,reason],...]  every track (calm-led-rules): state
 *                                            tent|conf|coast; distance from box height, from the feet, used
 *                                            (m); time to contact (s); sideways offset (m, - = left); in the
 *                                            corridor 0/1; level -1 hidden, 0 dim, 1 bright; reason
 *   "spd":[m_s,assumed,warn_dist_m]          speed used, 1 = assumed (no GPS), warning distance
 *
 * Level and shown changes are separate lines, see [eventLines]:
 *   {"t":"ev","ms":..,"clip":..,"fi":..,"pts":..,"id":7,"what":"level","from":0,"to":1,"why":"warn:dist",...}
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
                .append(f1(t.widthDeg)).append(',').append(d.estimatedLeds[i]).append(',').append(maxOf(0, t.level.wire)).append(']')
        }
        sb.append("],\"trk\":[")
        d.tracks.forEachIndexed { i, k ->
            if (i > 0) sb.append(',')
            sb.append('[').append(k.id).append(',').append(k.det).append(",\"").append(k.state.code).append("\",")
                .append(num(k.distHeightM)).append(',').append(num(k.distFeetM)).append(',').append(num(k.distM)).append(',')
                .append(num(k.ttcS)).append(',').append(num(k.lateralM)).append(',').append(if (k.inCorridor) 1 else 0).append(',')
                .append(k.level.wire).append(",\"").append(esc(k.reason)).append("\"]")
        }
        sb.append("],\"spd\":[").append(num(d.speedMps)).append(',').append(if (d.speedAssumed) 1 else 0).append(',').append(num(d.warnDistM))
        return sb.append(']').toString()
    }

    /**
     * The "ev" lines for a frame's level and shown changes. [prefix] holds the frame's position
     * fields without braces, e.g. `"ms":10,"clip":1,"fi":5,"pts":166`.
     */
    fun eventLines(d: Decision, prefix: String): List<String> = d.events.map { "{\"t\":\"ev\",$prefix,$it}" }

    /** A number with 1 decimal, or null when unknown. */
    fun num(v: Float): String = if (v.isNaN() || v.isInfinite()) "null" else f1(v)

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
