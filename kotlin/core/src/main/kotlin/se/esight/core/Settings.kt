package se.esight.core

import java.io.File
import java.io.Reader
import java.util.Properties

/**
 * Settings shared by the phone app and the PC simulator.
 *
 * Defaults come from `esight.properties` packaged in this library, so both sides start from
 * the same file. [overriding] lets a caller change single keys (the simulator's --set).
 */
class Settings private constructor(private val props: Properties) {

    /** Model input size in pixels (640 or 320). */
    val modelSize: Int get() = int("model.size")
    /** Minimum person score, 0..1. */
    val conf: Float get() = float("detect.conf")
    /** NMS overlap threshold. */
    val iou: Float get() = float("detect.iou")
    /** Maximum people per frame. */
    val maxDet: Int get() = int("detect.max_det")
    /** Camera horizontal field of view in degrees, for bearings. */
    val hfovDeg: Float get() = float("camera.hfov_deg")
    /** LEDs on the strip, for the uncalibrated on-screen estimate. */
    val ledCount: Int get() = int("led.count")
    /** Time-to-live sent with each scene, milliseconds. */
    val ttlMs: Int get() = int("link.ttl_ms")

    /** Boxes down to this score are logged as near misses (and can be replayed with a lower detect.conf). */
    val logFloor: Float get() = float("log.floor")
    /** At most this many near misses logged per frame. */
    val maxNearMisses: Int get() = int("log.max_near_misses")

    // Calm LED rules (OpenSpec change calm-led-rules), see esight.properties for what each means.
    /** "calm" (tracking, distance, urgency, at most show.max_targets) or "all" (every shown box, bright). */
    val policyMode: String get() = str("policy.mode")
    val trackIou: Float get() = float("track.iou")
    val trackCoastMs: Long get() = int("track.coast_ms").toLong()
    val trackConfirm: Int get() = int("track.confirm")
    val cameraHeightM: Float get() = float("camera.height_m")
    val cameraPitchDeg: Float get() = float("camera.pitch_deg")
    val personHeightM: Float get() = float("distance.person_height_m")
    val distanceEdge: Float get() = float("distance.edge")
    val corridorHalfWidthM: Float get() = float("corridor.half_width_m")
    val reactionS: Float get() = float("urgency.reaction_s")
    val decelMps2: Float get() = float("urgency.decel_mps2")
    val marginM: Float get() = float("urgency.margin_m")
    val ttcS: Float get() = float("urgency.ttc_s")
    val horizonS: Float get() = float("urgency.horizon_s")
    val nearM: Float get() = float("urgency.near_m")
    val speedDefaultKmh: Float get() = float("speed.default_kmh")
    val seenFactor: Float get() = float("seen.factor")
    val levelDownMs: Long get() = int("level.down_ms").toLong()
    val warnHoldMs: Long get() = int("level.warn_hold_ms").toLong()
    val ttcWindowMs: Long get() = int("ttc.window_ms").toLong()
    val maxTargets: Int get() = int("show.max_targets")
    val mergeDeg: Float get() = float("show.merge_deg")
    /** Detection-link version to send: 1 (no levels, Pi shows every target bright) or 2. */
    val linkVersion: Int get() = int("link.version")

    fun get(key: String): String? = props.getProperty(key)

    fun keys(): List<String> = props.stringPropertyNames().sorted()

    /** All keys and values, sorted, for start-up lines and logs. */
    fun describe(): String = props.stringPropertyNames().sorted().joinToString("  ") { "$it=${props.getProperty(it)}" }

    /** A copy with some keys replaced. Unknown keys are refused so typos don't pass silently. */
    fun overriding(values: Map<String, String>): Settings {
        val p = Properties().also { it.putAll(props) }
        for ((k, v) in values) {
            require(props.containsKey(k)) { "Unknown setting '$k'. Known: ${props.stringPropertyNames().sorted()}" }
            p.setProperty(k, v.trim())
        }
        return Settings(p).also { it.validate() }
    }

    private fun int(k: String): Int = props.getProperty(k)?.trim()?.toIntOrNull() ?: error("Setting $k must be a whole number")
    private fun str(k: String): String = props.getProperty(k)?.trim() ?: error("Setting $k missing")
    private fun float(k: String): Float = props.getProperty(k)?.trim()?.toFloatOrNull() ?: error("Setting $k must be a number")

    private fun validate() {
        require(modelSize == 320 || modelSize == 640) { "model.size must be 320 or 640, got $modelSize" }
        require(conf in 0f..1f) { "detect.conf must be 0..1" }
        require(iou in 0f..1f) { "detect.iou must be 0..1" }
        require(maxDet > 0) { "detect.max_det must be > 0" }
        require(hfovDeg > 0f && hfovDeg < 180f) { "camera.hfov_deg must be 0..180" }
        require(ledCount in 1..255) { "led.count must be 1..255" }
        require(logFloor in 0f..conf) { "log.floor must be between 0 and detect.conf" }
        require(maxNearMisses >= 0) { "log.max_near_misses must be >= 0" }
        require(ttlMs in 1..65535) { "link.ttl_ms must be 1..65535" }
        require(policyMode == "calm" || policyMode == "all") { "policy.mode must be calm or all" }
        require(trackIou in 0f..1f) { "track.iou must be 0..1" }
        require(trackConfirm in 1..3) { "track.confirm must be 1..3 (of the last 3 frames)" }
        require(trackCoastMs >= 0) { "track.coast_ms must be >= 0" }
        require(cameraHeightM > 0f) { "camera.height_m must be > 0" }
        require(cameraPitchDeg in -45f..45f) { "camera.pitch_deg must be -45..45" }
        require(personHeightM > 0f) { "distance.person_height_m must be > 0" }
        require(decelMps2 > 0f) { "urgency.decel_mps2 must be > 0" }
        require(maxTargets in 1..8) { "show.max_targets must be 1..8" }
        require(linkVersion == 1 || linkVersion == 2) { "link.version must be 1 or 2" }
    }

    companion object {
        const val RESOURCE = "/se/esight/core/esight.properties"

        /** The packaged defaults (the shared settings file). */
        val DEFAULT: Settings by lazy {
            val stream = Settings::class.java.getResourceAsStream(RESOURCE) ?: error("$RESOURCE missing from the core library")
            stream.reader(Charsets.UTF_8).use { read(it) }
        }

        fun read(reader: Reader): Settings = Settings(Properties().also { it.load(reader) }).also { it.validate() }

        /** Packaged defaults, with the keys in [file] on top. */
        fun load(file: File): Settings {
            val p = Properties().also { f -> file.reader(Charsets.UTF_8).use { f.load(it) } }
            return DEFAULT.overriding(p.stringPropertyNames().associateWith { p.getProperty(it) })
        }
    }
}
