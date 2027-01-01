package se.esight.probe

import android.os.SystemClock
import java.util.Locale

/**
 * Decision logic for [AutoLink]: Bluetooth LE is primary; if Bluetooth drops, slows down, or
 * loses too many packets while the USB cable link is connected, fail over to USB and stay there
 * while USB remains healthy (no flapping). If USB is unplugged while BLE is up, fail back to BLE.
 *
 * Pure JVM class (no Android dependencies) so every transition is unit-tested with a fake clock.
 */
class AutoLinkPolicy(initialActive: String = "ble") {

    data class SwitchEvent(val from: String, val to: String, val reason: String)

    companion object {
        const val BLE_DOWN_FALLBACK_MS = 2000L
        const val BLE_RTT_P95_LIMIT_MS = 80f
        const val BLE_LOSS_PCT_LIMIT = 5f
        const val MIN_WINDOW_SENT = 10L
        const val BAD_WINDOWS_TO_FALLBACK = 2
    }

    var active: String = initialActive; private set
    var fallbacks: Int = 0; private set
    var lastReason: String = ""; private set

    private var bleDownSinceMs = -1L
    private var badRttWindows = 0
    private var badLossWindows = 0
    private var prevBleSent = 0L
    private var prevBleLost = 0L

    /** Call once per second with current BLE and USB snapshots; returns a [SwitchEvent] when switching. */
    fun evaluate(nowMs: Long, ble: BleStats, usb: BleStats): SwitchEvent? {
        val bleUp = ble.state == "connected"
        val usbUp = usb.state == "connected"
        val dSent = (ble.sent - prevBleSent).coerceAtLeast(0L)
        val dLost = (ble.lost - prevBleLost).coerceAtLeast(0L)
        prevBleSent = ble.sent
        prevBleLost = ble.lost

        if (active == "ble") {
            if (!bleUp) {
                if (bleDownSinceMs < 0L) bleDownSinceMs = nowMs
                badRttWindows = 0
                badLossWindows = 0
            } else {
                bleDownSinceMs = -1L
                badRttWindows = if (!ble.rttP95.isNaN() && ble.rttP95 > BLE_RTT_P95_LIMIT_MS) badRttWindows + 1 else 0
                val lossPct = if (dSent >= MIN_WINDOW_SENT) 100f * dLost / dSent else Float.NaN
                badLossWindows = if (!lossPct.isNaN() && lossPct >= BLE_LOSS_PCT_LIMIT) badLossWindows + 1 else 0
            }

            if (usbUp) {
                val reason = when {
                    !bleUp && bleDownSinceMs >= 0L && nowMs - bleDownSinceMs >= BLE_DOWN_FALLBACK_MS ->
                        "ble_down (${ble.state} for ${nowMs - bleDownSinceMs} ms)"
                    badRttWindows >= BAD_WINDOWS_TO_FALLBACK ->
                        "ble_rtt95=${String.format(Locale.US, "%.1f", ble.rttP95)} ms > ${BLE_RTT_P95_LIMIT_MS.toInt()} ms"
                    badLossWindows >= BAD_WINDOWS_TO_FALLBACK ->
                        "ble_loss=${String.format(Locale.US, "%.1f", 100f * dLost / dSent)}% >= ${BLE_LOSS_PCT_LIMIT.toInt()}%"
                    else -> null
                }
                if (reason != null) {
                    active = "usb"
                    fallbacks++
                    lastReason = reason
                    bleDownSinceMs = -1L
                    badRttWindows = 0
                    badLossWindows = 0
                    return SwitchEvent("ble", "usb", reason)
                }
            }
        } else {
            // Sticky on USB while healthy; fail back to BLE immediately if USB cable is unplugged.
            if (!usbUp && bleUp) {
                val reason = "usb_disconnected (${usb.state})"
                active = "ble"
                lastReason = reason
                bleDownSinceMs = -1L
                badRttWindows = 0
                badLossWindows = 0
                return SwitchEvent("usb", "ble", reason)
            }
        }
        return null
    }
}

/**
 * Automatic dual-transport link: runs Bluetooth LE as primary and USB tethering in standby, sharing
 * one continuous 16-bit sequence counter so switching to USB causes zero LED flicker on the Pi.
 */
class AutoLink(
    private val ble: BleLink?,
    private val usb: UsbLink,
    private val log: (String) -> Unit,
    private val clockMs: () -> Long = { SystemClock.elapsedRealtime() },
) : PiLink {

    private val policy = AutoLinkPolicy(initialActive = if (ble != null) "ble" else "usb")
    private val seqLock = Any()
    private var seq = 0

    override val transportName: String get() = policy.active

    private fun activeLink(): PiLink = if (policy.active == "ble" && ble != null) ble else usb

    override val state: String
        get() {
            val a = activeLink()
            if (a.state == "connected") return "connected"
            val other = if (a === usb) ble else usb
            return if (other?.state == "connected") "connected" else a.state
        }

    override val hasStatus: Boolean
        get() = (ble?.hasStatus == true) || usb.hasStatus

    override val piStatus: PiStatus?
        get() {
            val a = activeLink()
            val other = if (a === usb) ble else usb
            val asSt = a.piStatus
            val osSt = other?.piStatus
            return when {
                asSt != null && osSt != null -> if (a.piStatusAtNs >= other.piStatusAtNs) asSt else osSt
                asSt != null -> asSt
                else -> osSt
            }
        }

    override val piStatusAtNs: Long
        get() = maxOf(ble?.piStatusAtNs ?: 0L, usb.piStatusAtNs)

    override val currentSeq: Int get() = synchronized(seqLock) { seq }

    override fun start() {
        log("AutoLink started (primary=${if (ble != null) "BLE" else "USB (no BT permission)"}, backup=USB)")
        ble?.start()
        usb.start()
    }

    override fun stop() {
        ble?.stop()
        usb.stop()
    }

    override fun send(targets: List<WireTarget>, test: Boolean): Boolean {
        val s: Int
        synchronized(seqLock) { s = seq; seq = (seq + 1) and 0xFFFF }
        return sendWithSeq(s, targets, test)
    }

    override fun sendWithSeq(seq: Int, targets: List<WireTarget>, test: Boolean): Boolean {
        val s = seq and 0xFFFF
        synchronized(seqLock) { this.seq = (s + 1) and 0xFFFF }
        return activeLink().sendWithSeq(s, targets, test)
    }

    override fun snapshot(resetWindow: Boolean): BleStats {
        val bleSt = ble?.snapshot(resetWindow) ?: BleStats(state = "no permission", transport = "ble", bleState = "no permission")
        val usbSt = usb.snapshot(resetWindow)
        val sw = policy.evaluate(clockMs(), bleSt, usbSt)
        if (sw != null) {
            log("Link fallback ${sw.from.uppercase(Locale.US)} -> ${sw.to.uppercase(Locale.US)}: ${sw.reason}, link seq=$currentSeq")
        }
        val activeSt = if (policy.active == "ble" && ble != null) bleSt else usbSt
        return activeSt.copy(
            transport = policy.active,
            peer = usbSt.peer,
            fallbacks = policy.fallbacks,
            fallbackReason = policy.lastReason,
            bleState = bleSt.state,
            usbState = usbSt.state,
        )
    }
}
