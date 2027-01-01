package com.tuancr.idotmatrix

import android.os.Handler
import android.os.Looper
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/**
 * Simulated iDotMatrix display for UI/UX testing without Bluetooth hardware.
 *
 * It implements [DisplayClient] and mimics how a real 32x32 panel behaves:
 *
 * - scanning finds one demo device (`iDotMatrix Demo (32x32)`) after a short delay;
 * - connecting takes a moment, then the device answers the info request with firmware
 *   `1.00-demo` and screen type 32x32;
 * - commands are acknowledged after a short delay;
 * - uploads report progress chunk by chunk and honor [cancelUpload] between packets.
 *
 * Everything that builds packets (images, GIF conversion, text, clock, effects, alarms)
 * is still the real code in [Protocol] and the converters — only the BLE transport and
 * the device replies are simulated. The device is never touched, so nothing here needs
 * Bluetooth permissions.
 */
class DemoDisplay : DisplayClient {

    companion object {
        const val ADDRESS = "DEMO-00-00-00-01"
        const val NAME = "iDotMatrix Demo (32x32)"
        val DEVICE = DisplayDevice(ADDRESS, NAME)

        private val DEMO_INFO = Protocol.DeviceInfo(
            firmwareVersion = "1.00-demo",
            switchStatus = 1,
            screenType = Protocol.ScreenSize.SIZE_32x32.typeCode,
            passwordProtected = false,
        )

        private const val CONNECT_DELAY_MS = 350L
        private const val SCAN_FOUND_DELAY_MS = 700L
        private const val SCAN_FINISH_DELAY_MS = 2600L
        private const val COMMAND_DELAY_MS = 35L
        private const val INFO_DELAY_MS = 120L
        private const val CANCEL_SLICE_MS = 20L
    }

    override val isDemo: Boolean = true

    @Volatile
    override var listener: DisplayClient.Listener? = null

    override val isBluetoothAvailable: Boolean = true
    override val isBluetoothEnabled: Boolean = true

    @Volatile
    override var isConnected: Boolean = false
        private set

    override val blePacketSize: Int = Protocol.BLE_PACKET_SIZE

    @Volatile
    override var deviceInfo: Protocol.DeviceInfo? = null
        private set

    override val discoveredScreenSize: Protocol.ScreenSize?
        get() = deviceInfo?.screenSize

    @Volatile
    override var uploadCancelled: Boolean = false
        private set

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "demo-io") }

    @Volatile
    private var shutDown = false

    @Volatile
    private var scanning = false

    @Volatile
    private var connectionToken = 0

    private val scanFoundRunnable = Runnable {
        if (scanning && !shutDown) {
            mainHandler.post { listener?.onDevicesFound(listOf(DEVICE)) }
        }
    }

    private val scanFinishRunnable = Runnable {
        if (scanning && !shutDown) {
            scanning = false
            postLinkState(scanning = false, connecting = false)
            postStatus("Scan finished — pick a display above and tap Connect.")
        }
    }

    override fun io(task: () -> Unit): Boolean {
        if (shutDown) return false
        return try {
            ioExecutor.execute {
                try {
                    task()
                } catch (e: Exception) {
                    postStatus("Error: ${e.message ?: e.javaClass.simpleName}")
                }
            }
            true
        } catch (_: RejectedExecutionException) {
            false
        }
    }

    override fun shutdown() {
        shutDown = true
        connectionToken++
        mainHandler.removeCallbacks(scanFoundRunnable)
        mainHandler.removeCallbacks(scanFinishRunnable)
        scanning = false
        isConnected = false
        uploadCancelled = false
        ioExecutor.shutdownNow()
    }

    // --- scanning ---

    override fun startScan(): Boolean {
        if (shutDown) return false
        stopScan()
        scanning = true
        postLinkState(scanning = true, connecting = false)
        postStatus("Scanning for iDotMatrix displays…")
        mainHandler.postDelayed(scanFoundRunnable, SCAN_FOUND_DELAY_MS)
        mainHandler.postDelayed(scanFinishRunnable, SCAN_FINISH_DELAY_MS)
        return true
    }

    override fun stopScan() {
        mainHandler.removeCallbacks(scanFoundRunnable)
        mainHandler.removeCallbacks(scanFinishRunnable)
        scanning = false
    }

    // --- connection ---

    override fun connect(device: DisplayDevice) {
        if (shutDown) return
        stopScan()
        postLinkState(scanning = false, connecting = true)
        uploadCancelled = false
        deviceInfo = null
        val token = ++connectionToken
        ioExecutor.execute {
            if (shutDown || token != connectionToken) return@execute
            postStatus("Connecting to ${deviceNameOf(device)}…")
            if (!sleepCancellable(CONNECT_DELAY_MS) { token != connectionToken }) return@execute
            if (shutDown || token != connectionToken) return@execute
            isConnected = true
            mainHandler.post {
                if (!shutDown && isConnected && token == connectionToken) {
                    listener?.onConnected(DEVICE)
                }
            }
        }
    }

    override fun disconnect() {
        connectionToken++
        isConnected = false
        deviceInfo = null
    }

    /** Drops the simulated link without a user disconnect, to exercise auto-reconnect in demo mode. */
    override fun simulateLinkDrop() {
        if (shutDown || !isConnected) return
        connectionToken++
        isConnected = false
        deviceInfo = null
        mainHandler.post {
            if (!shutDown && !isConnected) {
                listener?.onDisconnected("Simulated link drop — testing auto-reconnect.", wasConnected = true)
            }
        }
    }

    override fun requestDeviceInfo(timeoutMs: Long): Protocol.DeviceInfo? {
        check(isConnected) { "Not connected" }
        if (!sleepCancellable(INFO_DELAY_MS) { !isConnected }) return null
        if (!isConnected) return null
        deviceInfo = DEMO_INFO
        return DEMO_INFO
    }

    // --- commands / uploads ---

    override fun sendCommand(data: ByteArray, waitForAck: Boolean, timeoutMs: Long): Boolean {
        check(isConnected) { "Not connected" }
        sleepCancellable(COMMAND_DELAY_MS) { !isConnected }
        return isConnected
    }

    override fun sendBytesBlocking(data: ByteArray): Boolean {
        check(isConnected) { "Not connected" }
        for (chunk in Protocol.splitIntoChunks(data, blePacketSize)) {
            if (!isConnected) return false
            sleepCancellable(15L) { !isConnected }
            if (chunk.isEmpty()) return false
        }
        return isConnected
    }

    override fun prepareUpload() {
        uploadCancelled = false
    }

    override fun cancelUpload() {
        uploadCancelled = true
    }

    override fun sendUploadPackets(
        chunks: List<List<ByteArray>>,
        onProgress: ((done: Int, total: Int) -> Unit)?,
    ): Boolean {
        check(isConnected) { "Not connected" }
        if (chunks.isEmpty()) return true
        val total = chunks.size
        chunks.forEachIndexed { index, _ ->
            // Single-chunk pictures get a visible simulated transfer; longer animations
            // take proportionally longer, one slice per chunk.
            val chunkDelayMs = if (total == 1) 700L else 220L
            if (!sleepCancellable(chunkDelayMs) { uploadCancelled || !isConnected }) {
                if (uploadCancelled) postStatus("Upload cancelled.")
                return false
            }
            if (!isConnected) return false
            onProgress?.invoke(index + 1, total)
        }
        return isConnected
    }

    // --- helpers ---

    /**
     * Sleeps [durationMs] in small slices, stopping early and returning false when
     * [cancelled] becomes true or the thread is interrupted.
     */
    private fun sleepCancellable(durationMs: Long, cancelled: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + durationMs * 1_000_000L
        while (true) {
            if (shutDown || cancelled()) return false
            val remainingMs = (deadline - System.nanoTime()) / 1_000_000L
            if (remainingMs <= 0L) return true
            try {
                Thread.sleep(minOf(remainingMs, CANCEL_SLICE_MS))
            } catch (_: InterruptedException) {
                return false
            }
        }
    }

    private fun postLinkState(scanning: Boolean, connecting: Boolean) {
        mainHandler.post { listener?.onLinkState(scanning, connecting) }
    }

    private fun postStatus(message: String) {
        mainHandler.post { listener?.onStatus(message) }
    }
}
