package se.esight.probe

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.UiModeManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.net.Uri
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Foreground service that keeps detection (and the optional BLE test) running with the screen off
 * or with Android Auto in front. Started from the visible app, as Android requires for the camera.
 */
class ProbeService : LifecycleService() {

    companion object {
        const val ACTION_START = "se.esight.probe.START"
        const val ACTION_STOP = "se.esight.probe.STOP"
        private const val CHANNEL = "probe"
        private const val NOTIF_ID = 1
        /** Candidates down to this score go into the trace, so "why wasn't this person shown" can be answered. */
        const val TRACE_FLOOR = 0.10f
        private const val TRACE_MAX_DET = 100
        /** A press is served by the next frame; if none comes (stall) the tick serves it from the last preview. */
        private const val MARK_TIMEOUT_NS = 1_500_000_000L

        fun configToIntent(i: Intent, c: ProbeConfig): Intent = i.apply {
            putExtra("source", c.source.name)
            putStringArrayListExtra("videos", ArrayList(c.videoUris.map { it.toString() }))
            putExtra("maxSpeed", c.videoMaxSpeed)
            putExtra("maxFps", c.maxFps)
            putExtra("model", c.model.name)
            putExtra("backend", c.backend.name)
            putExtra("linkMode", c.linkMode.name)
            putExtra("ble", c.bleEnabled)
            putExtra("bleReal", c.bleSendDetections)
        }

        private fun configFromIntent(i: Intent): ProbeConfig {
            val lm = i.getStringExtra("linkMode")?.let { runCatching { LinkMode.valueOf(it) }.getOrNull() }
                ?: if (i.getBooleanExtra("ble", false)) LinkMode.BLE else LinkMode.OFF
            return ProbeConfig(
                source = Source.valueOf(i.getStringExtra("source") ?: Source.CAMERA.name),
                videoUris = i.getStringArrayListExtra("videos")?.map { Uri.parse(it) } ?: emptyList(),
                videoMaxSpeed = i.getBooleanExtra("maxSpeed", false),
                maxFps = i.getIntExtra("maxFps", 20),
                model = ModelChoice.valueOf(i.getStringExtra("model") ?: ModelChoice.N640.name),
                backend = Backend.valueOf(i.getStringExtra("backend") ?: Backend.NPU.name),
                linkMode = lm,
                bleSendDetections = i.getBooleanExtra("bleReal", false),
            )
        }
    }

    private val control = Executors.newSingleThreadExecutor { r -> Thread(r, "probe-control") }
    private val main = Handler(Looper.getMainLooper())
    private var bleTimer: ScheduledExecutorService? = null

    private lateinit var log: ProbeLog
    private lateinit var trace: TraceLog
    @Volatile private var runLine = "{}"
    @Volatile private var clipOf = 0
    @Volatile private var clipName = ""
    private val sb = StringBuilder(1024)
    @Volatile private var lastTrace: String = "{}"
    @Volatile private var lastFi = 0L; @Volatile private var lastClip = -1; @Volatile private var lastPtsUs = -1L
    @Volatile private var lastCandidates: List<Box> = emptyList()
    private var wakeLock: PowerManager.WakeLock? = null
    private lateinit var power: PowerManager

    private val pipeLock = Any()
    @Volatile private var config = ProbeConfig()
    @Volatile private var detector: YoloDetector? = null
    private var source: FrameSource? = null
    private var piLink: PiLink? = null
    private var activeLinkMode: LinkMode = LinkMode.OFF

    // Accumulators since the last 1 s tick (guarded by statLock).
    private val statLock = Any()
    private var nFrames = 0
    private var sumPre = 0.0; private var sumInf = 0.0; private var sumPost = 0.0; private var sumDelay = 0.0
    private var personsNow = 0
    private var personsMaxLog = 0
    private var totalFrames = 0L
    @Volatile private var lastFrameNs = 0L
    @Volatile private var lastBoxes: List<Box> = emptyList()
    /** The shared core's last decision (who to show, bearings, why), sent over BLE. */
    @Volatile private var lastDecision: se.esight.core.Decision? = null
    /** Set when a new clip starts: the brain forgets its tracks before the next frame. */
    @Volatile private var resetTracks = false
    private var speed: SpeedSource? = null
    /** Shared decision code (kotlin/core), rebuilt when the model or threshold changes. */
    @Volatile private var brain = se.esight.core.Brain()
    private var lastPreviewNs = 0L

    private var startedNs = 0L
    private var stalls = 0
    private var inStall = false
    private var lastThermal = -1
    private var lastScreen: Boolean? = null
    private var lastCar: Boolean? = null
    private var ticks = 0
    private var status = "Starting"

    private val thermalListener = PowerManager.OnThermalStatusChangedListener { st ->
        log.event("Thermal status -> $st (${thermalName(st)})")
    }

    override fun onCreate() {
        super.onCreate()
        power = getSystemService(PowerManager::class.java)
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "E-sight probe", NotificationManager.IMPORTANCE_LOW))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            ACTION_STOP -> { stopEverything(); return START_NOT_STICKY }
            ACTION_START -> {
                val newConfig = configFromIntent(intent)
                goForeground(newConfig)
                if (startedNs == 0L) firstStart()
                control.execute { applyConfig(newConfig) }
            }
        }
        return START_NOT_STICKY
    }

    private fun goForeground(c: ProbeConfig) {
        val stopPi = PendingIntent.getService(this, 1, Intent(this, ProbeService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        val openPi = PendingIntent.getActivity(this, 2, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val n: Notification = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentTitle("E-sight probe running")
            .setContentText("Detection test is logging. Tap to open.")
            .setContentIntent(openPi)
            .addAction(0, "Stop", stopPi)
            .setOngoing(true)
            .build()
        var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        if (c.linkMode.usesBle && ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED) {
            types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        }
        ServiceCompat.startForeground(this, NOTIF_ID, n, types)
    }

    private fun firstStart() {
        startedNs = SystemClock.elapsedRealtimeNanos()
        log = ProbeLog(this)
        trace = TraceLog(this, log.stamp)
        val pkg = packageManager.getPackageInfo(packageName, 0)
        log.event("Probe started. App ${LogDump.buildLabel(this)}, device ${android.os.Build.MODEL}, Android ${android.os.Build.VERSION.RELEASE}, trace ${trace.file.name}")
        wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "esight:probe").also { it.acquire() }
        power.addThermalStatusListener(thermalListener)
        speed = SpeedSource(this) { log.event(it) }.also { sp -> main.post { sp.start() } }
        main.post(tick)
    }

    /** Apply a new configuration: restart only what changed. Runs on the control thread. */
    private fun applyConfig(c: ProbeConfig) {
        val old = config
        val first = detector == null
        config = c
        log.event("Config: source ${c.source} videos ${c.videoUris.size} maxSpeed ${c.videoMaxSpeed} maxFps ${c.maxFps} model ${c.model} backend ${c.backend} conf ${c.confThreshold} link ${c.linkMode} sendReal ${c.bleSendDetections} showLeds ${c.showLeds} view ${c.view}")

        val needDetector = first || old.model != c.model || old.backend != c.backend
        val needSource = needDetector || old.source != c.source || old.videoUris != c.videoUris || old.videoMaxSpeed != c.videoMaxSpeed

        if (needSource) {
            val s = synchronized(pipeLock) { source.also { source = null } }
            if (s != null) runOnMainAndWait { } // let queued camera callbacks drain
            s?.stop()
        }
        if (needDetector) {
            synchronized(pipeLock) {
                detector?.close(); detector = null
            }
            status = "Loading model on ${c.backend}…"
            try {
                val d = YoloDetector(this, c.model, c.backend) { log.event(it) }
                synchronized(pipeLock) { detector = d }
                if (d.backend != c.backend) {
                    log.event("Fell back from ${c.backend} to ${d.backend}")
                    ProbeState.notice.value = "${c.backend} did not load: the model runs on ${d.backend}" +
                        if (d.backend == Backend.CPU) ", which uses a lot of CPU and heat" else ""
                }
            } catch (t: Throwable) {
                log.event("Model failed: ${t.message}")
                status = "Model failed: ${t.message}"
                return
            }
        }
        if (needSource) {
            val newSource: FrameSource? = when (c.source) {
                Source.CAMERA -> CameraSource(this, this, ::onFrame) { log.event(it) }
                Source.VIDEO -> c.videoUris.takeIf { it.isNotEmpty() }?.let { VideoSource(this, it, c.videoMaxSpeed, ::onFrame, { m -> log.event(m) }, ::onClip) }
            }
            if (newSource == null) {
                status = "Choose videos first"
                log.event(status)
            } else {
                synchronized(pipeLock) { source = newSource }
                writeRunLine(c)
                Reports.clearBefore()
                if (c.source == Source.CAMERA) main.post { newSource.start() } else newSource.start()
                status = "Running"
                inStall = false
                lastFrameNs = SystemClock.elapsedRealtimeNanos()
            }
        }

        if (c.linkMode != activeLinkMode) {
            stopLink()
            if (c.linkMode.enabled) startLink(c.linkMode)
        }
    }

    private fun runOnMainAndWait(block: () -> Unit) {
        val latch = java.util.concurrent.CountDownLatch(1)
        main.post { block(); latch.countDown() }
        latch.await(1, TimeUnit.SECONDS)
    }

    /** The "run" trace line: everything needed to know what ran (format in TRACE.md). */
    private fun writeRunLine(c: ProbeConfig) {
        val d = detector ?: return
        val pkg = packageManager.getPackageInfo(packageName, 0)
        val line = buildString {
            append("{\"t\":\"run\",\"v\":").append(TraceLog.VERSION).append(",\"src\":\"phone\"")
            append(",\"ms\":").append(trace.ms())
            append(",\"utc\":").append(TraceLog.q(ProbeLog.utcFormat().format(java.util.Date())))
            append(",\"app\":").append(TraceLog.q(pkg.versionName ?: "?")).append(",\"vc\":").append(pkg.longVersionCode).append(",\"git\":").append(TraceLog.q(BuildConfig.GIT_SHA)).append(",\"built_by\":").append(TraceLog.q(BuildConfig.BUILT_BY))
            append(",\"device\":").append(TraceLog.q(android.os.Build.MODEL)).append(",\"android\":").append(TraceLog.q(android.os.Build.VERSION.RELEASE))
            append(",\"model\":\"").append(d.model.name).append("\",\"model_file\":").append(TraceLog.q(d.model.asset))
            append(",\"imgsz\":").append(d.size).append(",\"backend\":\"").append(d.backend.name).append("\",\"backend_wanted\":\"").append(c.backend.name).append('"')
            append(",\"conf\":").append(c.confThreshold).append(",\"iou\":0.45,\"floor\":").append(TRACE_FLOOR)
            append(",\"source\":\"").append(c.source.name.lowercase()).append("\",\"videos\":").append(c.videoUris.size)
            append(",\"max_speed\":").append(c.videoMaxSpeed).append(",\"max_fps\":").append(c.maxFps)
            append(",\"ble\":").append(c.bleEnabled).append(",\"link_mode\":\"").append(c.linkMode.name.lowercase()).append("\",\"ble_real\":").append(c.bleSendDetections)
            append(",\"hfov\":").append(se.esight.core.Settings.DEFAULT.hfovDeg).append(",\"leds\":").append(ledCount())
            append(",\"show_leds\":").append(c.showLeds).append(",\"view\":\"").append(c.view.name.lowercase()).append("\"}")
        }
        runLine = line
        trace.run(line)
    }

    private fun ledCount(): Int = piLink?.piStatus?.ledCount?.takeIf { it > 0 } ?: se.esight.core.Settings.DEFAULT.ledCount

    private fun onClip(index: Int, of: Int, name: String, w: Int, h: Int) {
        clipOf = of; clipName = name
        resetTracks = true
        Reports.clearBefore()
        trace.add("{\"t\":\"clip\",\"ms\":${trace.ms()},\"clip\":$index,\"of\":$of,\"name\":${TraceLog.q(name)},\"w\":$w,\"h\":$h}")
    }

    private var nextDueNs = 0L
    @Volatile private var capDropped = 0L

    private fun onFrame(f: FrameIn) {
        // Rate cap first, before any work: a dropped frame costs only this check. Frames are due
        // every 1/maxFps s on average, so a 30 fps camera with a 20 cap keeps 2 of every 3 frames.
        val c = config
        val nowCap = SystemClock.elapsedRealtimeNanos()
        if (!(c.source == Source.VIDEO && c.videoMaxSpeed) && c.maxFps in 1..29 && Reports.pending.get() == null) {
            val interval = 1_000_000_000L / c.maxFps
            if (nowCap < nextDueNs - interval / 4) { capDropped++; return }
            nextDueNs = if (nowCap - nextDueNs > interval) nowCap + interval else nextDueNs + interval
        }
        synchronized(pipeLock) {
            val d = detector ?: return
            val now0 = SystemClock.elapsedRealtimeNanos()
            val mark = Reports.pending.get()
            val wantPreview = mark != null || (ProbeState.previewWanted && now0 - lastPreviewNs > 100_000_000L)
            val bmp = if (wantPreview) Bitmap.createBitmap(d.size, d.size, Bitmap.Config.ARGB_8888) else null
            val t0 = SystemClock.elapsedRealtimeNanos()
            d.preprocess(f.image, f.crop, f.rotation, bmp)
            val t1 = SystemClock.elapsedRealtimeNanos()
            d.infer()
            val t2 = SystemClock.elapsedRealtimeNanos()
            // One decode down to the trace floor; the shown set is the same as postprocess(conf)
            // because NMS only lets a higher score suppress a lower one.
            val candidates = d.postprocess(TRACE_FLOOR, maxDet = TRACE_MAX_DET)
            val thr = config.confThreshold
            val leds = ledCount()
            // Shared core decides who is shown, their fates, LED estimates and bearings for BLE.
            val b = brain.takeIf { it.settings.modelSize == d.size && it.settings.conf == thr && it.settings.ledCount == leds }
                ?: se.esight.core.Brain(se.esight.core.Settings.DEFAULT.overriding(mapOf(
                    "model.size" to d.size.toString(),
                    "detect.conf" to thr.toString(),
                    "led.count" to leds.toString(),
                ))).also { brain = it; log.event("Brain: policy ${it.settings.policyMode}, link v${it.settings.linkVersion}, camera h ${it.settings.cameraHeightM} m pitch ${it.settings.cameraPitchDeg} deg hfov ${it.settings.hfovDeg}") }
            if (resetTracks) { resetTracks = false; b.reset() }
            // Video clips have no real speed: the brain assumes speed.default_kmh and logs that.
            val gps = if (config.source == Source.CAMERA) speed?.speedMps else null
            val decision = b.decide(candidates, d.content, f.captureNs / 1_000_000, gps)
            LinkWire.version = b.settings.linkVersion
            LinkWire.overflow = decision.overflow
            val boxes = decision.boxes
            lastDecision = decision
            val t3 = SystemClock.elapsedRealtimeNanos()
            lastBoxes = boxes
            lastCandidates = candidates
            lastFrameNs = t3
            val line = traceLine(f, d, decision, t3, (t1 - t0) / 1e6f, (t2 - t1) / 1e6f, (t3 - t2) / 1e6f, (t3 - f.captureNs) / 1e6f)
            trace.add(line)
            if (decision.events.isNotEmpty()) {
                val pos = "\"ms\":${trace.ms(t3)},\"clip\":${f.clip},\"fi\":${f.frameNo},\"pts\":${if (f.ptsUs >= 0) f.ptsUs / 1000 else -1}"
                for (ev in se.esight.core.Trace.eventLines(decision, pos)) trace.add(ev)
            }
            lastTrace = line; lastFi = f.frameNo; lastClip = f.clip; lastPtsUs = f.ptsUs
            if (bmp != null) {
                lastPreviewNs = t3
                ProbeState.frame.value = ProbeFrame(bmp, d.size, boxes, d.contentX0, d.contentY0, d.contentW, d.contentH, marks(decision))
                Reports.offerBefore(bmp, d.contentX0, d.contentY0, d.contentW, d.contentH, f.frameNo, f.clip, f.ptsUs, trace.ms(t3), line)
            }
            if (mark != null && Reports.pending.compareAndSet(mark, null)) {
                serveMark(mark, bmp, d.contentX0, d.contentY0, d.contentW, d.contentH, true, f.frameNo, f.clip, f.ptsUs, line, candidates, d.size, decision)
            }
            synchronized(statLock) {
                nFrames++; totalFrames++
                sumPre += (t1 - t0) / 1e6; sumInf += (t2 - t1) / 1e6; sumPost += (t3 - t2) / 1e6
                sumDelay += (t3 - f.captureNs) / 1e6
                personsNow = boxes.size
                if (boxes.size > personsMaxLog) personsMaxLog = boxes.size
            }
        }
    }

    /** Each person as the calm rules left them, for the overlay (boxes in input pixels). */
    private fun marks(dec: se.esight.core.Decision): List<Mark> {
        val out = ArrayList<Mark>(dec.detections.size)
        val byDet = HashMap<Int, se.esight.core.TrackDiag>()
        for (k in dec.tracks) if (k.det >= 0) byDet[k.det] = k
        dec.targets.forEachIndexed { i, t ->
            val dist = byDet[t.det]?.distM ?: dec.tracks.firstOrNull { it.id == t.trackId }?.distM ?: Float.NaN
            out += Mark(t.box, maxOf(0, t.level.wire), "shown", dec.estimatedLeds[i], dist)
        }
        val shownDets = dec.targets.map { it.det }.toSet()
        dec.detections.forEachIndexed { i, det ->
            if (i in shownDets || !det.fate.startsWith("policy:")) return@forEachIndexed
            out += Mark(det.box, -1, det.fate.removePrefix("policy:"), -1, byDet[i]?.distM ?: Float.NaN)
        }
        return out
    }

    /** One "f" trace line (format in TRACE.md). Boxes are 0..1 of the picture without letterbox bars. */
    private fun traceLine(f: FrameIn, d: YoloDetector, decision: se.esight.core.Decision, tNs: Long, pre: Float, inf: Float, post: Float, lag: Float): String {
        val b = sb; b.setLength(0)
        with(TraceLog) {
            b.append("{\"t\":\"f\",\"ms\":").append(trace.ms(tNs))
            b.append(",\"clip\":").append(f.clip).append(",\"fi\":").append(f.frameNo)
            b.append(",\"pts\":").append(if (f.ptsUs >= 0) f.ptsUs / 1000 else -1)
            b.append(",\"lag\":").num(lag, 1).append(",\"pre\":").num(pre, 1).append(",\"inf\":").num(inf, 1).append(",\"post\":").num(post, 1)
            b.append(',').append(se.esight.core.Trace.decisionFields(decision, d.content))
            b.append(",\"seq\":").append(piLink?.currentSeq ?: -1).append('}')
        }
        return b.toString()
    }

    private fun serveMark(
        req: Reports.Request, bmp: Bitmap?, cx: Float, cy: Float, cw: Float, ch: Float, live: Boolean,
        fi: Long, clip: Int, ptsUs: Long, line: String, cands: List<Box>, size: Int, decision: se.esight.core.Decision?,
    ) {
        val m = Reports.Mark(
            req, bmp, cx, cy, cw, ch, live, fi, clip, clipOf, clipName, ptsUs,
            trace.ms(), trace.file.name, line, runLine, cands, size, config, ProbeState.stats.value, ledCount(),
            piLink?.currentSeq ?: -1, log.events, (SystemClock.elapsedRealtimeNanos() - req.elapsedNs) / 1_000_000L,
            decision,
        )
        val folder = Reports.folderName(m)
        val shownCount = decision?.targets?.size ?: cands.count { it.conf >= config.confThreshold }
        trace.add("{\"t\":\"mark\",\"ms\":${trace.ms()},\"clip\":$clip,\"fi\":$fi,\"pts\":${if (ptsUs >= 0) ptsUs / 1000 else -1},\"live\":$live,\"utc_ms\":${req.wallMs},\"report\":${TraceLog.q(folder)}}")
        log.event("MARK (Something's wrong here): frame $fi${if (clip >= 0) " clip ${clip + 1}/$clipOf $clipName at ${ptsUs / 1000} ms" else " camera"}, $shownCount shown of ${cands.size} candidates, report $folder")
        Reports.write(this, m) { path, err ->
            if (err != null) {
                log.event("Report failed: ${err.javaClass.simpleName}: ${err.message}")
                ProbeState.notice.value = "Could not save the report: ${err.message}"
            } else {
                log.event("Report saved to $path")
                ProbeState.notice.value = "Marked. Report saved to $path"
            }
        }
    }

    // ---------------- Pi link (BLE / USB / Auto) ----------------

    private fun hasBtPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    private fun startLink(mode: LinkMode) {
        val created: PiLink? = when (mode) {
            LinkMode.OFF -> null
            LinkMode.BLE -> {
                if (!hasBtPermission()) { log.event("BLE: no Bluetooth permission"); null }
                else BleLink(this) { log.event(it) }
            }
            LinkMode.USB -> UsbLink(log = { log.event(it) })
            LinkMode.AUTO -> {
                val blePart = if (hasBtPermission()) BleLink(this) { log.event(it) } else {
                    log.event("AutoLink: no Bluetooth permission, starting on USB only")
                    null
                }
                val usbPart = UsbLink(log = { log.event(it) })
                AutoLink(blePart, usbPart, log = { log.event(it) })
            }
        }
        if (created == null) {
            activeLinkMode = LinkMode.OFF
            return
        }
        activeLinkMode = mode
        piLink = created
        created.start()
        var dummyPhase = 0
        bleTimer = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "link-send") }.also { t ->
            t.scheduleAtFixedRate({
                try {
                    val link = piLink ?: return@scheduleAtFixedRate
                    if (!config.bleSendDetections) {
                        // Dummy scene: 8 targets sweeping, 46 bytes, test flag set.
                        dummyPhase = (dummyPhase + 1) % 600
                        val targets = (0 until 8).map { i ->
                            WireTarget(i + 1, ((dummyPhase - 300) + i * 40).coerceIn(-350, 350), 6, 200)
                        }
                        link.send(targets, test = true)
                    } else {
                        // Real detections, but silent when frames stopped (as the real protocol says).
                        val d = detector ?: return@scheduleAtFixedRate
                        if (SystemClock.elapsedRealtimeNanos() - lastFrameNs > BleLink.TTL_MS * 1_000_000L) return@scheduleAtFixedRate
                        // The shared core decided who to show and their bearings (camera.hfov_deg) in onFrame.
                        val dec = lastDecision ?: return@scheduleAtFixedRate
                        link.send(dec.wire, test = false)
                    }
                } catch (t: Throwable) {
                    log.event("Link send error: ${t.message}")
                }
            }, 0, 33, TimeUnit.MILLISECONDS)
        }
    }

    private fun stopLink() {
        bleTimer?.shutdownNow(); bleTimer = null
        piLink?.stop(); piLink = null
        activeLinkMode = LinkMode.OFF
    }

    // ---------------- 1 Hz tick: stats, watchdog, log ----------------

    private val tick = object : Runnable {
        override fun run() {
            try { doTick() } catch (t: Throwable) { log.event("Tick error: ${t.message}") }
            main.postDelayed(this, 1000)
        }
    }

    private var lastRadios = ""
    @Volatile private var radiosNow = ""

    /**
     * Wi-Fi, Bluetooth and car-mode state, as far as Android lets an app see it. Wireless Android
     * Auto (MK's CarTablet) shows up as a Wi-Fi network without internet plus Bluetooth audio and car mode.
     */
    private fun radioState(): String {
        val parts = ArrayList<String>()
        try {
            val wm = applicationContext.getSystemService(android.net.wifi.WifiManager::class.java)
            parts += "wifi=${if (wm?.isWifiEnabled == true) "on" else "off"}"
            val cm = getSystemService(android.net.ConnectivityManager::class.java)
            var wifiNets = 0; var wifiNoInternet = 0
            @Suppress("DEPRECATION")
            for (n in cm.allNetworks) {
                val caps = cm.getNetworkCapabilities(n) ?: continue
                if (!caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)) continue
                wifiNets++
                if (!caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)) wifiNoInternet++
            }
            parts += "wifi_nets=$wifiNets"; parts += "wifi_no_internet=$wifiNoInternet"
            val active = cm.getNetworkCapabilities(cm.activeNetwork)
            parts += "default=" + when {
                active == null -> "none"
                active.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                active.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) -> "cell"
                else -> "other"
            }
        } catch (t: Throwable) { parts += "wifi=?" }
        try {
            val ad = getSystemService(android.bluetooth.BluetoothManager::class.java)?.adapter
            parts += "bt=${if (ad?.isEnabled == true) "on" else "off"}"
            if (ad != null && ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED) {
                val a2dp = ad.getProfileConnectionState(android.bluetooth.BluetoothProfile.A2DP) == android.bluetooth.BluetoothProfile.STATE_CONNECTED
                val hfp = ad.getProfileConnectionState(android.bluetooth.BluetoothProfile.HEADSET) == android.bluetooth.BluetoothProfile.STATE_CONNECTED
                parts += "bt_audio=$a2dp"; parts += "bt_call=$hfp"
            } else parts += "bt_audio=?"
        } catch (t: Throwable) { parts += "bt=?" }
        val usbNet = UsbLink.findUsbNet()
        parts += if (usbNet != null) "usb_tether=true(${usbNet.ifName})" else "usb_tether=false"
        parts += "car_mode=${isCarMode()}"
        return parts.joinToString(" ").also { radiosNow = it }
    }

    private var lastTickNs = 0L
    private var lastSent = 0L

    private fun doTick() {
        val now = SystemClock.elapsedRealtimeNanos()
        val dt = if (lastTickNs == 0L) 1.0 else (now - lastTickNs) / 1e9
        lastTickNs = now
        ticks++

        // Watchdog: frames stopped?
        val sinceFrame = (now - lastFrameNs) / 1e9
        val src = synchronized(pipeLock) { source }
        if (src != null && sinceFrame > 2.0 && !inStall) {
            inStall = true; stalls++
            log.event("STALL: no frame for ${"%.1f".format(sinceFrame)} s (screen ${power.isInteractive}, car mode ${isCarMode()})")
        } else if (inStall && sinceFrame < 1.0) {
            inStall = false
            log.event("Frames resumed")
        }

        val radios = radioState()
        if (radios != lastRadios) { log.event("Radios: $radios"); lastRadios = radios }

        val screen = power.isInteractive
        if (screen != lastScreen) { log.event("Screen ${if (screen) "on" else "off"}"); lastScreen = screen }
        val car = isCarMode()
        if (car != lastCar) { log.event("Car mode (Android Auto) ${if (car) "on" else "off"}"); lastCar = car }

        val battery = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val tempC = (battery?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE) ?: Int.MIN_VALUE)
            .let { if (it == Int.MIN_VALUE) Float.NaN else it / 10f }
        val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val plugged = (battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
        val thermal = power.currentThermalStatus
        if (lastThermal == -1) { log.event("Thermal status at start: $thermal (${thermalName(thermal)})"); lastThermal = thermal }
        val headroom = try { power.getThermalHeadroom(10) } catch (_: Throwable) { Float.NaN }

        val logNow = ticks % 10 == 0
        val link = piLink
        val bs = link?.snapshot(resetWindow = logNow) ?: BleStats()
        val sendRate = ((bs.sent - lastSent) / dt).toFloat().coerceAtLeast(0f)
        lastSent = bs.sent
        val pi = link?.piStatus
        val piAge = if (pi == null) -1L else (now - link.piStatusAtNs) / 1_000_000L
        if (pi != null && (pi.underVoltageNow || pi.stripError) && ticks % 10 == 0) {
            log.event("Pi reports: undervoltage ${pi.underVoltageNow} strip error ${pi.stripError} throttled ${pi.throttledNow} cpu ${pi.cpuTempC} C")
        }
        piLink?.let {
            if (ticks % 30 == 0) log.event(
                "link mode=${config.linkMode.name.lowercase()} tx=${bs.transport} seq=${it.currentSeq} " +
                    "sent=${bs.sent} echoed=${bs.echoed} lost=${bs.lost} fb=${bs.fallbacks} state=${bs.state}"
            )
        }
        // A press that no frame served (stalled or paused): use the last preview instead.
        Reports.pending.get()?.let { req ->
            if (now - req.elapsedNs > MARK_TIMEOUT_NS && Reports.pending.compareAndSet(req, null)) {
                val pf = ProbeState.frame.value
                control.execute {
                    serveMark(req, pf?.bitmap, pf?.contentX0 ?: 0f, pf?.contentY0 ?: 0f, pf?.contentW ?: 1f, pf?.contentH ?: 1f, false,
                        lastFi, lastClip, lastPtsUs, lastTrace, lastCandidates, pf?.size ?: 0, lastDecision)
                }
            }
        }
        val d = detector
        val stats: ProbeStats
        val personsMax: Int
        synchronized(statLock) {
            val n = nFrames
            stats = ProbeStats(
                running = true,
                status = if (inStall) "STALLED (no frames)" else status,
                source = src?.name ?: "-",
                backend = d?.backend?.name ?: "-",
                model = d?.model?.name ?: "-",
                fps = (n / dt).toFloat(),
                preMs = if (n > 0) (sumPre / n).toFloat() else Float.NaN,
                inferMs = if (n > 0) (sumInf / n).toFloat() else Float.NaN,
                postMs = if (n > 0) (sumPost / n).toFloat() else Float.NaN,
                delayMs = if (n > 0) (sumDelay / n).toFloat() else Float.NaN,
                delayLabel = if (src?.name == "camera") "camera to result" else "decode to result",
                persons = personsNow,
                frames = totalFrames,
                stalls = stalls,
                thermalStatus = thermal,
                headroom = headroom,
                batteryTempC = tempC,
                batteryPct = if (level >= 0) level * 100 / scale else -1,
                charging = plugged,
                screenOn = screen,
                carMode = car,
                uptimeS = (now - startedNs) / 1_000_000_000L,
                ble = bs,
                bleSendRate = sendRate,
                bleSeq = link?.currentSeq ?: 0,
                linkMode = config.linkMode.name.lowercase(),
                piHasStatus = link?.hasStatus ?: false,
                pi = pi,
                piAgeMs = piAge,
                logFile = log.csv.name,
                clip = if (src?.name == "video") ProbeState.clip else "",
            )
            nFrames = 0; sumPre = 0.0; sumInf = 0.0; sumPost = 0.0; sumDelay = 0.0
            personsMax = personsMaxLog
            if (logNow) personsMaxLog = 0
        }
        ProbeState.stats.value = stats
        if (logNow) log.row(stats, personsMax)
        trace.add(statusLine(stats))
    }

    /** 1 Hz "s" trace line: speed, heat and link, so their development can be plotted next to the frames. */
    private fun statusLine(s: ProbeStats): String = buildString {
        with(TraceLog) {
            append("{\"t\":\"s\",\"ms\":").append(trace.ms()).append(",\"fps\":").num(s.fps, 1)
            append(",\"pre\":").num(s.preMs, 1).append(",\"inf\":").num(s.inferMs, 1).append(",\"post\":").num(s.postMs, 1).append(",\"lag\":").num(s.delayMs, 1)
            append(",\"frames\":").append(s.frames).append(",\"stalls\":").append(s.stalls).append(",\"stalled\":").append(inStall)
            append(",\"thermal\":").append(s.thermalStatus).append(",\"headroom\":").num(s.headroom, 3)
            append(",\"batt_c\":").num(s.batteryTempC, 1).append(",\"batt\":").append(s.batteryPct).append(",\"chg\":").append(s.charging)
            append(",\"screen\":").append(s.screenOn).append(",\"car\":").append(s.carMode)
            append(",\"ble\":").append(TraceLog.q(s.ble.state)).append(",\"ble_sent\":").append(s.ble.sent).append(",\"ble_lost\":").append(s.ble.lost)
            append(",\"link_tx\":").append(TraceLog.q(s.ble.transport)).append(",\"link_fb\":").append(s.ble.fallbacks)
            append(",\"rtt95\":").num(s.ble.rttP95, 1).append(",\"pi_age\":").append(s.piAgeMs)
            append(",\"gps\":").append(TraceLog.q(speed?.describe() ?: "off"))
            append(",\"pi_lit\":").append(s.pi?.litTargets ?: -1).append(",\"radios\":").append(TraceLog.q(radiosNow)).append(",\"drops\":").append(trace.droppedTotal).append(",\"cap_dropped\":").append(capDropped).append('}')
        }
    }

    private fun isCarMode(): Boolean =
        getSystemService(UiModeManager::class.java).currentModeType == Configuration.UI_MODE_TYPE_CAR

    private fun thermalName(s: Int) = when (s) {
        PowerManager.THERMAL_STATUS_NONE -> "none"
        PowerManager.THERMAL_STATUS_LIGHT -> "light"
        PowerManager.THERMAL_STATUS_MODERATE -> "moderate"
        PowerManager.THERMAL_STATUS_SEVERE -> "severe"
        PowerManager.THERMAL_STATUS_CRITICAL -> "critical"
        PowerManager.THERMAL_STATUS_EMERGENCY -> "emergency"
        PowerManager.THERMAL_STATUS_SHUTDOWN -> "shutdown"
        else -> "?"
    }

    private fun stopEverything() {
        main.removeCallbacks(tick)
        control.execute {
            val s = synchronized(pipeLock) { source.also { source = null } }
            s?.stop()
            stopLink()
            main.post { speed?.stop() }
            synchronized(pipeLock) { detector?.close(); detector = null }
            if (startedNs != 0L) {
                log.event("Probe stopped after ${(SystemClock.elapsedRealtimeNanos() - startedNs) / 1_000_000_000L} s, $stalls stalls, ${trace.droppedTotal} trace lines dropped")
                trace.add("{\"t\":\"stop\",\"ms\":${trace.ms()},\"utc\":${TraceLog.q(ProbeLog.utcFormat().format(java.util.Date()))}}")
                trace.close()
                power.removeThermalStatusListener(thermalListener)
            }
            wakeLock?.let { if (it.isHeld) it.release() }
            ProbeState.stats.value = ProbeState.stats.value.copy(running = false, status = "Stopped")
            main.post {
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    override fun onDestroy() {
        main.removeCallbacks(tick)
        control.shutdown()
        super.onDestroy()
    }
}
