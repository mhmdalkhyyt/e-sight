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
        log.event("Probe started. Device ${android.os.Build.MODEL}, Android ${android.os.Build.VERSION.RELEASE}")
        wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "esight:probe").also { it.acquire() }
        power.addThermalStatusListener(thermalListener)
        main.post(tick)
    }

    /** Apply a new configuration: restart only what changed. Runs on the control thread. */
    private fun applyConfig(c: ProbeConfig) {
        val old = config
        val first = detector == null
        config = c
        log.event("Config: source ${c.source} videos ${c.videoUris.size} maxSpeed ${c.videoMaxSpeed} model ${c.model} backend ${c.backend} ble ${c.bleEnabled} bleReal ${c.bleSendDetections}")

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
                Source.VIDEO -> c.videoUris.takeIf { it.isNotEmpty() }?.let { VideoSource(this, it, c.videoMaxSpeed, ::onFrame) { m -> log.event(m) } }
            }
            if (newSource == null) {
                status = "Choose videos first"
                log.event(status)
            } else {
                synchronized(pipeLock) { source = newSource }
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

    private fun onFrame(f: FrameIn) {
        synchronized(pipeLock) {
            val d = detector ?: return
            val now0 = SystemClock.elapsedRealtimeNanos()
            val wantPreview = ProbeState.previewWanted && now0 - lastPreviewNs > 100_000_000L
            val bmp = if (wantPreview) Bitmap.createBitmap(d.size, d.size, Bitmap.Config.ARGB_8888) else null
            val t0 = SystemClock.elapsedRealtimeNanos()
            d.preprocess(f.image, f.crop, f.rotation, bmp)
            val t1 = SystemClock.elapsedRealtimeNanos()
            d.infer()
            val t2 = SystemClock.elapsedRealtimeNanos()
            val b = brain.takeIf { it.settings.modelSize == d.size && it.settings.conf == config.confThreshold }
                ?: se.esight.core.Brain(se.esight.core.Settings.DEFAULT.overriding(mapOf(
                    "model.size" to d.size.toString(), "detect.conf" to config.confThreshold.toString()))).also { brain = it }
            val decision = b.decide(d.rawOutput(), d.numAnchors, d.content, f.captureNs / 1_000_000)
            val boxes = decision.boxes
            lastDecision = decision
            val t3 = SystemClock.elapsedRealtimeNanos()
            lastBoxes = boxes
            lastFrameNs = t3
            if (bmp != null) {
                lastPreviewNs = t3
                ProbeState.frame.value = ProbeFrame(bmp, d.size, boxes, d.contentX0, d.contentY0, d.contentW, d.contentH)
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
                log.event("Probe stopped after ${(SystemClock.elapsedRealtimeNanos() - startedNs) / 1_000_000_000L} s, $stalls stalls")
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
