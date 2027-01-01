package se.esight.core

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** One target on the wire: raw units as in docs/detection-link.md. [level]: v2 only, 0 seen (dim), 1 warn (bright). */
data class WireTarget(val trackId: Int, val bearingDeciDeg: Int, val widthHalfDeg: Int, val conf255: Int, val level: Int = 1)

/** Pi status message (type 0x81, 28 bytes), sent by the Pi once a second. */
data class PiStatus(
    val flags: Int,
    val lastSeq: Int,
    val rxRate: Float,
    val lost: Int,
    val stale: Int,
    val invalid: Int,
    val cpuTempC: Float?, // null = unknown
    val litTargets: Int,
    val uptimeS: Long,
    val ledCount: Int,
    val lit: List<Int>,
) {
    val linkUp get() = flags and 0x01 != 0
    val idleMarker get() = flags and 0x02 != 0
    val stripError get() = flags and 0x04 != 0
    val simulatedStrip get() = flags and 0x08 != 0
    val underVoltageNow get() = flags and 0x10 != 0
    val underVoltageSinceBoot get() = flags and 0x20 != 0
    val throttledNow get() = flags and 0x40 != 0
    val tempLimitNow get() = flags and 0x80 != 0
}

/** detection-link v1/v2 encode/decode (same layout as code/link/protocol.py on the Pi). */
object Protocol {
    const val VERSION = 1
    /** v2 adds one level byte per target (OpenSpec change calm-led-rules). */
    const val VERSION_2 = 2
    const val STATUS_TYPE = 0x81
    const val STATUS_SIZE = 28
    const val MAX_TARGETS = 8
    const val FLAG_OVERFLOW = 1
    const val FLAG_DEGRADED = 2
    const val FLAG_TEST = 4

    /**
     * Scene message: 6 + 5*N bytes (v1) or 6 + 6*N (v2, with levels). More than 8 targets are cut
     * and the overflow flag set.
     */
    fun encodeScene(seq: Int, ttlMs: Int, flags: Int, targets: List<WireTarget>, version: Int = VERSION): ByteArray {
        require(version == VERSION || version == VERSION_2) { "detection-link version $version not supported" }
        val n = minOf(MAX_TARGETS, targets.size)
        val f = if (targets.size > MAX_TARGETS) flags or FLAG_OVERFLOW else flags
        val per = if (version == VERSION_2) 6 else 5
        val b = ByteBuffer.allocate(6 + per * n).order(ByteOrder.LITTLE_ENDIAN)
        b.put(version.toByte()); b.put(f.toByte()); b.putShort(seq.toShort()); b.putShort(ttlMs.toShort())
        for (i in 0 until n) {
            val t = targets[i]
            b.put(t.trackId.toByte())
            b.putShort(t.bearingDeciDeg.coerceIn(-32768, 32767).toShort())
            b.put(t.widthHalfDeg.coerceIn(0, 255).toByte())
            b.put(t.conf255.coerceIn(0, 255).toByte())
            if (version == VERSION_2) b.put(t.level.coerceIn(0, 255).toByte())
        }
        return b.array()
    }

    /** Sequence number of an echo (the scene header sent back, v1 or v2), or -1 if it isn't one. */
    fun echoSeq(v: ByteArray): Int =
        if (v.size >= 4 && (v[0].toInt() == VERSION || v[0].toInt() == VERSION_2)) (v[2].toInt() and 0xFF) or ((v[3].toInt() and 0xFF) shl 8) else -1

    /** Decode a Pi status message, or null if it isn't one. */
    fun decodeStatus(v: ByteArray): PiStatus? {
        if (v.size != STATUS_SIZE || (v[0].toInt() and 0xFF) != STATUS_TYPE) return null
        val b = ByteBuffer.wrap(v).order(ByteOrder.LITTLE_ENDIAN)
        b.get()
        val flags = b.get().toInt() and 0xFF
        val seq = b.short.toInt() and 0xFFFF
        val rate = (b.short.toInt() and 0xFFFF) / 10f
        val lost = b.short.toInt() and 0xFFFF
        val stale = b.short.toInt() and 0xFFFF
        val invalid = b.short.toInt() and 0xFFFF
        val temp = b.short.toInt()
        val litN = b.get().toInt() and 0xFF
        val uptime = b.int.toLong() and 0xFFFFFFFFL
        val count = b.get().toInt() and 0xFF
        val bitmap = ByteArray(8).also { b.get(it) }
        val lit = (0 until 64).filter { (bitmap[it / 8].toInt() shr (it % 8)) and 1 == 1 }
        return PiStatus(flags, seq, rate, lost, stale, invalid, if (temp == -32768) null else temp / 10f, litN, uptime, count, lit)
    }
}
