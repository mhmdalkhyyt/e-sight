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
 * Main screen, in two layouts (design options: https://claude.ai/artifact/HpGEP28hS144Jezr3uYJt5):
 * - DRIVE: calm and glanceable. The picture is dimmed; one big line says where the nearest person
 *   is, and a copy of the 60-LED strip shows what the dashboard shows. Nothing invites a long look.
 * - MONITOR: for testing. The full picture with boxes, and a column of live tiles (fps, model time,
 *   phone heat, Pi link, lost messages, LEDs lit) with small trend lines.
 * Everything technical stays in the settings sheet behind the gear button.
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
    var onView: (ViewMode) -> Unit = {}
    var onDebug: () -> Unit = {}
    var onSaveDump: () -> Unit = {}
    var onCleanOldReports: () -> Unit = {}
    var onShareDump: () -> Unit = {}
    /** "Something's wrong here": save a report of this moment. */
    var onMark: () -> Unit = {}

    private fun dp(v: Int) = Ui.dpi(ctx, v)

    val root = FrameLayout(ctx).apply { setBackgroundColor(Ui.BG) }
    val overlay = OverlayView(ctx)
    private val content = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
    private val stage = FrameLayout(ctx)
    private val monitorCol = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }

    private var view = ViewMode.DRIVE
    private var showPicture = false
    private var stats = ProbeStats()
    private var frame: ProbeFrame? = null

    // DRIVE layer
    private val driveLayer = FrameLayout(ctx)
    private val driveDot = View(ctx)
    private val driveStatus = Ui.text(ctx, "Ready", 14f, Ui.MUTED)
    private val headline = Ui.text(ctx, "Ready", 40f, Ui.TEXT, bold = true).apply { gravity = Gravity.CENTER; letterSpacing = -0.01f }
    private val subline = Ui.text(ctx, "", 17f, Color.rgb(0xD4, 0xD4, 0xD4)).apply { gravity = Gravity.CENTER }
    private val strip = StripView(ctx)
    private val driveStart = FrameLayout(ctx)
    private val driveStartText = Ui.text(ctx, "Start", 18f, Ui.ON_PRIMARY, bold = true)
    private val driveStartIcon = IconView(ctx, IconView.Kind.PLAY, Ui.ON_PRIMARY)
    private val pictureBtn = Ui.text(ctx, "Show picture", 16f, Ui.TEXT, bold = true)
    private val driveMark = FrameLayout(ctx)

    // MONITOR layer
    private val monitorLayer = FrameLayout(ctx)
    private val monDot = View(ctx)
    private val monStatus = Ui.text(ctx, "Ready", 15f, Ui.TEXT, bold = true)
    private val monPeopleIcon = IconView(ctx, IconView.Kind.PERSON, Ui.MUTED)
    private val tiles = ArrayList<Tile>()
    private val monStart = FrameLayout(ctx)
    private val monStartText = Ui.text(ctx, "Start", 18f, Ui.ON_PRIMARY, bold = true)
    private val monStartIcon = IconView(ctx, IconView.Kind.PLAY, Ui.ON_PRIMARY)
    private val monMark = FrameLayout(ctx)
    private var lastLost = -1L

    // Shared
    private val gear = FrameLayout(ctx)
    private val clipChip = LinearLayout(ctx)
    private val clipText = Ui.text(ctx, "", 15f, Ui.TEXT, bold = true)

    private val scrim = View(ctx)
    private val sheet = LinearLayout(ctx)
    private var sheetOpen = false

    private lateinit var viewSeg: Segmented
    private lateinit var sourceSeg: Segmented
    private lateinit var videoBtn: TextView
    private lateinit var playlistText: TextView
    private lateinit var modelSeg: Segmented
    private lateinit var backendSeg: Segmented
    private lateinit var maxSpeedRow: SwitchRow
    private lateinit var fpsSeg: Segmented
    private lateinit var linkModeSeg: Segmented
    private lateinit var bleRealRow: SwitchRow
    private lateinit var ledsRow: SwitchRow
    private val details = Ui.text(ctx, "", 12f, Ui.MUTED).apply { typeface = Typeface.MONOSPACE }

    private val pulse = ObjectAnimator.ofFloat(driveDot, "alpha", 1f, 0.35f).apply {
        duration = 900; repeatMode = ValueAnimator.REVERSE; repeatCount = ValueAnimator.INFINITE
    }

    init {
        root.addView(content, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        content.addView(stage, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
        content.addView(monitorCol, LinearLayout.LayoutParams(dp(300), MATCH_PARENT))
        stage.addView(overlay, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        stage.addView(driveLayer, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        stage.addView(monitorLayer, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        buildDrive()
        buildMonitor()
        buildShared()
        buildSheet()
        applyView()
    }

    private fun glass(radius: Float = Ui.RADIUS) = Ui.rounded(Ui.GLASS, Ui.dp(ctx, radius), Ui.OUTLINE, dp(1))

    private fun iconButton(icon: IconView.Kind, color: Int, desc: String, onClick: () -> Unit) = FrameLayout(ctx).apply {
        background = Ui.ripple(glass())
        isClickable = true; contentDescription = desc
        setOnClickListener { onClick() }
        addView(IconView(ctx, icon, color), FrameLayout.LayoutParams(dp(30), dp(30), Gravity.CENTER))
    }

    private fun startButton(box: FrameLayout, icon: IconView, label: TextView) = box.apply {
        isClickable = true; contentDescription = "Start or stop"
        setOnClickListener { onStartStop() }
        val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        row.addView(icon, LinearLayout.LayoutParams(dp(26), dp(26)).apply { rightMargin = dp(8) })
        row.addView(label)
        addView(row, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER))
    }

    private fun buildDrive() {
        val status = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        driveDot.background = Ui.rounded(Ui.MUTED, Ui.dp(ctx, 5f))
        status.addView(driveDot, LinearLayout.LayoutParams(dp(10), dp(10)).apply { rightMargin = dp(10) })
        status.addView(driveStatus)
        driveLayer.addView(status, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.START).apply {
            leftMargin = dp(24); topMargin = dp(28)
        })

        val center = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL }
        center.addView(headline)
        center.addView(subline, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(10) })
        driveLayer.addView(center, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.CENTER).apply {
            bottomMargin = dp(70); leftMargin = dp(24); rightMargin = dp(24)
        })

        strip.contentDescription = "LED strip: what the dashboard shows"
        driveLayer.addView(strip, FrameLayout.LayoutParams(MATCH_PARENT, dp(34), Gravity.BOTTOM).apply {
            leftMargin = dp(20); rightMargin = dp(20); bottomMargin = dp(108)
        })

        val bottom = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        driveMark.apply {
            background = Ui.ripple(glass()); isClickable = true
            contentDescription = "Something's wrong here: save a report"
            setOnClickListener { onMark() }
            addView(IconView(ctx, IconView.Kind.FLAG, Ui.PERSON), FrameLayout.LayoutParams(dp(30), dp(30), Gravity.CENTER))
        }
        bottom.addView(driveMark, LinearLayout.LayoutParams(dp(76), dp(76)).apply { rightMargin = dp(10) })
        pictureBtn.apply {
            gravity = Gravity.CENTER; isClickable = true
            background = Ui.ripple(glass())
            setOnClickListener { showPicture = !showPicture; applyView() }
        }
        bottom.addView(pictureBtn, LinearLayout.LayoutParams(0, dp(76), 1f))
        bottom.addView(startButton(driveStart, driveStartIcon, driveStartText), LinearLayout.LayoutParams(dp(220), dp(76)).apply { leftMargin = dp(10) })
        driveLayer.addView(bottom, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM).apply {
            leftMargin = dp(20); rightMargin = dp(20); bottomMargin = dp(20)
        })
    }

    private fun buildMonitor() {
        val chip = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            background = glass(999f); setPadding(dp(14), dp(10), dp(18), dp(10))
        }
        monDot.background = Ui.rounded(Ui.MUTED, Ui.dp(ctx, 5f))
        chip.addView(monDot, LinearLayout.LayoutParams(dp(10), dp(10)).apply { rightMargin = dp(10) })
        chip.addView(monPeopleIcon, LinearLayout.LayoutParams(dp(24), dp(24)).apply { rightMargin = dp(6) })
        chip.addView(monStatus)
        monitorLayer.addView(chip, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.START).apply {
            leftMargin = dp(16); topMargin = dp(16)
        })

        monitorCol.setBackgroundColor(Ui.BG)
        monitorCol.setPadding(dp(12), dp(12), dp(12), dp(12))
        val grid = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        for (r in 0 until 3) {
            val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
            for (c in 0 until 2) {
                val t = Tile(ctx); tiles += t
                row.addView(t, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f).apply { if (c == 0) rightMargin = dp(8) })
            }
            grid.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f).apply { if (r > 0) topMargin = dp(8) })
        }
        monitorCol.addView(grid, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        val bottom = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        bottom.addView(iconButton(IconView.Kind.GEAR, Ui.TEXT, "Settings and debug") { openSheet() },
            LinearLayout.LayoutParams(dp(64), dp(64)).apply { rightMargin = dp(8) })
        monMark.apply {
            background = Ui.ripple(glass()); isClickable = true
            contentDescription = "Something's wrong here: save a report"
            setOnClickListener { onMark() }
            addView(IconView(ctx, IconView.Kind.FLAG, Ui.PERSON), FrameLayout.LayoutParams(dp(30), dp(30), Gravity.CENTER))
        }
        bottom.addView(monMark, LinearLayout.LayoutParams(dp(64), dp(64)).apply { rightMargin = dp(8) })
        bottom.addView(startButton(monStart, monStartIcon, monStartText), LinearLayout.LayoutParams(0, dp(64), 1f))
        monitorCol.addView(bottom, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(10) })
    }

    private fun buildShared() {
        gear.apply {
            background = Ui.ripple(glass()); isClickable = true; contentDescription = "Settings and debug"
            setOnClickListener { openSheet() }
            addView(IconView(ctx, IconView.Kind.GEAR, Ui.TEXT), FrameLayout.LayoutParams(dp(34), dp(34), Gravity.CENTER))
        }
        stage.addView(gear, FrameLayout.LayoutParams(dp(76), dp(76), Gravity.TOP or Gravity.END).apply {
            rightMargin = dp(20); topMargin = dp(20)
        })

        // Playlist control, only in video mode: previous / clip name / next.
        clipChip.apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            background = glass(); setPadding(dp(4), dp(4), dp(4), dp(4)); visibility = View.GONE
        }
        fun skipBtn(label: String, delta: Int) = Ui.text(ctx, label, 22f, Ui.TEXT, bold = true).apply {
            gravity = Gravity.CENTER; isClickable = true
            background = Ui.ripple(Ui.rounded(Ui.SURFACE_HI, Ui.dp(ctx, 10f)))
            contentDescription = if (delta > 0) "Next clip" else "Previous clip"
            setOnClickListener { onSkip(delta) }
        }
        clipChip.addView(skipBtn("‹", -1), LinearLayout.LayoutParams(dp(60), dp(60)))
        clipChip.addView(clipText, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { leftMargin = dp(14); rightMargin = dp(14) })
        clipChip.addView(skipBtn("›", 1), LinearLayout.LayoutParams(dp(60), dp(60)))
        stage.addView(clipChip, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
            topMargin = dp(20)
        })
    }

    /** Shows the layout for [view] and dims the picture in DRIVE unless the driver asked to see it. */
    private fun applyView() {
        val drive = view == ViewMode.DRIVE
        driveLayer.visibility = if (drive) View.VISIBLE else View.GONE
        monitorLayer.visibility = if (drive) View.GONE else View.VISIBLE
        monitorCol.visibility = if (drive) View.GONE else View.VISIBLE
        gear.visibility = if (drive) View.VISIBLE else View.GONE
        overlay.alpha = if (!drive || showPicture) 1f else 0.3f
        overlay.idleTitle = !drive
        overlay.innerStrip = !drive
        pictureBtn.text = if (showPicture) "Dim picture" else "Show picture"
        // DRIVE: clip control at the top centre; MONITOR: under the status chip, clear of the LED strip.
        clipChip.layoutParams = FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT,
            Gravity.TOP or (if (drive) Gravity.CENTER_HORIZONTAL else Gravity.START)).apply {
            topMargin = dp(if (drive) 20 else 76); leftMargin = dp(if (drive) 0 else 16)
        }
        overlay.invalidate()
    }

    private fun styleStart(running: Boolean) {
        for ((box, icon, label) in listOf(Triple(driveStart, driveStartIcon, driveStartText), Triple(monStart, monStartIcon, monStartText))) {
            box.background = Ui.ripple(Ui.rounded(if (running) Ui.STOP else Ui.PRIMARY, Ui.dp(ctx, Ui.RADIUS)))
            icon.icon = if (running) IconView.Kind.STOP else IconView.Kind.PLAY
            val fg = if (running) Color.WHITE else Ui.ON_PRIMARY
            icon.color = fg; icon.invalidate()
            label.text = if (running) "Stop" else "Start"
            label.setTextColor(fg)
        }
    }

    // ---- Settings sheet: grouped cards ----

    private fun group(parent: LinearLayout, title: String): LinearLayout {
        parent.addView(Ui.text(ctx, title.uppercase(Locale.US), 11f, Ui.MUTED, bold = true).apply { letterSpacing = 0.08f },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(20); bottomMargin = dp(8); leftMargin = dp(4) })
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = Ui.rounded(Ui.SURFACE, Ui.dp(ctx, Ui.RADIUS), Ui.OUTLINE, dp(1))
            setPadding(dp(14), dp(10), dp(14), dp(10))
        }
        parent.addView(card, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        return card
    }

    /** Adds [v] to a card, with a hairline above it when [divider] and it isn't the first item. */
    private fun item(card: LinearLayout, v: View, top: Int = 8, divider: Boolean = false) {
        if (divider && card.childCount > 0) {
            card.addView(View(ctx).apply { setBackgroundColor(Ui.OUTLINE) },
                LinearLayout.LayoutParams(MATCH_PARENT, dp(1)).apply { topMargin = dp(6); bottomMargin = dp(2) })
        }
        card.addView(v, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = if (card.childCount == 0) 0 else dp(top) })
    }

    private fun label(s: String) = Ui.text(ctx, s, 13f, Ui.MUTED)
    private fun note(s: String) = Ui.text(ctx, s, 12f, Ui.MUTED).apply { setLineSpacing(0f, 1.15f) }

    private fun navRow(text: String, onClick: () -> Unit) = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(52); isClickable = true
        background = Ui.ripple(Ui.rounded(Color.TRANSPARENT, Ui.dp(ctx, 8f)))
        setOnClickListener { onClick() }
        addView(Ui.text(ctx, text, 15f, Ui.TEXT), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        addView(IconView(ctx, IconView.Kind.CHEVRON, Ui.FAINT), LinearLayout.LayoutParams(dp(22), dp(22)))
    }

    private fun buildSheet() {
        scrim.setBackgroundColor(Ui.SCRIM)
        scrim.alpha = 0f; scrim.visibility = View.GONE
        scrim.setOnClickListener { closeSheet() }
        root.addView(scrim, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        sheet.orientation = LinearLayout.VERTICAL
        sheet.background = Ui.rounded(Ui.BG, Ui.dp(ctx, 20f), Ui.OUTLINE, dp(1))
        sheet.elevation = Ui.dp(ctx, 12f)
        sheet.setPadding(dp(20), dp(14), dp(14), dp(6))

        val header = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        header.addView(Ui.text(ctx, "Settings", 22f, Ui.TEXT, bold = true), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        header.addView(FrameLayout(ctx).apply {
            background = Ui.ripple(Ui.rounded(Ui.SURFACE, Ui.dp(ctx, 26f), Ui.OUTLINE, dp(1)))
            isClickable = true; contentDescription = "Close"
            setOnClickListener { closeSheet() }
            addView(IconView(ctx, IconView.Kind.CLOSE, Ui.TEXT), FrameLayout.LayoutParams(dp(30), dp(30), Gravity.CENTER))
        }, LinearLayout.LayoutParams(dp(52), dp(52)))
        sheet.addView(header)

        val body = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; setPadding(0, 0, dp(6), dp(24)) }
        sheet.addView(ScrollView(ctx).apply { isVerticalScrollBarEnabled = false; addView(body) },
            LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        var g = group(body, "Main screen")
        viewSeg = Segmented(ctx, ViewMode.entries.map { it.label }) { i -> setView(ViewMode.entries[i]); onView(view) }
        item(g, viewSeg)
        item(g, note("Drive: calm view with big text and the LED strip, picture dimmed. Monitor: full picture and live numbers, for testing."))

        g = group(body, "Source")
        sourceSeg = Segmented(ctx, listOf("Camera", "Video file")) { onSource(if (it == 0) Source.CAMERA else Source.VIDEO) }
        item(g, sourceSeg)
        val pickRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        videoBtn = Ui.pillButton(ctx, "Choose videos…") { onPickVideo() }
        pickRow.addView(videoBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { rightMargin = dp(6) })
        pickRow.addView(Ui.pillButton(ctx, "Choose folder…") { onPickFolder() }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { leftMargin = dp(6) })
        item(g, pickRow, 10)
        playlistText = note("")
        item(g, playlistText)
        maxSpeedRow = SwitchRow(ctx, "Max speed", "Video only: every frame, to heat-test the phone") { onMaxSpeed(it) }
        item(g, maxSpeedRow, divider = true)

        g = group(body, "Detection")
        item(g, label("Model"))
        modelSeg = Segmented(ctx, listOf("640 px", "320 px")) { onModel(ModelChoice.entries[it]) }
        item(g, modelSeg, 6)
        item(g, label("Runs on"), 14)
        backendSeg = Segmented(ctx, listOf("NPU", "GPU", "CPU")) { onBackend(Backend.entries[it]) }
        item(g, backendSeg, 6)
        item(g, label("Detections per second"), 14)
        fpsSeg = Segmented(ctx, FPS_CHOICES.map { "$it" }) { onMaxFps(FPS_CHOICES[it]) }
        item(g, fpsSeg, 6)
        item(g, note("Fewer = less CPU and heat. 20 is plenty for the LED strip; 30 uses every camera frame."))

        g = group(body, "Pi link")
        linkModeSeg = Segmented(ctx, LinkMode.entries.map { it.label }) { onLinkMode(LinkMode.entries[it]) }
        item(g, linkModeSeg)
        item(g, note("USB uses a cable + Android USB tethering. Auto uses Bluetooth and falls back to USB if it drops or slows."))
        bleRealRow = SwitchRow(ctx, "Send real detections", "Off: dummy pattern for timing") { onBleReal(it) }
        item(g, bleRealRow, divider = true)

        g = group(body, "Debug")
        ledsRow = SwitchRow(ctx, "Show LED targets", "Writes which LED each person lights; estimate unless the Pi reports it") { onShowLeds(it) }
        item(g, ledsRow)

        g = group(body, "Tools and logs")
        item(g, navRow("Open debug screen") { onDebug() }, divider = true)
        item(g, navRow("Save log dump to Download/E-sight") { onSaveDump() }, 0, divider = true)
        item(g, navRow("Share log dump") { onShareDump() }, 0, divider = true)
        item(g, navRow("Remove old loose report pictures") { onCleanOldReports() }, 0, divider = true)
        item(g, note("Reports are one zip each in Download/E-sight/reports. This removes only the picture folders older versions left there, after asking."), 4)

        g = group(body, "Live details")
        item(g, details)
        body.addView(Ui.text(ctx, "App " + try { LogDump.buildLabel(ctx) } catch (_: Throwable) { "?" }, 12f, Ui.FAINT),
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(16); leftMargin = dp(4) })

        sheet.visibility = View.GONE
        root.addView(sheet, FrameLayout.LayoutParams(dp(460), MATCH_PARENT, Gravity.END).apply {
            topMargin = dp(10); bottomMargin = dp(10); rightMargin = dp(10)
        })
    }

    fun openSheet(animate: Boolean = true) {
        if (sheetOpen) return
        sheetOpen = true
        scrim.visibility = View.VISIBLE; sheet.visibility = View.VISIBLE
        if (animate) {
            sheet.translationX = Ui.dp(ctx, 480f)
            sheet.animate().translationX(0f).setDuration(220).setInterpolator(android.view.animation.DecelerateInterpolator(2f)).start()
            scrim.animate().alpha(1f).setDuration(220).start()
        } else {
            sheet.translationX = 0f; scrim.alpha = 1f
        }
    }

    fun closeSheet(): Boolean {
        if (!sheetOpen) return false
        sheetOpen = false
        sheet.animate().translationX(Ui.dp(ctx, 480f)).setDuration(180).withEndAction { sheet.visibility = View.GONE }.start()
        scrim.animate().alpha(0f).setDuration(180).withEndAction { scrim.visibility = View.GONE }.start()
        return true
    }

    private fun setView(v: ViewMode) {
        if (v == view) return
        view = v
        applyView()
    }

    // ---- Binding ----

    private var cfgLink = LinkMode.OFF

    fun bindConfig(c: ProbeConfig) {
        cfgLink = c.linkMode
        viewSeg.selected = c.view.ordinal
        setView(c.view)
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

    fun bindFrame(f: ProbeFrame?) {
        frame = f
        overlay.frame = f; overlay.invalidate()
        updateScene()
    }

    /** Status title and colour shared by both layouts. */
    private fun statusOf(s: ProbeStats): Pair<Int, String> = when {
        !s.running -> Ui.MUTED to "Ready"
        s.status.startsWith("STALL") -> Ui.BAD to "No frames"
        s.status.contains("failed", true) || s.status.contains("Choose", true) -> Ui.BAD to s.status
        s.status.startsWith("Loading") || s.status.startsWith("Start") -> Ui.WARN to s.status.removeSuffix("…").plus("…")
        else -> Ui.OK to "Detecting"
    }

    private fun linked(s: ProbeStats) = (s.pi != null && s.piAgeMs in 0..2500) || s.ble.state == "connected"

    fun bindStats(s: ProbeStats) {
        stats = s
        styleStart(s.running)
        val (color, title) = statusOf(s)
        for (d in listOf(driveDot, monDot)) d.background = Ui.rounded(color, Ui.dp(ctx, 5f))
        if (s.running && color == Ui.OK) { if (!pulse.isStarted) pulse.start() } else { pulse.cancel(); driveDot.alpha = 1f }
        val link = when {
            !s.running -> if (cfgLink == LinkMode.OFF) "Pi link off" else "Pi link: ${cfgLink.label}"
            s.linkMode == "off" || s.linkMode == "-" -> "Pi link off"
            linked(s) -> "Pi linked (${s.ble.transport.uppercase(Locale.US)})"
            else -> "No Pi link"
        }
        driveStatus.text = if (s.running) "$title · $link" else "Ready · $link"
        details.text = detailsText(s)
        clipChip.visibility = if (s.running && s.clip.isNotEmpty()) View.VISIBLE else View.GONE
        driveMark.visibility = if (s.running) View.VISIBLE else View.GONE
        monMark.visibility = if (s.running) View.VISIBLE else View.GONE
        clipText.text = s.clip.let { if (it.length > 34) it.take(33) + "…" else it }
        // Real LEDs from the Pi status, only when fresh.
        overlay.piLit = if (s.pi != null && s.piAgeMs in 0..2500) s.pi.lit else null
        overlay.piLedCount = s.pi?.ledCount ?: 60
        strip.piLit = overlay.piLit
        strip.count = overlay.piLedCount
        bindTiles(s)
        updateScene()
    }

    /** Side of the picture a box is on, from its centre (content-normalised). */
    private fun side(b: Box, f: ProbeFrame): String {
        val cx = ((b.x1 + b.x2) / 2f - f.contentX0) / f.contentW
        return when { cx < 0.38f -> "on the left"; cx > 0.62f -> "on the right"; else -> "ahead" }
    }

    private fun sideShort(b: Box, f: ProbeFrame): String {
        val cx = ((b.x1 + b.x2) / 2f - f.contentX0) / f.contentW
        return when { cx < 0.38f -> "left"; cx > 0.62f -> "right"; else -> "centre" }
    }

    /** Headline, sub line, strip and monitor chip from the latest frame and stats. */
    private fun updateScene() {
        val s = stats
        val f = frame
        val bright = ArrayList<Int>(); val dim = ArrayList<Int>()
        var head = "Ready"; var sub = "Press Start to look for people"; var headColor = Ui.TEXT
        var people = 0; var nearest = Float.NaN
        if (s.running) {
            val (c, title) = statusOf(s)
            head = if (c == Ui.OK) "No one in view" else title
            headColor = if (c == Ui.OK) Ui.MUTED else c
            sub = ""
        }
        if (s.running && f != null && statusOf(s).first == Ui.OK) {
            val marks = f.marks
            if (marks != null) {
                val warn = marks.filter { it.level == 1 }.sortedBy { if (it.distM.isNaN()) Float.MAX_VALUE else it.distM }
                val seen = marks.filter { it.level == 0 }.sortedBy { if (it.distM.isNaN()) Float.MAX_VALUE else it.distM }
                warn.forEach { if (it.led >= 0) bright += it.led }
                seen.forEach { if (it.led >= 0) dim += it.led }
                people = warn.size + seen.size
                val top = warn.firstOrNull() ?: seen.firstOrNull()
                if (top != null) {
                    nearest = top.distM
                    val d = if (top.distM.isNaN()) "" else String.format(Locale.US, "%.0f m", top.distM)
                    val more = people - 1
                    if (warn.isNotEmpty()) {
                        head = "Person ${side(top.box, f)}"; headColor = Ui.PERSON
                    } else {
                        head = "Person seen, ${sideShort(top.box, f)}"; headColor = Color.argb(0xC0, 0xFF, 0xB0, 0x20)
                    }
                    sub = listOfNotNull(d.ifEmpty { null }, if (warn.isEmpty()) "not in your path" else null,
                        if (more > 0) "$more more" else null).joinToString(" · ")
                }
            } else if (f.boxes.isNotEmpty()) {
                val big = f.boxes.maxBy { it.y2 - it.y1 }
                f.boxes.forEach { bright += OverlayView.estimateLed(((it.x1 + it.x2) / 2f - f.contentX0) / f.contentW, strip.count) }
                people = f.boxes.size
                head = "Person ${side(big, f)}"; headColor = Ui.PERSON
                sub = if (people > 1) "${people - 1} more" else ""
            }
        }
        headline.text = head; headline.setTextColor(headColor)
        subline.text = sub; subline.visibility = if (sub.isEmpty()) View.GONE else View.VISIBLE
        strip.bright = bright; strip.dim = dim; strip.invalidate()
        lastEstLit = bright.size + dim.size
        val pc = if (people > 0) Ui.PERSON else Ui.MUTED
        monPeopleIcon.color = pc; monPeopleIcon.invalidate()
        val (_, title) = statusOf(s)
        monStatus.text = when {
            !s.running -> "Ready"
            people == 0 -> "$title · no one"
            nearest.isNaN() -> "$people ${if (people == 1) "person" else "people"}"
            else -> String.format(Locale.US, "%d %s · nearest %.0f m", people, if (people == 1) "person" else "people", nearest)
        }
    }

    private var lastEstLit = 0

    private fun bindTiles(s: ProbeStats) {
        fun f(v: Float, d: Int = 1) = if (v.isNaN()) "-" else String.format(Locale.US, "%.${d}f", v)
        val b = s.ble
        tiles[0].set("Speed", if (s.running) "${f(s.fps, 0)} fps" else "-", Ui.TEXT, false, s.fps)
        tiles[1].set(if (s.backend == "-") "Model" else s.backend, if (s.running) "${f(s.inferMs)} ms" else "-", Ui.TEXT, false, s.inferMs)
        val hot = s.thermalStatus >= 2
        tiles[2].set("Phone", if (s.batteryTempC.isNaN()) "-" else "${f(s.batteryTempC, 0)} °C",
            if (s.thermalStatus >= 3) Ui.BAD else if (hot) Ui.WARN else Ui.TEXT, hot, s.batteryTempC)
        val off = s.linkMode == "off" || s.linkMode == "-"
        val ok = linked(s)
        tiles[3].set("Pi link", when { off -> "Off"; ok -> b.transport.uppercase(Locale.US); else -> "No link" },
            when { off -> Ui.MUTED; ok -> Ui.TEXT; else -> Ui.WARN }, !off && !ok && s.running, b.rttP95)
        val lostNow = if (lastLost < 0) 0L else (b.lost - lastLost).coerceAtLeast(0)
        lastLost = b.lost
        tiles[4].set("Lost", "${b.lost}", if (lostNow > 0) Ui.WARN else Ui.TEXT, false, lostNow.toFloat())
        val lit = overlay.piLit?.size ?: lastEstLit
        tiles[5].set(if (overlay.piLit != null) "LEDs lit (Pi)" else "LEDs lit (est.)", "$lit of ${overlay.piLedCount}", Ui.TEXT, false, lit.toFloat())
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

/** One live number in the MONITOR column: label, value and a small trend line of recent values. */
class Tile(ctx: Context) : LinearLayout(ctx) {
    private val label = Ui.text(ctx, "", 11f, Ui.MUTED, bold = true).apply { letterSpacing = 0.06f }
    private val value = Ui.text(ctx, "-", 20f, Ui.TEXT, bold = true)
    private val spark = SparkView(ctx)

    init {
        orientation = VERTICAL
        setPadding(Ui.dpi(ctx, 10), Ui.dpi(ctx, 8), Ui.dpi(ctx, 10), Ui.dpi(ctx, 8))
        addView(label)
        addView(value, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = Ui.dpi(ctx, 4) })
        addView(spark, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = Ui.dpi(ctx, 4) })
        style(false)
    }

    private var alert: Boolean? = null

    private fun style(a: Boolean) {
        if (alert == a) return
        alert = a
        val c = context
        background = Ui.rounded(Ui.SURFACE, Ui.dp(c, Ui.RADIUS), if (a) Color.argb(0x99, 0xFF, 0xB0, 0x20) else Ui.OUTLINE, Ui.dpi(c, if (a) 2 else 1))
    }

    fun set(name: String, v: String, color: Int, alertOn: Boolean, sample: Float) {
        label.text = name.uppercase(Locale.US)
        value.text = v; value.setTextColor(color)
        style(alertOn)
        spark.color = color
        spark.add(sample)
    }
}

/** A tiny trend line of the last [MAX] samples (NaN samples are skipped). */
class SparkView(ctx: Context) : View(ctx) {
    companion object { const val MAX = 40 }
    private val values = ArrayDeque<Float>()
    var color = Ui.TEXT
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 2f * ctx.resources.displayMetrics.density
        strokeJoin = Paint.Join.ROUND; strokeCap = Paint.Cap.ROUND
    }
    private val path = android.graphics.Path()

    fun add(v: Float) {
        if (v.isNaN()) return
        values.addLast(v)
        while (values.size > MAX) values.removeFirst()
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        if (values.size < 2) return
        val lo = values.min(); val hi = values.max()
        val span = if (hi - lo < 1e-3f) 1f else hi - lo
        val pad = paint.strokeWidth
        val h = height - 2 * pad
        val step = width.toFloat() / (MAX - 1)
        val x0 = width - (values.size - 1) * step
        path.reset()
        values.forEachIndexed { i, v ->
            val x = x0 + i * step
            val y = pad + h - (v - lo) / span * h * 0.9f - h * 0.05f
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        paint.color = color
        paint.alpha = 0xB0
        canvas.drawPath(path, paint)
    }
}

/** The dashboard strip in large: amber = bright target, faint amber = dim, white ring = lit on the Pi. */
class StripView(ctx: Context) : View(ctx) {
    var count = 60
    var bright: List<Int> = emptyList()
    var dim: List<Int> = emptyList()
    var piLit: List<Int>? = null
    private val d = ctx.resources.displayMetrics.density
    private val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Ui.GLASS }
    private val border = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Ui.OUTLINE; style = Paint.Style.STROKE; strokeWidth = 1f * d }
    private val off = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Ui.SURFACE_HI }
    private val on = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Ui.PERSON }
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(0x55, 0xFF, 0xB0, 0x20) }
    private val faint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(0x80, 0xFF, 0xB0, 0x20) }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Ui.TEXT; style = Paint.Style.STROKE; strokeWidth = 1.8f * d }

    override fun onDraw(canvas: Canvas) {
        val n = count.coerceIn(2, 128)
        val h = height.toFloat()
        canvas.drawRoundRect(0f, 0f, width.toFloat(), h, h / 2, h / 2, bg)
        canvas.drawRoundRect(0.5f * d, 0.5f * d, width - 0.5f * d, h - 0.5f * d, h / 2, h / 2, border)
        val x0 = h * 0.6f; val x1 = width - h * 0.6f
        val step = (x1 - x0) / (n - 1)
        val rr = minOf(4f * d, step * 0.36f)
        val cy = h / 2
        for (i in 0 until n) {
            val x = x0 + i * step
            when (i) {
                in bright -> { canvas.drawCircle(x, cy, rr * 2.4f, glow); canvas.drawCircle(x, cy, rr * 1.2f, on) }
                in dim -> canvas.drawCircle(x, cy, rr, faint)
                else -> canvas.drawCircle(x, cy, rr * 0.8f, off)
            }
            if (piLit?.contains(i) == true) canvas.drawCircle(x, cy, rr + 3.5f * d, ring)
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
    /** Draw the "e-sight" title when there is no picture (off in DRIVE, which has its own headline). */
    var idleTitle = true
    /** Draw the small LED strip with "Show LED targets" (off in DRIVE, which always shows a big one). */
    var innerStrip = true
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
    private val ledOff = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(0x40, 0x40, 0x40) }
    private val ledEst = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Ui.PERSON }
    private val ledPi = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Ui.TEXT; style = Paint.Style.STROKE; strokeWidth = 2.5f * d }
    private val stripBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Ui.GLASS }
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
            if (!idleTitle) return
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
            if (showLeds && innerStrip) drawStrip(canvas)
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
        if (showLeds && innerStrip) drawStrip(canvas)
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

    /** The dashboard strip in miniature: amber = estimated target (faint = dim), white ring = lit on the Pi. */
    private fun drawStrip(canvas: Canvas) {
        val n = piLedCount.coerceIn(1, 64)
        val x0 = 28 * d; val x1 = width - 28 * d
        if (x1 - x0 < 200 * d) return
        val yc = height - 44 * d
        canvas.drawRoundRect(x0 - 12 * d, yc - 26 * d, x1 + 12 * d, yc + 14 * d, 16 * d, 16 * d, stripBg)
        canvas.drawText(if (piLit == null) "LED strip (estimate, no Pi)" else "LED strip (white ring = lit on the Pi)", x0, yc - 10 * d, stripText)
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
