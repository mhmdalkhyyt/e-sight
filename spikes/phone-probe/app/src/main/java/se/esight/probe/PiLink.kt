package se.esight.probe

/**
 * Common interface for phone -> Pi detection-link transports:
 * [BleLink] (Bluetooth LE), [UsbLink] (UDP over USB tethering), and [AutoLink] (BLE with USB fallback).
 */
interface PiLink {
    /** Active transport name ("ble" or "usb"). */
    val transportName: String

    /** Human-readable connection state ("off", "scanning", "waiting for USB tethering", "connected", ...). */
    val state: String

    /** True once the Pi has indicated it supports the status message. */
    val hasStatus: Boolean

    /** Latest decoded Pi status (once a second), or null if none received yet. */
    val piStatus: PiStatus?

    /** Elapsed-realtime nanos when [piStatus] was received. */
    val piStatusAtNs: Long

    /** Next sequence number to send; logged so phone and Pi logs line up. */
    val currentSeq: Int

    fun start()
    fun stop()

    /** Send one v1 scene message using the link's own sequence counter. */
    fun send(targets: List<WireTarget>, test: Boolean): Boolean

    /** Send one v1 scene message with an explicit 16-bit [seq] (used by [AutoLink] for seamless handover). */
    fun sendWithSeq(seq: Int, targets: List<WireTarget>, test: Boolean): Boolean

    /** Return link metrics for the current window and optionally reset RTT samples. */
    fun snapshot(resetWindow: Boolean): BleStats
}

/** Detection-link settings shared by every transport (calm-led-rules): version 2 carries dim/bright per person. */
object LinkWire {
    /** Version to encode: 2, or 1 for a Pi that doesn't read version 2 yet (setting link.version). */
    @Volatile var version: Int = se.esight.core.Settings.DEFAULT.linkVersion
    /** Set when more people warn than fit on the strip: the overflow flag. */
    @Volatile var overflow: Boolean = false

    fun flags(test: Boolean): Int =
        (if (test) se.esight.core.Protocol.FLAG_TEST else 0) or (if (overflow) se.esight.core.Protocol.FLAG_OVERFLOW else 0)
}
