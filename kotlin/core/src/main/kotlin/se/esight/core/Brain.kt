package se.esight.core

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * A person the LEDs should show, after all decisions.
 *
 * [bearingDeg]: 0 = straight ahead, negative = left. [centerX]: box centre across the picture, 0..1.
 */
data class Target(
    val trackId: Int,
    val bearingDeg: Float,
    val widthDeg: Float,
    val conf: Float,
    val centerX: Float,
    val box: Box,
) {
    /** The detection-link wire form (0.1 degree bearing, 0.5 degree width, 0..255 confidence). */
    fun toWire() = WireTarget(trackId, (bearingDeg * 10).roundToInt(), (widthDeg * 2).roundToInt(), (conf * 255).roundToInt())
}

/**
 * The place for the calm LED rules (distance, urgency, tracking, how many people to show).
 * It sees every frame's targets in order with the frame time, and returns the ones to show.
 * Today's behaviour is [ShowAll]; new rules are written once here and run on the phone and the PC.
 */
fun interface ScenePolicy {
    fun apply(targets: List<Target>, frameTimeMs: Long): List<Target>

    companion object {
        /** Show every detected person (the behaviour of the phone app v0.5 and the Pi today). */
        val ShowAll = ScenePolicy { targets, _ -> targets }
    }
}

/** What the brain decided for one frame. */
class Decision(
    /** Every person box the model found (input pixels), before the policy. */
    val boxes: List<Box>,
    /** People to show, nearest to straight ahead first. */
    val targets: List<Target>,
    /** The uncalibrated LED estimate for each target (the Pi maps bearings with its own calibration). */
    val estimatedLeds: List<Int>,
) {
    val wire: List<WireTarget> get() = targets.map { it.toWire() }
}

/**
 * The shared decision code: model output -> people -> bearings -> what to send and show.
 * Used unchanged by the phone app and the PC simulator.
 */
class Brain(val settings: Settings = Settings.DEFAULT, val policy: ScenePolicy = ScenePolicy.ShowAll) {

    /** Decode a raw [1, 84, N] model output and decide. */
    fun decide(output: FloatArray, numAnchors: Int, content: Content, frameTimeMs: Long): Decision =
        decide(YoloDecoder.decode(output, numAnchors, settings.modelSize, settings.conf, settings.iou, settings.maxDet), content, frameTimeMs)

    /** Decide from person boxes already decoded (input pixels). */
    fun decide(boxes: List<Box>, content: Content, frameTimeMs: Long): Decision {
        val targets = policy.apply(targets(boxes, content), frameTimeMs)
        return Decision(boxes, targets, targets.map { estimateLed(it.centerX, settings.ledCount) })
    }

    /** Boxes to targets: nearest to straight ahead first, bearing from the box centre across [Settings.hfovDeg]. */
    fun targets(boxes: List<Box>, content: Content): List<Target> {
        val fov = settings.hfovDeg
        return boxes.sortedBy { abs(it.cx - content.x0 - content.w / 2) }
            .mapIndexed { i, b ->
                val cx = (b.cx - content.x0) / content.w
                Target(i + 1, (cx - 0.5f) * fov, b.width / content.w * fov, b.conf, cx, b)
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
