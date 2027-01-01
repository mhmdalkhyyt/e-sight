package se.esight.probe

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.ContextCompat

/**
 * The car's speed from the phone's GPS, for the calm LED rules' warning distance
 * (OpenSpec change calm-led-rules). [speedMps] is null when there is no permission, no fix,
 * or the last fix is older than [MAX_AGE_MS]; the brain then assumes speed.default_kmh and the
 * trace says so ("spd":[..,1,..]). Every state change is logged.
 */
class SpeedSource(private val ctx: Context, private val log: (String) -> Unit) {
    @Volatile private var last: Location? = null
    @Volatile private var lastAtMs = 0L
    private var state = "off"
    private val lm = ctx.getSystemService(LocationManager::class.java)
    private val listener = LocationListener { loc ->
        if (loc.hasSpeed()) {
            last = loc; lastAtMs = SystemClock.elapsedRealtime()
            setState("fix")
        }
    }

    val speedMps: Float?
        get() {
            val l = last ?: return null
            if (SystemClock.elapsedRealtime() - lastAtMs > MAX_AGE_MS) { setState("stale"); return null }
            return l.speed
        }

    @SuppressLint("MissingPermission")
    fun start() {
        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            setState("no permission"); return
        }
        try {
            lm?.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, listener, Looper.getMainLooper())
            setState("waiting for fix")
        } catch (t: Throwable) {
            setState("failed: ${t.message}")
        }
    }

    fun stop() {
        try { lm?.removeUpdates(listener) } catch (_: Throwable) {}
        last = null
        setState("off")
    }

    /** For the 1 Hz status line. */
    fun describe(): String = speedMps?.let { String.format(java.util.Locale.US, "gps %.1f m/s", it) } ?: "gps $state"

    @Synchronized private fun setState(s: String) {
        if (s != state) { state = s; log("GPS speed: $s") }
    }

    companion object {
        /** A fix older than this doesn't count (tunnels, parking garages). */
        const val MAX_AGE_MS = 3000L
    }
}
