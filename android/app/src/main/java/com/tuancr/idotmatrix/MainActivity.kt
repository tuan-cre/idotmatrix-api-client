package com.tuancr.idotmatrix

import android.Manifest
import android.app.Activity
import android.bluetooth.BluetoothDevice
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import java.io.ByteArrayOutputStream

/**
 * Single-screen UI for the first-parity build, organized like the stock app's modes:
 * connection, display settings, color balancing (the extra), colour/effects, clock,
 * countdown, chronograph, scoreboard, text, music, picture (+ slots), and drawing.
 *
 * All BLE work runs on [BleClient]'s IO thread; button handlers capture widget values on
 * the main thread first. GIF upload, alarm pictures and the cloud gallery are the next
 * phases (see FEATURES.md) — they need the GIF encoder port.
 *
 * First target device: 32x32. Other sizes are selectable manually and auto-detected
 * from the device info reply when available.
 */
class MainActivity : Activity() {

    private lateinit var ble: BleClient
    private lateinit var prefs: SharedPreferences
    private lateinit var statusText: TextView
    private lateinit var deviceList: ListView
    private var deviceObjects: List<BluetoothDevice> = emptyList()

    private val sliders = mutableMapOf<String, SeekBar>()
    private val sliderMins = mutableMapOf<String, Int>()

    private lateinit var panelSpinner: Spinner
    private lateinit var previewImage: ImageView
    private lateinit var progressBar: ProgressBar
    private lateinit var colorSwatch: View
    private lateinit var drawingView: DrawingView
    private lateinit var gifStatusText: TextView

    private var sourceBitmap: Bitmap? = null
    private var previewBitmap: Bitmap? = null
    private var gifSourceBytes: ByteArray? = null
    private var gifFrameCount: Int = 0

    // Countdown remembers the last start time, like the official app / Python module.
    private var lastCountdownMinutes = 0
    private var lastCountdownSeconds = 0

    private val bleListener = object : BleClient.Listener {
        override fun onStatus(message: String) {
            if (::statusText.isInitialized) statusText.text = message
        }

        override fun onDevicesFound(devices: List<BluetoothDevice>) {
            deviceObjects = devices
            val names = devices.map { "${ble.deviceNameOf(it)}  •  ${it.address}" }
            deviceList.adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_list_item_single_choice, names)
        }

        override fun onConnected(device: BluetoothDevice) {
            statusText.text = "Connected to ${ble.deviceNameOf(device)}. Reading device info…"
            ble.io {
                val info = ble.requestDeviceInfo()
                if (info != null) {
                    val size = info.screenSize?.toString() ?: "type ${info.screenType} (unsupported yet)"
                    setStatus("Connected: firmware ${info.firmwareVersion}, screen $size${if (info.passwordProtected) ", password protected" else ""}")
                } else {
                    setStatus("Connected, but the device info did not answer — pick the panel size manually.")
                }
                runOnUiThread { refreshPreview() }
            }
        }

        override fun onDisconnected(reason: String) {
            statusText.text = reason
        }
    }

    // ------------------------------------------------------------------ setup

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences("idotmatrix", MODE_PRIVATE)
        ble = BleClient(this)
        ble.listener = bleListener

        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(32))
        }

        val title = TextView(this).apply {
            text = "iDotMatrix Studio"
            textSize = 24f
            setTypeface(Typeface.DEFAULT_BOLD)
        }
        page.addView(title)
        statusText = TextView(this).apply {
            text = "Not connected. Scan, pick your IDM panel, then Connect."
            textSize = 14f
            setPadding(0, dp(6), 0, dp(6))
        }
        page.addView(statusText)

        // ---- connection ----
        section(page, "Connection")
        button(page, "Scan for displays") {
            when {
                !ble.isBluetoothAvailable -> setStatus("Bluetooth LE is not available on this device.")
                !ble.isBluetoothEnabled -> setStatus("Bluetooth is off — turn it on, then scan again.")
                else -> {
                    ensureBlePermissions()
                    ble.startScan()
                }
            }
        }
        deviceList = ListView(this).apply {
            choiceMode = ListView.CHOICE_MODE_SINGLE
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(120))
        }
        page.addView(deviceList)
        button(page, "Connect to selected") {
            val pos = deviceList.selectedItemPosition
            if (pos < 0 || pos >= deviceObjects.size) {
                setStatus("Pick a display from the list first (tap it, then Connect).")
            } else {
                ble.connect(deviceObjects[pos])
            }
        }
        button(page, "Disconnect") {
            ble.disconnect()
            setStatus("Disconnected.")
        }
        button(page, "Sync time & read device info") {
            ble.io {
                if (!ble.isConnected) {
                    setStatus("Not connected — scan and connect first.")
                    return@io
                }
                val info = ble.requestDeviceInfo()
                setStatus(
                    if (info != null) "Time synced. Firmware ${info.firmwareVersion}, screen type ${info.screenType}."
                    else "Time command sent; no device-info reply received."
                )
                runOnUiThread { refreshPreview() }
            }
        }
        label(page, "Panel size (auto uses the device reply; first target is 32x32)")
        panelSpinner = spinner(page, listOf("Auto (from device)", "32x32", "64x64", "16x16", "24x48 (48 wide x 24 high)"), 1)
        panelSpinner.setOnItemSelectedListener(object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>, view: View?, position: Int, id: Long) {
                refreshPreview()
            }

            override fun onNothingSelected(parent: android.widget.AdapterView<*>) {}
        })

        // ---- display settings ----
        section(page, "Display settings")
        addSlider(page, "brightness", "Brightness % (5–100)", 5, 100, 80, percent = true, onStop = { v ->
            sendCommandUi(Protocol.brightnessCommand(v), "Brightness $v% sent.")
        })
        button(page, "Turn screen ON") { sendCommandUi(Protocol.screenOnOffCommand(true), "Screen on.") }
        button(page, "Turn screen OFF") { sendCommandUi(Protocol.screenOnOffCommand(false), "Screen off.") }
        var flipped = false
        button(page, "Flip screen 180°") {
            flipped = !flipped
            val target = flipped
            sendCommandUi(Protocol.flipCommand(target), "Flip ${if (target) "on" else "off"}.")
        }
        button(page, "Freeze / unfreeze (toggles)") { sendCommandUi(Protocol.freezeCommand(), "Freeze toggled.") }
        button(page, "Reset display (reboots it to defaults)") { sendCommandUi(Protocol.resetCommand(), "Reset sent.") }

        label(page, "Eco mode: dimmer brightness between two times (brightness unit on the device is not verified)")
        val ecoEnabled = checkbox(page, "Eco mode enabled", false)
        addSlider(page, "eco_start_h", "Eco start hour", 0, 23, 22)
        addSlider(page, "eco_end_h", "Eco end hour", 0, 23, 6)
        addSlider(page, "eco_brightness", "Eco brightness (0–255)", 0, 255, 10)
        button(page, "Apply eco settings") {
            val cmd = Protocol.ecoCommand(
                ecoEnabled.isChecked, sliderValue("eco_start_h"), 0,
                sliderValue("eco_end_h"), 0, sliderValue("eco_brightness"),
            )
            sendCommandUi(cmd, "Eco settings sent.")
        }

        // ---- color balancing (the extra beyond the stock app) ----
        section(page, "Color balancing for the LEDs")
        label(
            page,
            "Percent per value; 100 = unchanged. Lower Blue when white looks blue " +
                "(try Blue 50, Saturation 120, Contrast 110 first). Saved per app and applied " +
                "to pictures, drawings and chosen colors — not to the device's own clock/effects."
        )
        for ((key, name) in listOf("red" to "Red", "green" to "Green", "blue" to "Blue", "saturation" to "Saturation", "contrast" to "Contrast")) {
            addSlider(page, "cc_$key", name, 0, 200, prefs.getInt("cc_$key", 100), percent = true) {
                saveCorrectionPrefs()
                updateColorDependent()
                refreshPreview()
            }
        }
        val presets = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        page.addView(presets)
        presetButton(presets, "Neutral") { setCorrection(100, 100, 100, 100, 100) }
        presetButton(presets, "Warm white") { setCorrection(100, 100, 50, 120, 110) }
        presetButton(presets, "Strong warm") { setCorrection(110, 95, 30, 140, 115) }
        presetButton(presets, "Cool") { setCorrection(95, 100, 110, 100, 100) }

        // ---- color + effects ----
        section(page, "Color & effects")
        for ((key, name) in listOf("color_r" to "Red", "color_g" to "Green", "color_b" to "Blue")) {
            addSlider(page, key, name, 0, 255, 255) { updateColorDependent() }
        }
        colorSwatch = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(28))
        }
        page.addView(colorSwatch)
        label(page, "The swatch shows the color after color balancing.")
        button(page, "Show fullscreen color") {
            val c = correctedColor()
            sendCommandUi(Protocol.fullscreenColorCommand(c[0], c[1], c[2]), "Fullscreen color sent.")
        }
        label(page, "Effect style")
        val effectSpinner = spinner(
            page,
            listOf(
                "Horizontal rainbow gradient", "Random pixels on black", "White pixels, changing background",
                "Vertical rainbow", "Diagonal rainbow right", "Diagonal stripes on black", "Random colored pixels"
            ), 0
        )
        button(page, "Show effect") {
            val style = effectSpinner.selectedItemPosition
            val preset = listOf(
                intArrayOf(255, 0, 0), intArrayOf(255, 128, 0), intArrayOf(255, 255, 0),
                intArrayOf(0, 255, 0), intArrayOf(0, 0, 255), intArrayOf(128, 0, 255), intArrayOf(255, 255, 255),
            )
            val correction = currentCorrection()
            val colors = preset.map { correction.applyToRgb(it[0], it[1], it[2]) }
            sendCommandUi(Protocol.effectCommand(style, colors), "Effect sent.")
        }

        // ---- clock ----
        section(page, "Clock")
        label(page, "Clock style (drawn by the device; its colors cannot be re-balanced, only the color you send)")
        val clockSpinner = spinner(
            page,
            listOf("RGB swipe outline", "Christmas tree", "Checkers", "Color", "Hourglass", "Alarm clock", "Outlines", "RGB corners"), 0
        )
        val clockShowDate = checkbox(page, "Show date", true)
        val clock24h = checkbox(page, "24-hour", true)
        button(page, "Show clock (uses the color above, balanced)") {
            val style = clockSpinner.selectedItemPosition
            val date = clockShowDate.isChecked
            val h24 = clock24h.isChecked
            val c = correctedColor()
            ble.io {
                if (!ble.isConnected) {
                    setStatus("Not connected — scan and connect first.")
                    return@io
                }
                ble.sendCommand(Protocol.setTimeCommand(), waitForAck = false)
                val ok = ble.sendCommand(Protocol.clockCommand(style, date, h24, c[0], c[1], c[2]))
                setStatus(if (ok) "Clock shown." else "Clock sent (no/rejected ack).")
            }
        }

        // ---- countdown / chronograph / scoreboard ----
        section(page, "Countdown")
        addSlider(page, "cd_min", "Minutes", 0, 59, 5)
        addSlider(page, "cd_sec", "Seconds", 0, 59, 0)
        button(page, "Start countdown") {
            lastCountdownMinutes = sliderValue("cd_min")
            lastCountdownSeconds = sliderValue("cd_sec")
            sendCommandUi(
                Protocol.countdownCommand(1, lastCountdownMinutes, lastCountdownSeconds),
                "Countdown started."
            )
        }
        button(page, "Pause countdown") {
            sendCommandUi(Protocol.countdownCommand(2, lastCountdownMinutes, lastCountdownSeconds), "Countdown paused.")
        }
        button(page, "Resume countdown") {
            sendCommandUi(Protocol.countdownCommand(3, lastCountdownMinutes, lastCountdownSeconds), "Countdown resumed.")
        }
        button(page, "Stop countdown") {
            lastCountdownMinutes = 0; lastCountdownSeconds = 0
            sendCommandUi(Protocol.countdownCommand(0, 0, 0), "Countdown stopped.")
        }

        section(page, "Chronograph (stopwatch)")
        val chronoModes = listOf(0 to "Reset", 1 to "Start", 2 to "Pause", 3 to "Resume")
        for ((mode, name) in chronoModes) {
            button(page, name) { sendCommandUi(Protocol.chronographCommand(mode), "Chronograph: ${name.lowercase()}.") }
        }

        section(page, "Scoreboard")
        addSlider(page, "score1", "Counter 1", 0, 999, 0)
        addSlider(page, "score2", "Counter 2", 0, 999, 0)
        button(page, "Show scoreboard") {
            val size = currentScreenSize()
            val max = if (size == Protocol.ScreenSize.SIZE_24x48) 99 else 999
            sendCommandUi(
                Protocol.scoreboardCommand(sliderValue("score1"), sliderValue("score2"), max),
                "Scoreboard sent."
            )
        }

        // ---- text ----
        section(page, "Text")
        val textInput = EditText(this).apply {
            hint = "Text to show"
            setSingleLine(false)
        }
        page.addView(textInput)
        label(page, "Text mode")
        val textModeSpinner = spinner(
            page,
            listOf("Replace", "Marquee (scroll)", "Reversed marquee", "Rising marquee", "Lowering marquee", "Blinking", "Fading", "Tetris", "Filling"), 1
        )
        label(page, "Text color mode")
        val textColorSpinner = spinner(page, listOf("White (balanced)", "Own color (RGB above, balanced)", "Rainbow 1", "Rainbow 2", "Rainbow 3"), 0)
        addSlider(page, "text_speed", "Speed %", 5, 100, 95, percent = true)
        val textLarge = checkbox(page, "Large characters (16x32 cells instead of 8x16)", false)
        button(page, "Send text") {
            val text = textInput.text.toString()
            if (text.isEmpty()) {
                setStatus("Type a text first.")
                return@button
            }
            val mode = textModeSpinner.selectedItemPosition
            val colorMode = textColorSpinner.selectedItemPosition
            val speed = sliderValue("text_speed")
            val large = textLarge.isChecked
            val correction = currentCorrection()
            val rgbColor = correctedColor()
            val whiteBalanced = correction.applyToRgb(255, 255, 255)
            ble.io {
                if (!ble.isConnected) {
                    setStatus("Not connected — scan and connect first.")
                    return@io
                }
                try {
                    val bitmaps = TextRenderer.renderTextBitmaps(text, large)
                    val color = if (colorMode == 1) rgbColor else whiteBalanced
                    val packet = Protocol.textCommand(
                        bitmaps, text.length, mode, speed, colorMode,
                        color, textBgMode = 0, textBgColor = intArrayOf(0, 0, 0),
                    )
                    val ok = ble.sendBytesBlocking(packet)
                    setStatus(if (ok) "Text sent." else "Text could not be sent.")
                } catch (e: Exception) {
                    setStatus("Text failed: ${e.message}")
                }
            }
        }

        // ---- music ----
        section(page, "Music sync")
        label(page, "Device microphone scene (the panel reacts to sound on its own; show the clock to leave this mode)")
        addSlider(page, "mic_scene", "Scene (1–4 in the stock app)", 1, 4, 1)
        addSlider(page, "mic_sens", "Sensitivity %", 0, 100, 50, percent = true)
        button(page, "Start microphone mode") {
            sendCommandUi(
                Protocol.microphoneCommand(sliderValue("mic_scene"), sliderValue("mic_sens")),
                "Microphone mode started."
            )
        }
        addSlider(page, "rhythm_level", "Phone-mic loudness frame (1–7)", 1, 7, 4)
        button(page, "Send one phone-mic rhythm frame") {
            sendCommandUi(Protocol.imageRhythmCommand(sliderValue("rhythm_level")), "Rhythm frame sent.")
        }

        // ---- GIF animation ----
        section(page, "GIF animation")
        gifStatusText = TextView(this).apply {
            text = "No GIF chosen yet."
            textSize = 13f
        }
        page.addView(gifStatusText)
        button(page, "Choose a GIF") {
            val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                type = "image/gif"
                addCategory(Intent.CATEGORY_OPENABLE)
            }
            startActivityForResult(Intent.createChooser(intent, "Choose a GIF"), REQUEST_GIF)
        }
        label(page, "How the GIF is fitted to the panel (color balancing applies to every frame):")
        val gifResizeSpinner = spinner(page, listOf("Fit (letterbox, black bars)", "Fill (crop)", "Stretch"), 0)
        val gifPixelArt = checkbox(page, "Pixel art (nearest-neighbour scaling)", true)
        label(page, "Destination")
        val gifSlotSpinner = spinner(page, listOf("Show now") + (0..11).map { "Store in slot $it" }, 0)
        button(page, "Send GIF to panel") {
            val src = gifSourceBytes
            if (src == null) {
                setStatus("Choose a GIF first.")
                return@button
            }
            val size = currentScreenSize()
            val correction = currentCorrection()
            val mode = when (gifResizeSpinner.selectedItemPosition) {
                1 -> ImageConverter.ResizeMode.FILL
                2 -> ImageConverter.ResizeMode.STRETCH
                else -> ImageConverter.ResizeMode.FIT
            }
            val nearest = gifPixelArt.isChecked
            val slotPos = gifSlotSpinner.selectedItemPosition
            progressBar.visibility = View.VISIBLE
            progressBar.progress = 0
            ble.io {
                if (!ble.isConnected) {
                    runOnUiThread { progressBar.visibility = View.GONE }
                    setStatus("Not connected — scan and connect first.")
                    return@io
                }
                try {
                    val converted = GifConverter.convert(src, size.width, size.height, mode, nearest, correction)
                    val index = if (slotPos == 0) Protocol.INDEX_SHOW_NOW else slotPos - 1
                    val packets = Protocol.createGifPackets(converted.data, ble.blePacketSize, index)
                    val ok = ble.sendUploadPackets(packets) { done, total ->
                        runOnUiThread { progressBar.progress = if (total == 0) 0 else done * 100 / total }
                    }
                    runOnUiThread { progressBar.visibility = View.GONE }
                    setStatus(
                        if (ok) "GIF sent: ${converted.frameCount} frames, ${converted.data.size / 1024} KB."
                        else "GIF upload failed — see status above."
                    )
                } catch (e: Exception) {
                    runOnUiThread { progressBar.visibility = View.GONE }
                    setStatus("GIF failed: ${e.message}")
                }
            }
        }

        // ---- alarm ----
        section(page, "Alarm")
        label(
            page,
            "Uses the chosen GIF if one is picked above, otherwise the chosen picture, " +
                "balanced. The panel must stay powered; its clock is synced when you set the alarm. " +
                "Only slot 0 is known to ring on every panel — try it first."
        )
        label(page, "Alarm")
        val alarmSlotSpinner = spinner(page, (0..9).map { "Alarm slot $it" }, 0)
        addSlider(page, "alarm_hour", "Hour", 0, 23, 7)
        addSlider(page, "alarm_min", "Minute", 0, 59, 30)
        label(page, "Repeat on (none = once):")
        val weekdayChecks = mutableListOf<CheckBox>()
        for ((_, dayName) in listOf("Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday", "Sunday").withIndex()) {
            weekdayChecks.add(checkbox(page, dayName, false))
        }
        val ringDurations = listOf(10, 30, 60, 300, 900)
        label(page, "Ring duration")
        val ringSpinner = spinner(page, ringDurations.map { "${it} seconds" }, 0)
        val alarmBuzzer = checkbox(page, "Buzzer beep", true)
        button(page, "Set alarm with the chosen picture/GIF") {
            val slot = alarmSlotSpinner.selectedItemPosition
            val hour = sliderValue("alarm_hour")
            val minute = sliderValue("alarm_min")
            val weekdays = weekdayChecks.mapIndexedNotNull { i, c -> if (c.isChecked) i else null }.toSet()
            val ring = ringDurations[ringSpinner.selectedItemPosition]
            val buzzer = alarmBuzzer.isChecked
            val srcGif = gifSourceBytes
            val srcBitmap = sourceBitmap
            val size = currentScreenSize()
            val correction = currentCorrection()
            val nearest = gifPixelArt.isChecked
            progressBar.visibility = View.VISIBLE
            progressBar.progress = 0
            ble.io {
                if (!ble.isConnected) {
                    runOnUiThread { progressBar.visibility = View.GONE }
                    setStatus("Not connected — scan and connect first.")
                    return@io
                }
                try {
                    val gifData: ByteArray = when {
                        srcGif != null -> GifConverter.convert(
                            srcGif, size.width, size.height, ImageConverter.ResizeMode.FIT, nearest, correction
                        ).data
                        srcBitmap != null -> {
                            val corrected = ImageConverter.correctedBitmap(
                                srcBitmap, size.width, size.height,
                                ImageConverter.ResizeMode.FIT, nearest, correction,
                            )
                            try {
                                GifConverter.encodeStill(corrected)
                            } finally {
                                corrected.recycle()
                            }
                        }
                        else -> throw IllegalArgumentException("choose a picture or a GIF first")
                    }
                    // the device only rings at the real time, and it loses it without power
                    ble.sendCommand(Protocol.setTimeCommand(), waitForAck = false)
                    val packets = Protocol.createAlarmPackets(
                        gifData, slot, Protocol.alarmFlags(true, weekdays),
                        hour, minute, ring, buzzer, ble.blePacketSize,
                    )
                    val ok = ble.sendUploadPackets(packets) { done, total ->
                        runOnUiThread { progressBar.progress = if (total == 0) 0 else done * 100 / total }
                    }
                    runOnUiThread { progressBar.visibility = View.GONE }
                    setStatus(
                        if (ok) "Alarm set for %02d:%02d (slot %d). It shows a preview now.".format(hour, minute, slot)
                        else "Alarm upload failed — see status above."
                    )
                } catch (e: Exception) {
                    runOnUiThread { progressBar.visibility = View.GONE }
                    setStatus("Alarm failed: ${e.message}")
                }
            }
        }
        button(page, "Disable alarm (with the settings above)") {
            val weekdays = weekdayChecks.mapIndexedNotNull { i, c -> if (c.isChecked) i else null }.toSet()
            sendCommandUi(
                Protocol.disableAlarmCommand(
                    alarmSlotSpinner.selectedItemPosition, sliderValue("alarm_hour"), sliderValue("alarm_min"),
                    ringDurations[ringSpinner.selectedItemPosition], alarmBuzzer.isChecked, weekdays,
                ),
                "Alarm disabled."
            )
        }

        // ---- picture ----
        section(page, "Picture")
        button(page, "Choose a picture") {
            val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                type = "image/*"
                addCategory(Intent.CATEGORY_OPENABLE)
            }
            startActivityForResult(Intent.createChooser(intent, "Choose a picture"), REQUEST_IMAGE)
        }
        previewImage = ImageView(this).apply {
            setBackgroundColor(Color.BLACK)
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(240))
        }
        page.addView(previewImage)
        label(page, "Preview is the corrected picture at panel size. Fitting:")
        val resizeSpinner = spinner(page, listOf("Fit (letterbox, black bars)", "Fill (crop)", "Stretch"), 0)
        val pixelArt = checkbox(page, "Pixel art (nearest-neighbour scaling)", false)
        val sendPng = checkbox(page, "Send as PNG (default: raw RGB like the stock app)", false)
        label(page, "Destination")
        val slotSpinner = spinner(page, listOf("Show now") + (0..11).map { "Store in slot $it" }, 0)
        label(page, "Stored pictures cycle on the panel itself, 5 seconds each in this build.")
        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        page.addView(progressBar)
        button(page, "Send picture to panel") {
            val src = sourceBitmap
            if (src == null) {
                setStatus("Choose a picture first.")
                return@button
            }
            val size = currentScreenSize()
            val correction = currentCorrection()
            val mode = when (resizeSpinner.selectedItemPosition) {
                1 -> ImageConverter.ResizeMode.FILL
                2 -> ImageConverter.ResizeMode.STRETCH
                else -> ImageConverter.ResizeMode.FIT
            }
            val nearest = pixelArt.isChecked
            val asPng = sendPng.isChecked
            val slotPos = slotSpinner.selectedItemPosition
            progressBar.visibility = View.VISIBLE
            progressBar.progress = 0
            ble.io {
                if (!ble.isConnected) {
                    runOnUiThread { progressBar.visibility = View.GONE }
                    setStatus("Not connected — scan and connect first.")
                    return@io
                }
                try {
                    val data = ImageConverter.convert(src, size.width, size.height, mode, nearest, correction, asPng)
                    val index = if (slotPos == 0) Protocol.INDEX_SHOW_NOW else slotPos - 1
                    val packets = Protocol.createStaticImagePackets(data, ble.blePacketSize, index)
                    val ok = ble.sendUploadPackets(packets) { done, total ->
                        runOnUiThread { progressBar.progress = if (total == 0) 0 else done * 100 / total }
                    }
                    runOnUiThread { progressBar.visibility = View.GONE }
                    setStatus(if (ok) "Picture sent." else "Picture upload failed — see status above.")
                } catch (e: Exception) {
                    runOnUiThread { progressBar.visibility = View.GONE }
                    setStatus("Picture failed: ${e.message}")
                }
            }
        }

        // ---- cloud gallery ----
        section(page, "Cloud gallery (vendor animations)")
        label(page, "Animations from the vendor server for this panel size. They are downloaded, color-balanced like a GIF, and sent to the panel. The server is rate-limited, so fetching waits a second between requests.")
        val cloudCategorySpinner = spinner(page, CloudGallery.CATEGORIES.map { it.second }, 0)
        var cloudItems: List<CloudGallery.Item> = emptyList()
        var cloudPageNumber = 1
        val cloudList = ListView(this).apply {
            choiceMode = ListView.CHOICE_MODE_SINGLE
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(140))
        }
        page.addView(cloudList)

        fun fetchCloudPage(pageToFetch: Int) {
            val category = CloudGallery.CATEGORIES[cloudCategorySpinner.selectedItemPosition].first
            val sz = currentScreenSize()
            setStatus("Fetching cloud gallery page $pageToFetch…")
            ble.io {
                try {
                    val result = CloudGallery.listItems(category, sz.width, sz.height, pageToFetch)
                    cloudItems = result.items
                    cloudPageNumber = result.page
                    runOnUiThread {
                        cloudList.adapter = ArrayAdapter(
                            this@MainActivity,
                            android.R.layout.simple_list_item_single_choice,
                            result.items.map { "#${it.fileId} · ${it.width}x${it.height} · ${it.format}" },
                        )
                        setStatus("Cloud page ${result.page}/${result.totalPages} (${result.totalCount} animations). Pick one, then download & send.")
                    }
                } catch (e: Exception) {
                    setStatus("Cloud gallery failed: ${e.message}")
                }
            }
        }

        button(page, "Fetch cloud animations") {
            cloudPageNumber = 1
            fetchCloudPage(1)
        }
        button(page, "Next cloud page") { fetchCloudPage(cloudPageNumber + 1) }
        label(page, "Destination for the downloaded animation")
        val cloudSlotSpinner = spinner(page, listOf("Show now") + (0..11).map { "Store in slot $it" }, 0)
        button(page, "Download selected & send to panel") {
            val item = cloudItems.getOrNull(cloudList.selectedItemPosition)
            if (item == null) {
                setStatus("Fetch the cloud list and pick an animation first.")
                return@button
            }
            val size = currentScreenSize()
            val correction = currentCorrection()
            val slotPos = cloudSlotSpinner.selectedItemPosition
            progressBar.visibility = View.VISIBLE
            progressBar.progress = 0
            ble.io {
                try {
                    setStatus("Downloading cloud animation #${item.fileId}…")
                    val bytes = CloudGallery.download(item)
                    if (!ble.isConnected) {
                        runOnUiThread { progressBar.visibility = View.GONE }
                        setStatus("Downloaded, but not connected — scan and connect, then send again.")
                        return@io
                    }
                    val converted = GifConverter.convert(
                        bytes, size.width, size.height,
                        ImageConverter.ResizeMode.FIT, nearest = true, correction,
                    )
                    val index = if (slotPos == 0) Protocol.INDEX_SHOW_NOW else slotPos - 1
                    val packets = Protocol.createGifPackets(converted.data, ble.blePacketSize, index)
                    val ok = ble.sendUploadPackets(packets) { done, total ->
                        runOnUiThread { progressBar.progress = if (total == 0) 0 else done * 100 / total }
                    }
                    runOnUiThread { progressBar.visibility = View.GONE }
                    setStatus(
                        if (ok) "Cloud animation sent: ${converted.frameCount} frames, ${converted.data.size / 1024} KB."
                        else "Cloud animation upload failed — see status above."
                    )
                } catch (e: Exception) {
                    runOnUiThread { progressBar.visibility = View.GONE }
                    setStatus("Cloud send failed: ${e.message}")
                }
            }
        }

        section(page, "Device slots (stored pictures/animations)")
        addSlider(page, "clear_slot", "Slot to clear", 0, 11, 0)
        button(page, "Clear selected slot") {
            sendCommandUi(Protocol.deleteMaterialsCommand(listOf(sliderValue("clear_slot"))), "Slot cleared.")
        }
        button(page, "Clear ALL slots") {
            sendCommandUi(Protocol.deleteMaterialsCommand((0..11).toList()), "All slots cleared.")
        }

        // ---- drawing ----
        section(page, "Draw (graffiti)")
        label(page, "Draw with the color above (already balanced). Eraser sends black pixels for what you erase.")
        val sizeNow = currentScreenSize()
        drawingView = DrawingView(this, sizeNow.width, sizeNow.height)
        drawingView.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(300))
        page.addView(drawingView)
        val eraser = checkbox(page, "Eraser", false)
        eraser.setOnCheckedChangeListener { _, checked -> drawingView.erasing = checked }
        button(page, "Clear canvas") { drawingView.clearAll() }
        button(page, "Send drawing to panel") {
            val byColor = mutableMapOf<Int, MutableList<Pair<Int, Int>>>()
            val cells = drawingView.cells
            for (x in cells.indices) {
                for (y in cells[x].indices) {
                    val color = cells[x][y]
                    if (color != Color.BLACK) byColor.getOrPut(color) { mutableListOf() }.add(x to y)
                }
            }
            for ((x, y) in drawingView.erasedCells) {
                byColor.getOrPut(Color.BLACK) { mutableListOf() }.add(x to y)
            }
            if (byColor.isEmpty()) {
                setStatus("Nothing to send — draw something first (or erase something that was sent).")
                return@button
            }
            ble.io {
                if (!ble.isConnected) {
                    setStatus("Not connected — scan and connect first.")
                    return@io
                }
                var ok = true
                for ((color, points) in byColor) {
                    val commands = Protocol.graffitiCommands(Color.red(color), Color.green(color), Color.blue(color), points)
                    for (cmd in commands) {
                        if (!ble.sendCommand(cmd)) ok = false
                    }
                }
                if (ok) runOnUiThread { drawingView.erasedCells.clear() }
                setStatus(if (ok) "Drawing sent." else "Drawing sent with problems — see status above.")
            }
        }

        label(
            page,
            "\nGIF animation, alarm pictures and the vendor cloud gallery are included above. " +
                "Next: a live phone-microphone rhythm loop, schedules and widgets. " +
                "Protocol: docs/DEVICE-PROTOCOL.md of the Python library this app is ported from (GPL-3.0)."
        )

        val scroll = android.widget.ScrollView(this)
        scroll.addView(page)
        setContentView(scroll)

        ensureBlePermissions()
        updateColorDependent()
    }

    override fun onDestroy() {
        ble.shutdown()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ helpers

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

    private fun setStatus(message: String) {
        runOnUiThread {
            if (::statusText.isInitialized) statusText.text = message
        }
    }

    private fun section(parent: LinearLayout, title: String) {
        val view = TextView(this).apply {
            text = title
            textSize = 19f
            setTypeface(Typeface.DEFAULT_BOLD)
            setPadding(0, dp(20), 0, dp(4))
        }
        parent.addView(view)
    }

    private fun label(parent: LinearLayout, text: String) {
        val view = TextView(this).apply {
            this.text = text
            textSize = 13f
            setPadding(0, dp(4), 0, dp(2))
        }
        parent.addView(view)
    }

    private fun button(parent: LinearLayout, text: String, onClick: () -> Unit): Button {
        val view = Button(this).apply {
            this.text = text
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
            setOnClickListener { onClick() }
        }
        parent.addView(view)
        return view
    }

    private fun presetButton(parent: LinearLayout, text: String, onClick: () -> Unit) {
        val view = Button(this).apply {
            this.text = text
            textSize = 11f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { onClick() }
        }
        parent.addView(view)
    }

    private fun checkbox(parent: LinearLayout, text: String, initial: Boolean): CheckBox {
        val view = CheckBox(this).apply {
            this.text = text
            isChecked = initial
        }
        parent.addView(view)
        return view
    }

    private fun spinner(parent: LinearLayout, items: List<String>, initial: Int): Spinner {
        val view = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_item, items).apply {
                setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            }
            setSelection(initial)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        parent.addView(view)
        return view
    }

    private fun addSlider(
        parent: LinearLayout,
        name: String,
        labelText: String,
        minValue: Int,
        maxValue: Int,
        initial: Int,
        percent: Boolean = false,
        onStop: ((Int) -> Unit)? = null,
        onChanged: ((Int) -> Unit)? = null,
    ): SeekBar {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4), 0, dp(2))
        }
        val header = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val nameView = TextView(this).apply {
            text = labelText
            textSize = 14f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val valueView = TextView(this).apply { textSize = 14f }
        fun valueText(v: Int) = if (percent) "$v%" else "$v"
        valueView.text = valueText(initial)
        header.addView(nameView)
        header.addView(valueView)

        val seek = SeekBar(this).apply {
            max = maxValue - minValue
            progress = (initial - minValue).coerceIn(0, maxValue - minValue)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, progress: Int, fromUser: Boolean) {
                val v = progress + minValue
                valueView.text = valueText(v)
                onChanged?.invoke(v)
            }

            override fun onStartTrackingTouch(sb: SeekBar) {}
            override fun onStopTrackingTouch(sb: SeekBar) {
                onStop?.invoke(sb.progress + minValue)
            }
        })
        sliders[name] = seek
        sliderMins[name] = minValue
        container.addView(header)
        container.addView(seek)
        parent.addView(container)
        return seek
    }

    private fun sliderValue(name: String): Int {
        val seek = sliders[name] ?: return 0
        return seek.progress + (sliderMins[name] ?: 0)
    }

    private fun currentScreenSize(): Protocol.ScreenSize {
        val sel = if (::panelSpinner.isInitialized) panelSpinner.selectedItemPosition else 1
        return when (sel) {
            0 -> ble.discoveredScreenSize ?: Protocol.ScreenSize.SIZE_32x32
            2 -> Protocol.ScreenSize.SIZE_64x64
            3 -> Protocol.ScreenSize.SIZE_16x16
            4 -> Protocol.ScreenSize.SIZE_24x48
            else -> Protocol.ScreenSize.SIZE_32x32
        }
    }

    private fun currentCorrection(): ColorCorrection = ColorCorrection.fromPercents(
        sliderValue("cc_red").takeIf { sliders.containsKey("cc_red") } ?: prefs.getInt("cc_red", 100),
        sliderValue("cc_green").takeIf { sliders.containsKey("cc_green") } ?: prefs.getInt("cc_green", 100),
        sliderValue("cc_blue").takeIf { sliders.containsKey("cc_blue") } ?: prefs.getInt("cc_blue", 100),
        sliderValue("cc_saturation").takeIf { sliders.containsKey("cc_saturation") } ?: prefs.getInt("cc_saturation", 100),
        sliderValue("cc_contrast").takeIf { sliders.containsKey("cc_contrast") } ?: prefs.getInt("cc_contrast", 100),
    )

    private fun saveCorrectionPrefs() {
        if (!::prefs.isInitialized) return
        val editor = prefs.edit()
        for (key in listOf("red", "green", "blue", "saturation", "contrast")) {
            if (sliders.containsKey("cc_$key")) editor.putInt("cc_$key", sliderValue("cc_$key"))
        }
        editor.apply()
    }

    private fun setCorrection(red: Int, green: Int, blue: Int, saturation: Int, contrast: Int) {
        val values = mapOf(
            "cc_red" to red, "cc_green" to green, "cc_blue" to blue,
            "cc_saturation" to saturation, "cc_contrast" to contrast,
        )
        for ((key, value) in values) {
            val seek = sliders[key] ?: continue
            seek.progress = (value - (sliderMins[key] ?: 0)).coerceIn(0, seek.max)
        }
    }

    private fun correctedColor(): IntArray {
        val r = if (sliders.containsKey("color_r")) sliderValue("color_r") else 255
        val g = if (sliders.containsKey("color_g")) sliderValue("color_g") else 255
        val b = if (sliders.containsKey("color_b")) sliderValue("color_b") else 255
        return currentCorrection().applyToRgb(r, g, b)
    }

    private fun updateColorDependent() {
        if (!::colorSwatch.isInitialized && !::drawingView.isInitialized) return
        val c = correctedColor()
        val color = Color.rgb(c[0], c[1], c[2])
        if (::colorSwatch.isInitialized) colorSwatch.setBackgroundColor(color)
        if (::drawingView.isInitialized) {
            drawingView.paintColor = color
            drawingView.invalidate()
        }
    }

    private fun refreshPreview() {
        val src = sourceBitmap ?: return
        if (!::previewImage.isInitialized) return
        val size = currentScreenSize()
        val corrected = ImageConverter.correctedBitmap(
            src, size.width, size.height,
            mode = ImageConverter.ResizeMode.FIT,
            nearest = false,
            correction = currentCorrection(),
        )
        previewBitmap?.recycle()
        previewBitmap = corrected
        previewImage.setImageBitmap(corrected)
    }

    private fun sendCommandUi(data: ByteArray, successMessage: String) {
        ble.io {
            if (!ble.isConnected) {
                setStatus("Not connected — scan and connect first.")
                return@io
            }
            val ok = ble.sendCommand(data)
            setStatus(if (ok) successMessage else "$successMessage (display rejected it or did not ack — see above)")
        }
    }

    // ------------------------------------------------------------------ permissions & picture picking

    private fun ensureBlePermissions() {
        val needed: Array<String> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        } else {
            return
        }
        val missing = needed.filter {
            checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), REQUEST_BLE_PERMISSIONS)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_BLE_PERMISSIONS) {
            val denied = grantResults.any { it != PackageManager.PERMISSION_GRANTED }
            setStatus(if (denied) "Permission denied — scanning/connecting will fail without it." else "Permissions granted. Now tap Scan.")
        }
    }

    @Deprecated("Deprecated in API 30, kept because the app has no AndroidX dependency")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val uri: Uri = data?.data ?: return
        if (requestCode == REQUEST_GIF) {
            loadGif(uri)
            return
        }
        if (requestCode != REQUEST_IMAGE) return
        setStatus("Loading picture…")
        Thread {
            try {
                val bitmap = decodeDownscaled(uri)
                runOnUiThread {
                    sourceBitmap?.recycle()
                    sourceBitmap = bitmap
                    refreshPreview()
                    setStatus("Loaded ${bitmap.width}x${bitmap.height}. Preview shows it balanced at panel size.")
                }
            } catch (e: Exception) {
                setStatus("Could not load that picture: ${e.message}")
            }
        }.start()
    }

    private fun loadGif(uri: Uri) {
        setStatus("Loading GIF…")
        Thread {
            try {
                val bytes = contentResolver.openInputStream(uri)?.use { input ->
                    val out = ByteArrayOutputStream()
                    val buffer = ByteArray(8192)
                    var total = 0
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        total += read
                        require(total <= 20 * 1024 * 1024) { "GIF is larger than 20 MB" }
                        out.write(buffer, 0, read)
                    }
                    out.toByteArray()
                } ?: throw IllegalArgumentException("the GIF could not be read")
                var frames = 0
                var totalMs = 0
                var width = 0
                var height = 0
                GifDecoder.decode(bytes) { bitmap, delayMs ->
                    frames++
                    totalMs += delayMs
                    width = bitmap.width
                    height = bitmap.height
                }
                gifSourceBytes = bytes
                gifFrameCount = frames
                val info = "GIF: $frames frames, ${width}x$height, loop ${"%.1f".format(totalMs / 1000.0)} s, ${bytes.size / 1024} KB."
                runOnUiThread {
                    if (::gifStatusText.isInitialized) gifStatusText.text = info
                }
                setStatus(info)
            } catch (e: Exception) {
                setStatus("Could not load that GIF: ${e.message}")
            }
        }.start()
    }

    private fun decodeDownscaled(uri: Uri): Bitmap {
        val resolver = contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= 1024) sample *= 2
        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        val bitmap = resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
        return bitmap ?: throw IllegalArgumentException("not a readable picture")
    }

    companion object {
        private const val REQUEST_IMAGE = 41
        private const val REQUEST_BLE_PERMISSIONS = 42
        private const val REQUEST_GIF = 43
    }
}
