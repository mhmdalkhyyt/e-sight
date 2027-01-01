package se.esight.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.tan

/** Scenarios of openspec/changes/calm-led-rules/specs/scene-policy/spec.md. Picture 16:9, boxes in 0..1. */
class CalmTest {
    private val s = Settings.DEFAULT
    private val unit = Content(0f, 0f, 1f, 1f)
    private val aspect = 16f / 9f
    private val content = Content(0f, 0f, 1600f, 900f) // same aspect, input pixels
    private val fx = 0.5f / tan(Math.toRadians(35.0)).toFloat()
    private val fy = fx * aspect

    /** Box (pixels of [content]) for a person [heightM] tall standing [distM] ahead and [latM] to the side, feet on a flat road. */
    private fun person(distM: Float, latM: Float = 0f, heightM: Float = 1.7f, conf: Float = 0.8f): Box {
        val y2 = 0.5f + fy * (s.cameraHeightM / distM)
        val h = fy * heightM / distM
        val cx = 0.5f + fx * latM / distM
        val w = h * 0.4f / aspect
        return Box((cx - w / 2) * 1600, (y2 - h) * 900, (cx + w / 2) * 1600, y2 * 900, conf)
    }

    private fun run(brain: Brain, frames: Int, startMs: Long = 0, speed: Float? = null, boxes: (Int) -> List<Box>): Decision {
        var d: Decision? = null
        for (i in 0 until frames) d = brain.decide(boxes(i), content, startMs + i * 33L, speed)
        return d!!
    }

    @Test fun childWithVisibleFeet() {
        val est = Estimator(s)
        val b = person(15f, heightM = 1.1f)
        val n = content.normalize(b)
        val d = est.distance(n, aspect)
        assertEquals(15f, d.used, 15f * 0.25f)
        assertTrue("height cue alone reads far: ${d.height}", d.height > 20f)
    }

    @Test fun feetNotVisible() {
        val d = Estimator(s).distance(Box(0.45f, 0.3f, 0.55f, 0.995f, 0.9f), aspect)
        assertTrue(d.feetCut)
        assertTrue(d.used < s.nearM)
    }

    @Test fun feetAboveHorizonUseHeightOnly() {
        val d = Estimator(s).distance(Box(0.45f, 0.2f, 0.55f, 0.45f, 0.9f), aspect)
        assertTrue(d.feet.isNaN())
        assertEquals(d.height, d.used, 1e-4f)
    }

    @Test fun warningDistanceCitySpeed() {
        assertEquals(35f, Estimator(s).warnDistance(50f / 3.6f), 0.5f)
    }

    @Test fun noGpsAssumesDefault() {
        val d = run(Brain(s), 3) { listOf(person(20f)) }
        assertTrue(d.speedAssumed)
        assertEquals(50f / 3.6f, d.speedMps, 0.01f)
    }

    @Test fun singleFrameIsNotShown() {
        val d = Brain(s).decide(listOf(person(20f)), content, 0)
        assertEquals(0, d.targets.size)
        assertEquals("policy:tentative", d.detections[0].fate)
    }

    @Test fun detectorMissesOneFrame() {
        val brain = Brain(s)
        val ids = ArrayList<Int>()
        for (i in 0 until 10) {
            val boxes = if (i == 5) emptyList() else listOf(person(20f - i * 0.2f))
            val d = brain.decide(boxes, content, i * 33L)
            if (i >= 1) { assertEquals("frame $i", 1, d.targets.size); ids += d.targets[0].trackId }
        }
        assertEquals(1, ids.toSet().size)
    }

    /** The phone caps detection at 20 per second (PR 22): 50 ms frames, two misses in a row. */
    @Test fun twentyFpsWithGaps() {
        val brain = Brain(s)
        val ids = HashSet<Int>()
        var d: Decision? = null
        for (i in 0 until 20) {
            val boxes = if (i == 8 || i == 9) emptyList() else listOf(person(25f - i * 0.5f))
            d = brain.decide(boxes, content, i * 50L, 50f / 3.6f)
            if (i >= 1) { assertEquals("frame $i", 1, d.targets.size); ids += d.targets[0].trackId }
        }
        assertEquals(1, ids.size)
        assertTrue("ttc known at 20 fps", !d!!.tracks.single().ttcS.isNaN())
    }

    @Test fun personGoneForGood() {
        val brain = Brain(s)
        run(brain, 5) { listOf(person(20f)) }
        val d = run(brain, 20, startMs = 200) { emptyList() } // 660 ms without a box
        assertEquals(0, d.targets.size)
    }

    @Test fun personSteppingOutAheadIsBright() {
        val d = run(Brain(s), 4, speed = 50f / 3.6f) { listOf(person(25f)) }
        assertEquals(1, d.targets.size)
        assertEquals(Level.WARN, d.targets[0].level)
    }

    @Test fun farBystanderHidden() {
        val d = run(Brain(s), 4, speed = 50f / 3.6f) { listOf(person(90f, latM = 5f)) }
        assertEquals(0, d.targets.size)
        assertTrue(d.detections[0].fate, d.detections[0].fate == "policy:far")
    }

    @Test fun walkingAlongPavementNotInCorridor() {
        val d = run(Brain(s), 10, speed = 30f / 3.6f) { listOf(person(50f, latM = 4f)) }
        val k = d.tracks.single()
        assertTrue(!k.inCorridor)
        assertTrue(k.level != Level.WARN)
    }

    @Test fun walkingTowardRoadEntersCorridorEarly() {
        // 3.5 m to the side at 15 m, walking toward the car's path at 1.5 m/s
        val d = run(Brain(s), 12, speed = 0f) { i -> listOf(person(15f, latM = 3.5f - 1.5f * i * 0.033f)) }
        val k = d.tracks.single()
        assertTrue("lateral ${k.lateralM}", abs(k.lateralM) > s.corridorHalfWidthM)
        assertTrue(k.inCorridor)
    }

    @Test fun wobbleAroundThresholdStaysBright() {
        val brain = Brain(s)
        var changes = 0; var last: Level? = null
        for (i in 0 until 60) {
            val d = brain.decide(listOf(person(if (i % 2 == 0) 34f else 36f)), content, i * 33L, 50f / 3.6f)
            val lv = d.targets.firstOrNull()?.level
            if (i > 2 && lv != last) changes++
            last = lv
        }
        assertEquals(0, changes)
        assertEquals(Level.WARN, last)
    }

    @Test fun crowdMergesIntoOneMark() {
        val crowd = (0 until 8).map { person(30f, latM = 6f + it * 0.5f) }
        val d = run(Brain(s), 4) { crowd }
        assertEquals(1, d.targets.size)
        assertTrue(d.targets[0].widthDeg > 3f)
        assertEquals(7, d.detections.count { it.fate.startsWith("policy:merged:") })
    }

    @Test fun atMostThreeBrightNeverDropped() {
        val people = listOf(person(20f), person(40f, latM = -12f), person(40f, latM = 12f), person(30f, latM = -25f), person(30f, latM = 25f))
        val d = run(Brain(s), 4, speed = 50f / 3.6f) { people }
        assertEquals(3, d.targets.size)
        assertTrue(d.targets.any { it.level == Level.WARN && abs(it.bearingDeg) < 2f })
        assertEquals(2, d.detections.count { it.fate == "policy:rank" })
    }

    @Test fun traceExplainsEveryTrack() {
        val brain = Brain(s)
        val d = run(brain, 3) { listOf(person(20f), person(90f, latM = 8f)) }
        val line = "{" + Trace.decisionFields(d, content) + "}"
        assertTrue(line, line.contains("\"trk\":[["))
        assertTrue(line, line.contains("\"far\""))
        val ev = Trace.eventLines(run(Brain(s), 2) { listOf(person(20f)) }, "\"fi\":1")
        assertTrue(ev.joinToString(), ev.any { it.contains("\"what\":\"level\"") } && ev.any { it.contains("\"what\":\"shown\"") })
    }

    @Test fun replayGivesSameDecisions() {
        val a = Brain(s); val b = Brain(s)
        for (i in 0 until 30) {
            val px = listOf(person(30f - i * 0.5f, latM = 3f - i * 0.05f), person(60f, latM = -6f))
            val da = a.decide(px, content, i * 33L)
            val db = b.decide(px.map { content.normalize(it) }, unit, i * 33L, aspect = aspect)
            assertEquals(da.targets.map { it.trackId to it.level }, db.targets.map { it.trackId to it.level })
            assertEquals(da.tracks.map { it.reason }, db.tracks.map { it.reason })
        }
    }

    @Test fun wireV2CarriesLevels() {
        val d = run(Brain(s), 3, speed = 50f / 3.6f) { listOf(person(20f), person(60f, latM = -8f)) }
        val bytes = Protocol.encodeScene(1, 300, 0, d.wire, 2)
        assertEquals(6 + 6 * d.targets.size, bytes.size)
        assertEquals(setOf(0, 1), d.wire.map { it.level }.toSet())
        assertEquals(1, Protocol.echoSeq(bytes.copyOf(6)))
    }

    /** Same boxes as the phone app's TraceFormatTest, which can't run without Android here. */
    @Test fun phoneTraceFormatScenario() {
        val brain = Brain(s.overriding(mapOf("track.confirm" to "1")))
        val content = Content(0f, 140f, 640f, 360f)
        val d = brain.decide(listOf(Box(288f, 200f, 352f, 400f, 0.80f), Box(20f, 300f, 26f, 308f, 0.40f), Box(500f, 200f, 560f, 400f, 0.20f)), content, 1000L)
        assertEquals(listOf("shown", "policy:far", "low"), d.detections.map { it.fate })
        assertEquals(1, d.targets.size)
        assertEquals(0, d.targets[0].det)
        assertEquals(29, d.estimatedLeds[0])
    }

    @Suppress("unused") private fun atanDeg(v: Float) = Math.toDegrees(atan(v).toDouble())
}
