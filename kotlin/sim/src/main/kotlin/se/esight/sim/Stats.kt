package se.esight.sim

import se.esight.core.Decision
import se.esight.core.Fate
import java.io.File
import java.util.Locale

/** Per-clip numbers, the same for video runs and trace replays. */
class ClipStats(val name: String) {
    var frames = 0
    /** Frames with at least one person shown on the LEDs. */
    var shownFrames = 0
    /** Frames where nobody was shown but a near miss (score between log.floor and detect.conf) was there. */
    var nearMissOnly = 0
    var peopleShown = 0
    /** Frames where the set of estimated LEDs differs from the previous frame: a rough flicker count. */
    var ledChanges = 0
    var durationMs = 0L
    var inferMsSum = 0.0
    /** Replay only: frames whose shown targets differ from what the trace logged. */
    var changed = 0
    private var lastLeds: List<Int>? = null

    // Calm LED rules metrics (calm-led-rules design 12).
    /** LED switches: an LED turning on, off, or changing dim/bright. */
    var switches = 0
    /** An LED off for under 300 ms between two on periods. */
    var blinks = 0
    var maxLit = 0
    /** Frames with more than 3 LEDs lit as targets. */
    var over3 = 0
    /** Frames where the number of marks differs from the previous frame (people popping in and out). */
    var markChanges = 0
    /** Target-frames shown bright. */
    var brightShown = 0
    /** Hide reasons of confirmed tracks, summed over frames. */
    val hidden = java.util.TreeMap<String, Int>()
    private var lastLit = HashMap<Int, Int>()
    private var lastMarks = 0
    private val offSince = HashMap<Int, Long>()

    fun add(d: Decision, ptsMs: Long, inferMs: Double) {
        frames++
        inferMsSum += inferMs
        durationMs = maxOf(durationMs, ptsMs)
        if (d.targets.isNotEmpty()) shownFrames++
        else if (d.detections.any { it.fate == Fate.LOW }) nearMissOnly++
        peopleShown += d.targets.size
        val leds = d.estimatedLeds.sorted()
        if (lastLeds != null && leds != lastLeds) ledChanges++
        lastLeds = leds

        val lit = HashMap<Int, Int>()
        d.targets.forEachIndexed { i, t -> lit[d.estimatedLeds[i]] = maxOf(lit[d.estimatedLeds[i]] ?: 0, maxOf(0, t.level.wire)) }
        for (k in lit.keys + lastLit.keys) if (lit[k] != lastLit[k]) switches++
        for (k in lastLit.keys) if (k !in lit) offSince[k] = ptsMs
        for (k in lit.keys) if (k !in lastLit) offSince.remove(k)?.let { if (ptsMs - it < 300) blinks++ }
        if (frames > 1 && d.targets.size != lastMarks) markChanges++
        lastMarks = d.targets.size
        lastLit = lit
        maxLit = maxOf(maxLit, lit.size)
        if (lit.size > 3) over3++
        brightShown += d.targets.count { it.level.wire == 1 }
        for (k in d.tracks) if (k.level.wire < 0 && k.state.code != "tent") hidden.merge(k.reason.substringBefore(':'), 1, Int::plus)
    }

    /** The calm metrics on one line. */
    fun calmLine(): String {
        val perMin = if (durationMs <= 0) 0.0 else switches * 60000.0 / durationMs
        val mean = if (frames == 0) 0.0 else peopleShown.toDouble() / frames
        // switches also count a mark moving to the next LED as the person walks; mark changes don't.
        return String.format(Locale.US, "      mark count changes %d  LED switches %.0f/min  blinks %d  lit mean %.2f max %d  >3 lit %d frames  bright %d  hidden %s",
            markChanges, perMin, blinks, mean, maxLit, over3, brightShown, hidden)
    }

    fun line(prefix: String, replay: Boolean): String {
        val pct = if (frames == 0) 0.0 else 100.0 * shownFrames / frames
        val near = if (frames == 0) 0.0 else 100.0 * nearMissOnly / frames
        val perMin = if (durationMs <= 0) 0.0 else ledChanges * 60000.0 / durationMs
        val tail = if (replay) String.format(Locale.US, "  changed %d", changed)
        else String.format(Locale.US, "  %.1f ms/frame", if (frames == 0) 0.0 else inferMsSum / frames)
        return String.format(Locale.US, "%s %-26s %5d frames  shown %5.1f%%  near-miss only %4.1f%%  LED changes %4d (%.0f/min)%s",
            prefix, name.take(26), frames, pct, near, ledChanges, perMin, tail)
    }

    companion object {
        fun total(all: List<ClipStats>): ClipStats {
            val t = ClipStats("TOTAL (${all.size} clips)")
            for (c in all) {
                t.frames += c.frames; t.shownFrames += c.shownFrames; t.nearMissOnly += c.nearMissOnly
                t.peopleShown += c.peopleShown; t.ledChanges += c.ledChanges; t.durationMs += c.durationMs
                t.inferMsSum += c.inferMsSum; t.changed += c.changed
                t.switches += c.switches; t.markChanges += c.markChanges; t.blinks += c.blinks; t.maxLit = maxOf(t.maxLit, c.maxLit); t.over3 += c.over3
                t.brightShown += c.brightShown; for ((k, v) in c.hidden) t.hidden.merge(k, v, Int::plus)
            }
            return t
        }

        fun writeCsv(file: File, all: List<ClipStats>) {
            file.absoluteFile.parentFile?.mkdirs()
            file.printWriter().use { w ->
                w.println("clip,frames,shown_frames,near_miss_only_frames,people_shown,led_changes,duration_ms,infer_ms_avg,changed_frames," +
                    "led_switches,blinks,max_lit,over3_frames,bright_target_frames,hidden,mark_count_changes")
                for (c in all + total(all)) w.println(String.format(Locale.US, "%s,%d,%d,%d,%d,%d,%d,%.2f,%d,%d,%d,%d,%d,%d,%s,%d",
                    c.name.replace(",", " "), c.frames, c.shownFrames, c.nearMissOnly, c.peopleShown, c.ledChanges, c.durationMs,
                    if (c.frames == 0) 0.0 else c.inferMsSum / c.frames, c.changed,
                    c.switches, c.blinks, c.maxLit, c.over3, c.brightShown, c.hidden.entries.joinToString(" ") { "${it.key}=${it.value}" }, c.markChanges))
            }
        }
    }
}
