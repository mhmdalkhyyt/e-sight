package se.esight.probe

import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * Connection debug screen: the whole system on one page, refreshed every second.
 * PHONE (detection and heat), LINK (Bluetooth to the Pi) and PI (what the Pi reports back).
 * Every line starts with OK / WARN / BAD / -- so problems stand out at a glance.
 */
class DebugActivity : ComponentActivity() {
    private lateinit var text: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = Ui.dpi(this, 24)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(Ui.BG); setPadding(pad, pad, pad, 0)
        }
        val header = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = android.view.Gravity.CENTER_VERTICAL }
        header.addView(Ui.text(this, "System status", 24f, Ui.TEXT, bold = true), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(Ui.pillButton(this, "Close") { finish() })
        root.addView(header)
        text = TextView(this).apply { setTextColor(Ui.TEXT); typeface = Typeface.MONOSPACE; textSize = 14f; setLineSpacing(0f, 1.15f) }
        root.addView(ScrollView(this).apply {
            background = Ui.rounded(Ui.SURFACE, Ui.dp(this@DebugActivity, 24f))
            setPadding(pad, 0, pad, pad)
            addView(text)
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = pad; bottomMargin = pad })
        setContentView(root)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                ProbeState.stats.collect { text.text = renderStatus(it) }
            }
        }
    }

}

/** The debug page text, also used by the screenshot test. */
fun renderStatus(s: ProbeStats): CharSequence = DebugText.render(s)

private object DebugText {
    private enum class Lvl(val tag: String, val color: Int) {
        OK("OK  ", Ui.OK), WARN("WARN", Ui.WARN), BAD("BAD ", Ui.BAD), NA("--  ", Ui.MUTED)
    }

    fun render(s: ProbeStats): CharSequence {
        val sb = SpannableStringBuilder()
        fun header(t: String) {
            val st = sb.length
            sb.append("\n$t\n")
            sb.setSpan(StyleSpan(Typeface.BOLD), st, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.setSpan(ForegroundColorSpan(Ui.PRIMARY), st, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        fun line(l: Lvl, label: String, value: String) {
            val st = sb.length
            sb.append(l.tag)
            sb.setSpan(ForegroundColorSpan(l.color), st, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.append(" ${label.padEnd(18)} $value\n")
        }
        fun f(v: Float, d: Int = 1) = if (v.isNaN()) "-" else String.format(Locale.US, "%.${d}f", v)

        // ---------------- PHONE ----------------
        header("PHONE  ${android.os.Build.MODEL}")
        if (!s.running) {
            line(Lvl.NA, "probe", "stopped (press START on the main screen)")
        } else {
            line(if (s.status.startsWith("STALL") || s.status.contains("failed")) Lvl.BAD else Lvl.OK, "probe", "${s.status}, up ${s.uptimeS / 60} min ${s.uptimeS % 60} s")
            line(Lvl.OK, "source / runs on", "${s.source} / ${s.backend} / ${s.model}")
            line(when { s.fps >= 15 -> Lvl.OK; s.fps >= 10 -> Lvl.WARN; else -> Lvl.BAD }, "detection FPS", f(s.fps))
            line(Lvl.OK, "ms per frame", "prep ${f(s.preMs)}  model ${f(s.inferMs)}  post ${f(s.postMs)}")
            line(when { s.delayMs.isNaN() -> Lvl.NA; s.delayMs <= 100 -> Lvl.OK; s.delayMs <= 200 -> Lvl.WARN; else -> Lvl.BAD },
                "delay", "${f(s.delayMs, 0)} ms (${s.delayLabel})")
            line(Lvl.OK, "persons now", "${s.persons}")
            line(if (s.stalls == 0) Lvl.OK else Lvl.BAD, "camera stalls", "${s.stalls}")
        }
        line(when { s.thermalStatus <= 1 -> Lvl.OK; s.thermalStatus == 2 -> Lvl.WARN; else -> Lvl.BAD },
            "heat status", "${s.thermalStatus} (0 none, 2 moderate, 3 severe)  headroom ${f(s.headroom, 2)}")
        line(when { s.batteryTempC.isNaN() -> Lvl.NA; s.batteryTempC < 40 -> Lvl.OK; s.batteryTempC < 45 -> Lvl.WARN; else -> Lvl.BAD },
            "battery", "${f(s.batteryTempC)} C  ${s.batteryPct}%  ${if (s.charging) "charging" else "not charging"}")
        line(Lvl.OK, "screen / Auto", "screen ${if (s.screenOn) "on" else "off"}, Android Auto ${if (s.carMode) "connected" else "not connected"}")

        // ---------------- LINK ----------------
        val b = s.ble
        val linkTitle = when (s.linkMode) {
            "usb" -> "USB cable"
            "auto" -> "Auto -> ${b.transport.uppercase(Locale.US)}" + if (b.fallbacks > 0) ", ${b.fallbacks} fallback" else ""
            "ble" -> "Bluetooth LE"
            else -> if (b.state == "off") "off" else b.transport.uppercase(Locale.US)
        }
        header("LINK  phone -> Pi ($linkTitle)")
        if (b.state == "off") {
            line(Lvl.NA, "pi link", "off (choose Bluetooth, USB, or Auto in Settings)")
        } else {
            val detail = when (b.transport) {
                "usb" -> if (b.peer.isNotEmpty()) "  Pi ${b.peer}" else ""
                else -> "  MTU ${b.mtu}"
            }
            line(if (b.state == "connected") Lvl.OK else Lvl.BAD, "state", "${b.state}$detail")
            if (s.linkMode == "auto") {
                line(Lvl.OK, "transports", "BT: ${b.bleState.ifEmpty { "-" }}  |  USB: ${b.usbState.ifEmpty { "-" }}")
                if (b.fallbacks > 0 || b.fallbackReason.isNotEmpty()) {
                    line(Lvl.WARN, "fallback", "${b.fallbacks} switch(es), last: ${b.fallbackReason}")
                }
            }
            line(when { b.state != "connected" -> Lvl.NA; s.bleSendRate >= 25 -> Lvl.OK; else -> Lvl.WARN },
                "sending", "${f(s.bleSendRate)} msg/s, seq ${s.bleSeq}")
            val lostPct = if (b.sent > 0) 100f * b.lost / b.sent else Float.NaN
            line(when { lostPct.isNaN() -> Lvl.NA; lostPct < 1 -> Lvl.OK; lostPct < 5 -> Lvl.WARN; else -> Lvl.BAD },
                "lost (no echo)", "${b.lost} of ${b.sent} (${f(lostPct, 2)} %), busy ${b.busy}")
            line(when { b.rttP95.isNaN() -> Lvl.NA; b.rttP95 <= 60 -> Lvl.OK; b.rttP95 <= 120 -> Lvl.WARN; else -> Lvl.BAD },
                "round trip", "p50 ${f(b.rttP50)}  p95 ${f(b.rttP95)}  max ${f(b.rttMax)} ms (one way ~ half)")
            line(if (b.disconnects == 0) Lvl.OK else Lvl.WARN, "disconnects", "${b.disconnects}")
        }

        // ---------------- PI ----------------
        header("PI  (status the Pi sends once a second)")
        val p = s.pi
        when {
            b.state == "off" -> line(Lvl.NA, "pi", "unknown, Pi link is off")
            b.state != "connected" -> line(Lvl.BAD, "pi", "not connected")
            !s.piHasStatus -> line(Lvl.NA, "pi", "connected, but this Pi software sends no status (spike echo script?)")
            p == null -> line(Lvl.WARN, "pi", "connected, waiting for the first status")
            else -> {
                line(if (s.piAgeMs <= 2500) Lvl.OK else Lvl.BAD, "last status", "${s.piAgeMs} ms ago, Pi up ${p.uptimeS / 3600} h ${p.uptimeS / 60 % 60} min")
                line(if (p.linkUp) Lvl.OK else Lvl.BAD, "Pi sees link", if (p.linkUp) "up" else "down (no valid message within timeout)")
                line(if (p.rxRate >= 25) Lvl.OK else Lvl.WARN, "Pi receives", "${f(p.rxRate)} msg/s, last seq ${p.lastSeq} (phone at ${s.bleSeq})")
                line(if (p.lost == 0 && p.invalid == 0) Lvl.OK else Lvl.WARN, "Pi counted", "lost ${p.lost}  stale ${p.stale}  invalid ${p.invalid}")
                val cpuC = p.cpuTempC
                line(when { cpuC == null -> Lvl.NA; cpuC < 70 -> Lvl.OK; cpuC < 80 -> Lvl.WARN; else -> Lvl.BAD },
                    "CPU temperature", p.cpuTempC?.let { "${f(it)} C" } ?: "unknown")
                line(when { p.underVoltageNow || p.tempLimitNow -> Lvl.BAD; p.underVoltageSinceBoot || p.throttledNow -> Lvl.WARN; else -> Lvl.OK },
                    "power", "undervoltage ${if (p.underVoltageNow) "NOW" else "no"} (since boot ${if (p.underVoltageSinceBoot) "yes" else "no"}), " +
                        "throttled ${if (p.throttledNow) "yes" else "no"}, temp limit ${if (p.tempLimitNow) "yes" else "no"}")
                line(if (p.stripError) Lvl.BAD else Lvl.OK, "LED strip",
                    (if (p.stripError) "ERROR" else "ok") + (if (p.simulatedStrip) " (simulated, --test)" else "") + (if (p.idleMarker) ", idle marker on" else ""))
                val n = p.ledCount.coerceIn(1, 64)
                val bar = (0 until n).joinToString("") { if (it in p.lit) "#" else "." }
                line(Lvl.OK, "LEDs lit", "${p.litTargets} of ${p.ledCount}")
                sb.append("     [$bar]\n")
            }
        }
        return sb
    }
}
