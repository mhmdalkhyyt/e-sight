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
import android.provider.DocumentsContract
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

    /**
     * "Something's wrong here": capture this app's own window (PixelCopy, no permission needed),
     * then let the service attach the next processed frame and write the report folder.
     */
    private fun mark() {
        if (!ProbeState.stats.value.running) { Toast.makeText(this, "Start detection first", Toast.LENGTH_SHORT).show(); return }
        val wall = System.currentTimeMillis()
        val elapsed = android.os.SystemClock.elapsedRealtimeNanos()
        val root = window.decorView
        val done = { screen: android.graphics.Bitmap? ->
            Reports.pending.set(Reports.Request(wall, elapsed, screen))
            Toast.makeText(this, "Marking this moment…", Toast.LENGTH_SHORT).show()
        }
        if (root.width <= 0 || root.height <= 0) { done(null); return }
        val bmp = android.graphics.Bitmap.createBitmap(root.width, root.height, android.graphics.Bitmap.Config.ARGB_8888)
        try {
            android.view.PixelCopy.request(window, bmp, { result ->
                done(if (result == android.view.PixelCopy.SUCCESS) bmp else null)
            }, android.os.Handler(mainLooper))
        } catch (_: Throwable) { done(null) }
    }

    private lateinit var prefs: android.content.SharedPreferences
    private var config = ProbeConfig()

    private lateinit var ui: MainUi

    private val pickVideos = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris: List<Uri> ->
        if (uris.isNotEmpty()) {
            for (u in uris) try { contentResolver.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Throwable) {}
            update(config.copy(videoUris = uris.sortedBy { ProbeState.displayName(this, it) }, source = Source.VIDEO))
        } else render()
    }

    private val pickFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree: Uri? ->
        if (tree == null) { render(); return@registerForActivityResult }
        try { contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Throwable) {}
        val list = videosInFolder(tree)
        if (list.isEmpty()) {
            Toast.makeText(this, "No videos in that folder", Toast.LENGTH_LONG).show(); render()
        } else {
            Toast.makeText(this, "${list.size} videos loaded", Toast.LENGTH_SHORT).show()
            update(config.copy(videoUris = list, source = Source.VIDEO))
        }
    }

    /** Video files directly inside a picked folder, sorted by name. */
    private fun videosInFolder(tree: Uri): List<Uri> {
        val out = ArrayList<Pair<String, Uri>>()
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        contentResolver.query(children, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { c ->
            while (c.moveToNext()) {
                val mime = c.getString(1) ?: continue
                if (mime.startsWith("video/")) out += c.getString(2) to DocumentsContract.buildDocumentUriUsingTree(tree, c.getString(0))
            }
        }
        return out.sortedBy { it.first.lowercase() }.map { it.second }
    }

    private val askPermissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            if (config.linkMode.usesBle && res[Manifest.permission.BLUETOOTH_CONNECT] == false) {
                if (config.linkMode == LinkMode.BLE) {
                    Toast.makeText(this, "No Bluetooth permission: Pi link is off", Toast.LENGTH_LONG).show()
                    update(config.copy(linkMode = LinkMode.OFF), send = false)
                } else {
                    Toast.makeText(this, "No Bluetooth permission: Auto mode will use USB cable only", Toast.LENGTH_LONG).show()
                }
            }
            sendToService()
        } else {
            Toast.makeText(this, "The app needs the camera permission to run (even for video files).", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences("probe", Context.MODE_PRIVATE)
        // Full screen, dark: no status or navigation bar over the picture (swipe to show them).
        androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window, false)
        androidx.core.view.WindowCompat.getInsetsController(window, window.decorView).apply {
            hide(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        config = loadConfig()
        buildUi()
        render()
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { ProbeState.stats.collect { ui.bindStats(it) } }
                launch { ProbeState.frame.collect { ui.bindFrame(it) } }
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

    private fun buildUi() {
        ui = MainUi(this)
        ui.onStartStop = { if (ProbeState.stats.value.running) stopService() else start() }
        ui.onSource = { src ->
            if (src == Source.VIDEO && config.videoUris.isEmpty()) pickVideos.launch(arrayOf("video/*"))
            else update(config.copy(source = src))
        }
        ui.onPickVideo = { pickVideos.launch(arrayOf("video/*")) }
        ui.onPickFolder = { pickFolder.launch(null) }
        ui.onSkip = { ProbeState.videoSkip.set(it) }
        ui.onModel = { update(config.copy(model = it)) }
        ui.onBackend = { update(config.copy(backend = it)) }
        ui.onMaxSpeed = { update(config.copy(videoMaxSpeed = it)) }
        ui.onMaxFps = { update(config.copy(maxFps = it)) }
        ui.onLinkMode = { mode ->
            update(config.copy(linkMode = mode), send = false)
            if (ProbeState.stats.value.running) {
                if (mode.usesBle) start() else sendToService()
            }
        }
        ui.onBleReal = { update(config.copy(bleSendDetections = it)) }
        ui.onShowLeds = { update(config.copy(showLeds = it), send = false) }
        ui.onView = { update(config.copy(view = it), send = false) }
        ui.onDebug = { startActivity(Intent(this, DebugActivity::class.java)) }
        ui.onSaveDump = { dump(share = false) }
        ui.onCleanOldReports = { cleanOldReports() }
        ui.onShareDump = { dump(share = true) }
        ui.onMark = { mark() }
        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (!ui.closeSheet()) { isEnabled = false; onBackPressedDispatcher.onBackPressed(); isEnabled = true }
            }
        })
        setContentView(ui.root)
    }

    private fun render() = ui.bindConfig(config)

    private fun update(c: ProbeConfig, send: Boolean = true) {
        config = c
        saveConfig(c)
        render()
        if (send && ProbeState.stats.value.running) sendToService()
    }

    private fun start() {
        // Location: the car's GPS speed sets the warning distance of the calm LED rules (optional; denied = 50 km/h assumed).
        val perms = mutableListOf(Manifest.permission.CAMERA, Manifest.permission.POST_NOTIFICATIONS, Manifest.permission.ACCESS_FINE_LOCATION)
        if (config.linkMode.usesBle) perms += listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        askPermissions.launch(perms.toTypedArray())
    }

    private fun sendToService() {
        if (config.source == Source.VIDEO && config.videoUris.isEmpty()) {
            pickVideos.launch(arrayOf("video/*")); return
        }
        val i = ProbeService.configToIntent(Intent(this, ProbeService::class.java).setAction(ProbeService.ACTION_START), config)
        ContextCompat.startForegroundService(this, i)
        ProbeState.stats.value = ProbeState.stats.value.copy(running = true, status = "Starting…")
    }

    private fun stopService() {
        startService(Intent(this, ProbeService::class.java).setAction(ProbeService.ACTION_STOP))
    }

    /** Build the dump off the main thread, always keep a copy in Download/E-sight, optionally share it. */
    /** Old (v0.7-v0.14) reports were loose pictures in Download/E-sight/reports/<name>/: count, ask, delete. */
    private fun cleanOldReports() {
        Thread {
            val n = try { Reports.oldLooseFiles(this, delete = false) } catch (_: Throwable) { 0 }
            runOnUiThread {
                if (n == 0) { Toast.makeText(this, "No old report pictures to remove", Toast.LENGTH_SHORT).show(); return@runOnUiThread }
                android.app.AlertDialog.Builder(this)
                    .setTitle("Remove old report folders?")
                    .setMessage("$n files in Download/E-sight/reports/<date>_<clip>/ from app versions before 0.15. Copy any you want to keep to the PC first (phone-sync.cmd). New reports are zips and are not touched.")
                    .setPositiveButton("Remove") { _, _ ->
                        Thread {
                            val d = try { Reports.oldLooseFiles(this, delete = true) } catch (_: Throwable) { 0 }
                            runOnUiThread { Toast.makeText(this, "Removed $d files", Toast.LENGTH_LONG).show() }
                        }.start()
                    }
                    .setNegativeButton("Keep", null)
                    .show()
            }
        }.start()
    }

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

    private fun loadConfig(): ProbeConfig {
        val savedMode = prefs.getString("linkMode", null)?.let { runCatching { LinkMode.valueOf(it) }.getOrNull() }
            ?: if (prefs.getBoolean("ble", false)) LinkMode.BLE else LinkMode.OFF
        return ProbeConfig(
            source = runCatching { Source.valueOf(prefs.getString("source", "CAMERA")!!) }.getOrDefault(Source.CAMERA),
            videoUris = (prefs.getString("videos", null) ?: prefs.getString("video", null) ?: "")
                .split("\n").filter { it.isNotBlank() }.map { Uri.parse(it) },
            videoMaxSpeed = prefs.getBoolean("maxSpeed", false),
            maxFps = prefs.getInt("maxFps", 20),
            model = runCatching { ModelChoice.valueOf(prefs.getString("model", "N640")!!) }.getOrDefault(ModelChoice.N640),
            backend = runCatching { Backend.valueOf(prefs.getString("backend", "NPU")!!) }.getOrDefault(Backend.NPU),
            linkMode = savedMode,
            bleSendDetections = prefs.getBoolean("bleReal", false),
            showLeds = prefs.getBoolean("showLeds", false),
            view = runCatching { ViewMode.valueOf(prefs.getString("view", "DRIVE")!!) }.getOrDefault(ViewMode.DRIVE),
        )
    }

    private fun saveConfig(c: ProbeConfig) {
        prefs.edit()
            .putString("source", c.source.name).putString("videos", c.videoUris.joinToString("\n"))
            .putBoolean("maxSpeed", c.videoMaxSpeed).putInt("maxFps", c.maxFps).putString("model", c.model.name)
            .putString("backend", c.backend.name).putString("linkMode", c.linkMode.name)
            .putBoolean("ble", c.bleEnabled)
            .putBoolean("bleReal", c.bleSendDetections).putBoolean("showLeds", c.showLeds)
            .putString("view", c.view.name).apply()
    }
}

