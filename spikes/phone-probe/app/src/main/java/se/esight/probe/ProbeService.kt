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
            putExtra("model", c.model.name)
            putExtra("backend", c.backend.name)
            putExtra("ble", c.bleEnabled)
            putExtra("bleReal", c.bleSendDetections)
        }

        private fun configFromIntent(i: Intent) = ProbeConfig(
            source = Source.valueOf(i.getStringExtra("source") ?: Source.CAMERA.name),
            videoUris = i.getStringArrayListExtra("videos")?.map { Uri.parse(it) } ?: emptyList(),
            videoMaxSpeed = i.getBooleanExtra("maxSpeed", false),
            model = ModelChoice.valueOf(i.getStringExtra("model") ?: ModelChoice.N640.name),
            backend = Backend.valueOf(i.getStringExtra("backend") ?: Backend.NPU.name),
            bleEnabled = i.getBooleanExtra("ble", false),
            bleSendDetections = i.getBooleanExtra("bleReal", false),
        )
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
    private var ble: BleLink? = null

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
        if (c.bleEnabled && ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED) {
            types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        }
        ServiceCompat.startForeground(this, NOTIF_ID, n, types)
    }

    private fun firstStart() {
        startedNs = SystemClock.elapsedRealtimeNanos()
        log = ProbeLog(this)
        trace = TraceLog(this, log.stamp)
        val pkg = packageManager.getPackageInfo(packageName, 0)
        log.event("Probe started. App ${pkg.versionName} (${pkg.longVersionCode}), device ${android.os.Build.MODEL}, Android ${android.os.Build.VERSION.RELEASE}, trace ${trace.file.name}")
        wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "esight:probe").also { it.acquire() }
        power.addThermalStatusListener(thermalListener)
        main.post(tick)
    }

    /** Apply a new configuration: restart only what changed. Runs on the control thread. */
    private fun applyConfig(c: ProbeConfig) {
        val old = config
        val first = detector == null
        config = c
        log.event("Config: source ${c.source} videos ${c.videoUris.size} maxSpeed ${c.videoMaxSpeed} model ${c.model} backend ${c.backend} conf ${c.confThreshold} ble ${c.bleEnabled} bleReal ${c.bleSendDetections} showLeds ${c.showLeds}")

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
                if (d.backend != c.backend) log.event("Fell back from ${c.backend} to ${d.backend}")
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

        if (c.bleEnabled && ble == null) startBle()
        if (!c.bleEnabled && ble != null) stopBle()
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
            append(",\"app\":").append(TraceLog.q(pkg.versionName ?: "?")).append(",\"vc\":").append(pkg.longVersionCode)
            append(",\"device\":").append(TraceLog.q(android.os.Build.MODEL)).append(",\"android\":").append(TraceLog.q(android.os.Build.VERSION.RELEASE))
            append(",\"model\":\"").append(d.model.name).append("\",\"model_file\":").append(TraceLog.q(d.model.asset))
            append(",\"imgsz\":").append(d.size).append(",\"backend\":\"").append(d.backend.name).append("\",\"backend_wanted\":\"").append(c.backend.name).append('"')
            append(",\"conf\":").append(c.confThreshold).append(",\"iou\":0.45,\"floor\":").append(TRACE_FLOOR)
            append(",\"source\":\"").append(c.source.name.lowercase()).append("\",\"videos\":").append(c.videoUris.size)
            append(",\"max_speed\":").append(c.videoMaxSpeed)
            append(",\"ble\":").append(c.bleEnabled).append(",\"ble_real\":").append(c.bleSendDetections)
            append(",\"hfov\":").append(se.esight.core.Settings.DEFAULT.hfovDeg).append(",\"leds\":").append(ledCount())
            append(",\"show_leds\":").append(c.showLeds).append('}')
        }
        runLine = line
        trace.run(line)
    }

    private fun ledCount(): Int = ble?.piStatus?.ledCount?.takeIf { it > 0 } ?: 60

    private fun onClip(index: Int, of: Int, name: String, w: Int, h: Int) {
        clipOf = of; clipName = name
        Reports.clearBefore()
        trace.add("{\"t\":\"clip\",\"ms\":${trace.ms()},\"clip\":$index,\"of\":$of,\"name\":${TraceLog.q(name)},\"w\":$w,\"h\":$h}")
    }

    private fun onFrame(f: FrameIn) {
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
            // Shared core decides who is shown (and their bearings for BLE). TODO next: write
            // decision.detections fates and "tg" into the trace via Trace.decisionFields.
            val b = brain.takeIf { it.settings.modelSize == d.size && it.settings.conf == thr }
                ?: se.esight.core.Brain(se.esight.core.Settings.DEFAULT.overriding(mapOf(
                    "model.size" to d.size.toString(), "detect.conf" to thr.toString()))).also { brain = it }
            val decision = b.decide(candidates, d.content, f.captureNs / 1_000_000)
            val boxes = decision.boxes
            lastDecision = decision
            val t3 = SystemClock.elapsedRealtimeNanos()
            lastBoxes = boxes
            lastCandidates = candidates
            lastFrameNs = t3
            val line = traceLine(f, d, candidates, thr, t3, (t1 - t0) / 1e6f, (t2 - t1) / 1e6f, (t3 - t2) / 1e6f, (t3 - f.captureNs) / 1e6f)
            trace.add(line)
            lastTrace = line; lastFi = f.frameNo; lastClip = f.clip; lastPtsUs = f.ptsUs
            if (bmp != null) {
                lastPreviewNs = t3
                ProbeState.frame.value = ProbeFrame(bmp, d.size, boxes, d.contentX0, d.contentY0, d.contentW, d.contentH)
                Reports.offerBefore(bmp, d.contentX0, d.contentY0, d.contentW, d.contentH, f.frameNo, f.clip, f.ptsUs, trace.ms(t3), line)
            }
            if (mark != null && Reports.pending.compareAndSet(mark, null)) {
                serveMark(mark, bmp, d.contentX0, d.contentY0, d.contentW, d.contentH, true, f.frameNo, f.clip, f.ptsUs, line, candidates, d.size)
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

    /** One "f" trace line (format in TRACE.md). Boxes are 0..1 of the picture without letterbox bars. */
    private fun traceLine(f: FrameIn, d: YoloDetector, cands: List<Box>, thr: Float, tNs: Long, pre: Float, inf: Float, post: Float, lag: Float): String {
        val b = sb; b.setLength(0)
        val cx0 = d.contentX0; val cy0 = d.contentY0; val cw = d.contentW; val ch = d.contentH
        with(TraceLog) {
            b.append("{\"t\":\"f\",\"ms\":").append(trace.ms(tNs))
            b.append(",\"clip\":").append(f.clip).append(",\"fi\":").append(f.frameNo)
            b.append(",\"pts\":").append(if (f.ptsUs >= 0) f.ptsUs / 1000 else -1)
            b.append(",\"lag\":").num(lag, 1).append(",\"pre\":").num(pre, 1).append(",\"inf\":").num(inf, 1).append(",\"post\":").num(post, 1)
            b.append(",\"det\":[")
            for ((i, x) in cands.withIndex()) {
                if (i > 0) b.append(',')
                b.append('[').num((x.x1 - cx0) / cw, 3).append(',').num((x.y1 - cy0) / ch, 3).append(',')
                    .num((x.x2 - cx0) / cw, 3).append(',').num((x.y2 - cy0) / ch, 3).append(',').num(x.conf, 3).append(']')
            }
            b.append("],\"led\":[")
            val n = ledCount(); var first = true
            for (x in cands) if (x.conf >= thr) {
                if (!first) b.append(','); first = false
                b.append(MainUiLed.estimate(((x.x1 + x.x2) / 2f - cx0) / cw, n))
            }
            b.append("],\"seq\":").append(ble?.currentSeq ?: -1).append('}')
        }
        return b.toString()
    }

    private fun serveMark(
        req: Reports.Request, bmp: Bitmap?, cx: Float, cy: Float, cw: Float, ch: Float, live: Boolean,
        fi: Long, clip: Int, ptsUs: Long, line: String, cands: List<Box>, size: Int,
    ) {
        val m = Reports.Mark(
            req, bmp, cx, cy, cw, ch, live, fi, clip, clipOf, clipName, ptsUs,
            trace.ms(), trace.file.name, line, runLine, cands, size, config, ProbeState.stats.value, ledCount(),
            ble?.currentSeq ?: -1, log.events, (SystemClock.elapsedRealtimeNanos() - req.elapsedNs) / 1_000_000L,
        )
        val folder = Reports.folderName(m)
        trace.add("{\"t\":\"mark\",\"ms\":${trace.ms()},\"clip\":$clip,\"fi\":$fi,\"pts\":${if (ptsUs >= 0) ptsUs / 1000 else -1},\"live\":$live,\"utc_ms\":${req.wallMs},\"report\":${TraceLog.q(folder)}}")
        log.event("MARK (Something's wrong here): frame $fi${if (clip >= 0) " clip ${clip + 1}/$clipOf $clipName at ${ptsUs / 1000} ms" else " camera"}, ${cands.count { it.conf >= config.confThreshold }} shown of ${cands.size} candidates, report $folder")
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

    // ---------------- BLE ----------------

    private fun startBle() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            log.event("BLE: no Bluetooth permission"); return
        }
        val b = BleLink(this) { log.event(it) }
        ble = b
        b.start()
        var dummyPhase = 0
        bleTimer = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "ble-send") }.also { t ->
            t.scheduleAtFixedRate({
                try {
                    val link = ble ?: return@scheduleAtFixedRate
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
                    log.event("BLE send error: ${t.message}")
                }
            }, 0, 33, TimeUnit.MILLISECONDS)
        }
    }

    private fun stopBle() {
        bleTimer?.shutdownNow(); bleTimer = null
        ble?.stop(); ble = null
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
        val link = ble
        val bs = link?.snapshot(resetWindow = logNow) ?: BleStats()
        val sendRate = ((bs.sent - lastSent) / dt).toFloat().coerceAtLeast(0f)
        lastSent = bs.sent
        val pi = link?.piStatus
        val piAge = if (pi == null) -1L else (now - link.piStatusAtNs) / 1_000_000L
        if (pi != null && (pi.underVoltageNow || pi.stripError) && ticks % 10 == 0) {
            log.event("Pi reports: undervoltage ${pi.underVoltageNow} strip error ${pi.stripError} throttled ${pi.throttledNow} cpu ${pi.cpuTempC} C")
        }
        ble?.let { if (ticks % 30 == 0) log.event("link seq=${it.currentSeq} sent=${bs.sent} echoed=${bs.echoed} lost=${bs.lost} state=${bs.state}") }
        // A press that no frame served (stalled or paused): use the last preview instead.
        Reports.pending.get()?.let { req ->
            if (now - req.elapsedNs > MARK_TIMEOUT_NS && Reports.pending.compareAndSet(req, null)) {
                val pf = ProbeState.frame.value
                control.execute {
                    serveMark(req, pf?.bitmap, pf?.contentX0 ?: 0f, pf?.contentY0 ?: 0f, pf?.contentW ?: 1f, pf?.contentH ?: 1f, false,
                        lastFi, lastClip, lastPtsUs, lastTrace, lastCandidates, pf?.size ?: 0)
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
            append(",\"rtt95\":").num(s.ble.rttP95, 1).append(",\"pi_age\":").append(s.piAgeMs)
            append(",\"pi_lit\":").append(s.pi?.litTargets ?: -1).append(",\"radios\":").append(TraceLog.q(radiosNow)).append(",\"drops\":").append(trace.droppedTotal).append('}')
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
            stopBle()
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
