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
            }
            return t
        }

        fun writeCsv(file: File, all: List<ClipStats>) {
            file.absoluteFile.parentFile?.mkdirs()
            file.printWriter().use { w ->
                w.println("clip,frames,shown_frames,near_miss_only_frames,people_shown,led_changes,duration_ms,infer_ms_avg,changed_frames")
                for (c in all + total(all)) w.println(String.format(Locale.US, "%s,%d,%d,%d,%d,%d,%d,%.2f,%d",
                    c.name.replace(",", " "), c.frames, c.shownFrames, c.nearMissOnly, c.peopleShown, c.ledChanges, c.durationMs,
                    if (c.frames == 0) 0.0 else c.inferMsSum / c.frames, c.changed))
            }
        }
    }
}
