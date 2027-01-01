package se.esight.core

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * A person the LEDs should show.
 *
 * [bearingDeg]: 0 = straight ahead, negative = left. [centerX]: box centre across the picture, 0..1.
 * [det]: index of the box in [Decision.detections].
 */
data class Target(
    val trackId: Int,
    val bearingDeg: Float,
    val widthDeg: Float,
    val conf: Float,
    val centerX: Float,
    val box: Box,
    val det: Int = -1,
    /** How strongly to show it (calm-led-rules): SEEN = dim, WARN = bright. */
    val level: Level = Level.WARN,
) {
    /** The detection-link wire form (0.1 degree bearing, 0.5 degree width, 0..255 confidence, level). */
    fun toWire() = WireTarget(trackId, (bearingDeg * 10).roundToInt(), (widthDeg * 2).roundToInt(), (conf * 255).roundToInt(), maxOf(0, level.wire))
}

/** Why a box was or wasn't shown. */
object Fate {
    const val SHOWN = "shown"
    /** Score below detect.conf but above log.floor: a near miss. */
    const val LOW = "low"
    /** Over detect.max_det people in the frame. */
    const val MAX_DET = "max_det"
    /** Hidden by the calm rules: far, leaving, tentative, rank, merged:<id> (see Calm.kt). */
    fun policy(reason: String) = "policy:$reason"
}

/** One box after NMS, with its fate. */
data class Detection(val box: Box, val fate: String)

/** What the brain decided for one frame, with the reasons. */
class Decision(
    /** Every box after NMS down to log.floor (near misses capped at log.max_near_misses), best first. */
    val detections: List<Detection>,
    /** People to show, nearest to straight ahead first. */
    val targets: List<Target>,
    /** The uncalibrated LED estimate for each target (the Pi maps bearings with its own calibration). */
    val estimatedLeds: List<Int>,
    /** Per-track estimates and reasons for the trace ("trk"); empty in policy.mode=all before tracking. */
    val tracks: List<TrackDiag> = emptyList(),
    /** Level and shown changes this frame, trace "ev" fields. */
    val events: List<String> = emptyList(),
    /** More bright targets than fit: the overflow flag on the wire. */
    val overflow: Boolean = false,
    /** Speed used for the warning distance (m/s), whether it was assumed, and the warning distance (m). */
    val speedMps: Float = Float.NaN,
    val speedAssumed: Boolean = true,
    val warnDistM: Float = Float.NaN,
) {
    /** Boxes at or above detect.conf (within max_det), what the phone drew before the policy existed. */
    val boxes: List<Box> get() = detections.filter { it.fate == Fate.SHOWN || it.fate.startsWith("policy:") }.map { it.box }
    val wire: List<WireTarget> get() = targets.map { it.toWire() }
}

/**
 * The shared decision code: model output -> people -> tracks -> calm rules -> what to send and show.
 * Used unchanged by the phone app and the PC runner. Keeps track state between frames: call
 * [reset] when a new clip starts or the camera restarts.
 */
class Brain(val settings: Settings = Settings.DEFAULT) {
    private val tracker = Tracker(settings)
    private val calm = CalmPolicy(settings)

    /** Forget all tracks (new clip, camera restart, settings change). */
    fun reset() = tracker.reset()

    /** Decide from a raw [1, 84, N] model output (channel-major), [content] in input pixels. */
    fun decide(output: FloatArray, numAnchors: Int, content: Content, frameTimeMs: Long, speedMps: Float? = null): Decision =
        decide(YoloDecoder.candidates(output, numAnchors, settings.modelSize, settings.logFloor), content, frameTimeMs, speedMps)

    /**
     * Decide from candidate boxes (any order, any coordinate system matching [content]).
     * Replaying a trace passes its logged boxes here with content (0, 0, 1, 1).
     * [speedMps]: the car's GPS speed, or null when unknown (the PC runner).
     * [aspect]: picture width / height; defaults to the content's. A replay with content (0, 0, 1, 1)
     * must pass the clip's, or the distances come out wrong.
     */
    fun decide(candidates: List<Box>, content: Content, frameTimeMs: Long, speedMps: Float? = null, aspect: Float? = null): Decision {
        val s = settings
        val survivors = YoloDecoder.nms(candidates.sortedByDescending { it.conf }, s.iou, Int.MAX_VALUE)
        val fates = ArrayList<Detection>(survivors.size)
        var shown = 0
        var low = 0
        for (b in survivors) {
            val fate = when {
                b.conf < s.conf -> if (low++ < s.maxNearMisses) Fate.LOW else continue
                shown >= s.maxDet -> Fate.MAX_DET
                else -> { shown++; Fate.SHOWN }
            }
            fates += Detection(b, fate)
        }
        val high = ArrayList<Pair<Int, Box>>(); val lowBoxes = ArrayList<Pair<Int, Box>>()
        fates.forEachIndexed { i, d ->
            when (d.fate) { Fate.SHOWN -> high += i to content.normalize(d.box); Fate.LOW -> lowBoxes += i to content.normalize(d.box) }
        }
        val tracks = tracker.update(high, lowBoxes, frameTimeMs)
        val pictureAspect = aspect ?: if (content.h > 0f) content.w / content.h else 1f
        val r = calm.decide(tracks, frameTimeMs, pictureAspect, speedMps)

        if (s.policyMode == "all") {
            // The old behaviour, for before/after runs: every shown box, bright, ids from the tracker.
            val idByDet = tracks.filter { it.det >= 0 }.associate { it.det to it.id }
            val all = targets(fates, content).map { it.copy(trackId = idByDet[it.det] ?: it.trackId) }
            return Decision(fates, all, all.map { estimateLed(it.centerX, s.ledCount) }, r.diag, r.events, false, r.speedMps, r.speedAssumed, r.warnDistM)
        }

        // Fates of boxes the calm rules left out.
        for (t in tracks) {
            val why = r.hidden[t.id] ?: continue
            if (t.det >= 0 && fates[t.det].fate == Fate.SHOWN) fates[t.det] = Detection(fates[t.det].box, Fate.policy(why))
        }
        val fov = s.hfovDeg
        val keep = r.shown.map { m ->
            val cx = (m.bearingDeg / fov) + 0.5f
            val inputBox = Box(m.box.x1 * content.w + content.x0, m.box.y1 * content.h + content.y0,
                m.box.x2 * content.w + content.x0, m.box.y2 * content.h + content.y0, m.box.conf)
            Target(m.track.id, m.bearingDeg, m.widthDeg, m.conf, cx, inputBox, m.track.det, m.level)
        }
        return Decision(fates, keep, keep.map { estimateLed(it.centerX, s.ledCount) }, r.diag, r.events, r.overflow, r.speedMps, r.speedAssumed, r.warnDistM)
    }

    /** Shown boxes to targets: nearest to straight ahead first, bearing from the box centre across camera.hfov_deg. */
    private fun targets(dets: List<Detection>, content: Content): List<Target> {
        val fov = settings.hfovDeg
        return dets.indices.filter { dets[it].fate == Fate.SHOWN }
            .sortedBy { abs(dets[it].box.cx - content.x0 - content.w / 2) }
            .mapIndexed { i, k ->
                val b = dets[k].box
                val cx = (b.cx - content.x0) / content.w
                Target(i + 1, (cx - 0.5f) * fov, b.width / content.w * fov, b.conf, cx, b, k)
            }
    }

    companion object {
        /**
         * Uncalibrated LED for a box centre across the picture (0..1): the same rule as the old
         * Pi code, `int(centre_x / width * (count - 1))`. Only for on-screen estimates.
         */
        fun estimateLed(centerX: Float, count: Int): Int = (centerX.coerceIn(0f, 1f) * (count - 1)).toInt()
    }
}
