package se.esight.sim

import java.io.File

/** Command line of the PC runner. */
class Args(
    val inputs: List<File>,
    val replay: Boolean,
    val settingsFile: File?,
    val overrides: Map<String, String>,
    val modelDir: File,
    val send: Pair<String, Int>?,
    val realtime: Boolean,
    val trace: File?,
    val csv: File?,
) {
    companion object {
        val USAGE = """
            E-sight PC runner: puts video clips through the phone app's decision code (kotlin/core)
            and the same YOLO11n model, and reports numbers per clip and in total. No window: the
            phone app is the visual simulator.

            Usage: esight-sim [options] VIDEO_OR_FOLDER [...]
                   esight-sim --replay [options] TRACE.jsonl [...]

              VIDEO_OR_FOLDER   a video file, or a folder: every video in it, in name order
              --replay          inputs are phone (or PC) traces: re-run their logged boxes through the
                                core with the current settings and report what changes
              --settings FILE   settings on top of the shared defaults (keys as in esight.properties)
              --set KEY=VALUE   change one setting for this run, e.g. --set detect.conf=0.4
              --models DIR      where yolo11n_<size>.onnx lives (default: models)
              --trace FILE      write an esight-trace v1 file (same format as the phone's trace)
              --csv FILE        write the per-clip results as CSV
              --send HOST[:PORT] send each frame's people to an LED node (led_node.py) over UDP, port 5005 by default
              --realtime        play at video speed (useful with --send to watch the LED node)
        """.trimIndent()

        private val VIDEO_EXT = setOf("mp4", "mov", "mkv", "avi", "m4v", "webm", "mpg", "mpeg", "ts")

        fun parse(argv: Array<String>): Args {
            val inputs = ArrayList<File>()
            var replay = false
            var settings: File? = null
            val overrides = LinkedHashMap<String, String>()
            var models = File(System.getenv("ESIGHT_MODELS") ?: "models")
            var send: Pair<String, Int>? = null
            var realtime = false
            var trace: File? = null
            var csv: File? = null
            val raw = ArrayList<File>()
            var i = 0
            fun value(): String = argv.getOrNull(++i) ?: fail("${argv[i - 1]} needs a value")
            while (i < argv.size) {
                when (val a = argv[i]) {
                    "-h", "--help" -> { println(USAGE); kotlin.system.exitProcess(0) }
                    "--replay" -> replay = true
                    "--settings" -> settings = File(value())
                    "--set" -> {
                        val kv = value()
                        val eq = kv.indexOf('=')
                        if (eq <= 0) fail("--set wants KEY=VALUE, got '$kv'")
                        overrides[kv.substring(0, eq).trim()] = kv.substring(eq + 1)
                    }
                    "--models" -> models = File(value())
                    "--send" -> {
                        val v = value()
                        val c = v.lastIndexOf(':')
                        send = if (c > 0) v.substring(0, c) to (v.substring(c + 1).toIntOrNull() ?: fail("bad port in $v")) else v to 5005
                    }
                    "--realtime" -> realtime = true
                    "--trace" -> trace = File(value())
                    "--csv" -> csv = File(value())
                    else -> if (a.startsWith("--")) fail("Unknown option $a") else raw += File(a)
                }
                i++
            }
            for (f in raw) inputs += expand(f, if (replay) setOf("jsonl") else VIDEO_EXT)
            if (inputs.isEmpty()) fail(if (replay) "No trace given (or the folder has no .jsonl files)." else "No video given (or the folder has no videos).")
            return Args(inputs, replay, settings, overrides, models, send, realtime, trace, csv)
        }

        /** A file stays as it is; a folder becomes its matching files in natural name order (video_2 before video_10). */
        private fun expand(f: File, ext: Set<String>): List<File> {
            if (!f.exists()) fail("Not found: $f")
            if (f.isFile) return listOf(f)
            val list = f.listFiles { x -> x.isFile && x.extension.lowercase() in ext }?.toList().orEmpty()
            return list.sortedWith(compareBy(NaturalOrder) { it.name })
        }

        fun fail(msg: String): Nothing {
            System.err.println("esight-sim: $msg\n")
            System.err.println(USAGE)
            kotlin.system.exitProcess(2)
        }
    }
}

/** Compares names with embedded numbers by value. */
object NaturalOrder : Comparator<String> {
    private val parts = Regex("\\d+|\\D+")
    override fun compare(a: String, b: String): Int {
        val pa = parts.findAll(a.lowercase()).map { it.value }.toList()
        val pb = parts.findAll(b.lowercase()).map { it.value }.toList()
        for (k in 0 until minOf(pa.size, pb.size)) {
            val x = pa[k]; val y = pb[k]
            val c = if (x[0].isDigit() && y[0].isDigit()) x.toBigInteger().compareTo(y.toBigInteger()) else x.compareTo(y)
            if (c != 0) return c
        }
        return pa.size - pb.size
    }
}
