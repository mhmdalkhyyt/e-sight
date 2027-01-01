package se.esight.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Checks the Kotlin encoder/decoder against the shared vectors from code/link/vectors.json , the same file the Pi tests use. */
class ProtocolTest {
    private val json = JSONObject(java.io.File(System.getProperty("esight.vectors")).readText())

    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(2 * it, 2 * it + 2).toInt(16).toByte() }
    private fun ByteArray.toHex() = joinToString("") { "%02x".format(it) }

    @Test
    fun sceneVectorsEncodeToTheSameBytes() {
        val vs = json.getJSONArray("vectors")
        var checked = 0
        for (i in 0 until vs.length()) {
            val v = vs.getJSONObject(i)
            val d = v.optJSONObject("decoded") ?: continue
            val hexStr = v.optString("hex")
            val version = d.optInt("version", 1)
            if (hexStr.isEmpty() || !v.optBoolean("reencodes", true)) continue
            val ts = d.getJSONArray("targets")
            val targets = (0 until ts.length()).map {
                val t = ts.getJSONArray(it); WireTarget(t.getInt(0), t.getInt(1), t.getInt(2), t.getInt(3), if (version == 2) t.getInt(4) else 1)
            }
            val bytes = Protocol.encodeScene(d.getInt("seq"), d.getInt("ttl_ms"), d.getInt("flags"), targets, version)
            assertEquals(v.getString("name"), hexStr, bytes.toHex())
            assertEquals(d.getInt("seq"), Protocol.echoSeq(bytes.copyOf(6)))
            checked++
        }
        assert(checked >= 3) { "only $checked scene vectors checked" }
    }

    @Test
    fun statusVectorsDecode() {
        val vs = json.getJSONArray("status_vectors")
        for (i in 0 until vs.length()) {
            val v = vs.getJSONObject(i)
            val d = v.getJSONObject("decoded")
            val s = Protocol.decodeStatus(hex(v.getString("hex")))!!
            val name = v.getString("name")
            assertEquals(name, d.getInt("flags"), s.flags)
            assertEquals(name, d.getInt("last_seq"), s.lastSeq)
            assertEquals(name, d.getInt("rx_rate_x10") / 10f, s.rxRate, 0.001f)
            assertEquals(name, d.getInt("lost"), s.lost)
            assertEquals(name, d.getInt("stale"), s.stale)
            assertEquals(name, d.getInt("invalid"), s.invalid)
            val t = d.getInt("cpu_temp_x10")
            if (t == -32768) assertNull(s.cpuTempC) else assertEquals(name, t / 10f, s.cpuTempC!!, 0.001f)
            assertEquals(name, d.getInt("lit_targets"), s.litTargets)
            assertEquals(name, d.getLong("uptime_s"), s.uptimeS)
            assertEquals(name, d.getInt("led_count"), s.ledCount)
            val lit = d.getJSONArray("lit")
            assertEquals(name, (0 until lit.length()).map { lit.getInt(it) }, s.lit)
        }
    }

    @Test
    fun notAStatus() {
        assertNull(Protocol.decodeStatus(hex("010000002c01")))
    }
}
