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
