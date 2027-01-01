package se.esight.probe

import android.graphics.Bitmap
import android.net.Uri
import kotlinx.coroutines.flow.MutableStateFlow

/** Where frames come from. */
enum class Source { CAMERA, VIDEO }

/** Main screen layout: DRIVE = calm glanceable view (big text + LED strip, picture dimmed); MONITOR = picture + live tiles for testing. */
enum class ViewMode(val label: String) { DRIVE("Drive"), MONITOR("Monitor") }

/** Which processor runs the model. NPU falls back to GPU, then CPU, if it fails to load. */
enum class Backend { NPU, GPU, CPU }

/** How detections reach the Pi LED node. AUTO uses Bluetooth and falls back to USB tethering if BLE drops or slows down. */
enum class LinkMode(val label: String) {
    OFF("Off"),
    BLE("Bluetooth"),
    USB("USB"),
    AUTO("Auto"),
    ;

    val enabled: Boolean get() = this != OFF
    val usesBle: Boolean get() = this == BLE || this == AUTO
    val usesUsb: Boolean get() = this == USB || this == AUTO
}

/** Models shipped in assets/. */
enum class ModelChoice(val asset: String, val label: String) {
    N640("yolo11n_640_float32.tflite", "YOLO11n 640"),
    N320("yolo11n_320_float32.tflite", "YOLO11n 320 (same size as the Pi)"),
    ;

    companion object {
        /** The model for a size from the shared settings (model.size). */
        fun forSize(size: Int) = if (size == 320) N320 else N640
    }
}

/** Everything the user can choose on the main screen. */
data class ProbeConfig(
    val source: Source = Source.CAMERA,
    /** Playlist: one or more video files, played in order and looped. */
    val videoUris: List<Uri> = emptyList(),
    val videoMaxSpeed: Boolean = false,
    val model: ModelChoice = ModelChoice.forSize(se.esight.core.Settings.DEFAULT.modelSize),
    val backend: Backend = Backend.NPU,
    val linkMode: LinkMode = LinkMode.OFF,
    val bleSendDetections: Boolean = false,
    /** From the shared settings file (kotlin/core esight.properties), like the PC runner. */
    val confThreshold: Float = se.esight.core.Settings.DEFAULT.conf,
    /** Most detections per second (frames in between are dropped before any work). Max speed ignores it. */
    val maxFps: Int = 20,
    /** Debug overlay: write the LED each person maps to and draw the strip (UI only). */
    val showLeds: Boolean = false,
    /** Main screen layout (UI only, logged with the config). */
    val view: ViewMode = ViewMode.DRIVE,
) {
    /** True when any Pi link (Bluetooth, USB, or Auto) is enabled. */
    val bleEnabled: Boolean get() = linkMode.enabled
}

/** One detected person in model-input pixels (letterboxed square of side [ProbeFrame.size]). */
typealias Box = se.esight.core.Box

/** A preview frame for the screen: what the model saw plus the boxes it found. */
class ProbeFrame(
    val bitmap: Bitmap, val size: Int, val boxes: List<Box>,
    /** The picture inside the letterboxed square (input pixels), so the grey bars can be cut off. */
    val contentX0: Float = 0f, val contentY0: Float = 0f, val contentW: Float = size.toFloat(), val contentH: Float = size.toFloat(),
    /** What the calm LED rules did with each person (null = draw [boxes] as before). */
    val marks: List<Mark>? = null,
)

/**
 * One person as the calm LED rules left it: [level] 1 bright, 0 dim, -1 not shown; [why] is the
 * trace reason (warn:dist, seen:near, far, merged:3, ...); [led] the estimated LED or -1.
 */
class Mark(val box: Box, val level: Int, val why: String, val led: Int, val distM: Float)

/** Live numbers shown on screen and written to the log. */
data class ProbeStats(
    val running: Boolean = false,
    val status: String = "Stopped",
    val source: String = "-",
    val backend: String = "-",
    val model: String = "-",
    val fps: Float = 0f,
    val preMs: Float = 0f,
    val inferMs: Float = 0f,
    val postMs: Float = 0f,
    val delayMs: Float = Float.NaN,
    val delayLabel: String = "",
    val persons: Int = 0,
    val frames: Long = 0,
    val stalls: Int = 0,
    val thermalStatus: Int = 0,
    val headroom: Float = Float.NaN,
    val batteryTempC: Float = Float.NaN,
    val batteryPct: Int = -1,
    val charging: Boolean = false,
    val screenOn: Boolean = true,
    val carMode: Boolean = false,
    val uptimeS: Long = 0,
    val ble: BleStats = BleStats(),
    val bleSendRate: Float = 0f,
    val bleSeq: Int = 0,
    val linkMode: String = "off",
    val piHasStatus: Boolean = false,
    val pi: PiStatus? = null,
    val piAgeMs: Long = -1,
    val logFile: String = "",
    /** In video mode: "3/12 video_0003.mp4". */
    val clip: String = "",
)

data class BleStats(
    val state: String = "off",
    val sent: Long = 0,
    val echoed: Long = 0,
    val lost: Long = 0,
    val busy: Long = 0,
    val rttP50: Float = Float.NaN,
    val rttP95: Float = Float.NaN,
    val rttMax: Float = Float.NaN,
    val disconnects: Int = 0,
    val mtu: Int = 0,
    /** Active transport carrying scenes ("off", "ble", or "usb"). */
    val transport: String = "off",
    /** Discovered Pi address when using USB/UDP (e.g. "192.168.42.10:5005"). */
    val peer: String = "",
    /** Number of automatic BLE -> USB fallbacks in Auto mode. */
    val fallbacks: Int = 0,
    /** Reason for the last automatic transport switch, if any. */
    val fallbackReason: String = "",
    /** Individual transport states when in Auto mode. */
    val bleState: String = "",
    val usbState: String = "",
)

/** Shared between the service (writer) and the activity (reader). */
object ProbeState {
    val stats = MutableStateFlow(ProbeStats())
    val frame = MutableStateFlow<ProbeFrame?>(null)

    /** One-off message for the main screen (for example where a log dump was saved). */
    val notice = MutableStateFlow<String?>(null)

    /** True while the main screen is visible, so the service only draws previews when someone looks. */
    @Volatile var previewWanted = false

    /** Skip request for the video playlist: +1 next clip, -1 previous (read and cleared by VideoSource). */
    val videoSkip = java.util.concurrent.atomic.AtomicInteger(0)

    /** Clip now playing ("3/12 video_0003.mp4"), set by VideoSource. */
    @Volatile var clip = ""

    /** Human-readable file name of a content URI (falls back to the last path segment). */
    fun displayName(ctx: android.content.Context, uri: Uri): String = try {
        ctx.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
    } catch (_: Throwable) { null } ?: (uri.lastPathSegment?.substringAfterLast('/')?.substringAfterLast(':') ?: "video")
}
