package se.esight.probe

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.view.View
import app.cash.paparazzi.DeviceConfig
import app.cash.paparazzi.Paparazzi
import com.android.resources.ScreenOrientation
import org.junit.Rule
import org.junit.Test

/**
 * Renders the screens on the JVM (no phone needed): ./gradlew recordPaparazziRelease
 * Images land in app/src/test/snapshots/images/. Uses src/test/resources/sample_frame.png
 * (a 640x640 letterboxed frame, not committed) when present, else a plain grey picture.
 */
class ScreenshotTest {
    @get:Rule
    val paparazzi = Paparazzi(
        deviceConfig = DeviceConfig.PIXEL_6.copy(
            screenWidth = 2340, screenHeight = 1080, orientation = ScreenOrientation.LANDSCAPE, softButtons = false,
        ),
        theme = "android:Theme.Material.NoActionBar",
    )

    private fun sampleFrame(): ProbeFrame {
        val url = javaClass.classLoader?.getResource("sample_frame.png")
        val bmp = url?.openStream()?.use { BitmapFactory.decodeStream(it) }
            ?: Bitmap.createBitmap(640, 640, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.DKGRAY) }
        val boxes = listOf(Box(505.6f, 344.8f, 547.6f, 448.2f, 0.77f), Box(143.5f, 379.4f, 165.7f, 424.4f, 0.39f))
        return ProbeFrame(bmp, 640, boxes, 0f, 140f, 640f, 360f)
    }

    private val running = ProbeStats(
        running = true, status = "Running", source = "video", backend = "NPU", model = "N640",
        fps = 29.6f, preMs = 4.1f, inferMs = 6.8f, postMs = 0.4f, delayMs = 13f, delayLabel = "decode to result",
        persons = 2, frames = 5321, thermalStatus = 1, headroom = 0.42f, batteryTempC = 33.5f, batteryPct = 81,
        charging = true, uptimeS = 182, logFile = "probe_20261231_222500.csv", clip = "3/346 video_0003.mp4",
        ble = BleStats(state = "connected", sent = 5400, echoed = 5391, lost = 9, rttP50 = 22f, rttP95 = 38f, rttMax = 71f, mtu = 247,
            transport = "ble", bleState = "connected", usbState = "waiting for USB tethering"),
        bleSendRate = 30f, bleSeq = 5400, linkMode = "auto", piHasStatus = true, piAgeMs = 420,
        pi = PiStatus(flags = 0x01, lastSeq = 5399, rxRate = 29.8f, lost = 9, stale = 0, invalid = 0, cpuTempC = 51.2f,
            litTargets = 2, uptimeS = 7300, ledCount = 60, lit = listOf(14, 47)),
    )

    /** The same frame as the calm LED rules would leave it: one bright (warn) person, one dim. */
    private fun calmFrame(): ProbeFrame {
        val f = sampleFrame()
        val marks = listOf(Mark(f.boxes[0], 1, "warn:dist", 47, 18f), Mark(f.boxes[1], 0, "seen:near", 14, 31f))
        return ProbeFrame(f.bitmap, f.size, f.boxes, f.contentX0, f.contentY0, f.contentW, f.contentH, marks)
    }

    private fun main(stats: ProbeStats, frame: ProbeFrame?, sheet: Boolean, leds: Boolean = false, view: ViewMode = ViewMode.DRIVE): View {
        val ui = MainUi(paparazzi.context)
        ui.bindConfig(ProbeConfig(source = Source.VIDEO, linkMode = LinkMode.AUTO, showLeds = leds, view = view))
        ui.bindStats(stats)
        ui.bindFrame(frame)
        if (sheet) ui.openSheet(animate = false)
        return ui.root
    }

    @Test fun mainIdle() = paparazzi.snapshot(main(ProbeStats(), null, false))
    @Test fun mainRunning() = paparazzi.snapshot(main(running, sampleFrame(), false))
    @Test fun mainLedDebug() = paparazzi.snapshot(main(running, sampleFrame(), false, leds = true))
    @Test fun settingsSheet() = paparazzi.snapshot(main(running, sampleFrame(), true))
    @Test fun driveCalm() = paparazzi.snapshot(main(running, calmFrame(), false))
    @Test fun monitorIdle() = paparazzi.snapshot(main(ProbeStats(), null, false, view = ViewMode.MONITOR))
    @Test fun monitorRunning() = paparazzi.snapshot(main(running, calmFrame(), false, view = ViewMode.MONITOR))
    @Test fun monitorLedDebug() = paparazzi.snapshot(main(running, calmFrame(), false, leds = true, view = ViewMode.MONITOR))

    @Test fun debugScreen() {
        val tv = android.widget.TextView(paparazzi.context).apply {
            setBackgroundColor(Ui.BG); setTextColor(Ui.TEXT); typeface = android.graphics.Typeface.MONOSPACE; textSize = 14f
            setPadding(48, 24, 48, 24); text = renderStatus(running)
        }
        paparazzi.snapshot(tv)
    }
}
