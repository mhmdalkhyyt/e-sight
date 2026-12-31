package se.esight.probe

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.launch
import java.util.Locale

/** Main screen: preview with boxes on the left, controls and live numbers on the right. */
class MainActivity : ComponentActivity() {

    private lateinit var prefs: android.content.SharedPreferences
    private var config = ProbeConfig()

    private lateinit var overlay: OverlayView
    private lateinit var sourceBtn: Button
    private lateinit var pickBtn: Button
    private lateinit var modelBtn: Button
    private lateinit var backendBtn: Button
    private lateinit var maxSpeedBox: CheckBox
    private lateinit var bleBox: CheckBox
    private lateinit var bleRealBox: CheckBox
    private lateinit var startBtn: Button
    private lateinit var statsText: TextView

    private val pickVideo = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) {
            try { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Throwable) {}
            update(config.copy(videoUri = uri, source = Source.VIDEO))
        }
    }

    private val askPermissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            if (config.bleEnabled && res[Manifest.permission.BLUETOOTH_CONNECT] == false) {
                Toast.makeText(this, "No Bluetooth permission: the link test is off", Toast.LENGTH_LONG).show()
                update(config.copy(bleEnabled = false), send = false)
            }
            sendToService()
        } else {
            Toast.makeText(this, "The app needs the camera permission to run (even for video files).", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences("probe", Context.MODE_PRIVATE)
        config = loadConfig()
        buildUi()
        render()
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { ProbeState.stats.collect { showStats(it) } }
                launch { ProbeState.frame.collect { overlay.frame = it; overlay.invalidate() } }
                launch {
                    ProbeState.notice.collect { msg ->
                        if (msg != null) {
                            Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                            ProbeState.notice.value = null
                        }
                    }
                }
            }
        }
    }

    override fun onStart() { super.onStart(); ProbeState.previewWanted = true }
    override fun onStop() { ProbeState.previewWanted = false; super.onStop() }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun buildUi() {
        val root = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setBackgroundColor(Color.BLACK) }
        overlay = OverlayView(this)
        root.addView(overlay, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))

        val panel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(8), dp(8), dp(8), dp(8)) }
        val scroll = ScrollView(this).apply { addView(panel) }
        root.addView(scroll, LinearLayout.LayoutParams(dp(330), MATCH_PARENT))

        fun label(t: String) = TextView(this).apply { text = t; setTextColor(Color.WHITE); textSize = 13f }
        panel.addView(label("E-sight phone probe (test only, do not watch while driving)").apply { textSize = 14f; setTypeface(null, Typeface.BOLD) })

        sourceBtn = Button(this).apply {
            setOnClickListener {
                if (config.source == Source.CAMERA) {
                    if (config.videoUri == null) pickVideo.launch(arrayOf("video/*")) else update(config.copy(source = Source.VIDEO))
                } else update(config.copy(source = Source.CAMERA))
            }
        }
        pickBtn = Button(this).apply { text = "Choose video file…"; setOnClickListener { pickVideo.launch(arrayOf("video/*")) } }
        modelBtn = Button(this).apply {
            setOnClickListener {
                val all = ModelChoice.entries
                update(config.copy(model = all[(config.model.ordinal + 1) % all.size]))
            }
        }
        backendBtn = Button(this).apply {
            setOnClickListener {
                val all = Backend.entries
                update(config.copy(backend = all[(config.backend.ordinal + 1) % all.size]))
            }
        }
        maxSpeedBox = CheckBox(this).apply {
            text = "Video: max speed (heat stress)"; setTextColor(Color.WHITE)
            setOnClickListener { update(config.copy(videoMaxSpeed = isChecked)) }
        }
        bleBox = CheckBox(this).apply {
            text = "Bluetooth link test to the Pi"; setTextColor(Color.WHITE)
            setOnClickListener {
                update(config.copy(bleEnabled = isChecked), send = false)
                if (ProbeState.stats.value.running) start() // re-asks permissions if needed
            }
        }
        bleRealBox = CheckBox(this).apply {
            text = "Send real detections (off = dummy 8 targets)"; setTextColor(Color.WHITE)
            setOnClickListener { update(config.copy(bleSendDetections = isChecked)) }
        }
        startBtn = Button(this).apply {
            setOnClickListener { if (ProbeState.stats.value.running) stopService() else start() }
        }
        val saveDumpBtn = Button(this).apply {
            text = "Save log dump to Download/E-sight"
            setOnClickListener { dump(share = false) }
        }
        val shareDumpBtn = Button(this).apply {
            text = "Share log dump"
            setOnClickListener { dump(share = true) }
        }
        val debugBtn = Button(this).apply {
            text = "Debug screen (phone, link, Pi)"
            setOnClickListener { startActivity(Intent(this@MainActivity, DebugActivity::class.java)) }
        }
        statsText = TextView(this).apply { setTextColor(Color.WHITE); typeface = Typeface.MONOSPACE; textSize = 11f }

        for (v in listOf<View>(startBtn, sourceBtn, pickBtn, modelBtn, backendBtn, maxSpeedBox, bleBox, bleRealBox, debugBtn, saveDumpBtn, shareDumpBtn, statsText)) {
            panel.addView(v, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        setContentView(root)
    }

    private fun render() {
        sourceBtn.text = if (config.source == Source.CAMERA) "Source: CAMERA  (tap for video file)" else "Source: VIDEO FILE  (tap for camera)"
        pickBtn.text = "Choose video… ${config.videoUri?.lastPathSegment?.substringAfterLast('/')?.take(24) ?: "(none)"}"
        modelBtn.text = "Model: ${config.model.label}"
        backendBtn.text = "Runs on: ${config.backend} (tap to change)"
        maxSpeedBox.isChecked = config.videoMaxSpeed
        bleBox.isChecked = config.bleEnabled
        bleRealBox.isChecked = config.bleSendDetections
        startBtn.text = if (ProbeState.stats.value.running) "STOP" else "START"
    }

    private fun update(c: ProbeConfig, send: Boolean = true) {
        config = c
        saveConfig(c)
        render()
        if (send && ProbeState.stats.value.running) sendToService()
    }

    private fun start() {
        val perms = mutableListOf(Manifest.permission.CAMERA, Manifest.permission.POST_NOTIFICATIONS)
        if (config.bleEnabled) perms += listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        askPermissions.launch(perms.toTypedArray())
    }

    private fun sendToService() {
        if (config.source == Source.VIDEO && config.videoUri == null) {
            pickVideo.launch(arrayOf("video/*")); return
        }
        val i = ProbeService.configToIntent(Intent(this, ProbeService::class.java).setAction(ProbeService.ACTION_START), config)
        ContextCompat.startForegroundService(this, i)
        ProbeState.stats.value = ProbeState.stats.value.copy(running = true, status = "Starting…")
        render()
    }

    private fun stopService() {
        startService(Intent(this, ProbeService::class.java).setAction(ProbeService.ACTION_STOP))
    }

    @SuppressLint("SetTextI18n")
    private fun showStats(s: ProbeStats) {
        startBtn.text = if (s.running) "STOP" else "START"
        fun f(v: Float, d: Int = 1) = if (v.isNaN()) "-" else String.format(Locale.US, "%.${d}f", v)
        val b = s.ble
        statsText.text = buildString {
            append("${s.status}\n")
            append("source ${s.source}  on ${s.backend}  ${s.model}\n")
            append("FPS ${f(s.fps)}   persons ${s.persons}\n")
            append("ms: prep ${f(s.preMs)} model ${f(s.inferMs)} post ${f(s.postMs)}\n")
            append("delay ${f(s.delayMs, 0)} ms (${s.delayLabel})\n")
            append("frames ${s.frames}  stalls ${s.stalls}  up ${s.uptimeS / 60}m${s.uptimeS % 60}s\n")
            append("heat: status ${s.thermalStatus} headroom ${f(s.headroom, 2)}\n")
            append("battery ${f(s.batteryTempC)} C  ${s.batteryPct}%  ${if (s.charging) "charging" else "on battery"}\n")
            append("screen ${if (s.screenOn) "on" else "off"}  Android Auto ${if (s.carMode) "ON" else "off"}\n")
            append("BLE ${b.state} mtu ${b.mtu}\n")
            append("  sent ${b.sent} echoed ${b.echoed} lost ${b.lost} busy ${b.busy}\n")
            append("  round trip p50 ${f(b.rttP50)} p95 ${f(b.rttP95)} max ${f(b.rttMax)} ms\n")
            append("  disconnects ${b.disconnects}\n")
            append("log ${s.logFile}\n")
        }
    }

    /** Build the dump off the main thread, always keep a copy in Download/E-sight, optionally share it. */
    private fun dump(share: Boolean) {
        Toast.makeText(this, "Collecting logs…", Toast.LENGTH_SHORT).show()
        Thread {
            try {
                val zip = LogDump.build(this)
                val where = LogDump.saveToDownloads(this, zip)
                runOnUiThread {
                    Toast.makeText(this, "Saved to $where", Toast.LENGTH_LONG).show()
                    if (share) LogDump.share(this, zip)
                }
            } catch (t: Throwable) {
                runOnUiThread { Toast.makeText(this, "Dump failed: ${t.message}", Toast.LENGTH_LONG).show() }
            }
        }.start()
    }

    private fun loadConfig() = ProbeConfig(
        source = runCatching { Source.valueOf(prefs.getString("source", "CAMERA")!!) }.getOrDefault(Source.CAMERA),
        videoUri = prefs.getString("video", null)?.let { Uri.parse(it) },
        videoMaxSpeed = prefs.getBoolean("maxSpeed", false),
        model = runCatching { ModelChoice.valueOf(prefs.getString("model", "N640")!!) }.getOrDefault(ModelChoice.N640),
        backend = runCatching { Backend.valueOf(prefs.getString("backend", "NPU")!!) }.getOrDefault(Backend.NPU),
        bleEnabled = prefs.getBoolean("ble", false),
        bleSendDetections = prefs.getBoolean("bleReal", false),
    )

    private fun saveConfig(c: ProbeConfig) {
        prefs.edit()
            .putString("source", c.source.name).putString("video", c.videoUri?.toString())
            .putBoolean("maxSpeed", c.videoMaxSpeed).putString("model", c.model.name)
            .putString("backend", c.backend.name).putBoolean("ble", c.bleEnabled)
            .putBoolean("bleReal", c.bleSendDetections).apply()
    }
}

/** Draws what the model saw (letterboxed square) and the person boxes. */
class OverlayView(context: Context) : View(context) {
    var frame: ProbeFrame? = null
    private val boxPaint = Paint().apply { color = Color.GREEN; style = Paint.Style.STROKE; strokeWidth = 4f }
    private val textPaint = Paint().apply { color = Color.GREEN; textSize = 32f; isAntiAlias = true }
    private val hintPaint = Paint().apply { color = Color.GRAY; textSize = 36f; isAntiAlias = true; textAlign = Paint.Align.CENTER }
    private val dst = RectF()

    init { foregroundGravity = Gravity.CENTER }

    override fun onDraw(canvas: Canvas) {
        val f = frame
        if (f == null) {
            canvas.drawText("Press START. Preview appears here.", width / 2f, height / 2f, hintPaint)
            return
        }
        val side = minOf(width, height).toFloat()
        val left = (width - side) / 2f; val top = (height - side) / 2f
        dst.set(left, top, left + side, top + side)
        canvas.drawBitmap(f.bitmap, Rect(0, 0, f.size, f.size), dst, null)
        val k = side / f.size
        for (b in f.boxes) {
            canvas.drawRect(left + b.x1 * k, top + b.y1 * k, left + b.x2 * k, top + b.y2 * k, boxPaint)
            canvas.drawText(String.format(Locale.US, "%.2f", b.conf), left + b.x1 * k, top + b.y1 * k - 6f, textPaint)
        }
    }
}
