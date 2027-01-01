package se.esight.probe

import android.content.Context
import android.util.Log
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Two files per run in Android/data/se.esight.probe/files/logs/:
 * - probe_<time>.csv: one row every 10 s with the numbers that decide the spike
 * - probe_<time>_events.txt: anything that happened (start, camera state, stalls, BLE, heat steps)
 */
class ProbeLog(context: Context) {
    private val dir = logDir(context)
    val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
    val csv = File(dir, "probe_$stamp.csv")
    val events = File(dir, "probe_${stamp}_events.txt")
    // UTC with milliseconds, same format as the Pi's logs, so the two can be lined up.
    private val timeFmt = utcFormat()

    init {
        csv.writeText(
            "time,uptime_s,source,backend,model,fps,pre_ms,infer_ms,post_ms,delay_ms,persons_max,frames,stalls," +
                "thermal_status,thermal_headroom,battery_temp_c,battery_pct,charging,screen_on,car_mode," +
                "ble_state,ble_sent,ble_echoed,ble_lost,ble_busy,ble_rtt_p50_ms,ble_rtt_p95_ms,ble_rtt_max_ms,ble_disconnects," +
                "ble_send_rate,ble_seq,pi_status_age_ms,pi_flags,pi_last_seq,pi_rx_rate,pi_lost,pi_stale,pi_invalid,pi_cpu_temp_c,pi_lit_targets,pi_uptime_s,clip,link_mode,link_transport,link_fallbacks\n"
        )
    }

    @Synchronized
    fun event(msg: String) {
        Log.i("EsightProbe", msg)
        try {
            FileWriter(events, true).use { it.write("${timeFmt.format(Date())} $msg\n") }
        } catch (_: Throwable) {}
    }

    @Synchronized
    fun row(s: ProbeStats, personsMax: Int) {
        fun f(v: Float) = if (v.isNaN()) "" else String.format(Locale.US, "%.1f", v)
        fun f2(v: Float) = if (v.isNaN()) "" else String.format(Locale.US, "%.3f", v)
        val b = s.ble
        val line = listOf(
            timeFmt.format(Date()), s.uptimeS.toString(), s.source, s.backend, s.model,
            f(s.fps), f(s.preMs), f(s.inferMs), f(s.postMs), f(s.delayMs), personsMax.toString(), s.frames.toString(), s.stalls.toString(),
            s.thermalStatus.toString(), f2(s.headroom), f(s.batteryTempC), s.batteryPct.toString(), s.charging.toString(),
            s.screenOn.toString(), s.carMode.toString(),
            b.state.replace(',', ' '), b.sent.toString(), b.echoed.toString(), b.lost.toString(), b.busy.toString(),
            f(b.rttP50), f(b.rttP95), f(b.rttMax), b.disconnects.toString(),
            f(s.bleSendRate), s.bleSeq.toString(), s.piAgeMs.toString(),
            s.pi?.flags?.toString() ?: "", s.pi?.lastSeq?.toString() ?: "", s.pi?.let { f(it.rxRate) } ?: "",
            s.pi?.lost?.toString() ?: "", s.pi?.stale?.toString() ?: "", s.pi?.invalid?.toString() ?: "",
            s.pi?.cpuTempC?.let { f(it) } ?: "", s.pi?.litTargets?.toString() ?: "", s.pi?.uptimeS?.toString() ?: "",
            s.clip.replace(',', ' '), s.linkMode, b.transport, b.fallbacks.toString(),
        ).joinToString(",")
        try {
            FileWriter(csv, true).use { it.write(line + "\n") }
        } catch (_: Throwable) {}
    }

    companion object {
        fun utcFormat() = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }

        fun logDir(context: Context) = File(context.getExternalFilesDir(null), "logs").also { it.mkdirs() }

        /** Append one line to a crash/exit file right away (used when the process may be dying). */
        fun writeNow(context: Context, name: String, text: String) {
            try { File(logDir(context), name).appendText(text) } catch (_: Throwable) {}
        }

        /** Running logs are capped at this size; the oldest files go first. */
        private const val MAX_LOG_BYTES = 50L * 1024 * 1024

        /** Delete the oldest log files until the folder is under [MAX_LOG_BYTES]. */
        fun prune(context: Context) {
            val files = logDir(context).listFiles()?.sortedBy { it.lastModified() } ?: return
            var total = files.sumOf { it.length() }
            for (f in files) {
                if (total <= MAX_LOG_BYTES) break
                total -= f.length()
                f.delete()
            }
        }

        fun allLogs(context: Context): List<File> =
            File(context.getExternalFilesDir(null), "logs").listFiles()?.sortedBy { it.name } ?: emptyList()
    }
}
