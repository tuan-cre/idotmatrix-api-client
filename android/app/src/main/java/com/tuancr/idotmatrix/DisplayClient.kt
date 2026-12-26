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
        fun onConnected(device: DisplayDevice)
        fun onDisconnected(reason: String)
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

    /** Set by [cancelUpload], checked between upload packets. */
    val uploadCancelled: Boolean

    /** Runs [task] on this client's BLE IO thread. */
    fun io(task: () -> Unit)

    fun shutdown()

    fun startScan(): Boolean
    fun stopScan()
    fun connect(device: DisplayDevice)
    fun disconnect()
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

    fun deviceNameOf(device: DisplayDevice?): String {
        if (device == null) return "(none)"
        return device.name ?: device.address
    }
}
