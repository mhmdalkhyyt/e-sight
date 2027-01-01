package se.esight.probe

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.Locale

/**
 * Main screen. Glanceable by design: the picture with amber boxes, one status line, the number of
 * people, and one big start/stop button. Everything technical lives in the settings and debug
 * sheet behind the gear button, so nothing on the main screen invites a long look while driving.
 */
class MainUi(private val ctx: Context) {
    // Callbacks wired by the activity.
    var onStartStop: () -> Unit = {}
    var onSource: (Source) -> Unit = {}
    var onPickVideo: () -> Unit = {}
    var onPickFolder: () -> Unit = {}
    var onSkip: (Int) -> Unit = {}
    var onModel: (ModelChoice) -> Unit = {}
    var onBackend: (Backend) -> Unit = {}
    var onMaxSpeed: (Boolean) -> Unit = {}
    var onMaxFps: (Int) -> Unit = {}
    var onLinkMode: (LinkMode) -> Unit = {}
    var onBleReal: (Boolean) -> Unit = {}
    var onShowLeds: (Boolean) -> Unit = {}
    var onDebug: () -> Unit = {}
    var onSaveDump: () -> Unit = {}
    var onCleanOldReports: () -> Unit = {}
    var onShareDump: () -> Unit = {}
    /** "Something's wrong here": save a report of this moment. */
    var onMark: () -> Unit = {}

    private fun dp(v: Int) = Ui.dpi(ctx, v)

    val root = FrameLayout(ctx).apply { setBackgroundColor(Ui.BG) }
    val overlay = OverlayView(ctx)

    private val dot = View(ctx)
    private val statusText = Ui.text(ctx, "Ready", 18f, Ui.TEXT, bold = true)
    private val statusSub = Ui.text(ctx, "", 13f, Ui.MUTED)
    private val peopleIcon = IconView(ctx, IconView.Kind.PERSON, Ui.MUTED)
    private val peopleText = Ui.text(ctx, "0", 32f, Ui.MUTED, bold = true)
    private val heatText = Ui.text(ctx, "", 13f, Ui.MUTED)
    private val startIcon = IconView(ctx, IconView.Kind.PLAY, Ui.ON_PRIMARY)
    private val startBtn = FrameLayout(ctx)

    private val scrim = View(ctx)
    private val sheet = LinearLayout(ctx)
    private var sheetOpen = false

    private lateinit var sourceSeg: Segmented
    private lateinit var videoBtn: TextView
    private lateinit var playlistText: TextView
    private val clipChip = LinearLayout(ctx)
    private val markBtn = FrameLayout(ctx)
    private val clipText = Ui.text(ctx, "", 15f, Ui.TEXT, bold = true)
    private lateinit var modelSeg: Segmented
    private lateinit var backendSeg: Segmented
    private lateinit var maxSpeedRow: SwitchRow
    private lateinit var fpsSeg: Segmented
    private lateinit var linkModeSeg: Segmented
    private lateinit var bleRealRow: SwitchRow
    private lateinit var ledsRow: SwitchRow
    private val details = Ui.text(ctx, "", 12f, Ui.MUTED).apply { typeface = Typeface.MONOSPACE }

    private val pulse = ObjectAnimator.ofFloat(dot, "alpha", 1f, 0.35f).apply {
        duration = 900; repeatMode = ValueAnimator.REVERSE; repeatCount = ValueAnimator.INFINITE
    }

    init {
        root.addView(overlay, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        buildStatus()
        buildPeople()
        buildButtons()
        buildSheet()
    }

    private fun glass() = Ui.rounded(Color.argb(0xD9, 0x15, 0x1A, 0x21), Ui.dp(ctx, 24f))

    private fun buildStatus() {
        val pill = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            background = glass(); setPadding(dp(18), dp(12), dp(22), dp(12))
        }
        dot.background = Ui.rounded(Ui.MUTED, Ui.dp(ctx, 6f))
        pill.addView(dot, LinearLayout.LayoutParams(dp(12), dp(12)).apply { rightMargin = dp(12) })
        val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        col.addView(statusText)
        col.addView(statusSub, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(4) })
        pill.addView(col)
        root.addView(pill, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.START).apply {
            leftMargin = dp(20); topMargin = dp(20)
        })
    }

    private fun buildPeople() {
        val chip = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            background = glass(); setPadding(dp(14), dp(10), dp(22), dp(10))
        }
        chip.addView(peopleIcon, LinearLayout.LayoutParams(dp(40), dp(40)))
        chip.addView(peopleText, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { leftMargin = dp(6) })
        chip.addView(heatText, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { leftMargin = dp(18) })
        root.addView(chip, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.START).apply {
            leftMargin = dp(20); bottomMargin = dp(20)
        })
    }

    private fun buildButtons() {
        val gear = FrameLayout(ctx).apply {
            background = Ui.ripple(Ui.rounded(Color.argb(0xD9, 0x15, 0x1A, 0x21), Ui.dp(ctx, 38f)))
            isClickable = true; contentDescription = "Settings and debug"
            setOnClickListener { openSheet() }
            addView(IconView(ctx, IconView.Kind.GEAR, Ui.TEXT), FrameLayout.LayoutParams(dp(40), dp(40), Gravity.CENTER))
        }
        root.addView(gear, FrameLayout.LayoutParams(dp(76), dp(76), Gravity.TOP or Gravity.END).apply {
            rightMargin = dp(20); topMargin = dp(20)
        })
        startBtn.apply {
            isClickable = true; contentDescription = "Start or stop"
            elevation = Ui.dp(ctx, 6f)
            setOnClickListener { onStartStop() }
            addView(startIcon, FrameLayout.LayoutParams(dp(56), dp(56), Gravity.CENTER))
        }
        root.addView(startBtn, FrameLayout.LayoutParams(dp(96), dp(96), Gravity.BOTTOM or Gravity.END).apply {
            rightMargin = dp(20); bottomMargin = dp(20)
        })
        styleStart(false)

        // "Something's wrong here": one tap saves a report (frame, screen, reasons) of this moment.
        markBtn.apply {
            background = Ui.ripple(Ui.rounded(Color.argb(0xD9, 0x15, 0x1A, 0x21), Ui.dp(ctx, 38f)))
            isClickable = true; contentDescription = "Something's wrong here: save a report"
            setOnClickListener { onMark() }
            visibility = View.GONE
            addView(IconView(ctx, IconView.Kind.FLAG, Ui.PERSON), FrameLayout.LayoutParams(dp(40), dp(40), Gravity.CENTER))
        }
        root.addView(markBtn, FrameLayout.LayoutParams(dp(76), dp(76), Gravity.BOTTOM or Gravity.END).apply {
            rightMargin = dp(30); bottomMargin = dp(132)
        })

        // Playlist control, only in video mode: previous / clip name / next.
        clipChip.apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            background = glass(); setPadding(dp(4), dp(4), dp(4), dp(4)); visibility = View.GONE
        }
        fun skipBtn(label: String, delta: Int) = Ui.text(ctx, label, 22f, Ui.TEXT, bold = true).apply {
            gravity = Gravity.CENTER; isClickable = true
            background = Ui.ripple(Ui.rounded(Ui.SURFACE_HI, Ui.dp(ctx, 28f)))
            contentDescription = if (delta > 0) "Next clip" else "Previous clip"
            setOnClickListener { onSkip(delta) }
        }
        clipChip.addView(skipBtn("‹", -1), LinearLayout.LayoutParams(dp(64), dp(64)))
        clipChip.addView(clipText, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { leftMargin = dp(14); rightMargin = dp(14) })
        clipChip.addView(skipBtn("›", 1), LinearLayout.LayoutParams(dp(64), dp(64)))
        root.addView(clipChip, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
            topMargin = dp(20)
        })
    }

    private fun styleStart(running: Boolean) {
        startBtn.background = Ui.ripple(Ui.rounded(if (running) Ui.BAD else Ui.PRIMARY, Ui.dp(ctx, 48f)))
        startIcon.icon = if (running) IconView.Kind.STOP else IconView.Kind.PLAY
        startIcon.color = if (running) Color.WHITE else Ui.ON_PRIMARY
        startIcon.invalidate()
    }

    private fun section(parent: LinearLayout, title: String) {
        parent.addView(Ui.text(ctx, title.uppercase(Locale.US), 12f, Ui.PRIMARY, bold = true).apply { letterSpacing = 0.12f },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(24); bottomMargin = dp(10) })
    }

    private fun add(parent: LinearLayout, v: View, top: Int = 8) =
        parent.addView(v, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(top) })

    private fun buildSheet() {
        scrim.setBackgroundColor(Ui.SCRIM)
        scrim.alpha = 0f; scrim.visibility = View.GONE
        scrim.setOnClickListener { closeSheet() }
        root.addView(scrim, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        sheet.orientation = LinearLayout.VERTICAL
        sheet.background = Ui.rounded(Ui.SURFACE, Ui.dp(ctx, 28f))
        sheet.elevation = Ui.dp(ctx, 12f)
        sheet.setPadding(dp(24), dp(16), dp(16), dp(8))

        val header = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        header.addView(Ui.text(ctx, "Settings & debug", 22f, Ui.TEXT, bold = true), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        header.addView(FrameLayout(ctx).apply {
            background = Ui.ripple(Ui.rounded(Ui.SURFACE_HI, Ui.dp(ctx, 28f)))
            isClickable = true; contentDescription = "Close"
            setOnClickListener { closeSheet() }
            addView(IconView(ctx, IconView.Kind.CLOSE, Ui.TEXT), FrameLayout.LayoutParams(dp(32), dp(32), Gravity.CENTER))
        }, LinearLayout.LayoutParams(dp(56), dp(56)))
        sheet.addView(header)

        val body = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; setPadding(0, 0, dp(8), dp(24)) }
        sheet.addView(ScrollView(ctx).apply { isVerticalScrollBarEnabled = false; addView(body) },
            LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        section(body, "Source")
        sourceSeg = Segmented(ctx, listOf("Camera", "Video file")) { onSource(if (it == 0) Source.CAMERA else Source.VIDEO) }
        add(body, sourceSeg, 0)
        val pickRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        videoBtn = Ui.pillButton(ctx, "Choose videos…") { onPickVideo() }
        pickRow.addView(videoBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { rightMargin = dp(6) })
        pickRow.addView(Ui.pillButton(ctx, "Choose folder…") { onPickFolder() }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { leftMargin = dp(6) })
        add(body, pickRow, 12)
        playlistText = Ui.text(ctx, "", 13f, Ui.MUTED)
        add(body, playlistText, 10)
        maxSpeedRow = SwitchRow(ctx, "Max speed", "Video only: every frame, to heat-test the phone") { onMaxSpeed(it) }
        add(body, maxSpeedRow)

        section(body, "Detection model")
        modelSeg = Segmented(ctx, listOf("640 px", "320 px")) { onModel(ModelChoice.entries[it]) }
        add(body, modelSeg, 0)
        section(body, "Runs on")
        backendSeg = Segmented(ctx, listOf("NPU", "GPU", "CPU")) { onBackend(Backend.entries[it]) }
        add(body, backendSeg, 0)
        section(body, "Detections per second")
        fpsSeg = Segmented(ctx, FPS_CHOICES.map { "$it" }) { onMaxFps(FPS_CHOICES[it]) }
        add(body, fpsSeg, 0)
        add(body, Ui.text(ctx, "Fewer = less CPU and heat. 20 is plenty for the LED strip; 30 uses every camera frame.", 12f, Ui.MUTED), 8)

        section(body, "Pi link")
        linkModeSeg = Segmented(ctx, LinkMode.entries.map { it.label }) { onLinkMode(LinkMode.entries[it]) }
        add(body, linkModeSeg, 0)
        add(body, Ui.text(ctx, "USB uses a cable + Android USB tethering. Auto uses Bluetooth and falls back to USB if it drops or slows.", 12f, Ui.MUTED), 8)
        bleRealRow = SwitchRow(ctx, "Send real detections", "Off: dummy pattern for timing") { onBleReal(it) }
        add(body, bleRealRow, 6)

        section(body, "Debug")
        ledsRow = SwitchRow(ctx, "Show LED targets", "Writes which LED each person lights; estimate unless the Pi reports it") { onShowLeds(it) }
        add(body, ledsRow, 0)

        section(body, "Tools")
        add(body, Ui.pillButton(ctx, "Open debug screen", filled = true) { onDebug() }, 0)
        add(body, Ui.pillButton(ctx, "Save log dump to Download/E-sight") { onSaveDump() }, 12)
        add(body, Ui.pillButton(ctx, "Share log dump") { onShareDump() }, 12)
        add(body, Ui.pillButton(ctx, "Remove old loose report pictures") { onCleanOldReports() }, 12)
        add(body, Ui.text(ctx, "Reports are now one zip each in Download/E-sight/reports. This removes only the picture folders older versions left there, after asking.", 12f, Ui.MUTED), 8)

        section(body, "Live details")
        add(body, details, 0)
        add(body, Ui.text(ctx, "App " + try { LogDump.buildLabel(ctx) } catch (_: Throwable) { "?" }, 12f, Ui.MUTED), 16)

        sheet.visibility = View.GONE
        root.addView(sheet, FrameLayout.LayoutParams(dp(440), MATCH_PARENT, Gravity.END).apply {
            topMargin = dp(12); bottomMargin = dp(12); rightMargin = dp(12)
        })
    }

    fun openSheet(animate: Boolean = true) {
        if (sheetOpen) return
        sheetOpen = true
        scrim.visibility = View.VISIBLE; sheet.visibility = View.VISIBLE
        if (animate) {
            sheet.translationX = Ui.dp(ctx, 460f)
            sheet.animate().translationX(0f).setDuration(220).setInterpolator(android.view.animation.DecelerateInterpolator(2f)).start()
            scrim.animate().alpha(1f).setDuration(220).start()
        } else {
            sheet.translationX = 0f; scrim.alpha = 1f
        }
    }

    fun closeSheet(): Boolean {
        if (!sheetOpen) return false
        sheetOpen = false
        sheet.animate().translationX(Ui.dp(ctx, 460f)).setDuration(180).withEndAction { sheet.visibility = View.GONE }.start()
        scrim.animate().alpha(0f).setDuration(180).withEndAction { scrim.visibility = View.GONE }.start()
        return true
    }

    fun bindConfig(c: ProbeConfig) {
        sourceSeg.selected = if (c.source == Source.CAMERA) 0 else 1
        playlistText.text = when (c.videoUris.size) {
            0 -> "No videos chosen. Pick one or more files, or a whole folder (played in order, looped)."
            1 -> "1 video: ${ProbeState.displayName(ctx, c.videoUris[0])}"
            else -> "${c.videoUris.size} videos, played in order and looped: ${ProbeState.displayName(ctx, c.videoUris[0])} …"
        }
        modelSeg.selected = c.model.ordinal
        backendSeg.selected = c.backend.ordinal
        maxSpeedRow.checked = c.videoMaxSpeed
        fpsSeg.selected = FPS_CHOICES.indexOf(c.maxFps).coerceAtLeast(0)
        linkModeSeg.selected = c.linkMode.ordinal
        bleRealRow.checked = c.bleSendDetections
        ledsRow.checked = c.showLeds
        overlay.showLeds = c.showLeds
        overlay.invalidate()
    }

    fun bindFrame(f: ProbeFrame?) { overlay.frame = f; overlay.invalidate() }

    fun bindStats(s: ProbeStats) {
        styleStart(s.running)
        val (color, title) = when {
            !s.running -> Ui.MUTED to "Ready"
            s.status.startsWith("STALL") -> Ui.BAD to "No frames"
            s.status.contains("failed", true) || s.status.contains("Choose", true) -> Ui.BAD to s.status
            s.status.startsWith("Loading") || s.status.startsWith("Start") -> Ui.WARN to s.status.removeSuffix("…").plus("…")
            else -> Ui.OK to "Detecting"
        }
        dot.background = Ui.rounded(color, Ui.dp(ctx, 6f))
        if (s.running && color == Ui.OK) { if (!pulse.isStarted) pulse.start() } else { pulse.cancel(); dot.alpha = 1f }
        statusText.text = title
        statusSub.text = if (s.running) "${s.fps.toInt()} fps · ${s.backend} · ${if (s.source == "camera") "Camera" else "Video"} · ${s.model.replace("N", "")} px"
            else "Press the start button"
        val n = s.persons
        peopleText.text = n.toString()
        val pc = if (s.running && n > 0) Ui.PERSON else Ui.MUTED
        peopleText.setTextColor(pc); peopleIcon.color = pc; peopleIcon.invalidate()
        val heatColor = when { s.thermalStatus <= 1 -> Ui.OK; s.thermalStatus == 2 -> Ui.WARN; else -> Ui.BAD }
        heatText.text = when { s.thermalStatus <= 1 -> "Heat OK"; s.thermalStatus == 2 -> "Warm"; else -> "Hot!" }
        heatText.setTextColor(heatColor)
        details.text = detailsText(s)
        clipChip.visibility = if (s.running && s.clip.isNotEmpty()) View.VISIBLE else View.GONE
        markBtn.visibility = if (s.running) View.VISIBLE else View.GONE
        clipText.text = s.clip.let { if (it.length > 34) it.take(33) + "…" else it }
        // Real LEDs from the Pi status, only when fresh.
        overlay.piLit = if (s.pi != null && s.piAgeMs in 0..2500) s.pi.lit else null
        overlay.piLedCount = s.pi?.ledCount ?: 60
    }

    private fun detailsText(s: ProbeStats): String {
        fun f(v: Float, d: Int = 1) = if (v.isNaN()) "-" else String.format(Locale.US, "%.${d}f", v)
        val b = s.ble
        return buildString {
            append("status   ${s.status}\n")
            append("source   ${s.source} on ${s.backend}, ${s.model}\n")
            append("fps      ${f(s.fps)}   persons ${s.persons}\n")
            append("ms       prep ${f(s.preMs)} model ${f(s.inferMs)} post ${f(s.postMs)}\n")
            append("delay    ${f(s.delayMs, 0)} ms (${s.delayLabel})\n")
            append("frames   ${s.frames}  stalls ${s.stalls}  up ${s.uptimeS / 60}m${s.uptimeS % 60}s\n")
            append("heat     status ${s.thermalStatus} headroom ${f(s.headroom, 2)}\n")
            append("battery  ${f(s.batteryTempC)} C ${s.batteryPct}% ${if (s.charging) "charging" else ""}\n")
            append("screen   ${if (s.screenOn) "on" else "off"}  Android Auto ${if (s.carMode) "on" else "off"}\n")
            val fb = if (b.fallbacks > 0) " fb ${b.fallbacks}" else ""
            append("link     ${s.linkMode}/${b.transport} ${b.state} sent ${b.sent} lost ${b.lost} rtt p95 ${f(b.rttP95)} ms$fb\n")
            append("log      ${s.logFile}")
        }
    }
}

/** Draws what the model saw, filling the screen height, with amber rounded person boxes. */
class OverlayView(context: Context) : View(context) {
    var frame: ProbeFrame? = null
    var showLeds = false
    /** LEDs the Pi says are lit (null = no fresh Pi status). */
    var piLit: List<Int>? = null
    var piLedCount = 60
    private val d = context.resources.displayMetrics.density
    private val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Ui.PERSON; style = Paint.Style.STROKE; strokeWidth = 3.5f * d }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(0x40, 0xFF, 0xB0, 0x20); style = Paint.Style.STROKE; strokeWidth = 10f * d }
    private val chipPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Ui.PERSON }
    private val chipText = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; textSize = 13f * d; typeface = Typeface.DEFAULT_BOLD }
    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Ui.TEXT; textSize = 44f * d; textAlign = Paint.Align.CENTER; typeface = Typeface.create("sans-serif-medium", Typeface.BOLD); letterSpacing = 0.08f }
    private val hintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Ui.MUTED; textSize = 18f * d; textAlign = Paint.Align.CENTER }
    private val accentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Ui.PERSON }
    private val dst = RectF()
    private val src = Rect()
    private val r = RectF()
    private val ledOff = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(0x3A, 0x44, 0x50) }
    private val ledEst = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Ui.PERSON }
    private val ledPi = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Ui.PRIMARY; style = Paint.Style.STROKE; strokeWidth = 2.5f * d }
    private val stripBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(0xD9, 0x15, 0x1A, 0x21) }
    private val stripText = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Ui.MUTED; textSize = 12f * d }
    private val estLeds = ArrayList<Int>()
    private val dimLeds = ArrayList<Int>()
    private val dimBoxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(0xB0, 0xFF, 0xB0, 0x20); style = Paint.Style.STROKE; strokeWidth = 2.5f * d }
    private val hiddenBoxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(0x90, 0x9A, 0xA4, 0xB0); style = Paint.Style.STROKE; strokeWidth = 1.5f * d }
    private val hiddenText = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(0xC0, 0xC8, 0xD0, 0xD8); textSize = 12f * d }
    private val ledDim = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(0x90, 0xFF, 0xB0, 0x20) }

    companion object {
        /**
         * Same mapping as today's Pi code (detection.py): LED = int(centre_x / width * (count - 1)).
         * The Pi will own the real, calibrated mapping; this is the uncalibrated estimate.
         */
        fun estimateLed(centerXNorm: Float, count: Int = 60): Int = se.esight.core.Brain.estimateLed(centerXNorm, count)
    }

    override fun onDraw(canvas: Canvas) {
        val f = frame
        if (f == null) {
            val cy = height / 2f
            canvas.drawText("e-sight", width / 2f, cy, titlePaint)
            canvas.drawRoundRect(width / 2f - 28 * d, cy + 14 * d, width / 2f + 28 * d, cy + 19 * d, 3 * d, 3 * d, accentPaint)
            canvas.drawText("Pedestrian detection test", width / 2f, cy + 52 * d, hintPaint)
            return
        }
        // Fit the picture (without the letterbox bars) into the view, centred.
        val k = minOf(width / f.contentW, height / f.contentH)
        val left = (width - f.contentW * k) / 2f - f.contentX0 * k
        val top = (height - f.contentH * k) / 2f - f.contentY0 * k
        src.set(f.contentX0.toInt(), f.contentY0.toInt(), (f.contentX0 + f.contentW).toInt(), (f.contentY0 + f.contentH).toInt())
        dst.set(left + f.contentX0 * k, top + f.contentY0 * k, left + (f.contentX0 + f.contentW) * k, top + (f.contentY0 + f.contentH) * k)
        canvas.drawBitmap(f.bitmap, src, dst, null)
        val rad = 10f * d
        estLeds.clear(); dimLeds.clear()
        val marks = f.marks
        if (marks != null) {
            drawMarks(canvas, marks, left, top, k, rad)
            if (showLeds) drawStrip(canvas)
            return
        }
        for (b in f.boxes) {
            r.set(left + b.x1 * k, top + b.y1 * k, left + b.x2 * k, top + b.y2 * k)
            canvas.drawRoundRect(r, rad, rad, glowPaint)
            canvas.drawRoundRect(r, rad, rad, boxPaint)
            var label = String.format(Locale.US, "%d%%", (b.conf * 100).toInt())
            if (showLeds) {
                val led = estimateLed(((b.x1 + b.x2) / 2f - f.contentX0) / f.contentW, piLedCount)
                estLeds.add(led)
                label += "  LED $led" + if (piLit == null) " (est.)" else ""
            }
            val w = chipText.measureText(label) + 12 * d
            val cyTop = maxOf(dst.top, r.top - 22 * d)
            canvas.drawRoundRect(r.left, cyTop, r.left + w, cyTop + 20 * d, 10 * d, 10 * d, chipPaint)
            canvas.drawText(label, r.left + 6 * d, cyTop + 15 * d, chipText)
        }
        if (showLeds) drawStrip(canvas)
    }

    /**
     * Calm LED rules view: bright people get the full amber box, dim ones a thinner box, and people
     * the rules left out a thin grey box; with "Show LED targets" on, the left-out ones show why.
     */
    private fun drawMarks(canvas: Canvas, marks: List<Mark>, left: Float, top: Float, k: Float, rad: Float) {
        for (m in marks) {
            val b = m.box
            r.set(left + b.x1 * k, top + b.y1 * k, left + b.x2 * k, top + b.y2 * k)
            when (m.level) {
                1 -> { canvas.drawRoundRect(r, rad, rad, glowPaint); canvas.drawRoundRect(r, rad, rad, boxPaint) }
                0 -> canvas.drawRoundRect(r, rad, rad, dimBoxPaint)
                else -> {
                    if (showLeds) {
                        canvas.drawRoundRect(r, rad, rad, hiddenBoxPaint)
                        canvas.drawText(m.why, r.left, r.bottom + 14 * d, hiddenText)
                    }
                    continue
                }
            }
            if (m.led >= 0) (if (m.level == 1) estLeds else dimLeds).add(m.led)
            var label = String.format(Locale.US, "%d%%", (b.conf * 100).toInt())
            if (showLeds) {
                label += String.format(Locale.US, "  %s %.0f m", if (m.level == 1) "WARN" else "seen", m.distM)
                if (m.led >= 0) label += "  LED ${m.led}" + if (piLit == null) " (est.)" else ""
            }
            val w = chipText.measureText(label) + 12 * d
            val cyTop = maxOf(dst.top, r.top - 22 * d)
            canvas.drawRoundRect(r.left, cyTop, r.left + w, cyTop + 20 * d, 10 * d, 10 * d, if (m.level == 1) chipPaint else ledDim)
            canvas.drawText(label, r.left + 6 * d, cyTop + 15 * d, chipText)
        }
    }

    /** The dashboard strip in miniature: amber = estimated target (faint = dim), teal ring = lit on the Pi. */
    private fun drawStrip(canvas: Canvas) {
        val n = piLedCount.coerceIn(1, 64)
        val x0 = 236 * d; val x1 = width - 140 * d
        if (x1 - x0 < 200 * d) return
        val yc = height - 44 * d
        canvas.drawRoundRect(x0 - 12 * d, yc - 26 * d, x1 + 12 * d, yc + 14 * d, 16 * d, 16 * d, stripBg)
        canvas.drawText(if (piLit == null) "LED strip (estimate, no Pi)" else "LED strip (teal = lit on the Pi)", x0, yc - 10 * d, stripText)
        val step = (x1 - x0) / (n - 1)
        val rr = minOf(4f * d, step * 0.38f)
        for (i in 0 until n) {
            val x = x0 + i * step
            canvas.drawCircle(x, yc + 2 * d, rr, if (i in estLeds) ledEst else if (i in dimLeds) ledDim else ledOff)
            if (piLit?.contains(i) == true) canvas.drawCircle(x, yc + 2 * d, rr + 3 * d, ledPi)
        }
    }
}

/** Choices for the detection rate cap. */
val FPS_CHOICES = listOf(10, 15, 20, 30)
