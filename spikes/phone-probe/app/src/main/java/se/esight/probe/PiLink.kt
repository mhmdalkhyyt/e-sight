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
