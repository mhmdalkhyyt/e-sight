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
}
