package se.esight.probe

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import se.esight.probe.TraceLog.Companion.num

class TraceFormatTest {
    @Test fun numbers() {
        fun n(v: Float, d: Int) = StringBuilder().num(v, d).toString()
        assertEquals("0.123", n(0.1234f, 3))
        assertEquals("-0.050", n(-0.05f, 3))
        assertEquals("12.0", n(12f, 1))
        assertEquals("null", n(Float.NaN, 1))
        assertEquals("1.000", n(0.9999f, 3))
    }

    @Test fun stringsParseAsJson() {
        val name = "clip \"7\"\\a\tb.mp4"
        val o = JSONObject("{\"name\":${TraceLog.q(name)}}")
        assertEquals(name, o.getString("name"))
    }

    @Test fun frameLineIncludesDecisionFatesAndTargets() {
        val brain = se.esight.core.Brain(
            se.esight.core.Settings.DEFAULT,
            se.esight.core.ScenePolicy { targets, _ ->
                targets.filter { it.conf < 0.5f }.associate { it.trackId to "far" }
            },
        )
        val content = se.esight.core.Content(0f, 140f, 640f, 360f)
        val boxes = listOf(
            se.esight.core.Box(288f, 200f, 352f, 400f, 0.80f), // centre: shown
            se.esight.core.Box(64f, 200f, 128f, 400f, 0.40f),  // hidden by policy
            se.esight.core.Box(500f, 200f, 560f, 400f, 0.20f), // below conf: low
        )
        val decision = brain.decide(boxes, content, 1000L)
        val line = "{\"t\":\"f\",\"ms\":10,\"clip\":0,\"fi\":1,\"pts\":33,\"lag\":5.0,\"pre\":1.0,\"inf\":2.0,\"post\":0.5," +
            se.esight.core.Trace.decisionFields(decision, content) + ",\"seq\":42}"
        val o = JSONObject(line)
        val det = o.getJSONArray("det")
        assertEquals(3, det.length())
        assertEquals("shown", det.getJSONArray(0).getString(5))
        assertEquals("policy:far", det.getJSONArray(1).getString(5))
        assertEquals("low", det.getJSONArray(2).getString(5))
        val tg = o.getJSONArray("tg")
        assertEquals(1, tg.length())
        assertEquals(0, tg.getJSONArray(0).getInt(0))
        assertEquals(29, tg.getJSONArray(0).getInt(4))
        assertEquals(1, o.getJSONArray("led").length())
        assertEquals(29, o.getJSONArray("led").getInt(0))
        assertEquals(42, o.getInt("seq"))
    }
}
