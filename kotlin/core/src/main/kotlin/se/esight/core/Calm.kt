package se.esight.core

import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.tan

/** How strongly a person is shown. [wire] is the detection-link v2 level byte, -1 = not sent. */
enum class Level(val wire: Int) { HIDDEN(-1), SEEN(0), WARN(1) }

/**
 * What the calm rules worked out for one track in one frame: everything the trace needs to
 * explain the decision ("trk" field). NaN = not known.
 */
class TrackDiag(
    val id: Int,
    /** Index in Decision.detections, or -1 while coasting. */
    val det: Int,
    val state: Tracker.State,
    /** Distance from box height, from the feet (NaN when the feet are not usable), and the one used, metres. */
    val distHeightM: Float,
    val distFeetM: Float,
    val distM: Float,
    /** Time to contact from box growth, seconds (NaN = not approaching or not enough history). */
    val ttcS: Float,
    /** Sideways offset from the car's axis, metres (negative = left), and its speed, m/s. */
    val lateralM: Float,
    val lateralMps: Float,
    val inCorridor: Boolean,
    val level: Level,
    /** Why: warn:<cause>, seen:<cause>, or a hide reason (far, leaving, tentative, rank, merged:<id>). */
    val reason: String,
)

/**
 * Distance, time to contact and sideways position from a track's boxes
 * (OpenSpec change calm-led-rules, design 3 to 5). Picture coordinates 0..1, [aspect] = width / height.
 */
class Estimator(private val s: Settings) {
    private val fx = 0.5f / tan(Math.toRadians(s.hfovDeg / 2.0)).toFloat()
    private val pitch = Math.toRadians(s.cameraPitchDeg.toDouble()).toFloat()
    private val minFeetAngle = Math.toRadians(1.0).toFloat()

    class Distance(val height: Float, val feet: Float, val used: Float, val feetCut: Boolean)

    fun distance(b: Box, aspect: Float): Distance {
        val fy = fx * aspect
        val h = maxOf(1e-4f, b.y2 - b.y1)
        val dh = s.personHeightM * fy / h
        val feetCut = b.y2 >= 1f - s.distanceEdge
        var df = Float.NaN
        if (!feetCut) {
            val a = atan((b.y2 - 0.5f) / fy) + pitch
            if (a > minFeetAngle) df = s.cameraHeightM / tan(a)
        }
        var used = if (df.isNaN()) dh else minOf(dh, df)
        // Feet cut off by the picture bottom: the person is close, whatever the height says.
        if (feetCut) used = minOf(used, s.nearM * 0.99f)
        return Distance(dh, df, used, feetCut)
    }

    /** Sideways offset in metres at depth [distM] for a box centre [cx] (pinhole: x / Z = u / f). */
    fun lateral(cx: Float, distM: Float): Float = distM * (cx - 0.5f) / fx

    /** Least-squares slope of (t in seconds, v) over the observations within ttc.window_ms; NaN if too few. */
    fun slope(obs: List<Tracker.Obs>, nowMs: Long, v: (Tracker.Obs) -> Float): Float {
        var n = 0; var st = 0.0; var sv = 0.0; var stt = 0.0; var stv = 0.0
        for (o in obs) {
            if (nowMs - o.tMs > s.ttcWindowMs) continue
            val y = v(o); if (y.isNaN()) continue
            val t = (o.tMs - nowMs) / 1000.0
            n++; st += t; sv += y; stt += t * t; stv += t * y
        }
        if (n < MIN_OBS) return Float.NaN
        val den = n * stt - st * st
        if (den <= 1e-9) return Float.NaN
        return ((n * stv - st * sv) / den).toFloat()
    }

    /** Time to contact from box growth: height / (d height / dt), NaN when not growing. */
    fun ttc(obs: List<Tracker.Obs>, nowMs: Long): Float {
        val k = slope(obs, nowMs) { it.box.y2 - it.box.y1 }
        val h = obs.last().box.let { it.y2 - it.y1 }
        return if (k.isNaN() || k <= 1e-4f) Float.NaN else minOf(99f, h / k)
    }

    /** Warning distance for [speedMps] (design 6). Known and under 5 km/h: just the margin. */
    fun warnDistance(speedMps: Float): Float =
        if (speedMps < 5f / 3.6f) s.marginM
        else speedMps * s.reactionS + speedMps * speedMps / (2 * s.decelMps2) + s.marginM

    companion object {
        /** Observations needed for a slope (time to contact, sideways speed). */
        const val MIN_OBS = 4
    }
}

/** What the calm policy decided for one frame. */
class PolicyResult(
    /** Targets to send, best first, each with its level (groups already merged). */
    val shown: List<Shown>,
    /** Track id -> why it isn't shown on its own. */
    val hidden: Map<Int, String>,
    val diag: List<TrackDiag>,
    /** More warn targets than show.max_targets: sets the overflow flag on the wire. */
    val overflow: Boolean,
    /** Level and shown changes this frame, as trace "ev" JSON fields (without braces and "t"). */
    val events: List<String>,
    /** Speed used and whether it was assumed (no GPS). */
    val speedMps: Float,
    val speedAssumed: Boolean,
    val warnDistM: Float,
)

/** One mark on the strip: a track, or a merged group whose representative is [track]. */
class Shown(val track: Tracker.Track, val box: Box, val bearingDeg: Float, val widthDeg: Float, val conf: Float, val level: Level, val members: List<Int>)

/**
 * The calm LED rules (OpenSpec change calm-led-rules, design 6 and 7): levels with hysteresis,
 * merging close people, and at most show.max_targets marks. Stateless apart from the per-track
 * state kept on [Tracker.Track], so the same tracks give the same result on phone and PC.
 */
class CalmPolicy(private val s: Settings) {
    private val est = Estimator(s)

    /**
     * [tracks]: the tracker's tracks after this frame, boxes 0..1; [aspect]: picture width / height;
     * [speedMps]: GPS speed or null.
     */
    fun decide(tracks: List<Tracker.Track>, tMs: Long, aspect: Float, speedMps: Float?): PolicyResult {
        val assumed = speedMps == null || speedMps.isNaN()
        val v = if (assumed) s.speedDefaultKmh / 3.6f else speedMps!!
        val warnDist = est.warnDistance(v)
        val diags = ArrayList<TrackDiag>(tracks.size)
        val events = ArrayList<String>()
        val cands = ArrayList<Pair<Tracker.Track, TrackDiag>>()
        val hidden = HashMap<Int, String>()
        val fov = s.hfovDeg

        for (t in tracks) {
            val o = t.last
            val b = if (t.det >= 0) o.box else t.predict(tMs)
            val dist = est.distance(b, aspect)
            if (t.det >= 0) {
                o.distM = dist.used
                o.lateralM = est.lateral(b.cx, dist.used)
            }
            val lat = est.lateral(b.cx, dist.used)
            val latV = est.slope(t.obs, tMs) { it.lateralM }
            val ttc = est.ttc(t.obs, tMs)
            val half = s.corridorHalfWidthM
            val horizon = if (ttc.isNaN()) s.horizonS else minOf(ttc, s.horizonS)
            val towards = !latV.isNaN() && latV * lat < 0 && abs(latV) > APPROACH_MPS
            val predicted = if (latV.isNaN()) lat else lat + latV * horizon
            val crosses = towards && (predicted * lat <= 0f)
            val inCorridor = abs(lat) <= half || abs(predicted) <= half || crosses
            val leaving = !latV.isNaN() && latV * lat > 0 && abs(latV) > APPROACH_MPS && abs(lat) > half

            // Raw level from this frame's estimates (design 6). Unknowns never lower it.
            val (raw, why) = when {
                !t.confirmed -> Level.HIDDEN to "tentative"
                inCorridor && dist.feetCut -> Level.WARN to "warn:feet_cut"
                inCorridor && dist.used <= s.nearM -> Level.WARN to "warn:near"
                inCorridor && dist.used <= warnDist -> Level.WARN to "warn:dist"
                inCorridor && !ttc.isNaN() && ttc <= s.ttcS -> Level.WARN to "warn:ttc"
                dist.used <= s.nearM -> Level.SEEN to "seen:near"
                towards && abs(predicted) <= half + 1f -> Level.SEEN to "seen:approach"
                dist.used <= s.seenFactor * warnDist && !leaving -> Level.SEEN to "seen:dist"
                leaving -> Level.HIDDEN to "leaving"
                else -> Level.HIDDEN to "far"
            }

            // Hysteresis (design 6): up at once, down only after level.down_ms; warn held warn_hold_ms.
            val before = t.level
            var level = raw
            var reason = why
            if (t.det < 0 && t.confirmed) {
                level = before; reason = "coast:" + before.name.lowercase() // keep the level while coasting
            } else if (raw.ordinal >= before.ordinal) {
                t.lowerSinceMs = -1
            } else {
                if (t.lowerSinceMs < 0) t.lowerSinceMs = tMs
                val holdWarn = before == Level.WARN && tMs - t.lastWarnMs < s.warnHoldMs
                if (holdWarn || tMs - t.lowerSinceMs < s.levelDownMs) {
                    level = before; reason = "hold:${before.name.lowercase()}($why)"
                } else t.lowerSinceMs = -1
            }
            if (!t.confirmed) level = Level.HIDDEN
            if (level == Level.WARN && raw == Level.WARN) t.lastWarnMs = tMs
            if (level != before) {
                events += "\"id\":${t.id},\"what\":\"level\",\"from\":${before.wire},\"to\":${level.wire},\"why\":\"${Trace.esc(reason)}\"," +
                    "\"d\":${Trace.f1(dist.used)},\"ttc\":${numOrNull(ttc)},\"x\":${Trace.f1(lat)}"
            }
            t.level = level
            val d = TrackDiag(t.id, t.det, t.state, dist.height, dist.feet, dist.used, ttc, lat, latV, inCorridor, level, reason)
            diags += d
            if (level == Level.HIDDEN) hidden[t.id] = why else cands += t to d
        }

        // Merge people whose marks are close (design 7).
        data class G(var lo: Float, var hi: Float, val items: MutableList<Pair<Tracker.Track, TrackDiag>>)
        fun boxOf(t: Tracker.Track) = if (t.det >= 0) t.last.box else t.predict(tMs)
        val sorted = cands.sortedBy { (boxOf(it.first).cx - 0.5f) * fov }
        val groups = ArrayList<G>()
        for (c in sorted) {
            val b = boxOf(c.first)
            val lo = (b.x1 - 0.5f) * fov; val hi = (b.x2 - 0.5f) * fov
            val g = groups.lastOrNull()
            if (g != null && lo - g.hi <= s.mergeDeg) { g.hi = maxOf(g.hi, hi); g.items += c } else groups += G(lo, hi, mutableListOf(c))
        }
        val marks = groups.map { g ->
            val best = g.items.maxWith(compareBy<Pair<Tracker.Track, TrackDiag>> { it.second.level.ordinal }.thenBy { -it.second.distM })
            val rep = g.items.minBy { it.first.id }.first
            val lvl = best.second.level
            val union = g.items.map { boxOf(it.first) }.let { bs -> Box(bs.minOf { it.x1 }, bs.minOf { it.y1 }, bs.maxOf { it.x2 }, bs.maxOf { it.y2 }, bs.maxOf { it.conf }) }
            for ((t, _) in g.items) if (t !== rep) hidden[t.id] = "merged:${rep.id}"
            Triple(Shown(rep, union, (g.lo + g.hi) / 2, g.hi - g.lo, union.conf, lvl, g.items.map { it.first.id }),
                g.items.minOf { if (it.second.ttcS.isNaN()) 99f else it.second.ttcS }, g.items.minOf { it.second.distM })
        }
        // Rank: level, then time to contact, then distance; keep show.max_targets. Warn first, so a
        // dim mark never pushes out a bright one.
        val ranked = marks.sortedWith(compareBy<Triple<Shown, Float, Float>> { -it.first.level.ordinal }.thenBy { it.second }.thenBy { it.third })
        val keep = ranked.take(s.maxTargets).map { it.first }
        val dropped = ranked.drop(s.maxTargets).map { it.first }
        for (m in dropped) for (id in m.members) hidden[id] = "rank"
        val overflow = dropped.any { it.level == Level.WARN }

        // Shown / not shown changes, for the "ev" lines.
        val shownIds = keep.flatMap { it.members }.toSet()
        for (t in tracks) {
            val now = t.id in shownIds
            if (now != t.wasShown) events += "\"id\":${t.id},\"what\":\"${if (now) "shown" else "unshown"}\",\"why\":\"${Trace.esc(hidden[t.id] ?: "shown")}\""
            t.wasShown = now
        }
        // Final reasons for merged/ranked tracks, so "trk" says exactly why.
        val finalDiags = diags.map { d ->
            val h = hidden[d.id]
            if (h != null && (h == "rank" || h.startsWith("merged:"))) TrackDiag(d.id, d.det, d.state, d.distHeightM, d.distFeetM, d.distM, d.ttcS, d.lateralM, d.lateralMps, d.inCorridor, d.level, h) else d
        }
        return PolicyResult(keep.sortedBy { abs(it.bearingDeg) }, hidden, finalDiags, overflow, events, v, assumed, warnDist)
    }

    companion object {
        /** Sideways speed that counts as moving toward or away from the corridor, m/s. */
        const val APPROACH_MPS = 0.3f
        fun numOrNull(v: Float) = if (v.isNaN()) "null" else Trace.f1(v)
    }
}
