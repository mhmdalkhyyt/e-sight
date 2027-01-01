package se.esight.probe

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * "Something's wrong here" reports. Each press saves one zip (format in TRACE.md),
 * Download/E-sight/reports/report_<local date_time>_<clip or camera>.zip, holding one folder:
 *
 *   <local date_time>_<clip or camera>/
 *     frame.png    the exact picture the model got for the marked frame (lossless, model input size)
 *     screen.jpg   the app's own screen at the press (PixelCopy, no permission needed)
 *     report.json  timestamps, frame ids, every detection and why it was shown or not, LEDs, settings, speed, heat, link
 *     events.txt   the last lines of the event log
 *     before/      about 3 s before the press: small JPEGs + before.jsonl with their trace lines
 *
 * Pictures can show people and number plates, so they stay in the phone's Download folder until
 * MK moves or shares them. Only the newest [KEEP] report zips are kept. Zips, not loose
 * pictures, so the phone's Downloads view and gallery stay clean.
 */
object Reports {
    const val KEEP = 30
    private const val RING = 15            // frames kept for before/ (at ~5 per second = 3 s)
    private const val RING_INTERVAL_NS = 200_000_000L
    private const val RING_WIDTH = 320
    private const val BASE = "E-sight/reports"

    /** A press waiting for the next processed frame. [screen] is the PixelCopy of the window. */
    class Request(val wallMs: Long, val elapsedNs: Long, val screen: Bitmap?)

    val pending = AtomicReference<Request?>(null)

    class Before(val frameNo: Long, val clip: Int, val ptsUs: Long, val ms: Long, val jpeg: ByteArray, val line: String)

    private val ring = ArrayDeque<Before>()
    private var lastRingNs = 0L
    private val ringBusy = AtomicBoolean(false)
    private val ringExec = Executors.newSingleThreadExecutor { r -> Thread(r, "report-ring").apply { priority = Thread.MIN_PRIORITY } }
    private val writeExec = Executors.newSingleThreadExecutor { r -> Thread(r, "report-writer") }

    /**
     * Called from the frame loop with a preview bitmap that already exists. Shrinks and compresses
     * it on a low-priority thread, at most 5 per second; skipped if the previous one isn't done.
     */
    fun offerBefore(bmp: Bitmap, cx: Float, cy: Float, cw: Float, ch: Float, frameNo: Long, clip: Int, ptsUs: Long, ms: Long, line: String) {
        val now = SystemClock.elapsedRealtimeNanos()
        if (now - lastRingNs < RING_INTERVAL_NS || !ringBusy.compareAndSet(false, true)) return
        lastRingNs = now
        ringExec.execute {
            try {
                val c = Bitmap.createBitmap(bmp, cx.toInt(), cy.toInt(), cw.toInt().coerceAtMost(bmp.width - cx.toInt()), ch.toInt().coerceAtMost(bmp.height - cy.toInt()))
                val h = (c.height * RING_WIDTH / c.width).coerceAtLeast(1)
                val small = Bitmap.createScaledBitmap(c, RING_WIDTH, h, true)
                val out = ByteArrayOutputStream(24 * 1024)
                small.compress(Bitmap.CompressFormat.JPEG, 80, out)
                synchronized(ring) {
                    ring.addLast(Before(frameNo, clip, ptsUs, ms, out.toByteArray(), line))
                    while (ring.size > RING) ring.removeFirst()
                }
            } catch (_: Throwable) {
            } finally { ringBusy.set(false) }
        }
    }

    fun clearBefore() = synchronized(ring) { ring.clear() }

    private fun snapshotBefore(): List<Before> = synchronized(ring) { ring.toList() }

    /** Everything about the marked frame, gathered on the frame thread (cheap), written later. */
    class Mark(
        val req: Request,
        val frame: Bitmap?, val contentX0: Float, val contentY0: Float, val contentW: Float, val contentH: Float,
        val frameIsLive: Boolean,
        val frameNo: Long, val clip: Int, val clipOf: Int, val clipName: String, val ptsUs: Long,
        val traceMs: Long, val traceFile: String, val traceLine: String,
        val runLine: String,
        val candidates: List<Box>, val modelSize: Int,
        val config: ProbeConfig, val stats: ProbeStats, val ledCount: Int, val bleSeq: Int,
        val eventsFile: File?,
        val pressToFrameMs: Long,
        val decision: se.esight.core.Decision? = null,
    )

    /** Write the report in the background; [done] gets the folder ("Download/E-sight/reports/...") or an error. */
    fun write(ctx: Context, m: Mark, done: (String?, Throwable?) -> Unit) {
        writeExec.execute {
            try { done(writeNow(ctx, m), null) } catch (t: Throwable) { done(null, t) }
        }
    }

    /** JSON can't hold NaN (a figure not measured yet, e.g. right after start): write null instead. */
    private fun num(v: Float): Any = if (v.isNaN() || v.isInfinite()) JSONObject.NULL else v.toDouble()

    private fun safe(s: String) = s.replace(Regex("[^A-Za-z0-9._-]+"), "_").trim('_').take(40)

    fun folderName(m: Mark): String {
        val local = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(Date(m.req.wallMs))
        val what = if (m.clip >= 0) safe(m.clipName.substringBeforeLast('.')) else "camera"
        return "${local}_$what"
    }

    private fun writeNow(ctx: Context, m: Mark): String {
        val before = snapshotBefore()
        val name = folderName(m)
        // One zip per report, so the phone's Downloads view and gallery don't fill up with loose
        // pictures. Inside, the layout is the same folder as before: <name>/frame.png, ... before/.
        val zipName = "report_$name.zip"
        val rel = "${Environment.DIRECTORY_DOWNLOADS}/$BASE"
        put(ctx, rel, zipName, "application/zip") { out ->
            java.util.zip.ZipOutputStream(out).use { z ->
                fun entry(path: String, stored: Boolean = false, body: (java.io.OutputStream) -> Unit) {
                    val e = java.util.zip.ZipEntry("$name/$path")
                    z.putNextEntry(e); body(z); z.closeEntry()
                }
                m.frame?.let { b ->
                    val c = Bitmap.createBitmap(b, m.contentX0.toInt(), m.contentY0.toInt(),
                        m.contentW.toInt().coerceAtMost(b.width - m.contentX0.toInt()), m.contentH.toInt().coerceAtMost(b.height - m.contentY0.toInt()))
                    entry("frame.png") { c.compress(Bitmap.CompressFormat.PNG, 100, it) }
                }
                m.req.screen?.let { sc -> entry("screen.jpg") { sc.compress(Bitmap.CompressFormat.JPEG, 90, it) } }
                // A report must never be lost to one bad figure: fall back to a minimal one that says why.
                val json = try { reportJson(ctx, m, name, before) } catch (t: Throwable) {
                    JSONObject().apply {
                        put("type", "esight-report"); put("v", 1); put("folder", name); put("partial", true)
                        put("error", "${t.javaClass.simpleName}: ${t.message}")
                        put("utc_ms", m.req.wallMs); put("fi", m.frameNo); put("clip", m.clip); put("clip_name", m.clipName)
                        put("pts_ms", m.ptsUs / 1000); put("trace_ms", m.traceMs); put("trace_file", m.traceFile)
                        put("trace_line", m.traceLine)
                    }
                }
                entry("report.json") { it.write(json.toString(2).toByteArray()) }
                m.eventsFile?.takeIf { it.exists() }?.let { f ->
                    val tail = f.readLines().takeLast(60).joinToString("\n", postfix = "\n")
                    entry("events.txt") { it.write(tail.toByteArray()) }
                }
                if (before.isNotEmpty()) {
                    val lines = StringBuilder()
                    for (b in before) {
                        val fn = "f_${if (b.clip >= 0) "c${b.clip + 1}_" else ""}${b.frameNo}.jpg"
                        entry("before/$fn") { it.write(b.jpeg) }
                        lines.append(b.line).append('\n')
                    }
                    entry("before/before.jsonl") { it.write(lines.toString().toByteArray()) }
                }
            }
        }
        prune(ctx)
        return "Download/$BASE/$zipName"
    }

    private fun reportJson(ctx: Context, m: Mark, name: String, before: List<Before>): JSONObject {
        val utc = ProbeLog.utcFormat().format(Date(m.req.wallMs))
        val local = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", Locale.US).format(Date(m.req.wallMs))
        val pi = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        val thr = m.config.confThreshold
        fun r3(v: Float): Any = if (v.isNaN() || v.isInfinite()) JSONObject.NULL else Math.round(v * 1000) / 1000.0
        val dets = JSONArray()
        val dec = m.decision
        if (dec != null) {
            val ledByDet = HashMap<Int, Int>()
            dec.targets.forEachIndexed { ti, t -> ledByDet[t.det] = dec.estimatedLeds[ti] }
            for ((i, det) in dec.detections.withIndex()) {
                val b = det.box
                val x1 = (b.x1 - m.contentX0) / m.contentW; val x2 = (b.x2 - m.contentX0) / m.contentW
                val y1 = (b.y1 - m.contentY0) / m.contentH; val y2 = (b.y2 - m.contentY0) / m.contentH
                val shown = det.fate == se.esight.core.Fate.SHOWN
                val why = when {
                    shown -> "shown (conf ${r3(b.conf)} >= threshold $thr)"
                    det.fate == se.esight.core.Fate.LOW -> "low (conf ${r3(b.conf)} below threshold $thr)"
                    det.fate == se.esight.core.Fate.MAX_DET -> "max_det (over person limit)"
                    else -> det.fate
                }
                dets.put(JSONObject().apply {
                    put("i", i)
                    put("box", JSONArray(listOf(r3(x1), r3(y1), r3(x2), r3(y2))))
                    put("box_px", JSONArray(listOf(r3(b.x1), r3(b.y1), r3(b.x2), r3(b.y2))))
                    put("conf", r3(b.conf))
                    put("fate", det.fate)
                    put("shown", shown)
                    put("why", why)
                    ledByDet[i]?.let { put("led_est", it) }
                })
            }
        } else {
            for ((i, b) in m.candidates.withIndex()) {
                val x1 = (b.x1 - m.contentX0) / m.contentW; val x2 = (b.x2 - m.contentX0) / m.contentW
                val y1 = (b.y1 - m.contentY0) / m.contentH; val y2 = (b.y2 - m.contentY0) / m.contentH
                val shown = b.conf >= thr
                dets.put(JSONObject().apply {
                    put("i", i)
                    put("box", JSONArray(listOf(r3(x1), r3(y1), r3(x2), r3(y2))))
                    put("box_px", JSONArray(listOf(r3(b.x1), r3(b.y1), r3(b.x2), r3(b.y2))))
                    put("conf", r3(b.conf))
                    put("shown", shown)
                    put("why", if (shown) "conf ${r3(b.conf)} >= threshold $thr" else "conf ${r3(b.conf)} below threshold $thr")
                    if (shown) put("led_est", MainUiLed.estimate((x1 + x2) / 2f, m.ledCount))
                })
            }
        }
        val s = m.stats
        return JSONObject().apply {
            put("type", "esight-report"); put("v", 1); put("folder", name)
            put("time", JSONObject().apply {
                put("local", local); put("utc", utc); put("utc_ms", m.req.wallMs)
                put("press_to_frame_ms", m.pressToFrameMs)
                put("trace_ms", m.traceMs); put("uptime_s", s.uptimeS)
            })
            put("frame", JSONObject().apply {
                put("fi", m.frameNo); put("pts_ms", if (m.ptsUs >= 0) m.ptsUs / 1000 else JSONObject.NULL)
                put("live", m.frameIsLive)
                put("source", m.config.source.name.lowercase())
                if (m.clip >= 0) {
                    put("clip", m.clip); put("clip_of", m.clipOf); put("clip_name", m.clipName)
                    val t = m.ptsUs / 1000.0
                    put("clip_pos", String.format(Locale.US, "%02d:%04.1f", (t / 60000).toInt(), (t % 60000) / 1000.0))
                }
                put("png", if (m.frame != null) "frame.png" else JSONObject.NULL)
                put("png_is", "model input of this frame with the letterbox bars cut off; box = 0..1 of it, box_px = model-input pixels")
                put("model_size", m.modelSize)
                put("content_px", JSONArray(listOf(r3(m.contentX0), r3(m.contentY0), r3(m.contentW), r3(m.contentH))))
            })
            put("detections", dets)
            put("shown", dec?.targets?.size ?: m.candidates.count { it.conf >= thr })
            put("leds", m.ledCount)
            put("ble_seq", m.bleSeq)
            put("app", JSONObject().apply {
                put("version", pi.versionName); put("code", pi.longVersionCode); put("git", BuildConfig.GIT_SHA); put("built_by", BuildConfig.BUILT_BY)
                put("device", android.os.Build.MODEL); put("android", android.os.Build.VERSION.RELEASE)
            })
            put("settings", JSONObject().apply {
                val c = m.config
                put("source", c.source.name); put("videos", c.videoUris.size); put("max_speed", c.videoMaxSpeed)
                put("model", c.model.name); put("model_file", c.model.asset); put("backend_wanted", c.backend.name)
                put("backend_used", s.backend); put("conf", thr.toDouble()); put("iou", 0.45); put("floor", ProbeService.TRACE_FLOOR.toDouble())
                put("ble", c.bleEnabled); put("link_mode", c.linkMode.name.lowercase()); put("ble_real_detections", c.bleSendDetections); put("show_leds", c.showLeds); put("view", c.view.name.lowercase())
            })
            put("perf", JSONObject().apply {
                put("fps", num(s.fps)); put("pre_ms", num(s.preMs)); put("infer_ms", num(s.inferMs))
                put("post_ms", num(s.postMs)); put("delay_ms", num(s.delayMs)); put("frames", s.frames); put("stalls", s.stalls)
            }.also { o -> o.keys().asSequence().toList().forEach { k -> (o.opt(k) as? Double)?.let { if (it.isNaN()) o.put(k, JSONObject.NULL) } } })
            put("heat", JSONObject().apply {
                put("thermal_status", s.thermalStatus)
                put("headroom", if (s.headroom.isNaN()) JSONObject.NULL else s.headroom.toDouble())
                put("battery_c", if (s.batteryTempC.isNaN()) JSONObject.NULL else s.batteryTempC.toDouble())
                put("battery_pct", s.batteryPct); put("charging", s.charging)
                put("screen_on", s.screenOn); put("car_mode", s.carMode)
            })
            put("link", JSONObject().apply {
                val b = s.ble
                put("mode", s.linkMode); put("transport", b.transport); put("peer", b.peer)
                put("fallbacks", b.fallbacks); put("fallback_reason", b.fallbackReason)
                put("state", b.state); put("sent", b.sent); put("echoed", b.echoed); put("lost", b.lost)
                put("rtt_p95_ms", if (b.rttP95.isNaN()) JSONObject.NULL else b.rttP95.toDouble()); put("disconnects", b.disconnects)
                put("pi_status_age_ms", s.piAgeMs)
                s.pi?.let { p -> put("pi", JSONObject().apply {
                    put("flags", p.flags); put("last_seq", p.lastSeq); put("lost", p.lost); put("lit_targets", p.litTargets)
                    put("cpu_c", p.cpuTempC?.toDouble() ?: JSONObject.NULL); put("led_count", p.ledCount)
                }) }
            })
            put("trace", JSONObject().apply {
                put("file", m.traceFile); put("line", JSONObject(m.traceLine)); put("run", JSONObject(m.runLine))
            })
            put("before", JSONObject().apply {
                put("count", before.size)
                put("from_fi", before.firstOrNull()?.frameNo ?: JSONObject.NULL)
                put("to_fi", before.lastOrNull()?.frameNo ?: JSONObject.NULL)
                put("note", "small JPEGs (${RING_WIDTH} px wide, about 5 per second) and their trace lines in before.jsonl")
            })
        }
    }

    private fun put(ctx: Context, relPath: String, fileName: String, mime: String, body: (java.io.OutputStream) -> Unit) {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relPath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val r = ctx.contentResolver
        val uri = r.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: throw IllegalStateException("Could not create $relPath/$fileName")
        try {
            r.openOutputStream(uri)!!.use(body)
            values.clear(); values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            r.update(uri, values, null, null)
        } catch (t: Throwable) { r.delete(uri, null, null); throw t }
    }

    /** Keep only the newest [KEEP] report zips (only files this app created are visible here). */
    private fun prune(ctx: Context) {
        val dir = "${Environment.DIRECTORY_DOWNLOADS}/$BASE/"
        val zips = ArrayList<Pair<String, Long>>()
        ctx.contentResolver.query(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
            arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME),
            "${MediaStore.MediaColumns.RELATIVE_PATH} = ? AND ${MediaStore.MediaColumns.DISPLAY_NAME} LIKE 'report\\_%.zip' ESCAPE '\\'",
            arrayOf(dir), null,
        )?.use { c -> while (c.moveToNext()) zips.add(c.getString(1) to c.getLong(0)) }
        for ((_, id) in zips.sortedBy { it.first }.dropLast(KEEP)) { // names start with the local date and time
            try { ctx.contentResolver.delete(ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, id), null, null) } catch (_: Throwable) {}
        }
    }

    /**
     * Reports from v0.7-v0.14 were loose folders of pictures (Download/E-sight/reports/<name>/...).
     * Counts them, and deletes them when [delete] is true (only when MK presses the button).
     * Returns how many files there are (or were deleted).
     */
    fun oldLooseFiles(ctx: Context, delete: Boolean): Int {
        val prefix = "${Environment.DIRECTORY_DOWNLOADS}/$BASE/"
        val ids = ArrayList<Long>()
        ctx.contentResolver.query(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
            arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.RELATIVE_PATH),
            "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?", arrayOf("$prefix%/"), null,
        )?.use { c -> while (c.moveToNext()) if (c.getString(1) != prefix) ids.add(c.getLong(0)) }
        if (!delete) return ids.size
        var n = 0
        for (id in ids) try {
            n += ctx.contentResolver.delete(ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, id), null, null)
        } catch (_: Throwable) {}
        return n
    }
}

/** The uncalibrated LED estimate, shared by the overlay, the trace and reports (same as detection.py). */
object MainUiLed {
    fun estimate(centerXNorm: Float, count: Int): Int = OverlayView.estimateLed(centerXNorm, count)
}
