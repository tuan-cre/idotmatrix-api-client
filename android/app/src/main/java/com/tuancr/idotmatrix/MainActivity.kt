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
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

/**
 * UI modelled on the stock app (from its store screenshots and manual): a dark
 * navy/violet theme, a room-hero device card and 3x3 quick-action grid on Home, a
 * five-tab bottom bar (Home / Model / Cloud / Rhythm / Settings gear), and editor
 * screens (Graffiti, Animation, Text, Picture) opened from the Home grid with a
 * back header and no bottom bar. Model holds clock/lighting/timers/alarm; Settings
 * holds display/eco, the color balancing (the extra beyond stock), and slots.
 *
 * All BLE work runs on [BleClient]'s IO thread; button handlers capture widget values on
 * the main thread first.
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
    private lateinit var panelPreviewView: PanelPreviewView
    private lateinit var deviceCardText: TextView

    private var sourceBitmap: Bitmap? = null
    private var previewBitmap: Bitmap? = null
    private var gifSourceBytes: ByteArray? = null
    private var gifFrameCount: Int = 0

    private lateinit var libraryListView: ListView
    private var libraryItems: List<File> = emptyList()

    private var mediaPlayer: MediaPlayer? = null
    private val playerHandler = Handler(Looper.getMainLooper())
    private var playerProgressRunnable: Runnable? = null
    private var playerTrackTitleView: TextView? = null
    private var playerTimeView: TextView? = null
    private var playerSeekBar: SeekBar? = null
    private var playerPlayButton: Button? = null

    private var micRecord: AudioRecord? = null

    @Volatile
    private var micRunning = false
    private val micSendBusy = AtomicBoolean(false)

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
                    runOnUiThread {
                        if (::deviceCardText.isInitialized) {
                            deviceCardText.text = "${ble.deviceNameOf(device)} · $size · firmware ${info.firmwareVersion}"
                        }
                    }
                } else {
                    setStatus("Connected, but the device info did not answer — pick the panel size manually.")
                    runOnUiThread {
                        if (::deviceCardText.isInitialized) {
                            deviceCardText.text = "${ble.deviceNameOf(device)} · connected"
                        }
                    }
                }
                runOnUiThread { refreshPreview() }
            }
        }

        override fun onDisconnected(reason: String) {
            statusText.text = reason
            if (::deviceCardText.isInitialized) deviceCardText.text = "Not connected"
        }
    }

    // ------------------------------------------------------------------ setup

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences("idotmatrix", MODE_PRIVATE)
        ble = BleClient(this)
        ble.listener = bleListener

        // Stock-style shell: dark theme, five-tab bottom bar (Home / Model / Cloud /
        // Rhythm / Settings — the stock app's tabs), and editor overlays (Graffiti,
        // Animation, Text, Picture) opened from the Home grid with a back header.
        val homePage = tabPage()
        val modelPage = tabPage()
        val cloudTabPage = tabPage()
        val rhythmPage = tabPage()
        val settingsPage = tabPage()
        val tabPages = listOf(homePage, modelPage, cloudTabPage, rhythmPage, settingsPage)
        val tabScrolls = tabPages.map { tab ->
            android.widget.ScrollView(this).apply {
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
                )
                addView(tab)
                visibility = View.GONE
            }
        }
        val drawEditor = tabPage()
        val gifEditor = tabPage()
        val textEditor = tabPage()
        val pictureEditor = tabPage()
        val editorScrolls = listOf(drawEditor, gifEditor, textEditor, pictureEditor).map { editor ->
            android.widget.ScrollView(this).apply {
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
                )
                addView(editor)
                visibility = View.GONE
            }
        }
        val contentFrame = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        (tabScrolls + editorScrolls).forEach { contentFrame.addView(it) }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COLOR_BACKGROUND)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        val title = TextView(this).apply {
            text = "iDotMatrix Studio"
            textSize = 22f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(Color.WHITE)
            setPadding(dp(16), dp(12), dp(16), 0)
        }
        root.addView(title)
        statusText = TextView(this).apply {
            text = "Not connected. Scan, pick your IDM panel, then Connect."
            textSize = 13f
            setTextColor(COLOR_TEXT_SECONDARY)
            setPadding(dp(16), dp(4), dp(16), dp(10))
        }
        root.addView(statusText)
        root.addView(contentFrame)

        val navBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(COLOR_NAV_BACKGROUND)
            setPadding(dp(8), dp(6), dp(8), dp(10))
        }
        var currentTab = 0
        val navButtons = mutableListOf<Button>()
        fun styleNavButton(button: Button, selected: Boolean) {
            button.background = if (selected) gradientBackground(18) else null
            button.setTextColor(if (selected) Color.WHITE else COLOR_TEXT_SECONDARY)
        }
        fun showTab(index: Int) {
            currentTab = index
            tabScrolls.forEachIndexed { i, scroll -> scroll.visibility = if (i == index) View.VISIBLE else View.GONE }
            editorScrolls.forEach { it.visibility = View.GONE }
            navBar.visibility = View.VISIBLE
            navButtons.forEachIndexed { i, button -> styleNavButton(button, i == index) }
        }
        fun showEditor(scroll: android.widget.ScrollView) {
            tabScrolls.forEach { it.visibility = View.GONE }
            editorScrolls.forEach { it.visibility = if (it === scroll) View.VISIBLE else View.GONE }
            navBar.visibility = View.GONE
        }
        val navDefs = listOf(
            "Home" to R.drawable.ic_compass,
            "Model" to R.drawable.ic_grid,
            "Cloud" to R.drawable.ic_cloud,
            "Rhythm" to R.drawable.ic_music,
            "Settings" to R.drawable.ic_gear,
        )
        for ((index, def) in navDefs.withIndex()) {
            val button = Button(this).apply {
                text = def.first
                textSize = 10f
                isAllCaps = false
                minimumWidth = 0
                setCompoundDrawablesWithIntrinsicBounds(0, def.second, 0, 0)
                compoundDrawablePadding = dp(2)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener { showTab(index) }
            }
            navButtons.add(button)
            navBar.addView(button)
        }
        root.addView(navBar)
        showTab(0)

        fun editorHeader(container: LinearLayout, titleText: String) {
            val header = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            val back = TextView(this).apply {
                text = "‹"
                textSize = 30f
                setTextColor(Color.WHITE)
                setPadding(dp(4), 0, dp(12), 0)
                setOnClickListener { showTab(currentTab) }
            }
            val heading = TextView(this).apply {
                text = titleText
                textSize = 20f
                setTypeface(Typeface.DEFAULT_BOLD)
                setTextColor(Color.WHITE)
            }
            header.addView(back)
            header.addView(heading)
            container.addView(header)
        }
        editorHeader(drawEditor, "Creative Graffiti")
        editorHeader(gifEditor, "Creative Animation")
        editorHeader(textEditor, "Text")
        editorHeader(pictureEditor, "Picture")

        var page = homePage

        // Home hero: the display on the wall (stock home screen) + connection/power row.
        val heroCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBackground(18, COLOR_CARD)
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        val heroLabel = TextView(this).apply {
            text = "YOUR DISPLAY"
            textSize = 11f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(COLOR_ACCENT_LIGHT)
        }
        heroCard.addView(heroLabel)
        panelPreviewView = PanelPreviewView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(170)
            ).apply { topMargin = dp(8) }
        }
        heroCard.addView(panelPreviewView)
        val powerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        deviceCardText = TextView(this).apply {
            text = "Not connected"
            textSize = 15f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        powerRow.addView(deviceCardText)
        var powerIsOn = false
        val powerButton = Button(this).apply {
            text = "Power OFF"
            isAllCaps = false
            textSize = 13f
            background = gradientBackground(14)
            setTextColor(Color.WHITE)
            setOnClickListener {
                powerIsOn = !powerIsOn
                val on = powerIsOn
                text = if (on) "Power ON" else "Power OFF"
                sendCommandUi(Protocol.screenOnOffCommand(on), if (on) "Screen on." else "Screen off.")
            }
        }
        powerRow.addView(powerButton)
        heroCard.addView(powerRow)
        homePage.addView(heroCard)

        // Rhythm tab hero preview (rainbow pattern until frames are sent).
        val rhythmPreview = PanelPreviewView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(190))
        }
        rhythmPage.addView(rhythmPreview)

        // ---- connection (one card: Scan | Disconnect, device list, panel size) ----
        section(page, "Connection")
        val connectionCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBackground(16, COLOR_CARD)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
        }
        page.addView(connectionCard)
        val scanRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        connectionCard.addView(scanRow)
        button(scanRow, "Scan for displays", weight = 1f) {
            when {
                !ble.isBluetoothAvailable -> setStatus("Bluetooth LE is not available on this device.")
                !ble.isBluetoothEnabled -> setStatus("Bluetooth is off — turn it on, then scan again.")
                else -> {
                    if (ensureBlePermissions()) {
                        ble.startScan()
                    } else {
                        setStatus("Bluetooth permission not granted yet — allow it in the dialog, or in Settings > Apps > iDotMatrix Studio > Permissions (Nearby devices), then tap Scan again.")
                    }
                }
            }
        }
        button(scanRow, "Disconnect", weight = 1f) {
            ble.disconnect()
            setStatus("Disconnected.")
        }
        deviceList = ListView(this).apply {
            choiceMode = ListView.CHOICE_MODE_SINGLE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(120)
            ).apply { topMargin = dp(8) }
            // Tapping a row selects AND connects — one step, like the stock app.
            setOnItemClickListener { _, _, position, _ ->
                deviceObjects.getOrNull(position)?.let { device ->
                    setStatus("Connecting to ${ble.deviceNameOf(device)}…")
                    ble.connect(device)
                }
            }
        }
        connectionCard.addView(deviceList)
        label(connectionCard, "Tap a display to connect. Panel size (auto uses the device reply):")
        panelSpinner = spinner(connectionCard, listOf("Auto (from device)", "32x32", "64x64", "16x16", "24x48 (48 wide x 24 high)"), 1)

        // Time sync / device info belongs with the other device settings (stock Settings page).
        page = settingsPage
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
        page = homePage
        panelSpinner.setOnItemSelectedListener(object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>, view: View?, position: Int, id: Long) {
                refreshPreview()
            }

            override fun onNothingSelected(parent: android.widget.AdapterView<*>) {}
        })

        // Quick-action grid like the stock home screen: 3x3 neon tiles that open
        // the editor screens (Graffiti/Animation/Text/Picture) or jump to a tab.
        section(page, "Quick actions")
        val gridCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBackground(18, COLOR_CARD)
            setPadding(dp(10), dp(12), dp(10), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
        }
        fun quickTile(row: LinearLayout, labelText: String, iconRes: Int, onClick: () -> Unit) {
            val tile = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                background = GradientDrawable(
                    GradientDrawable.Orientation.TL_BR,
                    intArrayOf(Color.rgb(42, 36, 102), Color.rgb(20, 18, 54)),
                ).apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(14).toFloat()
                    setStroke(dp(1), Color.rgb(96, 78, 220))
                }
                setPadding(dp(6), dp(12), dp(6), dp(10))
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                ).apply {
                    leftMargin = dp(4); rightMargin = dp(4)
                }
                val icon = ImageView(this@MainActivity).apply {
                    setImageResource(iconRes)
                    layoutParams = LinearLayout.LayoutParams(dp(34), dp(34))
                }
                val caption = TextView(this@MainActivity).apply {
                    text = labelText
                    textSize = 12f
                    setTextColor(Color.rgb(226, 232, 255))
                    setPadding(0, dp(6), 0, 0)
                }
                addView(icon)
                addView(caption)
                setOnClickListener { onClick() }
            }
            row.addView(tile)
        }
        fun gridRow(): LinearLayout {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(8) }
            }
            gridCard.addView(row)
            return row
        }
        val gridRow1 = gridRow()
        quickTile(gridRow1, "Graffiti", R.drawable.ic_pencil) { showEditor(editorScrolls[0]) }
        quickTile(gridRow1, "Animation", R.drawable.ic_play) { showEditor(editorScrolls[1]) }
        quickTile(gridRow1, "Text", R.drawable.ic_text) { showEditor(editorScrolls[2]) }
        val gridRow2 = gridRow()
        quickTile(gridRow2, "Alarm clock", R.drawable.ic_alarm) { showTab(1) }
        quickTile(gridRow2, "Countdown", R.drawable.ic_hourglass) { showTab(1) }
        quickTile(gridRow2, "Stopwatch", R.drawable.ic_stopwatch) { showTab(1) }
        val gridRow3 = gridRow()
        quickTile(gridRow3, "Scoreboard", R.drawable.ic_scoreboard) { showTab(1) }
        quickTile(gridRow3, "Picture", R.drawable.ic_image) { showEditor(editorScrolls[3]) }
        quickTile(gridRow3, "Cloud", R.drawable.ic_cloud) { showTab(2) }
        page.addView(gridCard)

        // ---- display settings (Settings tab, like the stock app's gear page) ----
        page = settingsPage
        section(page, "Display & device")
        addSlider(page, "brightness", "Brightness % (5–100)", 5, 100, 80, percent = true, onStop = { v ->
            sendCommandUi(Protocol.brightnessCommand(v), "Brightness $v% sent.")
        })
        label(page, "Power on/off is the toggle on the Home hero card.")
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
        page = modelPage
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
        val countdownRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        page.addView(countdownRow)
        button(countdownRow, "Pause", weight = 1f) {
            sendCommandUi(Protocol.countdownCommand(2, lastCountdownMinutes, lastCountdownSeconds), "Countdown paused.")
        }
        button(countdownRow, "Resume", weight = 1f) {
            sendCommandUi(Protocol.countdownCommand(3, lastCountdownMinutes, lastCountdownSeconds), "Countdown resumed.")
        }
        button(countdownRow, "Stop", weight = 1f) {
            lastCountdownMinutes = 0; lastCountdownSeconds = 0
            sendCommandUi(Protocol.countdownCommand(0, 0, 0), "Countdown stopped.")
        }

        section(page, "Chronograph (stopwatch)")
        val chronoModes = listOf(0 to "Reset", 1 to "Start", 2 to "Pause", 3 to "Resume")
        for (pair in chronoModes.chunked(2)) {
            val chronoRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            page.addView(chronoRow)
            for ((mode, name) in pair) {
                button(chronoRow, name, weight = 1f) {
                    sendCommandUi(Protocol.chronographCommand(mode), "Chronograph: ${name.lowercase()}.")
                }
            }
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
        page = textEditor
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
        page = rhythmPage
        section(page, "Music rhythm")
        // Music player like the stock Rhythm page: play a track on this phone and
        // the panel syncs to it via the live microphone loop below.
        playerTrackTitleView = TextView(this).apply {
            text = "No track chosen"
            textSize = 16f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(Color.WHITE)
            setPadding(0, dp(4), 0, dp(2))
        }
        page.addView(playerTrackTitleView)
        playerTimeView = TextView(this).apply {
            text = "00:00 / 00:00"
            textSize = 13f
            setTextColor(COLOR_TEXT_SECONDARY)
        }
        page.addView(playerTimeView)
        playerSeekBar = SeekBar(this).apply {
            progressTintList = ColorStateList.valueOf(COLOR_ACCENT)
            thumbTintList = ColorStateList.valueOf(COLOR_ACCENT_LIGHT)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar, progress: Int, fromUser: Boolean) {}
                override fun onStartTrackingTouch(sb: SeekBar) {}
                override fun onStopTrackingTouch(sb: SeekBar) {
                    try {
                        mediaPlayer?.seekTo(sb.progress)
                    } catch (_: Exception) {
                    }
                    updatePlayerTimeText()
                }
            })
        }
        page.addView(playerSeekBar)
        val playerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        page.addView(playerRow)
        playerPlayButton = button(playerRow, "Play", weight = 1f) { togglePlayPause() }
        button(playerRow, "Stop", weight = 1f) { stopPlayer() }
        button(page, "Choose a music file") {
            val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                type = "audio/*"
                addCategory(Intent.CATEGORY_OPENABLE)
            }
            startActivityForResult(Intent.createChooser(intent, "Choose a music file"), REQUEST_AUDIO)
        }
        label(page, "Pressing Play also starts the live mic rhythm below when connected, so the panel moves with the music. The track is remembered in My material (audio folder) from the file picker.")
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
        label(page, "Live: the phone microphone measures loudness about every 60 ms (like the stock app) and sends it to the panel. Frames are dropped while a send is still in flight, so it cannot flood the BLE link.")
        val micRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        page.addView(micRow)
        button(micRow, "Start live mic rhythm", weight = 1f) { startMicRhythm() }
        button(micRow, "Stop", weight = 1f) { stopMicRhythm() }

        // ---- GIF animation ----
        page = gifEditor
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
        page = modelPage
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
        for (rowNames in listOf(listOf("Mon", "Tue", "Wed", "Thu"), listOf("Fri", "Sat", "Sun"))) {
            val weekdayRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            page.addView(weekdayRow)
            for (dayName in rowNames) {
                weekdayChecks.add(checkbox(weekdayRow, dayName, false))
            }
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
        page = pictureEditor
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
        page = cloudTabPage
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

        val cloudFetchRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        page.addView(cloudFetchRow)
        button(cloudFetchRow, "Fetch (page 1)", weight = 1f) {
            cloudPageNumber = 1
            fetchCloudPage(1)
        }
        button(cloudFetchRow, "Next page", weight = 1f) { fetchCloudPage(cloudPageNumber + 1) }
        label(page, "Destination for the downloaded animation")
        val cloudSlotSpinner = spinner(page, listOf("Show now") + (0..11).map { "Store in slot $it" }, 0)
        button(page, "Download selected & send to panel") {
            val item = cloudItems.getOrNull(cloudList.checkedItemPosition)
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
                    try {
                        saveToLibrary(bytes, "cloud-${item.fileId}.${item.format.ifEmpty { "gif" }}")
                        refreshLibrary()
                    } catch (_: Exception) {
                    }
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

        page = settingsPage
        section(page, "Device slots (stored pictures/animations)")
        addSlider(page, "clear_slot", "Slot to clear", 0, 11, 0)
        button(page, "Clear selected slot") {
            sendCommandUi(Protocol.deleteMaterialsCommand(listOf(sliderValue("clear_slot"))), "Slot cleared.")
        }
        button(page, "Clear ALL slots") {
            sendCommandUi(Protocol.deleteMaterialsCommand((0..11).toList()), "All slots cleared.")
        }

        // ---- my material library (in-app storage, Home page) ----
        page = homePage
        section(page, "My material (in-app library)")
        label(page, "Pictures/GIFs you pick, download from the cloud, or save from Draw are remembered here. No storage permission needed — this is the app's own folder.")
        libraryListView = ListView(this).apply {
            choiceMode = ListView.CHOICE_MODE_SINGLE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(150)
            ).apply { topMargin = dp(6) }
        }
        page.addView(libraryListView)
        val libraryRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        page.addView(libraryRow)
        button(libraryRow, "Use as picture", weight = 1f) {
            val file = libraryItems.getOrNull(libraryListView.checkedItemPosition)
            if (file == null) {
                setStatus("Pick an item in My material first.")
                return@button
            }
            Thread {
                try {
                    val bmp = BitmapFactory.decodeFile(file.absolutePath)
                        ?: throw IllegalArgumentException("that file is not a readable picture")
                    runOnUiThread {
                        sourceBitmap?.recycle()
                        sourceBitmap = bmp
                        refreshPreview()
                        showEditor(editorScrolls[3])
                        setStatus("Loaded ${file.name} — Picture editor open, press Send picture.")
                    }
                } catch (e: Exception) {
                    setStatus("Could not load ${file.name}: ${e.message}")
                }
            }.start()
        }
        button(libraryRow, "Use as GIF", weight = 1f) {
            val file = libraryItems.getOrNull(libraryListView.checkedItemPosition)
            if (file == null) {
                setStatus("Pick an item in My material first.")
                return@button
            }
            Thread {
                try {
                    require(file.extension.equals("gif", ignoreCase = true)) { "that file is not a GIF" }
                    val bytes = file.readBytes()
                    var frames = 0
                    var totalMs = 0
                    GifDecoder.decode(bytes) { _, delayMs ->
                        frames++
                        totalMs += delayMs
                    }
                    gifSourceBytes = bytes
                    gifFrameCount = frames
                    runOnUiThread {
                        if (::gifStatusText.isInitialized) {
                            gifStatusText.text = "GIF: $frames frames, loop ${"%.1f".format(totalMs / 1000.0)} s, ${bytes.size / 1024} KB."
                        }
                        showEditor(editorScrolls[1])
                    }
                    setStatus("Loaded ${file.name} ($frames frames) — GIF editor open, press Send GIF.")
                } catch (e: Exception) {
                    setStatus("Could not load ${file.name} as GIF: ${e.message}")
                }
            }.start()
        }
        button(libraryRow, "Delete", weight = 1f) {
            val file = libraryItems.getOrNull(libraryListView.checkedItemPosition)
            if (file == null) {
                setStatus("Pick an item in My material first.")
                return@button
            }
            Thread {
                val deleted = file.delete()
                refreshLibrary()
                setStatus(if (deleted) "Deleted ${file.name}." else "Could not delete ${file.name}.")
            }.start()
        }
        button(page, "Refresh library") {
            refreshLibrary()
            setStatus("My material: ${libraryItems.size} item(s).")
        }
        refreshLibrary()

        // ---- drawing ----
        page = drawEditor
        section(page, "Draw (graffiti)")
        label(page, "Draw with the color above (already balanced). Eraser sends black pixels for what you erase.")
        val sizeNow = currentScreenSize()
        drawingView = DrawingView(this, sizeNow.width, sizeNow.height)
        drawingView.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(300))
        page.addView(drawingView)
        val eraser = checkbox(page, "Eraser", false)
        eraser.setOnCheckedChangeListener { _, checked -> drawingView.erasing = checked }
        button(page, "Clear canvas") { drawingView.clearAll() }
        button(page, "Save drawing to My material") {
            val gridW = drawingView.gridWidth
            val gridH = drawingView.gridHeight
            val bmp = Bitmap.createBitmap(gridW, gridH, Bitmap.Config.ARGB_8888)
            val pixels = IntArray(gridW * gridH)
            for (x in 0 until gridW) {
                for (y in 0 until gridH) {
                    pixels[y * gridW + x] = drawingView.cells[x][y]
                }
            }
            bmp.setPixels(pixels, 0, gridW, 0, 0, gridW, gridH)
            Thread {
                try {
                    val out = ByteArrayOutputStream()
                    bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
                    saveToLibrary(out.toByteArray(), "drawing.png")
                    refreshLibrary()
                    setStatus("Drawing saved to My material (Home).")
                } catch (e: Exception) {
                    setStatus("Could not save the drawing: ${e.message}")
                } finally {
                    bmp.recycle()
                }
            }.start()
        }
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

        page = settingsPage
        val appVersion = try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: "0.1.0"
        } catch (e: Exception) {
            "0.1.0"
        }
        label(
            page,
            "\nSettings above: brightness, power, flip (upside down), freeze, eco mode " +
                "(energy saving), reset, color balancing and the device slots. " +
                "Next: schedules and widgets. " +
                "Protocol: docs/DEVICE-PROTOCOL.md of the Python library this app is ported from (GPL-3.0). " +
                "App version $appVersion."
        )

        setContentView(root)

        ensureBlePermissions()
        updateColorDependent()
    }

    override fun onDestroy() {
        playerHandler.removeCallbacksAndMessages(null)
        try {
            mediaPlayer?.release()
        } catch (_: Exception) {
        }
        mediaPlayer = null
        stopMicRhythm(message = null)
        ble.shutdown()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ helpers

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

    private fun tabPage(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(12), dp(16), dp(28))
        setBackgroundColor(COLOR_BACKGROUND)
    }

    private fun cardBackground(radiusDp: Int, fillColor: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(fillColor)
            setStroke(dp(1), COLOR_CARD_STROKE)
        }

    private fun gradientBackground(radiusDp: Int): GradientDrawable =
        GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(Color.rgb(107, 62, 255), Color.rgb(190, 60, 220)),
        ).apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
        }

    private fun setStatus(message: String) {
        runOnUiThread {
            if (::statusText.isInitialized) statusText.text = message
        }
    }

    private fun section(parent: LinearLayout, title: String) {
        val view = TextView(this).apply {
            text = title
            textSize = 18f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(COLOR_ACCENT_LIGHT)
            setPadding(0, dp(16), 0, dp(4))
        }
        parent.addView(view)
    }

    private fun label(parent: LinearLayout, text: String) {
        val view = TextView(this).apply {
            this.text = text
            textSize = 13f
            setTextColor(COLOR_TEXT_SECONDARY)
            setPadding(0, dp(4), 0, dp(2))
        }
        parent.addView(view)
    }

    private fun button(
        parent: LinearLayout, text: String, weight: Float = 0f, onClick: () -> Unit
    ): Button {
        val view = Button(this).apply {
            this.text = text
            isAllCaps = false
            textSize = 14f
            setTextColor(Color.WHITE)
            background = cardBackground(12, COLOR_CARD)
            minimumHeight = dp(46)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                if (weight > 0f) 0 else ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, weight,
            ).apply {
                topMargin = dp(6)
                if (weight > 0f) {
                    leftMargin = dp(3); rightMargin = dp(3)
                }
            }
            setOnClickListener { onClick() }
        }
        parent.addView(view)
        return view
    }

    private fun presetButton(parent: LinearLayout, text: String, onClick: () -> Unit) {
        val view = Button(this).apply {
            this.text = text
            textSize = 11f
            isAllCaps = false
            setTextColor(COLOR_ACCENT_LIGHT)
            background = cardBackground(10, COLOR_SLIDER_CARD)
            minimumWidth = 0
            setPadding(dp(4), dp(6), dp(4), dp(6))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { onClick() }
        }
        parent.addView(view)
    }

    private fun checkbox(parent: LinearLayout, text: String, initial: Boolean): CheckBox {
        val view = CheckBox(this).apply {
            this.text = text
            textSize = 14f
            setTextColor(Color.rgb(226, 232, 255))
            buttonTintList = ColorStateList.valueOf(COLOR_ACCENT)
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
            background = cardBackground(10, COLOR_SLIDER_CARD)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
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
            background = cardBackground(12, COLOR_SLIDER_CARD)
            setPadding(dp(12), dp(5), dp(12), dp(3))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
        }
        val header = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val nameView = TextView(this).apply {
            text = labelText
            textSize = 14f
            setTextColor(Color.rgb(226, 232, 255))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val valueView = TextView(this).apply {
            textSize = 14f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(COLOR_ACCENT_LIGHT)
        }
        fun valueText(v: Int) = if (percent) "$v%" else "$v"
        valueView.text = valueText(initial)
        header.addView(nameView)
        header.addView(valueView)

        val seek = SeekBar(this).apply {
            progressTintList = ColorStateList.valueOf(COLOR_ACCENT)
            thumbTintList = ColorStateList.valueOf(COLOR_ACCENT_LIGHT)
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
        if (::panelPreviewView.isInitialized) panelPreviewView.setBitmap(corrected)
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

    /** Returns true when all BLE permissions are already granted; otherwise requests them. */
    private fun ensureBlePermissions(): Boolean {
        val needed: Array<String> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        } else {
            return true
        }
        val missing = needed.filter {
            checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), REQUEST_BLE_PERMISSIONS)
            return false
        }
        return true
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_BLE_PERMISSIONS) {
            val denied = grantResults.any { it != PackageManager.PERMISSION_GRANTED }
            setStatus(
                if (denied) "Permission denied — scanning will find nothing without it. Enable Nearby devices in Settings > Apps > iDotMatrix Studio > Permissions, then tap Scan."
                else "Permissions granted. Now tap Scan."
            )
        } else if (requestCode == REQUEST_MIC) {
            val denied = grantResults.any { it != PackageManager.PERMISSION_GRANTED }
            setStatus(
                if (denied) "Microphone permission denied — live rhythm needs it."
                else "Microphone granted. Now tap Start live phone mic rhythm."
            )
        }
    }

    @Deprecated("Deprecated in API 30, kept because the app has no AndroidX dependency")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val uri: Uri = data?.data ?: return
        if (requestCode == REQUEST_AUDIO) {
            loadAudio(uri)
            return
        }
        if (requestCode == REQUEST_GIF) {
            loadGif(uri)
            return
        }
        if (requestCode != REQUEST_IMAGE) return
        setStatus("Loading picture…")
        Thread {
            try {
                try {
                    copyUriToLibrary(uri, displayNameFor(uri))
                    refreshLibrary()
                } catch (_: Exception) {
                }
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
                try {
                    saveToLibrary(bytes, displayNameFor(uri))
                    refreshLibrary()
                } catch (_: Exception) {
                }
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

    private fun startMicRhythm() {
        if (micRunning) {
            setStatus("Phone mic rhythm is already running.")
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_MIC)
            setStatus("Allow microphone access, then tap Start again.")
            return
        }
        val sampleRate = 44100
        val minBuffer = AudioRecord.getMinBufferSize(
            sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuffer <= 0) {
            setStatus("Microphone recording is not supported on this device.")
            return
        }
        val record = try {
            AudioRecord(
                MediaRecorder.AudioSource.MIC, sampleRate,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, minBuffer * 2,
            )
        } catch (e: Exception) {
            setStatus("Microphone could not be opened: ${e.message}")
            return
        }
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            setStatus("Microphone could not be initialised on this device.")
            return
        }
        micRecord = record
        micRunning = true
        record.startRecording()
        setStatus("Phone mic rhythm running — make some noise!")
        Thread {
            try {
                val buffer = ShortArray(sampleRate / 16) // about 62 ms of audio per chunk
                var level = 1
                while (micRunning) {
                    val readCount = record.read(buffer, 0, buffer.size)
                    if (readCount <= 0) continue
                    var sumSquares = 0.0
                    for (i in 0 until readCount) {
                        val sample = buffer[i].toDouble() / 32768.0
                        sumSquares += sample * sample
                    }
                    val rms = sqrt(sumSquares / readCount)
                    val target = (1 + (rms * 22).toInt()).coerceIn(1, 7)
                    level = if (target > level) target else maxOf(1, level - 1)
                    val sendLevel = level
                    if (micSendBusy.compareAndSet(false, true)) {
                        ble.io {
                            try {
                                if (ble.isConnected && micRunning) {
                                    ble.sendCommand(Protocol.imageRhythmCommand(sendLevel))
                                }
                            } finally {
                                micSendBusy.set(false)
                            }
                        }
                    }
                }
            } catch (_: Exception) {
                // recording stopped concurrently (Stop button / onDestroy) — loop just ends
            }
        }.start()
    }

    private fun stopMicRhythm(message: String? = "Phone mic rhythm stopped.") {
        micRunning = false
        val record = micRecord
        micRecord = null
        if (record != null) {
            try {
                record.stop()
            } catch (_: Exception) {
            }
            try {
                record.release()
            } catch (_: Exception) {
            }
        }
        if (message != null) setStatus(message)
    }

    // --- in-app library ("My material") ---
    // App-private storage (getExternalFilesDir with internal fallback): no storage
    // permission is needed on modern Android, and the system file/photo pickers
    // above additionally only ever show files the user explicitly picks.

    private fun libraryDir(): File {
        val dir = getExternalFilesDir("library") ?: File(filesDir, "library")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    private fun sanitizeFileName(name: String): String {
        val clean = name.replace(Regex("[^A-Za-z0-9._-]"), "_").trim('_', '.', '-')
        return clean.ifEmpty { "media" }
    }

    private fun saveToLibrary(bytes: ByteArray, suggestedName: String, folder: File = libraryDir()): File {
        if (!folder.exists()) folder.mkdirs()
        val file = File(folder, "${System.currentTimeMillis()}-${sanitizeFileName(suggestedName)}")
        file.writeBytes(bytes)
        return file
    }

    private fun copyUriToLibrary(uri: Uri, suggestedName: String, folder: File = libraryDir()): File? {
        if (!folder.exists()) folder.mkdirs()
        val file = File(folder, "${System.currentTimeMillis()}-${sanitizeFileName(suggestedName)}")
        val input = contentResolver.openInputStream(uri) ?: return null
        var total = 0L
        input.use { inp ->
            FileOutputStream(file).use { out ->
                val buffer = ByteArray(8192)
                while (true) {
                    val read = inp.read(buffer)
                    if (read < 0) break
                    total += read
                    if (total > 100L * 1024 * 1024) {
                        file.delete()
                        return null
                    }
                    out.write(buffer, 0, read)
                }
            }
        }
        return file
    }

    private fun displayNameFor(uri: Uri): String {
        try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val name = cursor.getString(0)
                    if (!name.isNullOrBlank()) return name
                }
            }
        } catch (_: Exception) {
        }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "media"
    }

    private fun libraryFiles(): List<File> {
        val extensions = setOf("png", "jpg", "jpeg", "gif", "webp", "bmp")
        return libraryDir().listFiles()
            ?.filter { it.isFile && it.extension.lowercase() in extensions }
            ?.sortedByDescending { it.lastModified() }
            ?: emptyList()
    }

    private fun refreshLibrary() {
        val files = libraryFiles()
        libraryItems = files
        if (!::libraryListView.isInitialized) return
        runOnUiThread {
            libraryListView.adapter = ArrayAdapter(
                this, android.R.layout.simple_list_item_single_choice,
                files.map { "${it.name} · ${it.length() / 1024} KB" },
            )
        }
    }

    // --- music player (Rhythm tab) ---

    private fun loadAudio(uri: Uri) {
        setStatus("Loading music file…")
        Thread {
            try {
                val name = displayNameFor(uri)
                val file = copyUriToLibrary(uri, name, File(libraryDir(), "audio"))
                    ?: throw IllegalArgumentException("the music file could not be read")
                var title = name
                var artist = ""
                var durationMs = 0L
                val retriever = MediaMetadataRetriever()
                try {
                    retriever.setDataSource(file.absolutePath)
                    title = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE) ?: name
                    artist = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST) ?: ""
                    durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                        ?.toLongOrNull() ?: 0L
                } catch (_: Exception) {
                } finally {
                    retriever.release()
                }
                runOnUiThread { setupMediaPlayer(file, title, artist, durationMs) }
            } catch (e: Exception) {
                setStatus("Could not load that music file: ${e.message}")
            }
        }.start()
    }

    private fun setupMediaPlayer(file: File, title: String, artist: String, durationMs: Long) {
        try {
            mediaPlayer?.release()
            val player = MediaPlayer()
            player.setDataSource(file.absolutePath)
            player.prepare()
            player.setOnCompletionListener {
                playerPlayButton?.text = "Play"
                playerSeekBar?.progress = playerSeekBar?.max ?: 0
                updatePlayerTimeText()
            }
            mediaPlayer = player
            val actualDuration = if (durationMs > 0) durationMs else player.duration.toLong()
            playerTrackTitleView?.text = if (artist.isNotEmpty()) "$title — $artist" else title
            playerSeekBar?.max = actualDuration.toInt().coerceAtLeast(0)
            playerSeekBar?.progress = 0
            playerPlayButton?.text = "Play"
            updatePlayerTimeText()
            schedulePlayerProgress()
            setStatus("Music loaded: $title. Press Play to play it on this phone.")
        } catch (e: Exception) {
            setStatus("Could not play that file: ${e.message}")
        }
    }

    private fun togglePlayPause() {
        val player = mediaPlayer
        if (player == null) {
            setStatus("Choose a music file first.")
            return
        }
        try {
            if (player.isPlaying) {
                player.pause()
                playerPlayButton?.text = "Play"
            } else {
                player.start()
                playerPlayButton?.text = "Pause"
                schedulePlayerProgress()
                if (ble.isConnected) {
                    startMicRhythm()
                } else {
                    setStatus("Playing. Connect the panel, then start the live mic rhythm to sync it.")
                }
            }
        } catch (e: Exception) {
            setStatus("Playback failed: ${e.message}")
        }
    }

    private fun stopPlayer() {
        try {
            mediaPlayer?.pause()
            mediaPlayer?.seekTo(0)
        } catch (_: Exception) {
        }
        playerPlayButton?.text = "Play"
        playerSeekBar?.progress = 0
        updatePlayerTimeText()
        setStatus("Playback stopped. (The live mic rhythm keeps running if started.)")
    }

    private fun schedulePlayerProgress() {
        playerProgressRunnable?.let { playerHandler.removeCallbacks(it) }
        val runnable = object : Runnable {
            override fun run() {
                val player = mediaPlayer ?: return
                try {
                    playerSeekBar?.progress = player.currentPosition
                    updatePlayerTimeText()
                    playerHandler.postDelayed(this, if (player.isPlaying) 250 else 800)
                } catch (_: Exception) {
                    // player released concurrently (track change / destroy)
                }
            }
        }
        playerProgressRunnable = runnable
        playerHandler.post(runnable)
    }

    private fun updatePlayerTimeText() {
        val player = mediaPlayer ?: return
        try {
            playerTimeView?.text = "${formatTime(player.currentPosition)} / ${formatTime(player.duration)}"
        } catch (_: Exception) {
        }
    }

    private fun formatTime(ms: Int): String {
        val totalSeconds = (ms.coerceAtLeast(0)) / 1000
        return "%d:%02d".format(totalSeconds / 60, totalSeconds % 60)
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
        private const val REQUEST_MIC = 44
        private const val REQUEST_AUDIO = 45

        // Stock app palette (from its screenshots): near-black navy background,
        // indigo cards, violet accent with a purple-to-magenta gradient for selected states.
        private val COLOR_BACKGROUND = Color.rgb(8, 8, 22)
        private val COLOR_NAV_BACKGROUND = Color.rgb(10, 10, 26)
        private val COLOR_CARD = Color.rgb(24, 24, 52)
        private val COLOR_CARD_STROKE = Color.rgb(52, 52, 110)
        private val COLOR_ACCENT = Color.rgb(124, 92, 255)
        private val COLOR_ACCENT_LIGHT = Color.rgb(183, 156, 255)
        private val COLOR_SLIDER_CARD = Color.rgb(18, 18, 40)
        private val COLOR_TEXT_SECONDARY = Color.rgb(168, 168, 196)
    }
}
