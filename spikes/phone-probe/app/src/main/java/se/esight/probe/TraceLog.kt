package se.esight.probe

import android.content.Context
import android.os.SystemClock
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Per-frame trace, format "esight-trace v1" (see spikes/phone-probe/TRACE.md): JSON Lines in
 * logs/trace_<stamp>.jsonl, one object per line, "t" = type. Lines are queued and written by a
 * background thread so detection never waits on the disk; if the queue is full a line is dropped
 * and counted (a {"t":"drop"} line says how many). Flushed at least once a second, so a crash loses
 * at most about a second. Files rotate at [ROTATE_BYTES]; the run line is repeated in each part.
 */
class TraceLog(context: Context, private val stamp: String) {
    private val dir = ProbeLog.logDir(context)
    private val queue = ArrayBlockingQueue<String>(4096)
    private val dropped = AtomicLong(0)
    @Volatile private var running = true
    @Volatile private var runLine: String? = null
    private var part = 0
    private var writer: BufferedWriter? = null
    private var bytes = 0L
    @Volatile var file: File = File(dir, "trace_$stamp.jsonl"); private set
    val droppedTotal: Long get() = dropped.get()

    /** Monotonic ms since this trace started; the "ms" field of every line. */
    val startNs = SystemClock.elapsedRealtimeNanos()
    fun ms(ns: Long = SystemClock.elapsedRealtimeNanos()): Long = (ns - startNs) / 1_000_000L

    private val thread = Thread({ loop() }, "trace-writer").apply { isDaemon = true; start() }

    /** Queue one finished JSON line (without newline). Never blocks. */
    fun add(line: String) {
        if (!queue.offer(line)) dropped.incrementAndGet()
    }

    /** The run line describes everything that ran; repeated at the top of each rotated part. */
    fun run(line: String) { runLine = line; add(line) }

    fun close() {
        running = false
        thread.join(2000)
    }

    private var reportedDrops = 0L

    private fun loop() {
        try {
            while (running || queue.isNotEmpty()) {
                val first = queue.poll(1, TimeUnit.SECONDS)
                if (first != null) {
                    write(first)
                    while (true) write(queue.poll() ?: break)
                }
                val d = dropped.get()
                if (d != reportedDrops) {
                    write("{\"t\":\"drop\",\"ms\":${ms()},\"n\":${d - reportedDrops},\"total\":$d}")
                    reportedDrops = d
                }
                writer?.flush()
            }
        } catch (_: Throwable) {
        } finally {
            try { writer?.close() } catch (_: Throwable) {}
        }
    }

    private fun write(line: String) {
        try {
            if (writer == null || bytes > ROTATE_BYTES) {
                writer?.close()
                if (writer != null) {
                    part++
                    file = File(dir, "trace_${stamp}_$part.jsonl")
                }
                writer = BufferedWriter(FileWriter(file, true), 64 * 1024)
                bytes = 0
                val rl = runLine
                if (part > 0 && rl != null && line !== rl) { writer!!.write(rl); writer!!.write("\n"); bytes += rl.length + 1 }
            }
            writer!!.write(line); writer!!.write("\n")
            bytes += line.length + 1
        } catch (_: Throwable) {}
    }

    companion object {
        const val VERSION = 1
        private const val ROTATE_BYTES = 8L * 1024 * 1024

        fun stampNow(): String = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

        /** JSON string literal with the few escapes file names and messages need. */
        fun q(s: String): String {
            val b = StringBuilder(s.length + 2).append('"')
            for (c in s) when {
                c == '"' -> b.append("\\\"")
                c == '\\' -> b.append("\\\\")
                c < ' ' -> b.append(String.format(Locale.US, "\\u%04x", c.code))
                else -> b.append(c)
            }
            return b.append('"').toString()
        }

        /** Fixed-point number without locale surprises (3 decimals for coordinates, 1 for ms). */
        fun StringBuilder.num(v: Float, decimals: Int): StringBuilder {
            if (v.isNaN() || v.isInfinite()) return append("null")
            var scale = 1; repeat(decimals) { scale *= 10 }
            val r = Math.round(v * scale).toLong()
            val neg = r < 0
            val a = if (neg) -r else r
            if (neg) append('-')
            append(a / scale)
            if (decimals > 0) {
                append('.')
                val frac = (a % scale).toString()
                repeat(decimals - frac.length) { append('0') }
                append(frac)
            }
            return this
        }
    }
}
