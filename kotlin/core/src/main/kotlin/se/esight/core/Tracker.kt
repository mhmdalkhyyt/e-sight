package se.esight.core

/**
 * Small multi-person tracker (OpenSpec change calm-led-rules, design 2).
 *
 * Works in picture coordinates (0..1, letterbox removed), so a phone trace replayed on the PC
 * gives the same tracks. Greedy IoU matching against boxes predicted with a constant velocity;
 * boxes above detect.conf are matched first, then near misses (log.floor..detect.conf) may keep an
 * existing track alive but never start one. A track is confirmed once it was matched in
 * track.confirm of the last 3 frames, and ends after track.coast_ms without a match.
 */
class Tracker(private val s: Settings) {

    /** One observation of a track: frame time, box (0..1), and the estimates made for it. */
    class Obs(val tMs: Long, val box: Box, var distM: Float = Float.NaN, var lateralM: Float = Float.NaN)

    enum class State(val code: String) { TENTATIVE("tent"), CONFIRMED("conf"), COASTING("coast") }

    class Track(val id: Int, first: Obs) {
        val obs = ArrayDeque<Obs>().apply { add(first) }
        var confirmed = false
        /** Last 3 frames as bits, newest in bit 0: 1 = matched that frame. */
        var hits = 1
        var lastSeenMs = first.tMs
        /** Index of the matched box in this frame's detections, or -1 when not matched. */
        var det = -1
        // Velocity in picture units per ms (centre x, centre y, height), smoothed.
        var vx = 0f; var vy = 0f; var vh = 0f
        // Policy state, kept with the track so it survives coasting.
        var level = Level.HIDDEN
        var lowerSinceMs = -1L
        var lastWarnMs = Long.MIN_VALUE / 2
        var wasShown = false

        val last: Obs get() = obs.last()
        val state: State get() = when {
            det < 0 && confirmed -> State.COASTING
            confirmed -> State.CONFIRMED
            else -> State.TENTATIVE
        }

        /** The box predicted at [tMs] from the last observation and the velocity. */
        fun predict(tMs: Long): Box {
            val b = last.box
            val dt = (tMs - last.tMs).toFloat()
            val cx = b.cx + vx * dt
            val cy = (b.y1 + b.y2) / 2 + vy * dt
            val h = maxOf(1e-3f, (b.y2 - b.y1) + vh * dt)
            val w = b.width * h / maxOf(1e-3f, b.y2 - b.y1)
            return Box(cx - w / 2, cy - h / 2, cx + w / 2, cy + h / 2, b.conf)
        }
    }

    private val tracks = ArrayList<Track>()
    private var nextId = 1

    val active: List<Track> get() = tracks

    /** Forget every track (new clip, or the camera restarted). */
    fun reset() {
        tracks.clear(); nextId = 1
    }

    /**
     * Match this frame's boxes to tracks.
     * [high]: detections at or above detect.conf, [low]: near misses; each pair is (index in
     * Decision.detections, box in 0..1). Returns the tracks alive after this frame.
     */
    fun update(high: List<Pair<Int, Box>>, low: List<Pair<Int, Box>>, tMs: Long): List<Track> {
        for (t in tracks) t.det = -1
        val free = tracks.toMutableList()
        val predicted = HashMap<Track, Box>(tracks.size * 2)
        for (t in tracks) predicted[t] = t.predict(tMs)
        val unmatchedHigh = match(high, free, predicted, tMs)
        match(low, free, predicted, tMs)

        // Unmatched tracks: shift history, end the stale ones.
        val it = tracks.iterator()
        while (it.hasNext()) {
            val t = it.next()
            if (t.det >= 0) continue
            t.hits = (t.hits shl 1) and 0b111
            val gone = tMs - t.lastSeenMs > s.trackCoastMs || (!t.confirmed && t.hits == 0)
            if (gone) it.remove()
        }
        for ((k, b) in unmatchedHigh) {
            val t = Track(newId(), Obs(tMs, b))
            t.det = k
            t.confirmed = s.trackConfirm <= 1
            tracks += t
        }
        return tracks
    }

    /** Greedy IoU matching; returns the boxes left over. Matched tracks get the observation. */
    private fun match(boxes: List<Pair<Int, Box>>, free: MutableList<Track>, predicted: Map<Track, Box>, tMs: Long): List<Pair<Int, Box>> {
        if (boxes.isEmpty()) return boxes
        val pairs = ArrayList<Triple<Float, Int, Track>>()
        for ((bi, p) in boxes.withIndex()) for (t in free) {
            val iou = YoloDecoder.iou(predicted.getValue(t), p.second)
            if (iou >= s.trackIou) pairs += Triple(iou, bi, t)
        }
        pairs.sortByDescending { it.first }
        val usedBox = BooleanArray(boxes.size)
        for ((_, bi, t) in pairs) {
            if (usedBox[bi] || t.det >= 0 || t !in free) continue
            usedBox[bi] = true
            free.remove(t)
            observe(t, boxes[bi].first, boxes[bi].second, tMs)
        }
        return boxes.filterIndexed { i, _ -> !usedBox[i] }
    }

    private fun observe(t: Track, det: Int, b: Box, tMs: Long) {
        val prev = t.last
        val dt = (tMs - prev.tMs).toFloat()
        if (dt > 0f) {
            val a = 0.5f // smoothing
            t.vx = a * (b.cx - prev.box.cx) / dt + (1 - a) * t.vx
            t.vy = a * (((b.y1 + b.y2) - (prev.box.y1 + prev.box.y2)) / 2) / dt + (1 - a) * t.vy
            t.vh = a * ((b.y2 - b.y1) - (prev.box.y2 - prev.box.y1)) / dt + (1 - a) * t.vh
        }
        t.obs.addLast(Obs(tMs, b))
        while (t.obs.size > 2 && tMs - t.obs.first().tMs > HISTORY_MS) t.obs.removeFirst()
        t.det = det
        t.lastSeenMs = tMs
        t.hits = ((t.hits shl 1) or 1) and 0b111
        if (!t.confirmed && Integer.bitCount(t.hits) >= s.trackConfirm) t.confirmed = true
    }

    /** Ids 1..255 (one byte on the wire), wrapping and skipping ids still in use. */
    private fun newId(): Int {
        repeat(255) {
            val id = nextId
            nextId = if (nextId >= 255) 1 else nextId + 1
            if (tracks.none { it.id == id }) return id
        }
        return nextId
    }

    companion object {
        /** Observations kept per track, for time to contact and sideways speed. */
        const val HISTORY_MS = 1500L
    }
}
