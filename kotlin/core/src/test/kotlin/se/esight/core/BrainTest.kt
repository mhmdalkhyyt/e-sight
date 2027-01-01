package se.esight.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BrainTest {
    private val s = Settings.DEFAULT

    @Test
    fun defaultsMatchThePhoneApp() {
        // The phone app v0.5 shipped with these values; the shared file must keep them until changed on purpose.
        assertEquals(640, s.modelSize)
        assertEquals(0.30f, s.conf, 1e-6f)
        assertEquals(0.45f, s.iou, 1e-6f)
        assertEquals(50, s.maxDet)
        assertEquals(70f, s.hfovDeg, 1e-6f)
        assertEquals(60, s.ledCount)
        assertEquals(300, s.ttlMs)
    }

    @Test
    fun overrideRefusesUnknownKeys() {
        assertEquals(320, s.overriding(mapOf("model.size" to "320")).modelSize)
        val e = runCatching { s.overriding(mapOf("detect.confidence" to "0.5")) }.exceptionOrNull()
        assertTrue(e is IllegalArgumentException)
    }

    @Test
    fun letterboxOf16by9() {
        val lb = Letterbox(1920, 1080, 640)
        assertEquals(640, lb.contentW); assertEquals(360, lb.contentH)
        assertEquals(0, lb.padX); assertEquals(140, lb.padY)
        assertEquals(-1, lb.srcY(139)); assertEquals(1, lb.srcY(140)) // (0 + 0.5) / (1/3) = 1.5 -> 1
        assertEquals(-1, lb.srcY(500))
        assertEquals(1918, lb.srcX(639) - 0) // (639.5 * 3).toInt() = 1918
    }

    /** Builds a fake [1, 84, n] output with the given boxes (cx, cy, w, h, person score). */
    private fun output(vararg a: FloatArray): Pair<FloatArray, Int> {
        val n = a.size
        val out = FloatArray(84 * n)
        a.forEachIndexed { i, v ->
            out[i] = v[0]; out[n + i] = v[1]; out[2 * n + i] = v[2]; out[3 * n + i] = v[3]; out[4 * n + i] = v[4]
        }
        return out to n
    }

    @Test
    fun decodesPixelAndNormalisedOutputsTheSame() {
        val (px, n) = output(floatArrayOf(320f, 320f, 64f, 128f, 0.9f), floatArrayOf(322f, 318f, 60f, 130f, 0.8f), floatArrayOf(100f, 300f, 20f, 40f, 0.2f))
        val (nm, _) = output(floatArrayOf(0.5f, 0.5f, 0.1f, 0.2f, 0.9f), floatArrayOf(322f / 640, 318f / 640, 60f / 640, 130f / 640, 0.8f), floatArrayOf(100f / 640, 300f / 640, 20f / 640, 40f / 640, 0.2f))
        val a = YoloDecoder.decode(px, n, 640, 0.3f, 0.45f, 50)
        val b = YoloDecoder.decode(nm, n, 640, 0.3f, 0.45f, 50)
        // The brain path (candidates -> NMS -> thresholds) keeps the same boxes as the old decode.
        val content = Content(0f, 0f, 640f, 640f)
        assertEquals(a, Brain(s).decide(px, n, content, 0).boxes)
        assertEquals(a, Brain(s).decide(nm, n, content, 0).boxes)
        assertEquals(1, a.size) // overlap merged, low score dropped
        assertEquals(a.size, b.size)
        assertEquals(a[0].x1, b[0].x1, 1e-3f); assertEquals(a[0].y2, b[0].y2, 1e-3f)
    }

    @Test
    fun bearingsLedsAndWireLikeThePhoneApp() {
        val content = Letterbox(1920, 1080, 640).content
        // Left person at 25% across, right person at 60% across.
        val left = Box(150f, 200f, 170f, 260f, 0.7f)
        val right = Box(374f, 200f, 394f, 260f, 0.5f)
        val d = Brain(s).decide(listOf(left, right), content, 0)
        assertEquals(listOf(right, left), d.targets.map { it.box }) // nearest to straight ahead first
        assertEquals(7f, d.targets[0].bearingDeg, 1e-3f) // (0.6 - 0.5) * 70
        assertEquals(-17.5f, d.targets[1].bearingDeg, 1e-3f)
        assertEquals(listOf(35, 14), d.estimatedLeds) // int(0.6 * 59), int(0.25 * 59)
        val w = d.wire
        assertEquals(WireTarget(1, 70, 4, 128), w[0]) // width 20/640*70 = 2.19 deg -> 4 half-degrees
        assertEquals(2, w[1].trackId)
    }

    @Test
    fun nearMissesAreLoggedWithTheirFate() {
        val content = Content(0f, 0f, 1f, 1f)
        val boxes = listOf(Box(0.1f, 0.1f, 0.2f, 0.4f, 0.8f), Box(0.11f, 0.1f, 0.21f, 0.4f, 0.7f), Box(0.6f, 0.1f, 0.65f, 0.3f, 0.2f))
        val d = Brain(s).decide(boxes, content, 0)
        assertEquals(listOf(Fate.SHOWN, Fate.LOW), d.detections.map { it.fate }) // overlap merged, 0.2 is a near miss
        val few = Brain(s.overriding(mapOf("detect.max_det" to "1"))).decide(listOf(boxes[0], Box(0.5f, 0.1f, 0.6f, 0.4f, 0.6f)), content, 0)
        assertEquals(listOf(Fate.SHOWN, Fate.MAX_DET), few.detections.map { it.fate })
        val line = Trace.decisionFields(d, content)
        assertEquals("\"det\":[[0.100,0.100,0.200,0.400,0.800,\"shown\"],[0.600,0.100,0.650,0.300,0.200,\"low\"]],\"led\":[8],\"tg\":[[0,1,-24.5,7.0,8]]", line)
    }

    @Test
    fun policyHookSeesTargets() {
        val onlyFirst = ScenePolicy { t, _ -> t.drop(1).associate { it.trackId to "test" } }
        val content = Letterbox(640, 640, 640).content
        val d = Brain(s, onlyFirst).decide(listOf(Box(0f, 0f, 10f, 10f, 0.9f), Box(300f, 0f, 340f, 10f, 0.9f)), content, 0)
        assertEquals(1, d.targets.size)
        assertEquals(2, d.boxes.size)
        assertEquals(listOf(Fate.SHOWN, "policy:test").sorted(), d.detections.map { it.fate }.sorted())
    }
}
