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
) {
    /** The detection-link wire form (0.1 degree bearing, 0.5 degree width, 0..255 confidence). */
    fun toWire() = WireTarget(trackId, (bearingDeg * 10).roundToInt(), (widthDeg * 2).roundToInt(), (conf * 255).roundToInt())
}

/**
 * The place for the calm LED rules (distance, urgency, tracking, how many people to show).
 * It sees every frame's targets in order with the frame time and returns, for each target it
 * hides, a short reason (track id -> reason). The reason goes into the trace as
 * "policy:<reason>", so every hidden person can be explained afterwards.
 * Today's behaviour is [ShowAll]. Rules written here run unchanged on the phone and the PC.
 */
fun interface ScenePolicy {
    fun hide(targets: List<Target>, frameTimeMs: Long): Map<Int, String>

    companion object {
        /** Show every detected person (phone app v0.5 to v0.7 and the Pi today). */
        val ShowAll = ScenePolicy { _, _ -> emptyMap() }
    }
}

/** Why a box was or wasn't shown. */
object Fate {
    const val SHOWN = "shown"
    /** Score below detect.conf but above log.floor: a near miss. */
    const val LOW = "low"
    /** Over detect.max_det people in the frame. */
    const val MAX_DET = "max_det"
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
) {
    /** Boxes at or above detect.conf (within max_det), what the phone drew before the policy existed. */
    val boxes: List<Box> get() = detections.filter { it.fate == Fate.SHOWN || it.fate.startsWith("policy:") }.map { it.box }
    val wire: List<WireTarget> get() = targets.map { it.toWire() }
}

/**
 * The shared decision code: model output -> people -> bearings -> what to send and show.
 * Used unchanged by the phone app and the PC runner.
 */
class Brain(val settings: Settings = Settings.DEFAULT, val policy: ScenePolicy = ScenePolicy.ShowAll) {

    /** Decide from a raw [1, 84, N] model output (channel-major), [content] in input pixels. */
    fun decide(output: FloatArray, numAnchors: Int, content: Content, frameTimeMs: Long): Decision =
        decide(YoloDecoder.candidates(output, numAnchors, settings.modelSize, settings.logFloor), content, frameTimeMs)

    /**
     * Decide from candidate boxes (any order, any coordinate system matching [content]).
     * Replaying a trace passes its logged boxes here with content (0, 0, 1, 1).
     */
    fun decide(candidates: List<Box>, content: Content, frameTimeMs: Long): Decision {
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
        val all = targets(fates, content)
        val hidden = if (all.isEmpty()) emptyMap() else policy.hide(all, frameTimeMs)
        val keep = ArrayList<Target>(all.size)
        for (t in all) {
            val why = hidden[t.trackId]
            if (why == null) keep += t else fates[t.det] = Detection(t.box, Fate.policy(why))
        }
        return Decision(fates, keep, keep.map { estimateLed(it.centerX, s.ledCount) })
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
