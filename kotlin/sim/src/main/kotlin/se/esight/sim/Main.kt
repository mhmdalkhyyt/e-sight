package se.esight.sim

import org.json.JSONArray
import org.json.JSONObject
import se.esight.core.Box
import se.esight.core.Brain
import se.esight.core.Content
import se.esight.core.Fate
import se.esight.core.RgbLetterboxer
import se.esight.core.Settings
import se.esight.core.Trace
import java.io.File
import java.io.PrintWriter
import java.time.Instant
import kotlin.system.exitProcess

private val LINE = "=".repeat(100)

fun main(argv: Array<String>) {
    val args = Args.parse(argv)
    var settings = args.settingsFile?.let { Settings.load(it) } ?: Settings.DEFAULT
    if (args.overrides.isNotEmpty()) settings = settings.overriding(args.overrides)
    val results = if (args.replay) replay(args, settings) else runVideos(args, settings)
    val total = ClipStats.total(results)
    println("-".repeat(100))
    println(total.line("     ", args.replay))
    println(total.calmLine())
    args.csv?.let { ClipStats.writeCsv(it, results); println("Per-clip CSV: $it") }
    args.trace?.let { println("Trace: $it") }
    exitProcess(0)
}

private fun header(args: Args, settings: Settings, what: String) {
    println(LINE)
    println("E-sight PC runner: the phone app's decision code (kotlin/core), $what")
    println(LINE)
    println("Setup:    PHONE  YOLO11n ${settings.modelSize}, conf ${settings.conf}, iou ${settings.iou}, max ${settings.maxDet} people, " +
        "no edge/size filters, bearing over ${settings.hfovDeg} deg, ${settings.ledCount} LEDs")
    println("Inputs:   ${args.inputs.size} file(s)  " + if (args.inputs.size == 1) "${args.inputs[0]}" else "from ${args.inputs.first().absoluteFile.parentFile}")
    println("Settings: ${settings.describe()}")
}

/** Video files through the model and the core. */
private fun runVideos(args: Args, settings: Settings): List<ClipStats> {
    val modelFile = File(args.modelDir, "yolo11n_${settings.modelSize}.onnx")
    if (!modelFile.isFile) Args.fail("Model not found: $modelFile (export it with kotlin/tools/export_onnx.py; the launcher does this for you)")
    header(args, settings, "on video files")
    println("Model:    $modelFile (ONNX copy of the phone's model, same weights; ONNX Runtime on the CPU)")
    println("Send:     " + (args.send?.let { "${it.first}:${it.second} (detection-link over UDP)" } ?: "off"))
    println(LINE)

    val brain = Brain(settings)
    val model = OnnxModel(modelFile)
    require(model.size == settings.modelSize) { "Model ${modelFile.name} has input ${model.size}, settings say ${settings.modelSize}" }
    val letterboxer = RgbLetterboxer(model.size)
    val trace = args.trace?.let { it.absoluteFile.parentFile?.mkdirs(); PrintWriter(it.bufferedWriter()) }
    val link = args.send?.let { LinkSender(it.first, it.second, settings.ttlMs, settings.linkVersion) }
    val start = System.nanoTime()
    fun ms() = (System.nanoTime() - start) / 1_000_000
    trace?.println("{\"t\":\"run\",\"v\":${Trace.VERSION},\"src\":\"pc\",\"utc\":\"${Instant.now()}\",\"app\":\"esight-sim\"," +
        "\"model\":\"N${settings.modelSize}\",\"backend\":\"onnx-cpu\",\"source\":\"video\",${Trace.settingsFields(settings)}}")
    val results = ArrayList<ClipStats>()
    try {
        args.inputs.forEachIndexed { ci, file ->
            val st = ClipStats(file.name)
            brain.reset() // new clip: no tracks carried over
            VideoReader(file).use { v ->
                trace?.println("{\"t\":\"clip\",\"ms\":${ms()},\"clip\":${ci + 1},\"of\":${args.inputs.size},\"name\":\"${Trace.esc(file.name)}\",\"w\":${v.width},\"h\":${v.height}}")
                val frameNs = 1e9 / v.fps
                val t0 = System.nanoTime()
                while (true) {
                    val f = v.read() ?: break
                    val lb = letterboxer.fill(f.pixels, v.width, v.height, v.width * 3, bgr = true, out = model.inputBuffer())
                    val ti = System.nanoTime()
                    model.run()
                    val inferMs = (System.nanoTime() - ti) / 1e6
                    val d = brain.decide(model.output, model.numAnchors, lb.content, f.ptsMs)
                    val seq = link?.send(d.wire, d.overflow) ?: -1
                    st.add(d, f.ptsMs, inferMs)
                    trace?.println("{\"t\":\"f\",\"ms\":${ms()},\"clip\":${ci + 1},\"fi\":${f.index},\"pts\":${f.ptsMs},\"inf\":${Trace.f1(inferMs.toFloat())}," +
                        "${Trace.decisionFields(d, lb.content)},\"seq\":$seq}")
                    trace?.let { t -> Trace.eventLines(d, "\"ms\":${ms()},\"clip\":${ci + 1},\"fi\":${f.index},\"pts\":${f.ptsMs}").forEach(t::println) }
                    if (args.realtime) {
                        val wait = ((t0 + (f.index + 1) * frameNs - System.nanoTime()) / 1e6).toLong()
                        if (wait > 0) Thread.sleep(wait)
                    }
                }
            }
            results += st
            println(st.line(String.format("[%d/%d]", ci + 1, args.inputs.size), false))
            println(st.calmLine())
        }
    } finally {
        trace?.close(); link?.close(); model.close()
    }
    return results
}

/**
 * Phone (or PC) traces through the core again, with the current settings. The trace holds every
 * box after NMS down to its log floor, so any detect.conf at or above that floor replays exactly.
 */
private fun replay(args: Args, settings: Settings): List<ClipStats> {
    header(args, settings, "replaying traces")
    println(LINE)
    val brain = Brain(settings)
    val unit = Content(0f, 0f, 1f, 1f)
    val out = args.trace?.let { it.absoluteFile.parentFile?.mkdirs(); PrintWriter(it.bufferedWriter()) }
    val results = ArrayList<ClipStats>()
    try {
        for (file in args.inputs) {
            var cur: ClipStats? = null
            var runConf = settings.conf
            var aspect: Float? = null
            fun finish() { cur?.let { results += it; println(it.line(String.format("[%d]", results.size), true)); println(it.calmLine()) }; cur = null }
            file.forEachLine { raw ->
                if (raw.isBlank()) return@forEachLine
                val o = try { JSONObject(raw) } catch (_: Exception) { return@forEachLine }
                when (o.optString("t")) {
                    "run" -> {
                        runConf = o.optDouble("conf", settings.conf.toDouble()).toFloat()
                        val floor = o.optDouble("floor", Double.NaN)
                        println("Trace ${file.name}: ${o.optString("src", "phone")} ${o.optString("app")} model ${o.optString("model")} " +
                            "on ${o.optString("backend")}, logged with conf $runConf, floor $floor")
                        if (!floor.isNaN() && settings.conf < floor) println("  ! detect.conf ${settings.conf} is below the trace's floor $floor: boxes under $floor were not logged")
                        out?.println(raw)
                    }
                    "clip" -> {
                        finish()
                        brain.reset()
                        val w = o.optDouble("w", 0.0); val h = o.optDouble("h", 0.0)
                        aspect = if (w > 0 && h > 0) (w / h).toFloat() else null
                        cur = ClipStats("${file.nameWithoutExtension}:${o.optString("name", "clip ${o.optInt("clip")}")}")
                        out?.println(raw)
                    }
                    "f" -> {
                        val st = cur ?: ClipStats(file.nameWithoutExtension).also { cur = it }
                        val det = o.optJSONArray("det") ?: JSONArray()
                        val boxes = ArrayList<Box>(det.length())
                        val loggedShown = ArrayList<String>()
                        for (k in 0 until det.length()) {
                            val a = det.getJSONArray(k)
                            val b = Box(a.getDouble(0).toFloat(), a.getDouble(1).toFloat(), a.getDouble(2).toFloat(), a.getDouble(3).toFloat(), a.getDouble(4).toFloat())
                            boxes += b
                            val fate = if (a.length() > 5) a.getString(5) else if (b.conf >= runConf) Fate.SHOWN else Fate.LOW
                            if (fate == Fate.SHOWN) loggedShown += key(b)
                        }
                        // Logged GPS speed replays as logged; assumed speed follows the current settings.
                        val spd = o.optJSONArray("spd")
                        val speed = if (spd != null && spd.optInt(1, 1) == 0 && !spd.isNull(0)) spd.getDouble(0).toFloat() else null
                        val d = brain.decide(boxes, unit, o.optLong("pts", 0), speed, aspect)
                        st.add(d, o.optLong("pts", 0), o.optDouble("inf", 0.0))
                        if (d.targets.map { key(it.box) }.sorted() != loggedShown.sorted()) st.changed++
                        if (out != null) {
                            val keep = JSONObject(raw)
                            for (k in listOf("det", "led", "tg", "trk", "spd")) keep.remove(k)
                            val s = keep.toString()
                            out.println(s.substring(0, s.length - 1) + "," + Trace.decisionFields(d, unit) + "}")
                            Trace.eventLines(d, "\"clip\":${o.optInt("clip")},\"fi\":${o.optInt("fi")},\"pts\":${o.optLong("pts", 0)}").forEach(out::println)
                        }
                    }
                    "ev" -> {} // recomputed above with the current settings
                    else -> out?.println(raw)
                }
            }
            finish()
        }
    } finally {
        out?.close()
    }
    return results
}

private fun key(b: Box) = "%.3f,%.3f,%.3f,%.3f".format(b.x1, b.y1, b.x2, b.y2)
