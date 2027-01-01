package com.tuancr.idotmatrix

import android.bluetooth.BluetoothDevice

/**
 * A device the UI can talk to: a real iDotMatrix panel over BLE ([BleClient]) or the
 * in-app simulated display ([DemoDisplay]), which lets the whole app be exercised
 * without any Bluetooth hardware (see the "Demo display" button / Settings toggle).
 */
data class DisplayDevice(
    val address: String,
    val name: String?,
    /** The real Bluetooth device behind this entry; null in demo mode. */
    val bluetoothDevice: BluetoothDevice? = null,
)

/**
 * Connection and command surface used by [MainActivity]. Both the real BLE client and
 * the demo display implement it, so the UI does not care which one is active.
 *
 * All `send*`/`request*` functions block until the display answered or a timeout hit.
 * Run them from [io] (or another background thread), never from the main thread.
 * Listener callbacks are delivered on the main thread.
 */
interface DisplayClient {

    interface Listener {
        fun onStatus(message: String)
        fun onDevicesFound(devices: List<DisplayDevice>)

        /** Scanning/connecting started or ended; the UI derives its state from this, not from messages. */
        fun onLinkState(scanning: Boolean, connecting: Boolean)
        fun onConnected(device: DisplayDevice)

        /**
         * The link was lost ([wasConnected]) or could not be established. Not called after
         * [DisplayClient.disconnect]: the caller asked for that and already knows.
         */
        fun onDisconnected(reason: String, wasConnected: Boolean)
    }

    /** True for the simulated demo display, false for real BLE. */
    val isDemo: Boolean

    var listener: Listener?

    val isBluetoothAvailable: Boolean
    val isBluetoothEnabled: Boolean
    val isConnected: Boolean

    /** Negotiated upload packet size in bytes (509 like the official app, or less at a small MTU). */
    val blePacketSize: Int

    val deviceInfo: Protocol.DeviceInfo?
    val discoveredScreenSize: Protocol.ScreenSize?

    /** Set by [cancelUpload], cleared by [prepareUpload]. */
    val uploadCancelled: Boolean

    /** Runs [task] on this client's BLE IO thread. Returns false when the client is shut down. */
    fun io(task: () -> Unit): Boolean

    fun shutdown()

    fun startScan(): Boolean
    fun stopScan()
    fun connect(device: DisplayDevice)
    fun disconnect()

    /** Call when the user starts an upload, before converting: a cancel during the conversion counts too. */
    fun prepareUpload()

    /** Stops the running upload at the next chunk border (never inside a chunk). */
    fun cancelUpload()

    fun sendCommand(
        data: ByteArray,
        waitForAck: Boolean = Protocol.isAcknowledgedCommand(data),
        timeoutMs: Long = 3000,
    ): Boolean

    fun sendUploadPackets(
        chunks: List<List<ByteArray>>,
        onProgress: ((done: Int, total: Int) -> Unit)? = null,
    ): Boolean

    fun sendBytesBlocking(data: ByteArray): Boolean

    fun requestDeviceInfo(timeoutMs: Long = 5000): Protocol.DeviceInfo?

    /**
     * Dead-link detection: after [intervalMs] of silence the client pings the panel with a
     * standard GATT device-name read and drops the link when it does not answer. 0 disables it.
     * Clients without a radio (demo) may ignore this.
     */
    fun setHeartbeatInterval(intervalMs: Long) {}

    /** Requests a faster BLE connection interval while a live game renders. */
    fun setHighPriority(high: Boolean) {}

    /** Test hook for the demo display: drop the simulated link as if the panel vanished. */
    fun simulateLinkDrop() {}

    /** Measures acked write speed on the connected display; blocking, call from [io]. */
    fun runWriteBenchmark(rounds: Int = 40): String =
        "BLE benchmark needs a real display (demo mode has no radio)."

    fun deviceNameOf(device: DisplayDevice?): String {
        if (device == null) return "(none)"
        return device.name ?: device.address
    }
}
