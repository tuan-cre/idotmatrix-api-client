package com.tuancr.idotmatrix

import android.Manifest
import android.app.Activity
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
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
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.provider.Settings
import android.content.ContentUris
import android.text.TextUtils
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

private data class LibraryEntry(val file: File, val kind: String)

private data class ActionItem(
    val label: String,
    val danger: Boolean = false,
    val action: () -> Unit,
)

private class MusicHolder(val title: TextView, val sub: TextView)

private class LibraryHolder(
    val imageView: ImageView,
    val nameView: TextView,
    val metaView: TextView,
    val fallbackIcon: PixelIconView,
)

/**
 * Light sky-blue glass UI.
 *
 * Shell: clean header (back / title / connection pill), always-visible status
 * strip with upload progress + Cancel, lazily built screens in a frame, and a
 * floating glass bottom navigation bar. Screens are built once on first open and then
 * only shown/hidden, so tab switches never rebuild anything. All heavy work
 * (decode/convert/network/file IO) runs on background executors; BLE work runs
 * on [BleClient]'s single IO thread. The protocol/conversion logic itself is
 * unchanged from the previous UI.
 */
class MainActivity : Activity() {

    private lateinit var ble: DisplayClient
    private lateinit var prefs: SharedPreferences

    private val mainHandler = Handler(Looper.getMainLooper())
    private val bgExecutor = Executors.newFixedThreadPool(2) { r -> Thread(r, "ui-bg") }

    // ---- shell views ----
    private lateinit var overlayRoot: FrameLayout
    private lateinit var contentFrame: FrameLayout
    private lateinit var hotbar: LinearLayout
    private var backButtonView: View? = null
    private var headerTitleView: TextView? = null
    private var pillDotView: View? = null
    private var pillTextView: TextView? = null
    private var updateBanner: LinearLayout? = null
    private var updateBannerText: TextView? = null
    private var updateStatusView: TextView? = null
    private var updateCheckButton: PixelButton? = null
    private var pendingUpdateInfo: AppUpdate.Info? = null
    private var updateChecking = false
    private var updateDownloading = false
    private var pendingInstallApk: File? = null
    private var awaitingInstallPermission = false
    private var updateAutoChecked = false
    private var progressContainer: LinearLayout? = null
    private var progressLabelView: TextView? = null
    private var progressView: PixelProgressView? = null

    private val hotbarSlots = mutableListOf<View>()
    private val hotbarLabels = mutableListOf<TextView>()
    private val hotbarIcons = mutableListOf<PixelIconView>()

    // ---- navigation ----
    private var currentTab = 0
    private val screenStack = mutableListOf<String>()
    private val screensBuilt = mutableMapOf<String, View>()

    // ---- connection state ----
    private var scanning = false
    private var connectedName: String? = null
    private var pendingScan = false
    private var pendingMicStart = false
    private var homeDemoButton: PixelButton? = null
    private var settingsDemoToggle: PixelToggleRow? = null

    // ---- diagnostics ----
    private val logEntries = mutableListOf<String>()

    // ---- shared media state ----
    private var sourceBitmap: Bitmap? = null
    private var sourceName: String? = null
    private var previewBitmap: Bitmap? = null
    private var gifBytes: ByteArray? = null
    private var gifSourceName: String? = null
    private var gifFrameCount = 0
    private var gifFirstFrame: Bitmap? = null
    private var gifPreviewBitmap: Bitmap? = null

    private val chosenRgb = intArrayOf(255, 255, 255)
    private var flipped = false
    private var lastCountdownMinutes = 0
    private var lastCountdownSeconds = 0
    private var powerOn = false

    // ---- home view refs ----
    private var homePreview: PanelPreviewView? = null
    private var homeDeviceName: TextView? = null
    private var homeDeviceSub: TextView? = null
    private var homeScanButton: PixelButton? = null
    private var homeHeroScanButton: PixelButton? = null
    private var homeReconnectButton: PixelButton? = null
    private var homePanelSelector: PixelSelectorField? = null
    private var homeDeviceList: ListView? = null
    private var homeEmptyText: TextView? = null
    private var deviceObjects: List<DisplayDevice> = emptyList()
    private var deviceAdapter: DeviceAdapter? = null
    private var lastConnectAddress: String? = null
    private var lastConnectMs = 0L

    // ---- settings view refs ----
    private val settingsValues = mutableMapOf<String, TextView>()
    private var settingsPanelSelector: PixelSelectorField? = null
    private var settingsRememberedText: TextView? = null
    private var settingsDiagnosticsText: TextView? = null
    private var settingsCloudCacheText: TextView? = null
    private var ecoGroupView: View? = null
    private var ecoToggleRow: PixelToggleRow? = null

    // ---- color correction (settings) ----
    private val ccRows = mutableMapOf<String, PixelSliderRow>()
    private var colorWhiteSwatch: View? = null
    private val colorChannelSwatches = mutableMapOf<String, View>()
    private var colorValuesLabel: TextView? = null

    // ---- library (Model) ----
    private var libraryGrid: GridView? = null
    private var libraryCountText: TextView? = null
    private var libraryEmptyText: TextView? = null
    private val libraryChips = mutableListOf<PixelChip>()
    private var libraryFilter = "ALL"
    private var libraryItems: List<File> = emptyList()
    private var libraryShown: List<LibraryEntry> = emptyList()
    private var libraryAdapter: LibraryAdapter? = null
    private val thumbCache = object : LruCache<String, Bitmap>(32 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = (value.byteCount / 1024).coerceAtLeast(1)
    }

    // ---- cloud ----
    private var cloudGridView: GridView? = null
    private var cloudPageLabel: TextView? = null
    private val cloudChips = mutableListOf<PixelChip>()
    private var cloudItems: List<CloudGallery.Item> = emptyList()
    private var cloudPageNumber = 1
    private var cloudTotalPages = 1
    private var cloudCategoryPos = 0
    private var cloudFetching = false
    private var cloudAutoTried = false
    private var cloudAdapter: CloudAdapter? = null
    private var cloudThumbGeneration = 0
    private val cloudListCache = java.util.concurrent.ConcurrentHashMap<String, CloudGallery.Page>()
    private var cloudPrefetchStarted = false
    private var cloudViewerIndex = -1
    private var cloudViewerImage: ImageView? = null
    private var cloudViewerPlayRunnable: Runnable? = null
    private val cloudViewerFrameCache = object : LruCache<Long, MutableList<Pair<Bitmap, Int>>>(8 * 1024) {
        override fun sizeOf(key: Long, value: MutableList<Pair<Bitmap, Int>>): Int =
            (value.sumOf { it.first.byteCount } / 1024).coerceAtLeast(1)
    }
    private val cloudPrefetchExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "cloud-prefetch") }
    private val cloudThumbCache = object : LruCache<Long, Bitmap>(48 * 1024) {
        override fun sizeOf(key: Long, value: Bitmap): Int = (value.byteCount / 1024).coerceAtLeast(1)
    }
    private val cloudRawCache = object : LruCache<Long, ByteArray>(4 * 1024 * 1024) {
        override fun sizeOf(key: Long, value: ByteArray): Int = (value.size / 1024).coerceAtLeast(1)
    }
    private val cloudPreviewExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "cloud-preview") }

    // ---- rhythm / player / mic ----
    private var rhythmPreview: PanelPreviewView? = null
    private var playerTitleView: TextView? = null
    private var musicCountLabel: TextView? = null
    private var musicEmptyText: TextView? = null
    private var musicListView: ListView? = null
    private var musicAdapter: MusicAdapter? = null
    private var deviceTracks: List<DeviceTrack> = emptyList()
    private var currentTrackIndex = -1
    private var musicAccessChecked = false
    private var playerSubView: TextView? = null
    private var playerTimeView: TextView? = null
    private var playerElapsedView: TextView? = null
    private var playerSeek: PixelSliderView? = null
    private var playerPlayIcon: PixelIconView? = null
    private var mediaPlayer: MediaPlayer? = null
    private val playerHandler = Handler(Looper.getMainLooper())
    private var playerProgressRunnable: Runnable? = null
    private var musicRepeat = false
    private var musicShuffle = false
    private val rhythmSpectrums = mutableListOf<RhythmSpectrumView>()
    private var rhythmPhase = 0f
    private var rhythmTickRunnable: Runnable? = null
    private var rhythmMicLevel = 3
    private var micToggleRow: PixelToggleRow? = null
    private val micLevelBlocks = mutableListOf<View>()
    private var micSceneRow: PixelSliderRow? = null
    private var micSensRow: PixelSliderRow? = null
    private var rhythmLevelRow: PixelSliderRow? = null
    private var micRecord: AudioRecord? = null
    @Volatile private var micRunning = false
    private val micSendBusy = AtomicBoolean(false)

    // ---- picture editor ----
    private var picPreview: PanelPreviewView? = null
    private var picInfoText: TextView? = null
    private val picFitChips = mutableListOf<PixelChip>()
    private var picFitPos = 0
    private var picPixelToggle: PixelToggleRow? = null
    private var picPngToggle: PixelToggleRow? = null
    private var picDestSelector: PixelSelectorField? = null
    private var picDestPos = 0

    // ---- gif editor ----
    private var gifPreview: PanelPreviewView? = null
    private var gifInfoText: TextView? = null
    private val gifFitChips = mutableListOf<PixelChip>()
    private var gifFitPos = 0
    private var gifPixelToggle: PixelToggleRow? = null
    private var gifDestSelector: PixelSelectorField? = null
    private var gifDestPos = 0

    // ---- text editor ----
    private var textInputView: android.widget.EditText? = null
    private var textModeSelector: PixelSelectorField? = null
    private var textColorSelector: PixelSelectorField? = null
    private var textSpeedRow: PixelSliderRow? = null
    private var textLargeToggle: PixelToggleRow? = null
    private var textModePos = 1
    private var textColorPos = 0

    // ---- graffiti ----
    private var drawingHost: LinearLayout? = null
    private var drawingView: DrawingView? = null
    private var eraserToggle: PixelToggleRow? = null
    private var liveDrawToggle: PixelToggleRow? = null
    private val paletteSwatches = mutableListOf<Pair<View, IntArray>>()

    // ---- clock & timers ----
    private var clockStyleSelector: PixelSelectorField? = null
    private var clockStylePos = 0
    private var clockDateToggle: PixelToggleRow? = null
    private var clock24Toggle: PixelToggleRow? = null
    private var cdMinRow: PixelSliderRow? = null
    private var cdSecRow: PixelSliderRow? = null
    private var score1Row: PixelSliderRow? = null
    private var score2Row: PixelSliderRow? = null

    // ---- color & effects tools ----
    private val colorRows = mutableMapOf<String, PixelSliderRow>()
    private var colorRawSwatch: View? = null
    private var colorBalancedSwatch: View? = null
    private var colorBalancedLabel: TextView? = null
    private var effectStyleSelector: PixelSelectorField? = null
    private var effectStylePos = 0

    // ---- alarms ----
    private var alarmSourceLabel: TextView? = null
    private var alarmSlotSelector: PixelSelectorField? = null
    private var alarmSlotPos = 0
    private var alarmHourRow: PixelSliderRow? = null
    private var alarmMinRow: PixelSliderRow? = null
    private val alarmWeekdayChips = mutableListOf<PixelChip>()
    private val alarmWeekdays = mutableSetOf<Int>()
    private var alarmRingSelector: PixelSelectorField? = null
    private var alarmRingPos = 0
    private var alarmBuzzerToggle: PixelToggleRow? = null

    // ---- slots ----
    private var slotsGrid: GridView? = null
    private var slotSelected = 0
    // Slot assignments (slot index 0..11) so the slots grid can show each
    // slot's item thumbnail. Values: "c:<fileId>" for cloud items, or a
    // library file name for library items. Persisted in prefs — the panel has
    // no command to read its slots back, so the app must remember them itself.
    private val slotItems = HashMap<Int, String>()
    // Resolved slot thumbnails, keyed by entry string (small — at most a dozen).
    private val slotThumbCache = HashMap<String, Bitmap>()

    private val bleListener = object : DisplayClient.Listener {
        override fun onStatus(message: String) {
            when {
                message.startsWith("Scanning") -> {
                    scanning = true
                    refreshConnectionUi()
                }
                message.startsWith("Scan finished") || message.startsWith("No display found") ||
                    message.contains("Scan failed") || message.contains("Scan could not") ||
                    message.contains("Scan registration") || message.contains("BLE scanning is not") -> {
                    scanning = false
                    refreshConnectionUi()
                }
                message.startsWith("Connecting to") -> refreshConnectionUi(connecting = true)
            }
            setStatus(message)
        }

        override fun onDevicesFound(devices: List<DisplayDevice>) {
            deviceObjects = devices
            deviceAdapter?.notifyDataSetChanged()
            homeEmptyText?.visibility = if (devices.isEmpty()) View.VISIBLE else View.GONE
            if (devices.isNotEmpty()) {
                setStatus("Found ${devices.size} display(s) — tap yours to connect.")
            }
        }

        override fun onConnected(device: DisplayDevice) {
            val name = ble.deviceNameOf(device)
            connectedName = name
            if (!ble.isDemo) {
                prefs.edit()
                    .putString("last_device_address", device.address)
                    .putString("last_device_name", name)
                    .apply()
            }
            refreshConnectionUi()
            setStatus("Connected to $name${if (ble.isDemo) " (demo)" else ""}. Reading device info…")
            ble.io {
                val info = ble.requestDeviceInfo()
                runOnUiThread {
                    if (info != null) {
                        val sizeText = info.screenSize?.toString() ?: "type ${info.screenType}"
                        settingsValues["firmware"]?.text = info.firmwareVersion
                        settingsValues["panel"]?.text = sizeText
                        settingsValues["status"]?.text =
                            if (info.passwordProtected) "Connected (password protected)" else "Connected"
                        homeDeviceSub?.text = "$sizeText · firmware ${info.firmwareVersion}"
                        if (panelSizeIndex() == 0 && info.screenSize != null) {
                            val label = "Auto — ${info.screenSize}"
                            homePanelSelector?.setValue(label)
                            settingsPanelSelector?.setValue("Auto — ${info.screenSize}")
                        }
                        setStatus("Connected: $sizeText, firmware ${info.firmwareVersion}")
                    } else {
                        settingsValues["status"]?.text = "Connected (no info reply)"
                        homeDeviceSub?.text = "Connected · no device info reply"
                        setStatus("Connected, but the device info did not answer — pick the panel size manually.")
                    }
                    refreshConnectionUi()
                    schedulePreviewRefresh()
                }
            }
        }

        override fun onDisconnected(reason: String) {
            connectedName = null
            scanning = false
            settingsValues["status"]?.text = "Not connected"
            homeDeviceSub?.text = "Not connected — scan and tap your display."
            refreshConnectionUi()
            setStatus(reason)
        }
    }

    // ------------------------------------------------------------------ setup

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        prefs = getSharedPreferences("idotmatrix", MODE_PRIVATE)
        PixelTheme.setDark(prefs.getBoolean("dark_theme", false))
        applySystemUiTheme()
        loadSlotItems()
        // The panel cannot be queried for its power state; default to on (the
        // panels boot showing content) and remember what the app last set.
        powerOn = prefs.getBoolean("power_on", true)
        // Populate the library list at startup so slot thumbnails resolve even
        // when the user opens the Slots screen before ever visiting the Model tab.
        refreshLibrary()
        val demoExtra = if (intent?.hasExtra("demo") == true) intent?.getBooleanExtra("demo", false) == true else null
        if (demoExtra == true) prefs.edit().putBoolean("demo_mode", true).apply()
        if (demoExtra == false) prefs.edit().putBoolean("demo_mode", false).apply()
        val startInDemo = demoExtra ?: prefs.getBoolean("demo_mode", false)
        if (!startInDemo) clearRememberedDemo()
        ble = createDisplayClient(startInDemo)
        ble.listener = bleListener

        val shell = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = StoneBackgroundDrawable(PixelTheme.dp(this@MainActivity, 18).toFloat())
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
            // edge-to-edge on modern Android: keep content below the status bar
            // and above the navigation/gesture bar.
            val topInset = resources.getIdentifier("status_bar_height", "dimen", "android")
                .let { if (it > 0) resources.getDimensionPixelSize(it) else 0 }
            val bottomInset = resources.getIdentifier("navigation_bar_height", "dimen", "android")
                .let { if (it > 0) resources.getDimensionPixelSize(it) else 0 }
            setPadding(0, topInset, 0, bottomInset)
        }

        // header: back | large title | connection pill
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val p = PixelTheme.dp(this@MainActivity, 12)
            setPadding(p, PixelTheme.dp(this@MainActivity, 4), p, PixelTheme.dp(this@MainActivity, 2))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        backButtonView = pixelIconButton(this, "back", "Back") { goBack() }.apply {
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                PixelTheme.dp(this@MainActivity, 40), PixelTheme.dp(this@MainActivity, 40)
            ).apply { rightMargin = PixelTheme.dp(this@MainActivity, 4) }
        }
        header.addView(backButtonView)
        headerTitleView = pixelText(this, "iDotMatrix Studio", 20f, PixelTheme.TEXT, bold = true).apply {
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        header.addView(headerTitleView)
        val pill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = pixelBevelStateList(PixelTheme.PANEL)
            val pp = PixelTheme.dp(this@MainActivity, 10)
            setPadding(pp, PixelTheme.dp(this@MainActivity, 6), pp, PixelTheme.dp(this@MainActivity, 6))
            isClickable = true
            contentDescription = "Connection status — tap to open connection"
            setOnClickListener { showTab(0) }
        }
        pillDotView = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                PixelTheme.dp(this@MainActivity, 8), PixelTheme.dp(this@MainActivity, 8)
            ).apply { rightMargin = PixelTheme.dp(this@MainActivity, 5) }
        }
        pill.addView(pillDotView)
        pillTextView = pixelText(this, "OFFLINE", 11f, PixelTheme.TEXT_MUTED, bold = true)
        pill.addView(pillTextView)
        header.addView(pill)
        shell.addView(header)
        shell.addView(buildUpdateBanner())

        // Persistent status strip dropped; errors surface as short toasts,
        // everything stays in the diagnostics log (Settings -> Diagnostics).

        // upload progress strip (hidden unless a task runs)
        progressContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = PixelBevelDrawable(PixelTheme.PANEL)
            val p = PixelTheme.dp(this@MainActivity, 10)
            setPadding(p, PixelTheme.dp(this@MainActivity, 6), p, PixelTheme.dp(this@MainActivity, 6))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = PixelTheme.dp(this@MainActivity, 6); leftMargin = PixelTheme.dp(this@MainActivity, 12); rightMargin = PixelTheme.dp(this@MainActivity, 12) }
            visibility = View.GONE
        }
        progressLabelView = pixelText(this, "", 12f, PixelTheme.ACCENT, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        progressContainer?.addView(progressLabelView)
        progressView = PixelProgressView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                PixelTheme.dp(this@MainActivity, 110), PixelTheme.dp(this@MainActivity, 16)
            ).apply { leftMargin = PixelTheme.dp(this@MainActivity, 8); rightMargin = PixelTheme.dp(this@MainActivity, 8) }
        }
        progressContainer?.addView(progressView)
        val cancelButton = pixelButton(this, "Cancel", fill = PixelTheme.RED_DARK_FILL, snow = false, slim = true) {
            ble.cancelUpload()
            setStatus("Cancelling upload…")
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        cancelButton.tag = "progress-cancel"
        progressContainer?.addView(cancelButton)
        shell.addView(progressContainer)

        // content
        contentFrame = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        shell.addView(contentFrame)

        // floating glass bottom navigation
        hotbar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = PixelBevelDrawable(PixelTheme.PANEL)
            val p = PixelTheme.dp(this@MainActivity, 6)
            setPadding(p, PixelTheme.dp(this@MainActivity, 4), p, PixelTheme.dp(this@MainActivity, 4))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                leftMargin = PixelTheme.dp(this@MainActivity, 12)
                rightMargin = PixelTheme.dp(this@MainActivity, 12)
                bottomMargin = PixelTheme.dp(this@MainActivity, 4)
                topMargin = PixelTheme.dp(this@MainActivity, 2)
            }
        }
        for ((index, def) in TAB_DEFS.withIndex()) {
            val slot = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                    leftMargin = PixelTheme.dp(this@MainActivity, 1)
                    rightMargin = PixelTheme.dp(this@MainActivity, 1)
                }
                setPadding(
                    PixelTheme.dp(this@MainActivity, 1), PixelTheme.dp(this@MainActivity, 3),
                    PixelTheme.dp(this@MainActivity, 1), PixelTheme.dp(this@MainActivity, 2),
                )
                isClickable = true
                isFocusable = true
                contentDescription = def.second
                background = hotbarSlotStateList()
                setOnClickListener { showTab(index) }
            }
            val iconHolder = FrameLayout(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, PixelTheme.dp(this@MainActivity, 22)
                )
            }
            val iconView = PixelIconView(this).apply {
                icon = def.third
                tint = PixelTheme.TEXT_MUTED
                layoutParams = FrameLayout.LayoutParams(
                    PixelTheme.dp(this@MainActivity, 18), PixelTheme.dp(this@MainActivity, 18), Gravity.CENTER
                )
            }
            iconHolder.addView(iconView)
            slot.addView(iconHolder)
            val shortLabel = HOTBAR_LABELS.getOrElse(index) { def.second }
            val label = pixelText(this, shortLabel, 9.5f, PixelTheme.TEXT_MUTED, bold = true).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, PixelTheme.dp(this@MainActivity, 1), 0, 0)
                includeFontPadding = false
                gravity = Gravity.CENTER_HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            slot.addView(label)
            hotbarSlots.add(slot)
            hotbarLabels.add(label)
            hotbarIcons.add(iconView)
            hotbar.addView(slot)
        }
        shell.addView(hotbar)

        overlayRoot = FrameLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        val root = FrameLayout(this).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
            addView(shell)
            addView(overlayRoot)
        }
        setContentView(root)

        val startTab = prefs.getInt("last_tab", 0).coerceIn(0, TAB_DEFS.size - 1)
        showTab(startTab)
        refreshConnectionUi()
        mainHandler.postDelayed({
            if (!updateAutoChecked) {
                updateAutoChecked = true
                checkForAppUpdate(silent = true)
            }
        }, 1500)

        // Demo mode connects itself; a real display auto-reconnects only if enabled.
        if (ble.isDemo) {
            mainHandler.postDelayed({
                if (ble.isDemo && !ble.isConnected && !scanning) {
                    lastConnectAddress = null
                    connectDevice(DemoDisplay.DEVICE)
                }
            }, 350)
        } else if (prefs.getBoolean("auto_reconnect", false)) {
            val addr = prefs.getString("last_device_address", null)
            if (!addr.isNullOrBlank()) {
                mainHandler.postDelayed({ tryReconnect(addr) }, 700)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.hasExtra("demo")) {
            setDemoMode(intent.getBooleanExtra("demo", false))
        }
    }

    private fun createDisplayClient(demo: Boolean): DisplayClient =
        if (demo) DemoDisplay() else BleClient(this)

    /** Older builds saved the demo device as the remembered display; drop that placeholder. */
    private fun clearRememberedDemo() {
        if (prefs.getString("last_device_address", null) == DemoDisplay.ADDRESS) {
            prefs.edit().remove("last_device_address").remove("last_device_name").apply()
        }
    }

    /** Name and address shown as "remembered display" (the demo device while in demo mode). */
    private fun rememberedDevice(): Pair<String?, String?> =
        if (ble.isDemo) DemoDisplay.NAME to DemoDisplay.ADDRESS
        else prefs.getString("last_device_name", null) to prefs.getString("last_device_address", null)

    /** Switches between the real BLE display and the simulated demo display. */
    /**
     * Switches between the real BLE client and the simulated demo display.
     * [persist] writes the choice as the default for future launches — only the
     * Setup toggle does that; the Home "try demo" button is session-only so the
     * demo never silently becomes permanent.
     */
    private fun setDemoMode(enabled: Boolean, persist: Boolean = true) {
        if (ble.isDemo == enabled) {
            refreshConnectionUi()
            return
        }
        if (persist) prefs.edit().putBoolean("demo_mode", enabled).apply()
        val previous = ble
        previous.listener = null
        try {
            previous.cancelUpload()
            previous.stopScan()
            previous.disconnect()
            previous.shutdown()
        } catch (_: Exception) {
        }
        scanning = false
        connectedName = null
        deviceObjects = emptyList()
        deviceAdapter?.notifyDataSetChanged()
        homeEmptyText?.visibility = View.VISIBLE
        lastConnectAddress = null
        lastConnectMs = 0L
        if (!enabled) clearRememberedDemo()
        ble = createDisplayClient(enabled)
        ble.listener = bleListener
        settingsDemoToggle?.checked = enabled
        homeDeviceSub?.text = if (enabled) {
            "Demo display — no Bluetooth hardware needed."
        } else {
            "Not connected — scan and tap your display."
        }
        refreshConnectionUi()
        if (enabled) {
            setStatus("Demo display mode on — no Bluetooth display needed.")
            mainHandler.postDelayed({
                if (ble.isDemo && !ble.isConnected) {
                    lastConnectAddress = null
                    connectDevice(DemoDisplay.DEVICE)
                }
            }, 150)
        } else {
            setStatus("Demo display mode off — scan for a real display.")
        }
    }

    override fun onDestroy() {
        playerHandler.removeCallbacksAndMessages(null)
        rhythmTickRunnable?.let { playerHandler.removeCallbacks(it) }
        try {
            mediaPlayer?.release()
        } catch (_: Exception) {
        }
        mediaPlayer = null
        stopMicRhythm(message = null)
        bgExecutor.shutdownNow()
        cloudPreviewExecutor.shutdownNow()
        cloudPrefetchExecutor.shutdownNow()
        ble.shutdown()
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        if (awaitingInstallPermission) {
            awaitingInstallPermission = false
            if (Build.VERSION.SDK_INT < 26 || packageManager.canRequestPackageInstalls()) {
                pendingInstallApk?.takeIf { it.exists() }?.let { launchUpdateInstaller(it) }
            } else {
                setStatus("Install permission was not granted.")
            }
        }
    }

    override fun onBackPressed() {
        if (overlayRoot.childCount > 0) {
            dismissOverlay()
            return
        }
        if (!goBack()) {
            super.onBackPressed()
        }
    }

    private fun goBack(): Boolean {
        if (screenStack.size > 1) {
            screenStack.removeAt(screenStack.lastIndex)
            displayCurrent()
            return true
        }
        if (currentTab != 0) {
            showTab(0)
            return true
        }
        return false
    }

    // ------------------------------------------------------------------ navigation

    private fun tabScreenId(index: Int): String = "tab_$index"

    private fun showTab(index: Int) {
        currentTab = index
        screenStack.clear()
        screenStack.add(tabScreenId(index))
        prefs.edit().putInt("last_tab", index).apply()
        hotbar.visibility = View.VISIBLE
        displayCurrent()
    }

    private fun openScreen(id: String) {
        if (screenStack.lastOrNull() == id) return
        screenStack.add(id)
        hotbar.visibility = View.GONE
        displayCurrent()
    }

    private fun displayCurrent() {
        val id = screenStack.lastOrNull() ?: tabScreenId(0)
        val view = ensureScreen(id)
        screensBuilt.values.forEach { it.visibility = if (it === view) View.VISIBLE else View.GONE }
        headerTitleView?.text = screenTitle(id)
        backButtonView?.visibility = if (screenStack.size > 1) View.VISIBLE else View.GONE
        hotbar.visibility = if (screenStack.size > 1) View.GONE else View.VISIBLE
        updateHotbar()
        onScreenShown(id)
    }

    private fun ensureScreen(id: String): View {
        screensBuilt[id]?.let { return it }
        val view = buildScreen(id)
        view.layoutParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        )
        view.visibility = View.GONE
        contentFrame.addView(view)
        screensBuilt[id] = view
        return view
    }

    /** Light status/nav icons on the dark theme, dark icons on the light theme. */
    private fun applySystemUiTheme() {
        val flags = if (PixelTheme.isDark) 0 else
            View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        window.decorView.systemUiVisibility = flags
    }

    /** Applies a theme change live by rebuilding every cached screen in place. */
    private fun applyTheme(dark: Boolean) {
        PixelTheme.setDark(dark)
        prefs.edit().putBoolean("dark_theme", dark).apply()
        applySystemUiTheme()
        headerTitleView?.setTextColor(PixelTheme.TEXT)
        hotbar?.background = PixelBevelDrawable(PixelTheme.PANEL)
        updateHotbar()
        progressContainer?.background = PixelBevelDrawable(PixelTheme.PANEL)
        progressLabelView?.setTextColor(PixelTheme.ACCENT)
        screensBuilt.values.forEach { contentFrame.removeView(it) }
        screensBuilt.clear()
        displayCurrent()
        refreshConnectionUi()
    }

    private fun updateHotbar() {
        hotbarSlots.forEachIndexed { i, slot ->
            val selected = i == currentTab && screenStack.size == 1
            slot.isSelected = selected
            hotbarLabels.getOrNull(i)?.setTextColor(if (selected) PixelTheme.ACCENT else PixelTheme.TEXT_MUTED)
            hotbarIcons.getOrNull(i)?.tint = if (selected) PixelTheme.ACCENT else PixelTheme.TEXT_MUTED
        }
    }

    private fun onScreenShown(id: String) {
        when (id) {
            SCREEN_CLOUD -> if (!cloudAutoTried && cloudItems.isEmpty() && !cloudFetching) {
                cloudAutoTried = true
                fetchCloudPage(1)
            }
            "tab_3" -> ensureMusicAccess()
            SCREEN_MODEL -> refreshLibrary()
            SCREEN_GRAFFITI -> ensureDrawingSize()
            SCREEN_ALARMS -> alarmSourceLabel?.text = alarmSourceText()
            SCREEN_SETTINGS -> {
                settingsValues["panel"]?.text = currentScreenSize().toString()
                settingsDiagnosticsText?.text = recentLogText()
            }
            SCREEN_HOME -> refreshConnectionUi()
        }
    }

    private fun screenTitle(id: String): String = when (id) {
        "tab_0" -> "iDotMatrix Studio"
        "tab_1" -> "My Material"
        "tab_2" -> "Cloud Gallery"
        "tab_3" -> "Rhythm"
        "tab_4" -> "Settings"
        SCREEN_PICTURE -> "Picture"
        SCREEN_GIF -> "Animation"
        SCREEN_TEXT -> "Text"
        SCREEN_GRAFFITI -> "Graffiti"
        SCREEN_TOOLS -> "Clock & Timers"
        SCREEN_COLOR_TOOLS -> "Color & Effects"
        SCREEN_ALARMS -> "Alarms"
        SCREEN_SLOTS -> "Device Slots"
        else -> "iDotMatrix Studio"
    }

    // ------------------------------------------------------------------ status & progress

    private fun setStatus(message: String, forceKind: Int = KIND_AUTO) {
        runOnUiThread {
            val time = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
            synchronized(logEntries) {
                logEntries.add("[$time] $message")
                while (logEntries.size > 120) logEntries.removeAt(0)
            }
            val kind = if (forceKind != KIND_AUTO) forceKind else classify(message)
            if (kind == KIND_ERROR) {
                Toast.makeText(this@MainActivity, message, Toast.LENGTH_SHORT).show()
            }
            settingsDiagnosticsText?.text = recentLogText()
        }
    }

    private fun classify(message: String): Int {
        val m = message.lowercase(Locale.ROOT)
        return when {
            m.contains("fail") || m.contains("error") || m.contains("denied") ||
                m.contains("not connected") || m.contains("no acknowledgement") ||
                m.contains("rejected") || m.contains("timed out") || m.contains("could not") ||
                m.contains("not found") || m.contains("no display") || m.contains("cancelled") ||
                m.contains("is off") -> KIND_ERROR
            m.contains("connecting") || m.contains("scanning") || m.contains("loading") ||
                m.contains("fetching") || m.contains("downloading") || m.contains("sending") ||
                m.contains("reading") -> KIND_PROGRESS
            m.contains("sent") || m.contains("connected") || m.contains("loaded") ||
                m.contains("saved") || m.contains("granted") || m.contains("started") ||
                m.contains("found") || m.contains("deleted") -> KIND_SUCCESS
            else -> KIND_INFO
        }
    }

    private fun recentLogText(): String = synchronized(logEntries) {
        if (logEntries.isEmpty()) "(no messages yet)" else logEntries.takeLast(10).joinToString("\n")
    }

    private var progressLabelBase = ""

    private fun beginProgress(label: String, cancellable: Boolean = true) {
        runOnUiThread {
            progressLabelBase = label
            progressContainer?.visibility = View.VISIBLE
            progressLabelView?.text = label
            progressView?.fraction = -1f
            progressContainer?.findViewWithTag<View>("progress-cancel")?.visibility =
                if (cancellable) View.VISIBLE else View.GONE
        }
    }

    private fun updateProgress(done: Int, total: Int) {
        runOnUiThread {
            val fraction = if (total <= 0) 0f else done.toFloat() / total.toFloat()
            progressView?.fraction = fraction
            progressLabelView?.text = "$progressLabelBase — $done/$total chunks"
            listOfNotNull(homePreview, rhythmPreview, picPreview, gifPreview).forEach { it.setProgress(fraction) }
        }
    }

    private fun endProgress() {
        runOnUiThread {
            progressContainer?.visibility = View.GONE
            progressView?.fraction = -1f
            listOfNotNull(homePreview, rhythmPreview, picPreview, gifPreview).forEach { it.setProgress(-1f) }
        }
    }

    // ------------------------------------------------------------------ dialogs

    // ------------------------------------------------------------------ app update

    private fun buildUpdateBanner(): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = pixelBevelStateList(PixelTheme.PANEL, snow = false, snowSeed = nextSnowSeed())
            val p = PixelTheme.dp(this@MainActivity, 10)
            setPadding(p, PixelTheme.dp(this@MainActivity, 6), p, PixelTheme.dp(this@MainActivity, 6))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                leftMargin = PixelTheme.dp(this@MainActivity, 12)
                rightMargin = PixelTheme.dp(this@MainActivity, 12)
                topMargin = PixelTheme.dp(this@MainActivity, 6)
            }
            visibility = View.GONE
            isClickable = true
            contentDescription = "App update available"
            setOnClickListener { pendingUpdateInfo?.let { promptUpdate(it) } }
        }
        row.addView(PixelIconView(this).apply {
            icon = "download"
            tint = PixelTheme.ACCENT
            layoutParams = LinearLayout.LayoutParams(
                PixelTheme.dp(this@MainActivity, 18), PixelTheme.dp(this@MainActivity, 18)
            ).apply { rightMargin = PixelTheme.dp(this@MainActivity, 8) }
        })
        updateBannerText = pixelText(this, "Update available", 12.5f, PixelTheme.TEXT, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        row.addView(updateBannerText)
        val action = PixelButton(this).apply {
            text = "Update"
            contentDescription = "Update the app"
            setSlim()
            setStyle(PixelTheme.GREEN_DARK)
            minHeight = PixelTheme.dp(this@MainActivity, 34)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener { pendingUpdateInfo?.let { promptUpdate(it) } }
        }
        row.addView(action)
        updateBanner = row
        return row
    }

    private fun installedVersionCode(): Long = try {
        val info = packageManager.getPackageInfo(packageName, 0)
        if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else @Suppress("DEPRECATION") info.versionCode.toLong()
    } catch (_: Exception) {
        0L
    }

    private fun installedVersionName(): String = try {
        packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
    } catch (_: Exception) {
        "?"
    }

    private fun checkForAppUpdate(silent: Boolean) {
        if (updateChecking) return
        updateChecking = true
        if (!silent) updateStatusView?.text = "Checking for updates…"
        bg {
            val result = runCatching {
                AppUpdate.check(installedVersionCode(), installedVersionName())
            }
            runOnUiThread {
                updateChecking = false
                val version = installedVersionName()
                result.onSuccess { info ->
                    pendingUpdateInfo = info
                    if (info != null) {
                        updateBanner?.visibility = View.VISIBLE
                        updateBannerText?.text = "Version ${info.versionName} available"
                        updateStatusView?.text = "Update ${info.versionName} available"
                    } else {
                        updateBanner?.visibility = View.GONE
                        updateStatusView?.text = "Up to date · $version"
                    }
                }.onFailure { e ->
                    if (!silent) updateStatusView?.text = "Could not check for updates: ${e.message}"
                }
            }
        }
    }

    private fun promptUpdate(info: AppUpdate.Info) {
        val panel = dialogPanel("Update to ${info.versionName}")
        val notes = info.notes?.trim()
        panel.addView(pixelBody(
            this,
            if (!notes.isNullOrEmpty()) notes else "Download the latest app and install it over this version.",
            12.5f, PixelTheme.TEXT_MUTED,
        ).apply { setPadding(0, PixelTheme.dp(this@MainActivity, 4), 0, PixelTheme.dp(this@MainActivity, 2)) })
        val row = horizontalRow(this, 8)
        panel.addView(row)
        stackedButton(row, this, "Later", fill = PixelTheme.BTN_SECONDARY, snow = false, weight = 1f) { dismissOverlay() }
        stackedButton(row, this, "Download", fill = PixelTheme.GREEN_DARK, weight = 1f) {
            dismissOverlay()
            downloadAndInstallUpdate(info)
        }
        showOverlay(panel)
    }

    private fun downloadAndInstallUpdate(info: AppUpdate.Info) {
        if (updateDownloading) return
        updateDownloading = true
        val dest = File(File(cacheDir, "updates"), "idotmatrix-${info.versionName}.apk")
        beginProgress("Downloading update ${info.versionName}…", cancellable = false)
        bg {
            try {
                val sha = AppUpdate.download(info.apkUrl, dest) { pct ->
                    if (pct >= 0) runOnUiThread { updateProgress(pct, 100) }
                }
                val expected = info.sha256
                if (!expected.isNullOrBlank() && !sha.equals(expected, ignoreCase = true)) {
                    dest.delete()
                    runOnUiThread {
                        endProgress()
                        updateDownloading = false
                        setStatus("Update checksum mismatch — download discarded.")
                    }
                    return@bg
                }
                if (!updateApkMatchesInstalledSignature(dest)) {
                    dest.delete()
                    runOnUiThread {
                        endProgress()
                        updateDownloading = false
                        setStatus("Update rejected: signed with a different key. Install it manually from the release page.")
                    }
                    return@bg
                }
                runOnUiThread {
                    endProgress()
                    updateDownloading = false
                    pendingInstallApk = dest
                    launchUpdateInstaller(dest)
                }
            } catch (e: Exception) {
                runOnUiThread {
                    endProgress()
                    updateDownloading = false
                    setStatus("Update download failed: ${e.message}")
                }
            }
        }
    }

    private fun updateApkMatchesInstalledSignature(apk: File): Boolean {
        return try {
            val flags = if (Build.VERSION.SDK_INT >= 28) {
                PackageManager.GET_SIGNING_CERTIFICATES
            } else {
                @Suppress("DEPRECATION") PackageManager.GET_SIGNATURES
            }
            val archive = packageManager.getPackageArchiveInfo(apk.absolutePath, flags) ?: return false
            val installed = packageManager.getPackageInfo(packageName, flags)
            val archiveSigners = if (Build.VERSION.SDK_INT >= 28) {
                archive.signingInfo?.apkContentsSigners
            } else {
                @Suppress("DEPRECATION") archive.signatures
            }
            val installedSigners = if (Build.VERSION.SDK_INT >= 28) {
                installed.signingInfo?.apkContentsSigners
            } else {
                @Suppress("DEPRECATION") installed.signatures
            }
            val a = archiveSigners?.firstOrNull()?.toByteArray() ?: return false
            val b = installedSigners?.firstOrNull()?.toByteArray() ?: return false
            val md = java.security.MessageDigest.getInstance("SHA-256")
            md.digest(a).contentEquals(md.digest(b))
        } catch (_: Exception) {
            false
        }
    }

    private fun launchUpdateInstaller(apk: File) {
        if (Build.VERSION.SDK_INT >= 26 && !packageManager.canRequestPackageInstalls()) {
            awaitingInstallPermission = true
            try {
                startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:$packageName"),
                    )
                )
                setStatus("Allow installs from this app, then return to continue the update.")
            } catch (_: Exception) {
                setStatus("Allow 'Install unknown apps' for this app in Settings, then update again.")
            }
            return
        }
        try {
            val uri = Uri.parse("content://$packageName.updates/${apk.name}")
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
            setStatus("Confirm the install in the system dialog.")
        } catch (e: Exception) {
            setStatus("Could not open the installer: ${e.message}")
        }
    }

    private fun dismissOverlay() {
        stopCloudViewerAnimation()
        overlayRoot.removeAllViews()
    }

    private fun showOverlay(panel: View) {
        dismissOverlay()
        val dim = FrameLayout(this).apply {
            setBackgroundColor(Color.argb(120, 22, 44, 82))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
            isClickable = true
            setOnClickListener { dismissOverlay() }
        }
        val holder = FrameLayout(this).apply {
            val p = PixelTheme.dp(this@MainActivity, 18)
            setPadding(p, p, p, p)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        panel.isClickable = true
        panel.layoutParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER
        )
        holder.addView(panel)
        dim.addView(holder)
        overlayRoot.addView(dim)
    }

    private fun dialogPanel(title: String, subtitle: String? = null): LinearLayout {
        val panel = tooltipPanel(this)
        panel.addView(pixelText(this, title, 17f, PixelTheme.GOLD, bold = true))
        if (!subtitle.isNullOrBlank()) {
            panel.addView(pixelBody(this, subtitle, 13f, PixelTheme.TEXT_MUTED).apply {
                setPadding(0, PixelTheme.dp(this@MainActivity, 6), 0, PixelTheme.dp(this@MainActivity, 2))
            })
        }
        return panel
    }

    private fun showChoiceDialog(
        title: String,
        options: List<String>,
        current: Int,
        onPick: (Int) -> Unit,
    ) {
        val panel = dialogPanel(title)
        options.forEachIndexed { index, option ->
            panel.addView(dialogEntry(this, option, selected = index == current) {
                dismissOverlay()
                onPick(index)
            })
        }
        panel.addView(dialogEntry(this, "Cancel") { dismissOverlay() })
        showOverlay(panel)
    }

    private fun showConfirmDialog(
        title: String,
        message: String,
        confirmText: String,
        danger: Boolean = true,
        onConfirm: () -> Unit,
    ) {
        val panel = dialogPanel(title, message)
        val row = horizontalRow(this, 10)
        panel.addView(row)
        stackedButton(row, this, "Cancel", fill = PixelTheme.BTN_SECONDARY, snow = false, weight = 1f) {
            dismissOverlay()
        }
        stackedButton(row, this, confirmText, fill = if (danger) PixelTheme.RED_DARK_FILL else PixelTheme.GREEN_DARK, snow = false, weight = 1f) {
            dismissOverlay()
            onConfirm()
        }
        showOverlay(panel)
    }

    private fun showActionSheet(title: String, subtitle: String?, items: List<ActionItem>) {
        val panel = dialogPanel(title, subtitle)
        for (item in items) {
            panel.addView(dialogEntry(this, item.label, danger = item.danger) {
                dismissOverlay()
                item.action()
            })
        }
        panel.addView(dialogEntry(this, "Cancel") { dismissOverlay() })
        showOverlay(panel)
    }

    private fun showMessageDialog(title: String, message: String) {
        val panel = dialogPanel(title, message)
        stackedButton(panel, this, "OK", fill = PixelTheme.GREEN_DARK, weight = 1f) { dismissOverlay() }
        showOverlay(panel)
    }

    // ------------------------------------------------------------------ prefs & sizes

    private fun panelSizeIndex(): Int = prefs.getInt("panel_size", 1)

    private fun panelSizeLabel(index: Int): String = PANEL_SIZE_OPTIONS[index.coerceIn(0, PANEL_SIZE_OPTIONS.lastIndex)]

    private fun currentScreenSize(): Protocol.ScreenSize {
        return when (panelSizeIndex()) {
            0 -> ble.discoveredScreenSize ?: Protocol.ScreenSize.SIZE_32x32
            2 -> Protocol.ScreenSize.SIZE_64x64
            3 -> Protocol.ScreenSize.SIZE_16x16
            4 -> Protocol.ScreenSize.SIZE_24x48
            else -> Protocol.ScreenSize.SIZE_32x32
        }
    }

    private fun getCorrection(): ColorCorrection {
        fun v(key: String) = ccRows[key]?.value ?: prefs.getInt("cc_$key", 100)
        return ColorCorrection.fromPercents(v("red"), v("green"), v("blue"), v("saturation"), v("contrast"))
    }

    private fun saveCorrectionPrefs() {
        val editor = prefs.edit()
        for (key in listOf("red", "green", "blue", "saturation", "contrast")) {
            ccRows[key]?.let { editor.putInt("cc_$key", it.value) }
        }
        editor.apply()
    }

    private fun correctedChosenColor(): IntArray {
        val c = getCorrection()
        return c.applyToRgb(chosenRgb[0], chosenRgb[1], chosenRgb[2])
    }

    private fun refreshConnectionUi(connecting: Boolean = false) {
        runOnUiThread {
            val connected = ble.isConnected
            val demo = ble.isDemo
            val dotColor = when {
                connected && demo -> PixelTheme.ACCENT
                connected -> PixelTheme.SUCCESS
                scanning -> PixelTheme.ACCENT
                connecting -> PixelTheme.AQUA
                else -> PixelTheme.RED
            }
            pillDotView?.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(dotColor)
            }
            pillTextView?.text = when {
                connected && demo -> "DEMO"
                connected -> "CONNECTED"
                scanning && demo -> "DEMO SCAN"
                scanning -> "SCANNING"
                connecting && demo -> "DEMO…"
                connecting -> "CONNECTING"
                else -> "OFFLINE"
            }
            pillTextView?.setTextColor(
                when {
                    connected && demo -> PixelTheme.ACCENT
                    connected -> PixelTheme.SUCCESS
                    scanning -> PixelTheme.ACCENT
                    connecting -> PixelTheme.AQUA
                    else -> PixelTheme.RED
                }
            )
            listOfNotNull(homePreview, rhythmPreview, picPreview, gifPreview).forEach { it.setConnected(connected) }
            val scanLabel = if (scanning) "Stop scan" else "Scan for displays"
            homeScanButton?.text = scanLabel
            homeHeroScanButton?.text = scanLabel
            homeHeroScanButton?.visibility = if (connected) View.GONE else View.VISIBLE
            homeDemoButton?.text = if (demo) "Leave demo mode" else "Try demo display (this session)"
            homeDemoButton?.setStyle(if (demo) PixelTheme.BTN_SECONDARY else PixelTheme.AQUA_DARK, snow = false)
            settingsDemoToggle?.checked = demo
            val (lastName, lastAddr) = rememberedDevice()
            homeReconnectButton?.visibility =
                if (!connected && !lastAddr.isNullOrBlank()) View.VISIBLE else View.GONE
            homeReconnectButton?.text = "Reconnect ${lastName ?: lastAddr ?: ""}"
            settingsRememberedText?.text = when {
                lastName != null -> "$lastName\n$lastAddr"
                !lastAddr.isNullOrBlank() -> lastAddr
                else -> "None saved yet — connect once and it is remembered."
            }
            if (connected && connectedName != null) {
                homeDeviceName?.text = connectedName
            } else if (!connected) {
                homeDeviceName?.text = "Not connected"
            }
            settingsValues["name"]?.text = connectedName ?: "Not connected"
            settingsValues["status"]?.text = if (connected) "Connected" else "Not connected"
        }
    }

    private fun connectDevice(device: DisplayDevice) {
        val now = System.currentTimeMillis()
        if (device.address == lastConnectAddress && now - lastConnectMs < 3000) return
        lastConnectAddress = device.address
        lastConnectMs = now
        setStatus("Connecting to ${ble.deviceNameOf(device)}…")
        refreshConnectionUi(connecting = true)
        ble.connect(device)
    }

    private fun tryReconnect(address: String) {
        if (ble.isDemo) {
            setStatus("Reconnecting to ${ble.deviceNameOf(DemoDisplay.DEVICE)}…")
            refreshConnectionUi(connecting = true)
            ble.connect(DemoDisplay.DEVICE)
            return
        }
        if (!ble.isBluetoothAvailable) {
            setStatus("Bluetooth LE is not available on this device.")
            return
        }
        if (!ble.isBluetoothEnabled) {
            setStatus("Bluetooth is off — turn it on, then reconnect.")
            return
        }
        if (!ensureBlePermissions()) return
        val name = prefs.getString("last_device_name", null)
        val device = DisplayDevice(address, name)
        setStatus("Reconnecting to ${ble.deviceNameOf(device)}…")
        refreshConnectionUi(connecting = true)
        ble.connect(device)
    }

    // ------------------------------------------------------------------ background helpers

    private fun bg(task: () -> Unit) {
        bgExecutor.execute {
            try {
                task()
            } catch (e: Exception) {
                setStatus("Error: ${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    private fun requireConnected(): Boolean {
        if (!ble.isConnected) {
            setStatus("Not connected — scan and connect first.")
            return false
        }
        return true
    }

    private fun sendCommandUi(data: ByteArray, successMessage: String) {
        if (!requireConnected()) return
        ble.io {
            try {
                val ok = ble.sendCommand(data)
                setStatus(if (ok) successMessage else "$successMessage (display did not ack — it may still have applied it)")
            } catch (e: Exception) {
                setStatus("Send failed: ${e.message}")
            }
        }
    }

    private val previewRefreshRunnable = Runnable { refreshPicturePreviewNow() }

    /** Re-applies the current color balancing to the graffiti canvas. */
    private fun applyDrawingBalance() {
        val correction = getCorrection()
        drawingView?.setBalance { raw ->
            val c = correction.applyToRgb(Color.red(raw), Color.green(raw), Color.blue(raw))
            Color.rgb(c[0], c[1], c[2])
        }
    }

    /** The last content delivered to the panel; re-sent when the color balancing changes. */
    private var resendLast: (() -> Unit)? = null

    private val autoResendRunnable = Runnable {
        val action = resendLast ?: return@Runnable
        if (ble.isConnected) {
            setStatus("Applying the new color balancing…")
            action()
        }
    }

    /** Live draw: send the canvas after each finished stroke (when enabled + connected). */
    private fun maybeAutoSendDrawing() {
        if (!(liveDrawToggle?.checked ?: true) || !ble.isConnected) return
        sendDrawing(auto = true)
    }

    private fun scheduleAutoResend() {
        mainHandler.removeCallbacks(autoResendRunnable)
        mainHandler.postDelayed(autoResendRunnable, 450)
    }

    /** Fired when a color-balance slider is released: converts the loaded
     *  picture/GIF with the new balance in the background, so the auto re-send
     *  450 ms later finds it in the cache (or shares the conversion via the
     *  in-flight key if it is still running). */
    private fun prewarmForBalanceChange() {
        try {
            val sz = currentScreenSize()
            val correction = getCorrection()
            val gif = gifBytes
            if (gif != null) {
                val mode = fitMode(gifFitPos)
                val nearest = gifPixelToggle?.checked ?: true
                val name = gifSourceName
                bg {
                    try {
                        convertGifCached(gif, name, sz.width, sz.height, mode, nearest, correction)
                    } catch (_: Exception) {
                    }
                }
                return
            }
            val name = sourceName
            if (name != null && name.indexOf('/') < 0) {
                val mode = fitMode(picFitPos)
                val nearest = picPixelToggle?.checked ?: false
                val asPng = picPngToggle?.checked ?: false
                val file = File(libraryDir(), name)
                if (file.isFile) {
                    bg {
                        try {
                            convertPictureCached(file, sz.width, sz.height, mode, nearest, correction, asPng)
                        } catch (_: Exception) {
                        }
                    }
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun schedulePreviewRefresh() {
        mainHandler.removeCallbacks(previewRefreshRunnable)
        mainHandler.postDelayed(previewRefreshRunnable, 80)
    }

    private fun refreshPicturePreviewNow() {
        val src = sourceBitmap ?: return
        val size = currentScreenSize()
        val correction = getCorrection()
        val mode = fitMode(picFitPos)
        val nearest = picPixelToggle?.checked ?: false
        bg {
            try {
                val corrected = ImageConverter.correctedBitmap(src, size.width, size.height, mode, nearest, correction)
                runOnUiThread {
                    previewBitmap?.recycle()
                    previewBitmap = corrected
                    picPreview?.setBitmap(corrected)
                    homePreview?.setBitmap(corrected)
                    rhythmPreview?.setBitmap(corrected)
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun fitMode(pos: Int): ImageConverter.ResizeMode = when (pos) {
        1 -> ImageConverter.ResizeMode.FILL
        2 -> ImageConverter.ResizeMode.STRETCH
        else -> ImageConverter.ResizeMode.FIT
    }

    private fun destinationIndex(pos: Int): Int =
        if (pos <= 0) Protocol.INDEX_SHOW_NOW else pos - 1

    // ------------------------------------------------------------------ screen builders

    private fun buildScreen(id: String): View = when (id) {
        "tab_0" -> buildHome()
        "tab_1" -> buildModel()
        "tab_2" -> buildCloud()
        "tab_3" -> buildRhythm()
        "tab_4" -> buildSettings()
        SCREEN_PICTURE -> buildPictureEditor()
        SCREEN_GIF -> buildGifEditor()
        SCREEN_TEXT -> buildTextEditor()
        SCREEN_GRAFFITI -> buildGraffitiEditor()
        SCREEN_TOOLS -> buildTools()
        SCREEN_COLOR_TOOLS -> buildColorTools()
        SCREEN_ALARMS -> buildAlarms()
        SCREEN_SLOTS -> buildSlots()
        else -> buildHome()
    }

    /** Scrollable page: returns the ScrollView root and its content column. */
    private fun scrollPage(): Pair<ScrollView, LinearLayout> {
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val p = PixelTheme.dp(this@MainActivity, 12)
            setPadding(p, PixelTheme.dp(this@MainActivity, 4), p, PixelTheme.dp(this@MainActivity, 18))
        }
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
            addView(page)
        }
        return scroll to page
    }

    /** Editor layout: scrollable page + sticky footer with the primary action. */
    private fun editorScreen(
        footerText: String,
        onFooter: () -> Unit,
    ): Triple<View, LinearLayout, PixelButton> {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val p = PixelTheme.dp(this@MainActivity, 12)
            setPadding(p, PixelTheme.dp(this@MainActivity, 4), p, PixelTheme.dp(this@MainActivity, 14))
        }
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
            addView(page)
        }
        root.addView(scroll)

        val footerBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = PixelBevelDrawable(PixelTheme.PANEL)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                leftMargin = PixelTheme.dp(this@MainActivity, 12)
                rightMargin = PixelTheme.dp(this@MainActivity, 12)
                bottomMargin = PixelTheme.dp(this@MainActivity, 8)
                topMargin = PixelTheme.dp(this@MainActivity, 6)
            }
        }
        val footerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            val p = PixelTheme.dp(this@MainActivity, 6)
            setPadding(p, p, p, p)
        }
        val footerButton = pixelButton(this, footerText, fill = PixelTheme.GREEN_DARK) { onFooter() }.apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        footerRow.addView(footerButton)
        footerBox.addView(footerRow)
        root.addView(footerBox)
        return Triple(root, page, footerButton)
    }

    private fun settingValueRow(parent: LinearLayout, key: String, label: String, initial: String): TextView {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = PixelTheme.dp(this@MainActivity, 4) }
        }
        val nameView = pixelText(this, label, 12.5f, PixelTheme.TEXT_MUTED).apply {
            layoutParams = LinearLayout.LayoutParams(PixelTheme.dp(this@MainActivity, 110), ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        val valueView = pixelText(this, initial, 13f, PixelTheme.TEXT, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            maxLines = 2
        }
        row.addView(nameView)
        row.addView(valueView)
        parent.addView(row)
        settingsValues[key] = valueView
        return valueView
    }

    private fun refreshChips(chips: List<PixelChip>, selectedIndex: Int) {
        chips.forEachIndexed { i, chip -> chip.setChipSelected(i == selectedIndex) }
    }

    private fun fitChipsRow(parent: LinearLayout, chips: MutableList<PixelChip>, isGif: Boolean) {
        val row = horizontalRow(this, 6)
        parent.addView(row)
        val labels = listOf("Fit", "Fill", "Stretch")
        for ((index, label) in labels.withIndex()) {
            val chip = PixelChip(this, label) {
                if (isGif) {
                    gifFitPos = index
                    refreshChips(gifFitChips, gifFitPos)
                    refreshGifPreview()
                } else {
                    picFitPos = index
                    refreshChips(picFitChips, picFitPos)
                    schedulePreviewRefresh()
                }
            }
            chips.add(chip)
            row.addView(chip)
        }
        refreshChips(chips, if (isGif) gifFitPos else picFitPos)
    }

    private fun quickTile(row: LinearLayout, icon: String, label: String, onClick: () -> Unit) {
        val tile = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = pixelBevelStateList(PixelTheme.PANEL_DARK, snow = false, snowSeed = nextSnowSeed())
            val hp = PixelTheme.dp(this@MainActivity, 6)
            val vp = PixelTheme.dp(this@MainActivity, 9)
            setPadding(hp, vp, hp, vp)
            minimumHeight = PixelTheme.dp(this@MainActivity, 74)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                leftMargin = PixelTheme.dp(this@MainActivity, 3)
                rightMargin = PixelTheme.dp(this@MainActivity, 3)
            }
            isClickable = true
            isFocusable = true
            contentDescription = label
            setOnClickListener { onClick() }
        }
        val iconView = PixelIconView(this).apply {
            this.icon = icon
            layoutParams = LinearLayout.LayoutParams(
                PixelTheme.dp(this@MainActivity, 22), PixelTheme.dp(this@MainActivity, 22)
            )
        }
        tile.addView(iconView)
        tile.addView(pixelText(this, label, 11.5f, PixelTheme.TEXT, bold = true).apply {
            gravity = Gravity.CENTER
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setLineSpacing(0f, 1.0f)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = PixelTheme.dp(this@MainActivity, 3) }
        })
        row.addView(tile)
    }

    // ---- Home ----

    private fun buildHome(): View {
        val (scroll, page) = scrollPage()

        // compact hero: square panel preview + device summary + power in one row
        val hero = pixelCard(this, snow = true)
        page.addView(hero)
        val heroRow = horizontalRow(this, 0)
        hero.addView(heroRow)
        homePreview = PanelPreviewView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                PixelTheme.dp(this@MainActivity, 96), PixelTheme.dp(this@MainActivity, 96)
            )
        }
        heroRow.addView(homePreview)
        val info = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                leftMargin = PixelTheme.dp(this@MainActivity, 10)
            }
        }
        heroRow.addView(info)
        info.addView(pixelText(this, "Your display", 11f, PixelTheme.ACCENT, bold = true))
        homeDeviceName = pixelText(this, "Not connected", 13f, PixelTheme.TEXT, bold = true).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setLineSpacing(0f, 1.0f)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = PixelTheme.dp(this@MainActivity, 2) }
        }
        info.addView(homeDeviceName)
        homeDeviceSub = pixelText(this, "Not connected — scan and tap your display.", 11f, PixelTheme.TEXT_MUTED).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setLineSpacing(0f, 1.0f)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        info.addView(homeDeviceSub)
        val powerRow = PixelToggleRow(this, "Power", powerOn) { on ->
            powerOn = on
            prefs.edit().putBoolean("power_on", on).apply()
            sendCommandUi(Protocol.screenOnOffCommand(on), if (on) "Screen on." else "Screen off.")
        }
        info.addView(powerRow)
        homeHeroScanButton = stackedButton(hero, this, "Scan for displays", fill = PixelTheme.GREEN_DARK) {
            toggleScan()
        }.apply {
            visibility = if (ble.isConnected) View.GONE else View.VISIBLE
        }

        // quick actions grid (first thing below the compact hero)
        page.addView(sectionHeader(this, "Quick actions"))
        val gridCard = pixelCard(this)
        page.addView(gridCard)
        val tiles: List<List<Triple<String, String, () -> Unit>>> = listOf(
            listOf(
                Triple("pencil", "Graffiti") { openScreen(SCREEN_GRAFFITI) },
                Triple("play", "Animation") { openScreen(SCREEN_GIF) },
                Triple("text", "Text") { openScreen(SCREEN_TEXT) },
            ),
            listOf(
                Triple("picture", "Picture") { openScreen(SCREEN_PICTURE) },
                Triple("clock", "Timers") { openScreen(SCREEN_TOOLS) },
                Triple("bell", "Alarms") { openScreen(SCREEN_ALARMS) },
            ),
            listOf(
                Triple("palette", "Color & FX") { openScreen(SCREEN_COLOR_TOOLS) },
                Triple("box", "Slots") { openScreen(SCREEN_SLOTS) },
                Triple("cloud", "Cloud") { showTab(2) },
            ),
        )
        for ((rowIndex, rowTiles) in tiles.withIndex()) {
            val row = horizontalRow(this, if (rowIndex == 0) 0 else 5)
            gridCard.addView(row)
            for ((icon, label, action) in rowTiles) {
                quickTile(row, icon, label, action)
            }
        }

        // screen brightness
        page.addView(sectionHeader(this, "Screen"))
        val screenCard = pixelCard(this)
        page.addView(screenCard)
        val brightnessRow = PixelSliderRow(
            this, "Brightness", 5, 100, prefs.getInt("brightness", 80), percent = true,
            onChanged = { v -> prefs.edit().putInt("brightness", v).apply() },
            onStop = { v -> sendCommandUi(Protocol.brightnessCommand(v), "Brightness $v% sent.") },
        )
        screenCard.addView(brightnessRow)

        // connection card
        page.addView(sectionHeader(this, "Connection"))
        val connCard = pixelCard(this)
        page.addView(connCard)
        homeScanButton = stackedButton(connCard, this, "Scan for displays", fill = PixelTheme.GREEN_DARK) {
            toggleScan()
        }
        homeReconnectButton = stackedButton(connCard, this, "Reconnect", fill = PixelTheme.BTN_SECONDARY, snow = false) {
            val addr = rememberedDevice().second
            if (addr.isNullOrBlank()) setStatus("No remembered display yet — scan and connect once.") else tryReconnect(addr)
        }
        homeDemoButton = stackedButton(connCard, this, "Try demo display (this session)", fill = PixelTheme.BTN_SECONDARY, snow = false) {
            setDemoMode(!ble.isDemo, persist = false)
        }
        val well = recessedWell(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = PixelTheme.dp(this@MainActivity, 8) }
        }
        connCard.addView(well)
        homeEmptyText = pixelText(this, "No displays yet — tap Scan.", 13f, PixelTheme.TEXT_DIM).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        well.addView(homeEmptyText)
        deviceAdapter = DeviceAdapter()
        homeDeviceList = ListView(this).apply {
            adapter = deviceAdapter
            divider = null
            dividerHeight = 0
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, PixelTheme.dp(this@MainActivity, 108)
            )
            setOnItemClickListener { _, _, position, _ ->
                deviceObjects.getOrNull(position)?.let { connectDevice(it) }
            }
        }
        well.addView(homeDeviceList)
        homePanelSelector = PixelSelectorField(this, "Panel size", panelSizeLabel(panelSizeIndex())) {
            showChoiceDialog("Panel size", PANEL_SIZE_OPTIONS, panelSizeIndex()) { picked ->
                prefs.edit().putInt("panel_size", picked).apply()
                homePanelSelector?.setValue(panelSizeLabel(picked))
                settingsPanelSelector?.setValue(panelSizeLabel(picked))
                settingsValues["panel"]?.text = currentScreenSize().toString()
                schedulePreviewRefresh()
                setStatus("Panel size: ${panelSizeLabel(picked)}.")
            }
        }
        connCard.addView(homePanelSelector)
        if (deviceObjects.isNotEmpty()) homeEmptyText?.visibility = View.GONE
        return scroll
    }

    private fun toggleScan() {
        if (scanning) {
            ble.stopScan()
            scanning = false
            refreshConnectionUi()
            setStatus("Scan stopped.")
            return
        }
        when {
            ble.isDemo -> {
                pendingScan = false
                ble.startScan()
            }
            !ble.isBluetoothAvailable -> setStatus("Bluetooth LE is not available on this device.")
            !ble.isBluetoothEnabled -> setStatus("Bluetooth is off — turn it on, then scan again.")
            else -> {
                pendingScan = true
                if (ensureBlePermissions()) {
                    pendingScan = false
                    ble.startScan()
                } else {
                    setStatus("Allow Nearby devices permission, then tap Scan again.")
                }
            }
        }
    }

    // ---- Model / My Material ----

    private fun buildModel(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val p = PixelTheme.dp(this@MainActivity, 12)
            setPadding(p, PixelTheme.dp(this@MainActivity, 4), p, PixelTheme.dp(this@MainActivity, 10))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        val chipRow = horizontalRow(this, 0)
        root.addView(chipRow)
        val filters = listOf("ALL" to "All", "PICTURE" to "Pics", "GIF" to "GIFs", "DRAWING" to "Draw", "AUDIO" to "Audio")
        for ((key, label) in filters) {
            val chip = PixelChip(this, label) { }
            chip.setOnClickListener {
                libraryFilter = key
                refreshLibraryChips()
                applyLibraryFilter()
            }
            libraryChips.add(chip)
            chipRow.addView(chip)
        }
        refreshLibraryChips()

        val importRow = horizontalRow(this, 6)
        root.addView(importRow)
        stackedButton(importRow, this, "Add picture", fill = PixelTheme.GREEN_DARK, weight = 1f) { launchImagePicker() }
        stackedButton(importRow, this, "Add GIF", fill = PixelTheme.GREEN_DARK, weight = 1f) { launchGifPicker() }

        val listBox = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            ).apply { topMargin = PixelTheme.dp(this@MainActivity, 6) }
        }
        libraryAdapter = LibraryAdapter()
        libraryGrid = GridView(this).apply {
            numColumns = 3
            verticalSpacing = PixelTheme.dp(this@MainActivity, 8)
            horizontalSpacing = PixelTheme.dp(this@MainActivity, 8)
            stretchMode = GridView.STRETCH_COLUMN_WIDTH
            selector = android.graphics.drawable.ColorDrawable(Color.TRANSPARENT)
            adapter = libraryAdapter
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
            setOnItemClickListener { _, _, position, _ ->
                libraryShown.getOrNull(position)?.let { showLibraryItemActions(it) }
            }
        }
        listBox.addView(libraryGrid)
        libraryEmptyText = pixelText(this, "No items yet — add a picture or GIF.", 12.5f, PixelTheme.TEXT_DIM).apply {
            gravity = Gravity.CENTER
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER
            )
        }
        listBox.addView(libraryEmptyText)
        root.addView(listBox)
        return root
    }

    private fun refreshLibraryChips() {
        val keys = listOf("ALL", "PICTURE", "GIF", "DRAWING", "AUDIO")
        libraryChips.forEachIndexed { i, chip -> chip.setChipSelected(keys.getOrNull(i) == libraryFilter) }
    }

    // ---- Cloud ----

    private fun buildCloud(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val p = PixelTheme.dp(this@MainActivity, 12)
            setPadding(p, PixelTheme.dp(this@MainActivity, 4), p, PixelTheme.dp(this@MainActivity, 10))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        val chipRow = horizontalRow(this, 0)
        root.addView(chipRow)
        for ((index, category) in CloudGallery.CATEGORIES.withIndex()) {
            val chip = PixelChip(this, category.second) {
                cloudCategoryPos = index
                refreshChips(cloudChips, cloudCategoryPos)
                cloudPageNumber = 1
                fetchCloudPage(1)
            }
            cloudChips.add(chip)
            chipRow.addView(chip)
        }
        refreshChips(cloudChips, cloudCategoryPos)

        val navRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = PixelTheme.dp(this@MainActivity, 4) }
        }
        navRow.addView(pixelIconButton(this, "chevron_left", "Previous page", sizeDp = 32) {
            if (cloudPageNumber > 1) fetchCloudPage(cloudPageNumber - 1)
        })
        val refresh = pixelIconButton(this, "refresh", "Refresh cloud gallery", sizeDp = 32) {
            fetchCloudPage(cloudPageNumber)
        }
        navRow.addView(refresh, LinearLayout.LayoutParams(
            PixelTheme.dp(this@MainActivity, 32), PixelTheme.dp(this@MainActivity, 32)
        ).apply { leftMargin = PixelTheme.dp(this@MainActivity, 3) })
        cloudPageLabel = pixelText(this, "", 11.5f, PixelTheme.TEXT_MUTED, bold = true).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        navRow.addView(cloudPageLabel)
        navRow.addView(pixelIconButton(this, "chevron_right", "Next page", sizeDp = 32) {
            if (cloudPageNumber < cloudTotalPages) fetchCloudPage(cloudPageNumber + 1)
        })
        root.addView(navRow)

        cloudAdapter = CloudAdapter()
        cloudGridView = GridView(this).apply {
            numColumns = 2
            verticalSpacing = PixelTheme.dp(this@MainActivity, 10)
            horizontalSpacing = PixelTheme.dp(this@MainActivity, 10)
            stretchMode = GridView.STRETCH_COLUMN_WIDTH
            selector = android.graphics.drawable.ColorDrawable(Color.TRANSPARENT)
            adapter = cloudAdapter
            clipToPadding = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            ).apply { topMargin = PixelTheme.dp(this@MainActivity, 6) }
            setOnItemClickListener { _, _, position, _ ->
                cloudItems.getOrNull(position)?.let { showCloudItemActions(it) }
            }
        }
        root.addView(cloudGridView)
        return root
    }

    // ---- Rhythm ----

    private fun buildRhythm(): View {
        val (scroll, page) = scrollPage()
        rhythmPreview = null
        rhythmSpectrums.clear()

        // Stock-style dark purple player hero
        val hero = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.rgb(20, 14, 42), Color.rgb(38, 20, 66), Color.rgb(18, 14, 38)),
            )
            setPadding(
                PixelTheme.dp(this@MainActivity, 16), PixelTheme.dp(this@MainActivity, 8),
                PixelTheme.dp(this@MainActivity, 16), PixelTheme.dp(this@MainActivity, 14),
            )
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        page.addView(hero)

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        topRow.addView(pixelText(this, "Rhythm", 14f, Color.rgb(228, 220, 250), bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        topRow.addView(pixelIconButton(this, "mic", "Toggle live phone mic rhythm", sizeDp = 36) {
            if (micRunning) stopMicRhythm() else startMicRhythm()
        })
        hero.addView(topRow)

        hero.addView(pixelText(this, "No track chosen", 20f, Color.WHITE, bold = true).apply {
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            playerTitleView = this
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = PixelTheme.dp(this@MainActivity, 18) }
        })
        hero.addView(pixelText(this, "Choose a music file to play it on this phone.", 13f, Color.argb(175, 168, 190, 225)).apply {
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            playerSubView = this
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = PixelTheme.dp(this@MainActivity, 8) }
        })

        // Three-panel spectrum carousel: center large, sides peeking in from the edges.
        val sideW = PixelTheme.dp(this, 82)
        val centerW = (resources.displayMetrics.widthPixels
            - 2 * PixelTheme.dp(this, 16) - 2 * sideW - 2 * PixelTheme.dp(this, 4))
            .coerceAtLeast(PixelTheme.dp(this, 170))
        val carousel = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, centerW
            ).apply { topMargin = PixelTheme.dp(this@MainActivity, 16) }
        }
        fun spectrum(w: Int, h: Int, variant: Int): RhythmSpectrumView =
            RhythmSpectrumView(this).apply {
                layoutParams = LinearLayout.LayoutParams(w, h)
                rhythmSpectrums.add(this)
            }
        carousel.addView(spectrum(sideW, (centerW * 0.78f).toInt(), 1))
        carousel.addView(spectrum(centerW, centerW, 0).apply {
            layoutParams = LinearLayout.LayoutParams(centerW, centerW).apply {
                leftMargin = PixelTheme.dp(this@MainActivity, 4)
                rightMargin = PixelTheme.dp(this@MainActivity, 4)
            }
        })
        carousel.addView(spectrum(sideW, (centerW * 0.78f).toInt(), 2))
        hero.addView(carousel)

        // Transport controls: five circular buttons on one consistent row.
        fun circleButton(icon: String, desc: String, sizeDp: Int, onClick: () -> Unit): FrameLayout {
            val size = PixelTheme.dp(this, sizeDp)
            return FrameLayout(this).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.rgb(116, 70, 208))
                    setStroke(PixelTheme.dp(this@MainActivity, 1), Color.rgb(170, 138, 240))
                }
                contentDescription = desc
                layoutParams = LinearLayout.LayoutParams(size, size)
                addView(PixelIconView(this@MainActivity).apply {
                    this.icon = icon
                    tint = Color.WHITE
                    layoutParams = FrameLayout.LayoutParams(
                        PixelTheme.dp(this@MainActivity, sizeDp / 2),
                        PixelTheme.dp(this@MainActivity, sizeDp / 2), Gravity.CENTER
                    )
                })
                setOnClickListener { onClick() }
            }
        }
        val transport = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = PixelTheme.dp(this@MainActivity, 18) }
        }
        fun transportButton(icon: String, desc: String, sizeDp: Int, onClick: () -> Unit): FrameLayout =
            circleButton(icon, desc, sizeDp, onClick).apply {
                layoutParams = LinearLayout.LayoutParams(
                    PixelTheme.dp(this@MainActivity, sizeDp), PixelTheme.dp(this@MainActivity, sizeDp)
                ).apply { leftMargin = PixelTheme.dp(this@MainActivity, 6); rightMargin = PixelTheme.dp(this@MainActivity, 6) }
            }
        transport.addView(transportButton("shuffle", "Shuffle tracks", 46) {
            musicShuffle = !musicShuffle
            setStatus(if (musicShuffle) "Shuffle on." else "Shuffle off.")
        })
        transport.addView(transportButton("chevron_left", "Previous track", 46) { prevDeviceTrack() })
        transport.addView(circleButton("play", "Play", 66) {
            togglePlayPause()
        }.apply {
            playerPlayIcon = getChildAt(0) as? PixelIconView
            layoutParams = LinearLayout.LayoutParams(
                PixelTheme.dp(this@MainActivity, 66), PixelTheme.dp(this@MainActivity, 66)
            ).apply { leftMargin = PixelTheme.dp(this@MainActivity, 6); rightMargin = PixelTheme.dp(this@MainActivity, 6) }
        })
        transport.addView(transportButton("chevron_right", "Next track", 46) { nextDeviceTrack() })
        transport.addView(transportButton("list", "Playlist", 46) { showPlaylist() })
        hero.addView(transport)

        // Seek bar with elapsed / total time on either side.
        val seekRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = PixelTheme.dp(this@MainActivity, 18) }
        }
        playerElapsedView = pixelText(this, "0:00", 11f, Color.argb(190, 185, 180, 220)).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        seekRow.addView(playerElapsedView)
        playerSeek = PixelSliderView(this).apply {
            minValue = 0
            maxValue = 0
            layoutParams = LinearLayout.LayoutParams(
                0, PixelTheme.dp(this@MainActivity, 28), 1f
            ).apply { leftMargin = PixelTheme.dp(this@MainActivity, 8); rightMargin = PixelTheme.dp(this@MainActivity, 8) }
            onChanged = { v -> setPlayerTime(v, maxValue) }
            onStop = { v ->
                try {
                    mediaPlayer?.seekTo(v)
                } catch (_: Exception) {
                }
            }
        }
        seekRow.addView(playerSeek)
        playerTimeView = pixelText(this, "0:00", 11f, Color.argb(190, 185, 180, 220)).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        seekRow.addView(playerTimeView)
        hero.addView(seekRow)
        startRhythmSpectrumTick()

        // Extra controls below the player hero
        stackedButton(page, this, "Choose a music file", fill = PixelTheme.BTN_SECONDARY) { launchAudioPicker() }
        page.addView(pixelLabel(this, "Play starts the live mic rhythm too. Files are kept in Material › Audio."))

        page.addView(sectionHeader(this, "Device music"))
        val musicCard = pixelCard(this)
        page.addView(musicCard)
        musicCountLabel = pixelText(this, "Looking for music…", 12f, PixelTheme.AQUA, bold = true)
        musicCard.addView(musicCountLabel)
        musicEmptyText = pixelText(this, "No music found on this phone yet.", 12.5f, PixelTheme.TEXT_DIM).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = PixelTheme.dp(this@MainActivity, 4) }
        }
        musicCard.addView(musicEmptyText)
        val musicBox = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, PixelTheme.dp(this@MainActivity, 240)
            ).apply { topMargin = PixelTheme.dp(this@MainActivity, 6) }
        }
        musicAdapter = MusicAdapter()
        musicListView = ListView(this).apply {
            adapter = musicAdapter
            divider = null
            dividerHeight = 0
            selector = android.graphics.drawable.ColorDrawable(Color.TRANSPARENT)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
            setOnItemClickListener { _, _, position, _ -> playDeviceTrack(position) }
        }
        musicBox.addView(musicListView)
        musicCard.addView(musicBox)
        musicCard.addView(pixelLabel(this, "All audio on this phone. Tap a track to play it; the next one follows automatically."))

        page.addView(sectionHeader(this, "Live phone mic"))
        val micCard = pixelCard(this)
        page.addView(micCard)
        micToggleRow = PixelToggleRow(this, "Live phone mic rhythm", false) { on ->
            if (on) startMicRhythm() else stopMicRhythm()
        }
        micCard.addView(micToggleRow)
        val meterRow = horizontalRow(this, 8).also { micCard.addView(it) }
        micLevelBlocks.clear()
        for (i in 0 until 7) {
            val block = View(this).apply {
                background = PixelBevelDrawable(PixelTheme.SLOT, recessed = true)
                layoutParams = LinearLayout.LayoutParams(0, PixelTheme.dp(this@MainActivity, 24), 1f).apply {
                    leftMargin = PixelTheme.dp(this@MainActivity, 3)
                    rightMargin = PixelTheme.dp(this@MainActivity, 3)
                }
            }
            micLevelBlocks.add(block)
            meterRow.addView(block)
        }
        micCard.addView(pixelLabel(this, "Measures loudness about every 60 ms and sends it to the panel."))

        page.addView(sectionHeader(this, "Panel microphone"))
        val panelMicCard = pixelCard(this)
        page.addView(panelMicCard)
        panelMicCard.addView(pixelLabel(this, "Panel reacts to sound on its own. Show the clock to leave."))
        micSceneRow = PixelSliderRow(this, "Scene", 1, 4, 1)
        micSensRow = PixelSliderRow(this, "Sensitivity", 0, 100, 50, percent = true)
        panelMicCard.addView(micSceneRow)
        panelMicCard.addView(micSensRow)
        stackedButton(panelMicCard, this, "Start microphone mode", fill = PixelTheme.GREEN_DARK) {
            sendCommandUi(
                Protocol.microphoneCommand(micSceneRow?.value ?: 1, micSensRow?.value ?: 50),
                "Microphone mode started."
            )
        }
        rhythmLevelRow = PixelSliderRow(this, "Phone-mic loudness frame", 1, 7, 4)
        panelMicCard.addView(rhythmLevelRow)
        stackedButton(panelMicCard, this, "Send one rhythm frame", fill = PixelTheme.BTN_SECONDARY, snow = false) {
            sendCommandUi(Protocol.imageRhythmCommand(rhythmLevelRow?.value ?: 4), "Rhythm frame sent.")
        }
        return scroll
    }

    private fun updateMicLevelBlocks(level: Int) {
        rhythmMicLevel = level
        micLevelBlocks.forEachIndexed { index, block ->
            val on = index < level
            val color = when {
                !on -> PixelTheme.SLOT
                index < 4 -> PixelTheme.GREEN
                index < 6 -> PixelTheme.AMBER
                else -> PixelTheme.RED
            }
            block.background = PixelBevelDrawable(color, recessed = !on, snow = on && index == 6)
        }
    }

    // ---- Settings ----

    private fun pickPanelSize() {
        showChoiceDialog("Panel size", PANEL_SIZE_OPTIONS, panelSizeIndex()) { picked ->
            prefs.edit().putInt("panel_size", picked).apply()
            homePanelSelector?.setValue(panelSizeLabel(picked))
            settingsPanelSelector?.setValue(panelSizeLabel(picked))
            settingsValues["panel"]?.text = currentScreenSize().toString()
            schedulePreviewRefresh()
            setStatus("Panel size: ${panelSizeLabel(picked)}.")
        }
    }

    private fun buildSettings(): View {
        val (scroll, page) = scrollPage()

        // device info
        page.addView(sectionHeader(this, "Device"))
        val deviceCard = pixelCard(this)
        page.addView(deviceCard)
        settingValueRow(deviceCard, "name", "Display", connectedName ?: "Not connected")
        settingValueRow(deviceCard, "firmware", "Firmware", ble.deviceInfo?.firmwareVersion ?: "—")
        settingValueRow(deviceCard, "panel", "Panel size", currentScreenSize().toString())
        settingValueRow(deviceCard, "status", "Status", if (ble.isConnected) "Connected" else "Not connected")
        stackedButton(deviceCard, this, "Sync time & read device info", fill = PixelTheme.GREEN_DARK) {
            if (!requireConnected()) return@stackedButton
            ble.io {
                try {
                    val info = ble.requestDeviceInfo()
                    runOnUiThread {
                        if (info != null) {
                            settingsValues["firmware"]?.text = info.firmwareVersion
                            settingsValues["panel"]?.text = info.screenSize?.toString() ?: "type ${info.screenType}"
                            setStatus("Time synced. Firmware ${info.firmwareVersion}, screen type ${info.screenType}.")
                        } else {
                            setStatus("Time command sent; no device-info reply received.")
                        }
                        schedulePreviewRefresh()
                    }
                } catch (e: Exception) {
                    setStatus("Sync failed: ${e.message}")
                }
            }
        }

        // panel card
        page.addView(sectionHeader(this, "Panel"))
        val panelCard = pixelCard(this)
        page.addView(panelCard)
        settingsPanelSelector = PixelSelectorField(this, "Panel size", panelSizeLabel(panelSizeIndex())) {
            pickPanelSize()
        }
        panelCard.addView(settingsPanelSelector)
        val flipToggle = PixelToggleRow(this, "Flip screen 180°", flipped) { on ->
            flipped = on
            sendCommandUi(Protocol.flipCommand(on), if (on) "Flip on." else "Flip off.")
        }
        panelCard.addView(flipToggle)
        stackedButton(panelCard, this, "Freeze / unfreeze", fill = PixelTheme.BTN_SECONDARY, snow = false) {
            sendCommandUi(Protocol.freezeCommand(), "Freeze toggled.")
        }
        stackedButton(panelCard, this, "Reset display…", danger = true) {
            showConfirmDialog(
                "Reset display?",
                "The panel reboots to its defaults. This changes the display for everyone using it.",
                "Reset",
            ) { sendCommandUi(Protocol.resetCommand(), "Reset sent.") }
        }

        // eco card
        page.addView(sectionHeader(this, "Eco mode"))
        val ecoCard = pixelCard(this)
        page.addView(ecoCard)
        ecoCard.addView(pixelLabel(this, "Dimmer brightness between two times."))
        ecoToggleRow = PixelToggleRow(this, "Eco mode enabled", prefs.getBoolean("eco_enabled", false)) { on ->
            prefs.edit().putBoolean("eco_enabled", on).apply()
            ecoGroupView?.visibility = if (on) View.VISIBLE else View.GONE
        }
        ecoCard.addView(ecoToggleRow)
        val ecoGroup = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (ecoToggleRow?.checked == true) View.VISIBLE else View.GONE
        }
        ecoGroupView = ecoGroup
        ecoCard.addView(ecoGroup)
        val ecoStart = PixelSliderRow(this, "Eco start hour", 0, 23, prefs.getInt("eco_start_h", 22))
        val ecoEnd = PixelSliderRow(this, "Eco end hour", 0, 23, prefs.getInt("eco_end_h", 6))
        val ecoBright = PixelSliderRow(this, "Eco brightness (0–255)", 0, 255, prefs.getInt("eco_brightness", 10))
        ecoGroup.addView(ecoStart)
        ecoGroup.addView(ecoEnd)
        ecoGroup.addView(ecoBright)
        stackedButton(ecoGroup, this, "Apply eco settings", fill = PixelTheme.GREEN_DARK) {
            prefs.edit()
                .putInt("eco_start_h", ecoStart.value)
                .putInt("eco_end_h", ecoEnd.value)
                .putInt("eco_brightness", ecoBright.value)
                .apply()
            sendCommandUi(
                Protocol.ecoCommand(
                    ecoToggleRow?.checked ?: false, ecoStart.value, 0, ecoEnd.value, 0, ecoBright.value,
                ),
                "Eco settings sent."
            )
        }

        // color balancing card
        page.addView(sectionHeader(this, "Color Balancing"))
        val colorCard = pixelCard(this)
        page.addView(colorCard)
        colorCard.addView(pixelLabel(this, "100 = unchanged. Lower Blue when white looks blue. Applied to pictures, drawings and chosen colors."))
        colorWhiteSwatch = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, PixelTheme.dp(this@MainActivity, 44)
            ).apply { topMargin = PixelTheme.dp(this@MainActivity, 8) }
        }
        colorCard.addView(colorWhiteSwatch)
        colorCard.addView(pixelLabel(this, "White after balancing:"))
        val channelRow = horizontalRow(this, 2).also { colorCard.addView(it) }
        for ((key, name) in listOf("red" to "R", "green" to "G", "blue" to "B")) {
            val column = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    leftMargin = PixelTheme.dp(this@MainActivity, 3)
                    rightMargin = PixelTheme.dp(this@MainActivity, 3)
                }
            }
            val swatch = View(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, PixelTheme.dp(this@MainActivity, 36)
                )
            }
            colorChannelSwatches[key] = swatch
            column.addView(swatch)
            column.addView(pixelText(this, name, 11f, PixelTheme.TEXT_MUTED, bold = true).apply {
                gravity = Gravity.CENTER
            })
            channelRow.addView(column)
        }
        colorValuesLabel = pixelText(this, "", 12f, PixelTheme.AQUA, bold = true).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = PixelTheme.dp(this@MainActivity, 4) }
        }
        colorCard.addView(colorValuesLabel)
        for ((key, name) in listOf(
            "red" to "Red", "green" to "Green", "blue" to "Blue",
            "saturation" to "Saturation", "contrast" to "Contrast",
        )) {
            val row = PixelSliderRow(
                this, name, 0, 200, prefs.getInt("cc_$key", 100), percent = true,
                onChanged = {
                    saveCorrectionPrefs()
                    updateColorSwatches()
                    schedulePreviewRefresh()
                    refreshGifPreview()
                    applyDrawingBalance()
                },
                onStop = {
                    prewarmForBalanceChange()
                    scheduleAutoResend()
                },
            )
            ccRows[key] = row
            colorCard.addView(row)
        }
        val presetRow = horizontalRow(this, 6)
        colorCard.addView(presetRow)
        stackedButton(presetRow, this, "Neutral", fill = PixelTheme.BTN_SECONDARY, snow = false, weight = 1f) { setCorrectionValues(100, 100, 100, 100, 100) }
        stackedButton(presetRow, this, "Warm", fill = PixelTheme.BTN_SECONDARY, snow = false, weight = 1f) { setCorrectionValues(100, 100, 50, 120, 110) }
        stackedButton(presetRow, this, "Strong warm", fill = PixelTheme.BTN_SECONDARY, snow = false, weight = 1f) { setCorrectionValues(110, 95, 30, 140, 115) }
        stackedButton(presetRow, this, "Cool", fill = PixelTheme.BTN_SECONDARY, snow = false, weight = 1f) { setCorrectionValues(95, 100, 110, 100, 100) }
        updateColorSwatches()

        // connection card
        page.addView(sectionHeader(this, "Connection"))
        val connCard = pixelCard(this)
        page.addView(connCard)
        settingsRememberedText = pixelText(this, "None saved yet.", 13f, PixelTheme.TEXT).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        connCard.addView(settingsRememberedText)
        stackedButton(connCard, this, "Reconnect remembered display", fill = PixelTheme.GREEN_DARK) {
            val addr = rememberedDevice().second
            if (addr.isNullOrBlank()) setStatus("No remembered display yet — scan and connect once.") else tryReconnect(addr)
        }
        val autoToggle = PixelToggleRow(this, "Auto-reconnect on launch", prefs.getBoolean("auto_reconnect", false)) { on ->
            prefs.edit().putBoolean("auto_reconnect", on).apply()
            setStatus(if (on) "Auto-reconnect on." else "Auto-reconnect off.")
        }
        connCard.addView(autoToggle)
        settingsDemoToggle = PixelToggleRow(this, "Demo display (no hardware)", ble.isDemo) { on ->
            setDemoMode(on)
        }
        connCard.addView(settingsDemoToggle)
        connCard.addView(pixelLabel(this, "Simulates a 32x32 panel for testing without hardware."))
        refreshConnectionUi()

        // appearance card
        page.addView(sectionHeader(this, "Appearance"))
        val appearanceCard = pixelCard(this)
        page.addView(appearanceCard)
        appearanceCard.addView(PixelToggleRow(this, "Dark theme", PixelTheme.isDark) { on ->
            applyTheme(on)
        })

        // cloud cache card
        page.addView(sectionHeader(this, "Cloud cache"))
        val cloudCacheCard = pixelCard(this)
        page.addView(cloudCacheCard)
        settingsCloudCacheText = pixelBody(this, cloudCacheSummary(), 12f, PixelTheme.TEXT_MUTED).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        cloudCacheCard.addView(settingsCloudCacheText)
        cloudCacheCard.addView(pixelLabel(this, "Update rebuilds preview grids from cached files; Clear removes all cloud downloads."))
        val cacheRow = horizontalRow(this, 4).also { cloudCacheCard.addView(it) }
        stackedButton(cacheRow, this, "Update previews", fill = PixelTheme.BTN_SECONDARY, snow = false, weight = 1f) {
            updateCloudThumbCache()
        }
        stackedButton(cacheRow, this, "Clear cache", danger = true, weight = 1f) {
            showConfirmDialog(
                "Clear cloud cache?",
                "Removes cached preview thumbnails and animation files. The gallery will re-download them from the vendor (rate-limited). Your library and slots are untouched.",
                "Clear",
            ) { clearCloudCache() }
        }

        // diagnostics card
        page.addView(sectionHeader(this, "Diagnostics"))
        val diagCard = pixelCard(this)
        page.addView(diagCard)
        settingsDiagnosticsText = pixelBody(this, recentLogText(), 12f, PixelTheme.TEXT_MUTED).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        diagCard.addView(settingsDiagnosticsText)
        val diagRow = horizontalRow(this, 4).also { diagCard.addView(it) }
        stackedButton(diagRow, this, "Copy log", fill = PixelTheme.BTN_SECONDARY, snow = false, weight = 1f) {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("idotmatrix-log", synchronized(logEntries) { logEntries.joinToString("\n") }))
            setStatus("Diagnostics log copied.")
        }
        stackedButton(diagRow, this, "Clear log", fill = PixelTheme.BTN_SECONDARY, snow = false, weight = 1f) {
            synchronized(logEntries) { logEntries.clear() }
            settingsDiagnosticsText?.text = "(cleared)"
            setStatus("Diagnostics log cleared.")
        }

        // updates card
        page.addView(sectionHeader(this, "Updates"))
        val updatesCard = pixelCard(this)
        page.addView(updatesCard)
        val appVersion = installedVersionName()
        val pending = pendingUpdateInfo
        updateStatusView = pixelText(
            this,
            pending?.let { "Update ${it.versionName} available" } ?: "Version $appVersion",
            12.5f,
            if (pending != null) PixelTheme.ACCENT else PixelTheme.TEXT_MUTED,
            bold = pending != null,
        )
        updatesCard.addView(updateStatusView)
        updateCheckButton = stackedButton(updatesCard, this, "Check for updates", fill = PixelTheme.GREEN_DARK, snow = false) {
            checkForAppUpdate(silent = false)
        }

        // about card
        page.addView(sectionHeader(this, "About"))
        val aboutCard = pixelCard(this)
        page.addView(aboutCard)
        aboutCard.addView(pixelLabel(this, "iDotMatrix Studio $appVersion · GPL-3.0 · Android port of the Python library."))
        return scroll
    }

    private fun setCorrectionValues(red: Int, green: Int, blue: Int, saturation: Int, contrast: Int) {
        val values = mapOf(
            "red" to red, "green" to green, "blue" to blue,
            "saturation" to saturation, "contrast" to contrast,
        )
        for ((key, value) in values) {
            ccRows[key]?.setValue(value, notify = false)
        }
        saveCorrectionPrefs()
        updateColorSwatches()
        schedulePreviewRefresh()
        setStatus("Color balancing preset applied.")
    }

    private fun updateColorSwatches() {
        val correction = getCorrection()
        val white = correction.applyToRgb(255, 255, 255)
        colorWhiteSwatch?.setBackgroundColor(Color.rgb(white[0], white[1], white[2]))
        val bases = mapOf(
            "red" to intArrayOf(255, 0, 0),
            "green" to intArrayOf(0, 255, 0),
            "blue" to intArrayOf(0, 0, 255),
        )
        for ((key, rgb) in bases) {
            val c = correction.applyToRgb(rgb[0], rgb[1], rgb[2])
            colorChannelSwatches[key]?.setBackgroundColor(Color.rgb(c[0], c[1], c[2]))
        }
        fun v(key: String) = ccRows[key]?.value ?: prefs.getInt("cc_$key", 100)
        colorValuesLabel?.text =
            "R ${v("red")}% · G ${v("green")}% · B ${v("blue")}% · Sat ${v("saturation")}% · Con ${v("contrast")}%"
    }

    // ---- Picture editor ----

    private fun buildPictureEditor(): View {
        val (root, page, _) = editorScreen("Send picture") { sendPicture() }
        val previewCard = pixelCard(this, snow = true)
        page.addView(previewCard)
        picPreview = PanelPreviewView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, PixelTheme.dp(this@MainActivity, 180)
            ).apply { topMargin = PixelTheme.dp(this@MainActivity, 4) }
        }
        previewCard.addView(picPreview)
        picInfoText = pixelLabel(this, sourceName?.let { "Picture: $it" } ?: "No picture chosen yet.")
        previewCard.addView(picInfoText)

        val card = pixelCard(this)
        page.addView(card)
        stackedButton(card, this, "Choose a picture", fill = PixelTheme.GREEN_DARK) { launchImagePicker() }
        fitChipsRow(card, picFitChips, isGif = false)
        picPixelToggle = PixelToggleRow(this, "Pixel art (nearest-neighbour scaling)", false) { schedulePreviewRefresh() }
        card.addView(picPixelToggle)
        picPngToggle = PixelToggleRow(this, "Send as PNG (default: raw RGB like the stock app)", false) { }
        card.addView(picPngToggle)
        picDestSelector = PixelSelectorField(this, "Destination", DEST_OPTIONS[picDestPos]) {
            showChoiceDialog("Destination", DEST_OPTIONS, picDestPos) { picked ->
                picDestPos = picked
                picDestSelector?.setValue(DEST_OPTIONS[picked])
            }
        }
        card.addView(picDestSelector)
        card.addView(pixelLabel(this, "Preview is the corrected picture at panel size."))
        return root
    }

    // ---- GIF editor ----

    private fun buildGifEditor(): View {
        val (root, page, _) = editorScreen("Send GIF") { sendGif() }
        val previewCard = pixelCard(this, snow = true)
        page.addView(previewCard)
        gifPreview = PanelPreviewView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, PixelTheme.dp(this@MainActivity, 180)
            ).apply { topMargin = PixelTheme.dp(this@MainActivity, 4) }
        }
        previewCard.addView(gifPreview)
        gifInfoText = pixelLabel(this, "No GIF chosen yet.")
        previewCard.addView(gifInfoText)

        val card = pixelCard(this)
        page.addView(card)
        stackedButton(card, this, "Choose a GIF", fill = PixelTheme.GREEN_DARK) { launchGifPicker() }
        fitChipsRow(card, gifFitChips, isGif = true)
        gifPixelToggle = PixelToggleRow(this, "Pixel art (nearest-neighbour scaling)", true) { refreshGifPreview() }
        card.addView(gifPixelToggle)
        gifDestSelector = PixelSelectorField(this, "Destination", DEST_OPTIONS[gifDestPos]) {
            showChoiceDialog("Destination", DEST_OPTIONS, gifDestPos) { picked ->
                gifDestPos = picked
                gifDestSelector?.setValue(DEST_OPTIONS[picked])
            }
        }
        card.addView(gifDestSelector)
        return root
    }

    // ---- Text editor ----

    private fun buildTextEditor(): View {
        val (root, page, _) = editorScreen("Send text") { sendText() }
        val card = pixelCard(this)
        page.addView(card)
        textInputView = pixelTextField(this, "Send on Done — type text to show", multiline = true) {
            sendText()
        }
        card.addView(textInputView)
        textModeSelector = PixelSelectorField(this, "Text mode", TEXT_MODE_OPTIONS[textModePos]) {
            showChoiceDialog("Text mode", TEXT_MODE_OPTIONS, textModePos) { picked ->
                textModePos = picked
                textModeSelector?.setValue(TEXT_MODE_OPTIONS[picked])
            }
        }
        card.addView(textModeSelector)
        textColorSelector = PixelSelectorField(this, "Text color mode", TEXT_COLOR_OPTIONS[textColorPos]) {
            showChoiceDialog("Text color mode", TEXT_COLOR_OPTIONS, textColorPos) { picked ->
                textColorPos = picked
                textColorSelector?.setValue(TEXT_COLOR_OPTIONS[picked])
            }
        }
        card.addView(textColorSelector)
        textSpeedRow = PixelSliderRow(this, "Speed", 5, 100, 95, percent = true)
        card.addView(textSpeedRow)
        textLargeToggle = PixelToggleRow(this, "Large characters (16x32 cells instead of 8x16)", false) { }
        card.addView(textLargeToggle)
        card.addView(pixelLabel(this, "White uses the balanced white."))
        return root
    }

    // ---- Graffiti editor ----

    private fun buildGraffitiEditor(): View {
        val (root, page, _) = editorScreen("Send drawing") { sendDrawing() }
        val card = pixelCard(this)
        page.addView(card)
        card.addView(pixelLabel(this, "Draw, then send. Eraser sends black pixels."))
        drawingHost = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = PixelBevelDrawable(PixelTheme.SLOT, recessed = true)
            val p = PixelTheme.dp(this@MainActivity, 6)
            setPadding(p, p, p, p)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = PixelTheme.dp(this@MainActivity, 6) }
        }
        card.addView(drawingHost)

        val paletteRow = horizontalRow(this, 6)
        card.addView(paletteRow)
        val palette = listOf(
            intArrayOf(255, 255, 255) to "White",
            intArrayOf(255, 59, 48) to "Red",
            intArrayOf(255, 149, 0) to "Orange",
            intArrayOf(255, 204, 0) to "Yellow",
            intArrayOf(52, 199, 89) to "Green",
            intArrayOf(85, 255, 255) to "Cyan",
            intArrayOf(0, 122, 255) to "Blue",
            intArrayOf(191, 90, 242) to "Purple",
        )
        paletteSwatches.clear()
        for ((rgb, name) in palette) {
            val swatch = View(this).apply {
                val c = getCorrection().applyToRgb(rgb[0], rgb[1], rgb[2])
                setBackgroundColor(Color.rgb(c[0], c[1], c[2]))
                layoutParams = LinearLayout.LayoutParams(0, PixelTheme.dp(this@MainActivity, 40), 1f).apply {
                    leftMargin = PixelTheme.dp(this@MainActivity, 3)
                    rightMargin = PixelTheme.dp(this@MainActivity, 3)
                }
                contentDescription = name
                isClickable = true
                setOnClickListener {
                    chosenRgb[0] = rgb[0]; chosenRgb[1] = rgb[1]; chosenRgb[2] = rgb[2]
                    refreshPaletteSelection()
                    updateColorToolSwatches()
                    // Raw color: the canvas balances it live (see DrawingView).
                    drawingView?.paintColor = Color.rgb(chosenRgb[0], chosenRgb[1], chosenRgb[2])
                }
            }
            paletteSwatches.add(swatch to rgb)
            paletteRow.addView(swatch)
        }
        refreshPaletteSelection()

        eraserToggle = PixelToggleRow(this, "Eraser", false) { on -> drawingView?.erasing = on }
        card.addView(eraserToggle)
        liveDrawToggle = PixelToggleRow(this, "Live draw — send each finished stroke", true) { }
        card.addView(liveDrawToggle)
        val buttonRow = horizontalRow(this, 4).also { card.addView(it) }
        stackedButton(buttonRow, this, "Clear canvas", danger = true, weight = 1f) { drawingView?.clearAll() }
        stackedButton(buttonRow, this, "Save to My Material", fill = PixelTheme.BTN_SECONDARY, snow = false, weight = 1f) { saveDrawingToLibrary() }
        ensureDrawingSize()
        return root
    }

    private fun refreshPaletteSelection() {
        for ((view, rgb) in paletteSwatches) {
            val selected = rgb.contentEquals(chosenRgb)
            val c = getCorrection().applyToRgb(rgb[0], rgb[1], rgb[2])
            view.background = PixelBevelDrawable(
                Color.rgb(c[0], c[1], c[2]),
                selected = selected,
                snow = selected,
                snowSeed = 5,
            )
        }
    }

    private fun ensureDrawingSize() {
        val host = drawingHost ?: return
        val size = currentScreenSize()
        val existing = drawingView
        if (existing != null && existing.gridWidth == size.width && existing.gridHeight == size.height) {
            existing.paintColor = Color.rgb(chosenRgb[0], chosenRgb[1], chosenRgb[2])
            existing.erasing = eraserToggle?.checked ?: false
            existing.onStrokeEnd = { maybeAutoSendDrawing() }
            applyDrawingBalance()
            return
        }
        val view = DrawingView(this, size.width, size.height).apply {
            paintColor = Color.rgb(chosenRgb[0], chosenRgb[1], chosenRgb[2])
            erasing = eraserToggle?.checked ?: false
            onStrokeEnd = { maybeAutoSendDrawing() }
            background = PixelBevelDrawable(Color.rgb(22, 37, 62))
            clipToOutline = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, PixelTheme.dp(this@MainActivity, 300)
            )
        }
        host.removeAllViews()
        host.addView(view)
        drawingView = view
    }

    // ---- Clock & timers ----

    private fun buildTools(): View {
        val (scroll, page) = scrollPage()

        page.addView(sectionHeader(this, "Clock"))
        val clockCard = pixelCard(this)
        page.addView(clockCard)
        clockCard.addView(pixelLabel(this, "Clock style (drawn by the device; its colors cannot be re-balanced, only the color you send)."))
        clockStyleSelector = PixelSelectorField(this, "Clock style", CLOCK_STYLE_OPTIONS[clockStylePos]) {
            showChoiceDialog("Clock style", CLOCK_STYLE_OPTIONS, clockStylePos) { picked ->
                clockStylePos = picked
                clockStyleSelector?.setValue(CLOCK_STYLE_OPTIONS[picked])
            }
        }
        clockCard.addView(clockStyleSelector)
        clockDateToggle = PixelToggleRow(this, "Show date", true) { }
        clock24Toggle = PixelToggleRow(this, "24-hour", true) { }
        clockCard.addView(clockDateToggle)
        clockCard.addView(clock24Toggle)
        stackedButton(clockCard, this, "Show clock", fill = PixelTheme.GREEN_DARK) { sendClock() }

        page.addView(sectionHeader(this, "Countdown"))
        val countdownCard = pixelCard(this)
        page.addView(countdownCard)
        cdMinRow = PixelSliderRow(this, "Minutes", 0, 59, 5)
        cdSecRow = PixelSliderRow(this, "Seconds", 0, 59, 0)
        countdownCard.addView(cdMinRow)
        countdownCard.addView(cdSecRow)
        stackedButton(countdownCard, this, "Start countdown", fill = PixelTheme.GREEN_DARK) {
            lastCountdownMinutes = cdMinRow?.value ?: 0
            lastCountdownSeconds = cdSecRow?.value ?: 0
            sendCommandUi(
                Protocol.countdownCommand(1, lastCountdownMinutes, lastCountdownSeconds),
                "Countdown started."
            )
        }
        val countdownRow = horizontalRow(this, 2).also { countdownCard.addView(it) }
        stackedButton(countdownRow, this, "Pause", fill = PixelTheme.BTN_SECONDARY, weight = 1f) {
            sendCommandUi(Protocol.countdownCommand(2, lastCountdownMinutes, lastCountdownSeconds), "Countdown paused.")
        }
        stackedButton(countdownRow, this, "Resume", fill = PixelTheme.BTN_SECONDARY, weight = 1f) {
            sendCommandUi(Protocol.countdownCommand(3, lastCountdownMinutes, lastCountdownSeconds), "Countdown resumed.")
        }
        stackedButton(countdownRow, this, "Stop", danger = true, weight = 1f) {
            lastCountdownMinutes = 0; lastCountdownSeconds = 0
            sendCommandUi(Protocol.countdownCommand(0, 0, 0), "Countdown stopped.")
        }

        page.addView(sectionHeader(this, "Chronograph (stopwatch)"))
        val chronoCard = pixelCard(this)
        page.addView(chronoCard)
        val chronoModes = listOf(1 to "Start", 2 to "Pause", 3 to "Resume", 0 to "Reset")
        for (pair in chronoModes.chunked(2)) {
            val row = horizontalRow(this, 2).also { chronoCard.addView(it) }
            for ((mode, name) in pair) {
                stackedButton(row, this, name, fill = PixelTheme.BTN_SECONDARY, weight = 1f) {
                    sendCommandUi(Protocol.chronographCommand(mode), "Chronograph: ${name.lowercase(Locale.ROOT)}.")
                }
            }
        }

        page.addView(sectionHeader(this, "Scoreboard"))
        val scoreCard = pixelCard(this)
        page.addView(scoreCard)
        score1Row = PixelSliderRow(this, "Counter 1", 0, 999, 0)
        score2Row = PixelSliderRow(this, "Counter 2", 0, 999, 0)
        scoreCard.addView(score1Row)
        scoreCard.addView(score2Row)
        stackedButton(scoreCard, this, "Show scoreboard", fill = PixelTheme.GREEN_DARK) {
            val size = currentScreenSize()
            val max = if (size == Protocol.ScreenSize.SIZE_24x48) 99 else 999
            sendCommandUi(
                Protocol.scoreboardCommand(score1Row?.value ?: 0, score2Row?.value ?: 0, max),
                "Scoreboard sent."
            )
        }
        return scroll
    }

    // ---- Color & effects tools ----

    private fun buildColorTools(): View {
        val (scroll, page) = scrollPage()

        page.addView(sectionHeader(this, "Fullscreen color"))
        val colorCard = pixelCard(this)
        page.addView(colorCard)
        for ((key, name, index) in listOf(
            Triple("r", "Red", 0), Triple("g", "Green", 1), Triple("b", "Blue", 2),
        )) {
            val row = PixelSliderRow(
                this, name, 0, 255, chosenRgb[index],
                onChanged = { v ->
                    chosenRgb[index] = v
                    updateColorToolSwatches()
                    drawingView?.paintColor = Color.rgb(chosenRgb[0], chosenRgb[1], chosenRgb[2])
                    refreshPaletteSelection()
                },
            )
            colorRows[key] = row
            colorCard.addView(row)
        }
        val swatchRow = horizontalRow(this, 8)
        colorCard.addView(swatchRow)
        fun swatchColumn(label: String): Pair<LinearLayout, View> {
            val column = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    leftMargin = PixelTheme.dp(this@MainActivity, 4)
                    rightMargin = PixelTheme.dp(this@MainActivity, 4)
                }
            }
            val swatch = View(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, PixelTheme.dp(this@MainActivity, 52)
                )
            }
            column.addView(swatch)
            column.addView(pixelText(this, label, 11f, PixelTheme.TEXT_MUTED, bold = true).apply {
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = PixelTheme.dp(this@MainActivity, 4) }
            })
            swatchRow.addView(column)
            return column to swatch
        }
        colorRawSwatch = swatchColumn("Chosen").second
        colorBalancedSwatch = swatchColumn("After balancing").second
        colorBalancedLabel = pixelText(this, "", 12f, PixelTheme.AQUA, bold = true).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = PixelTheme.dp(this@MainActivity, 6) }
        }
        colorCard.addView(colorBalancedLabel)
        updateColorToolSwatches()
        stackedButton(colorCard, this, "Show fullscreen color", fill = PixelTheme.GREEN_DARK) {
            val c = correctedChosenColor()
            sendCommandUi(Protocol.fullscreenColorCommand(c[0], c[1], c[2]), "Fullscreen color sent.")
        }

        page.addView(sectionHeader(this, "Effects"))
        val effectCard = pixelCard(this)
        page.addView(effectCard)
        effectStyleSelector = PixelSelectorField(this, "Effect style", EFFECT_OPTIONS[effectStylePos]) {
            showChoiceDialog("Effect style", EFFECT_OPTIONS, effectStylePos) { picked ->
                effectStylePos = picked
                effectStyleSelector?.setValue(EFFECT_OPTIONS[picked])
            }
        }
        effectCard.addView(effectStyleSelector)
        stackedButton(effectCard, this, "Show effect", fill = PixelTheme.GREEN_DARK) {
            val preset = listOf(
                intArrayOf(255, 0, 0), intArrayOf(255, 128, 0), intArrayOf(255, 255, 0),
                intArrayOf(0, 255, 0), intArrayOf(0, 0, 255), intArrayOf(128, 0, 255), intArrayOf(255, 255, 255),
            )
            val correction = getCorrection()
            val colors = preset.map { correction.applyToRgb(it[0], it[1], it[2]) }
            sendCommandUi(Protocol.effectCommand(effectStylePos, colors), "Effect sent.")
        }
        return scroll
    }

    private fun updateColorToolSwatches() {
        colorRawSwatch?.setBackgroundColor(Color.rgb(chosenRgb[0], chosenRgb[1], chosenRgb[2]))
        val c = correctedChosenColor()
        colorBalancedSwatch?.setBackgroundColor(Color.rgb(c[0], c[1], c[2]))
        colorBalancedLabel?.text = "Balanced: RGB ${c[0]}, ${c[1]}, ${c[2]}"
    }

    // ---- Alarms ----

    private fun alarmSourceText(): String = when {
        gifBytes != null -> "Source: the chosen GIF (Animation editor). Balanced per frame."
        sourceBitmap != null -> "Source: the chosen picture${sourceName?.let { " ($it)" } ?: ""} (Picture editor), balanced."
        else -> "No source yet — choose a picture (Picture editor) or a GIF (Animation editor) first. The panel must stay powered; its clock is synced when you set the alarm."
    }

    private fun buildAlarms(): View {
        val (root, page, _) = editorScreen("Set alarm") { sendAlarm() }
        val card = pixelCard(this)
        page.addView(card)
        alarmSourceLabel = pixelLabel(this, alarmSourceText())
        card.addView(alarmSourceLabel)
        val slotOptions = (0..9).map { "Alarm slot $it" }
        alarmSlotSelector = PixelSelectorField(this, "Alarm slot", slotOptions[alarmSlotPos]) {
            showChoiceDialog("Alarm slot", slotOptions, alarmSlotPos) { picked ->
                alarmSlotPos = picked
                alarmSlotSelector?.setValue(slotOptions[picked])
            }
        }
        card.addView(alarmSlotSelector)
        alarmHourRow = PixelSliderRow(this, "Hour", 0, 23, 7)
        alarmMinRow = PixelSliderRow(this, "Minute", 0, 59, 30)
        card.addView(alarmHourRow)
        card.addView(alarmMinRow)
        card.addView(pixelLabel(this, "Repeat on (none = once):"))
        val weekdayRow = horizontalRow(this, 2).also { card.addView(it) }
        alarmWeekdayChips.clear()
        for ((index, dayName) in WEEKDAY_NAMES.withIndex()) {
            val chip = PixelChip(this, dayName) {
                if (alarmWeekdays.contains(index)) alarmWeekdays.remove(index) else alarmWeekdays.add(index)
                alarmWeekdayChips.forEachIndexed { i, c -> c.setChipSelected(alarmWeekdays.contains(i)) }
            }
            chip.textSize = PixelTheme.scaledSp(10f)
            alarmWeekdayChips.add(chip)
            weekdayRow.addView(chip)
        }
        val ringOptions = RING_DURATIONS.map { "$it seconds" }
        alarmRingSelector = PixelSelectorField(this, "Ring duration", ringOptions[alarmRingPos]) {
            showChoiceDialog("Ring duration", ringOptions, alarmRingPos) { picked ->
                alarmRingPos = picked
                alarmRingSelector?.setValue(ringOptions[picked])
            }
        }
        card.addView(alarmRingSelector)
        alarmBuzzerToggle = PixelToggleRow(this, "Buzzer beep", true) { }
        card.addView(alarmBuzzerToggle)
        stackedButton(card, this, "Disable alarm (with the settings above)", danger = true) {
            sendCommandUi(
                Protocol.disableAlarmCommand(
                    alarmSlotPos, alarmHourRow?.value ?: 7, alarmMinRow?.value ?: 30,
                    RING_DURATIONS[alarmRingPos], alarmBuzzerToggle?.checked ?: true, alarmWeekdays.toSet(),
                ),
                "Alarm disabled."
            )
        }
        card.addView(pixelLabel(this, "Only slot 0 is known to ring on every panel — try it first."))
        return root
    }

    // ---- Device slots ----

    /** Persists the slot→item map so slot thumbnails survive app restarts. */
    private fun saveSlotItems() {
        val arr = JSONArray()
        for ((slot, entry) in slotItems.toSortedMap()) {
            val obj = JSONObject()
            obj.put("slot", slot)
            obj.put("item", entry)
            arr.put(obj)
        }
        prefs.edit().putString("slot_items", arr.toString()).apply()
    }

    private fun loadSlotItems() {
        try {
            val arr = JSONArray(prefs.getString("slot_items", "[]") ?: "[]")
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                slotItems[obj.getInt("slot")] = obj.getString("item")
            }
        } catch (_: Exception) {
        }
    }

    /** Records what a slot now holds, persists it and refreshes the slots grid. */
    private fun recordSlotItem(slot: Int, entry: String) {
        slotItems[slot] = entry
        saveSlotItems()
        slotThumbCache.clear()
        runOnUiThread { (slotsGrid?.adapter as? BaseAdapter)?.notifyDataSetChanged() }
    }

    private fun clearSlotRecords(slots: List<Int>) {
        slots.forEach { slotItems.remove(it) }
        saveSlotItems()
        slotThumbCache.clear()
        runOnUiThread { (slotsGrid?.adapter as? BaseAdapter)?.notifyDataSetChanged() }
    }

    private fun buildSlots(): View {
        val (scroll, page) = scrollPage()
        val card = pixelCard(this)
        page.addView(card)
        card.addView(pixelLabel(this, "The 12 places in the panel's memory. Stored pictures cycle on the panel itself, 5 seconds each. Tap a slot to select it."))
        slotsGrid = GridView(this).apply {
            numColumns = 3
            verticalSpacing = PixelTheme.dp(this@MainActivity, 8)
            horizontalSpacing = PixelTheme.dp(this@MainActivity, 8)
            stretchMode = GridView.STRETCH_COLUMN_WIDTH
            selector = android.graphics.drawable.ColorDrawable(Color.TRANSPARENT)
            adapter = SlotsAdapter()
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, PixelTheme.dp(this@MainActivity, 412)
            ).apply { topMargin = PixelTheme.dp(this@MainActivity, 8) }
            setOnItemClickListener { _, _, position, _ ->
                slotSelected = position
                (adapter as? SlotsAdapter)?.notifyDataSetChanged()
            }
        }
        card.addView(slotsGrid)
        stackedButton(card, this, "Clear selected slot", danger = true) {
            showConfirmDialog(
                "Clear slot $slotSelected?",
                "The stored picture/animation in slot $slotSelected is deleted from the panel.",
                "Clear slot",
            ) {
                clearSlotRecords(listOf(slotSelected))
                sendCommandUi(Protocol.deleteMaterialsCommand(listOf(slotSelected)), "Slot $slotSelected cleared.")
            }
        }
        stackedButton(card, this, "Clear ALL slots…", danger = true) {
            showConfirmDialog(
                "Clear all slots?",
                "Every stored picture/animation on the panel is deleted. This cannot be undone.",
                "Clear all",
            ) {
                clearSlotRecords((0..11).toList())
                sendCommandUi(Protocol.deleteMaterialsCommand((0..11).toList()), "All slots cleared.")
            }
        }
        return scroll
    }

    // ------------------------------------------------------------------ pickers & permissions

    private fun launchImagePicker() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            type = "image/*"
            addCategory(Intent.CATEGORY_OPENABLE)
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        }
        startActivityForResult(Intent.createChooser(intent, "Choose pictures"), REQUEST_IMAGE)
    }

    private fun launchGifPicker() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            type = "image/gif"
            addCategory(Intent.CATEGORY_OPENABLE)
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        }
        startActivityForResult(Intent.createChooser(intent, "Choose GIFs"), REQUEST_GIF)
    }

    private fun launchAudioPicker() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            type = "audio/*"
            addCategory(Intent.CATEGORY_OPENABLE)
        }
        startActivityForResult(Intent.createChooser(intent, "Choose a music file"), REQUEST_AUDIO)
    }

    /** Returns true when all BLE permissions are already granted; otherwise requests them. */
    private fun ensureBlePermissions(): Boolean {
        val needed: Array<String> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        } else {
            return true
        }
        val missing = needed.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), REQUEST_BLE_PERMISSIONS)
            return false
        }
        return true
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val denied = grantResults.isEmpty() || grantResults.any { it != PackageManager.PERMISSION_GRANTED }
        when (requestCode) {
            REQUEST_BLE_PERMISSIONS -> {
                if (denied) {
                    pendingScan = false
                    setStatus("Permission denied — enable Nearby devices in Settings > Apps > iDotMatrix Studio > Permissions, then tap Scan.")
                } else {
                    setStatus("Permissions granted.")
                    if (pendingScan) {
                        pendingScan = false
                        if (ble.isBluetoothEnabled) ble.startScan()
                    }
                }
            }
            REQUEST_MUSIC -> {
                if (!denied) {
                    refreshDeviceMusic()
                } else {
                    musicCountLabel?.text = "No access"
                    setStatus("Music permission denied — allow it to list your phone's audio.")
                }
            }
            REQUEST_MIC -> {
                if (denied) {
                    pendingMicStart = false
                    micToggleRow?.checked = false
                    setStatus("Microphone permission denied — live rhythm needs it.")
                } else {
                    setStatus("Microphone granted.")
                    if (pendingMicStart) {
                        pendingMicStart = false
                        startMicInternal()
                    }
                }
            }
        }
    }

    @Deprecated("Deprecated in API 30, kept because the app has no AndroidX dependency")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        if (requestCode == REQUEST_AUDIO) {
            data?.data?.let { loadAudio(it) }
            return
        }
        if (requestCode != REQUEST_IMAGE && requestCode != REQUEST_GIF) return

        // The picker allows multiple selections; every extra goes to My Material
        // and the first one also loads into the editor.
        val uris = mutableListOf<Uri>()
        val clip = data?.clipData
        if (clip != null) {
            for (i in 0 until clip.itemCount) uris.add(clip.getItemAt(i).uri)
        } else {
            data?.data?.let { uris.add(it) }
        }
        if (uris.isEmpty()) return
        if (uris.size > 1) {
            val extras = uris.drop(1)
            setStatus("Adding ${uris.size} items…")
            bg {
                var added = 0
                for (uri in extras) {
                    try {
                        val saved = copyUriToLibrary(uri, displayNameFor(uri))
                        added++
                        saved?.let { preprocessLibraryFile(it) }
                    } catch (_: Exception) {
                    }
                }
                val ok = added
                runOnUiThread {
                    refreshLibrary()
                    // delayed so the editor's own "Loaded…" status is not the last word
                    mainHandler.postDelayed({
                        setStatus("Added ${ok + 1} items to My Material — the first one is loaded below.")
                    }, 600)
                }
            }
        }
        if (requestCode == REQUEST_GIF) loadGifUri(uris[0]) else loadPictureUri(uris[0])
    }

    // ------------------------------------------------------------------ picture / GIF loading

    private fun loadPictureUri(uri: Uri) {
        setStatus("Loading picture…")
        bg {
            try {
                val name = displayNameFor(uri)
                // The library file gets a timestamp prefix when saved — remember
                // that real name so slot thumbnails can find it again.
                var savedName: String? = null
                try {
                    val saved = copyUriToLibrary(uri, name)
                    savedName = saved?.name
                    refreshLibrary()
                    saved?.let { preprocessLibraryFile(it) }
                } catch (_: Exception) {
                }
                val bitmap = decodeSampledFromUri(uri)
                runOnUiThread {
                    sourceBitmap?.recycle()
                    sourceBitmap = bitmap
                    sourceName = savedName ?: name
                    picInfoText?.text = "Picture: ${savedName ?: name} (${bitmap.width}x${bitmap.height})"
                    schedulePreviewRefresh()
                    setStatus("Loaded ${bitmap.width}x${bitmap.height}. Preview shows it balanced at panel size.")
                }
            } catch (e: Exception) {
                setStatus("Could not load that picture: ${e.message}")
            }
        }
    }

    private fun decodeSampled(openStream: () -> java.io.InputStream?): Bitmap {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        openStream()?.use { BitmapFactory.decodeStream(it, null, bounds) }
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= 1024) sample *= 2
        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        val bitmap = openStream()?.use { BitmapFactory.decodeStream(it, null, options) }
        return bitmap ?: throw IllegalArgumentException("not a readable picture")
    }

    private fun decodeSampledFromUri(uri: Uri): Bitmap =
        decodeSampled { contentResolver.openInputStream(uri) }

    private fun decodeSampledFromFile(file: File): Bitmap =
        decodeSampled { java.io.FileInputStream(file) }

    private fun loadGifUri(uri: Uri) {
        setStatus("Loading GIF…")
        gifSourceName = displayNameFor(uri)
        bg {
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
                    // The library file gets a timestamp prefix when saved —
                    // remember that real name so slot thumbnails can find it.
                    gifSourceName = saveToLibrary(bytes, displayNameFor(uri)).name
                    refreshLibrary()
                } catch (_: Exception) {
                }
                loadGifBytes(bytes)
            } catch (e: Exception) {
                setStatus("Could not load that GIF: ${e.message}")
            }
        }
    }

    /** Decodes frame info + first frame, stores state, updates editors. Runs on a bg thread. */
    private fun loadGifBytes(bytes: ByteArray) {
        var frames = 0
        var totalMs = 0
        var width = 0
        var height = 0
        var firstFrame: Bitmap? = null
        GifDecoder.decode(bytes) { frame, delayMs ->
            frames++
            totalMs += delayMs
            width = frame.width
            height = frame.height
            if (firstFrame == null) {
                firstFrame = try {
                    frame.copy(frame.config ?: Bitmap.Config.ARGB_8888, true)
                } catch (_: Exception) {
                    null
                }
            }
        }
        gifBytes = bytes
        gifFrameCount = frames
        gifFirstFrame?.recycle()
        gifFirstFrame = firstFrame
        val info = "GIF: $frames frames, ${width}x$height, loop ${"%.1f".format(totalMs / 1000.0)} s, ${bytes.size / 1024} KB."
        runOnUiThread {
            gifInfoText?.text = info
            refreshGifPreview()
            // Pre-process with the current settings in the background, so the
            // first Send press is served instantly from the conversion cache.
            try {
                val sz = currentScreenSize()
                val mode = fitMode(gifFitPos)
                val nearest = gifPixelToggle?.checked ?: true
                val correction = getCorrection()
                val name = gifSourceName
                bg {
                    try {
                        convertGifCached(bytes, name, sz.width, sz.height, mode, nearest, correction)
                    } catch (_: Exception) {
                    }
                }
            } catch (_: Exception) {
            }
        }
        setStatus(info)
    }

    private fun refreshGifPreview() {
        val src = gifFirstFrame ?: return
        val size = currentScreenSize()
        val correction = getCorrection()
        val mode = fitMode(gifFitPos)
        val nearest = gifPixelToggle?.checked ?: true
        bg {
            try {
                val corrected = ImageConverter.correctedBitmap(src, size.width, size.height, mode, nearest, correction)
                runOnUiThread {
                    gifPreviewBitmap?.recycle()
                    gifPreviewBitmap = corrected
                    gifPreview?.setBitmap(corrected)
                }
            } catch (_: Exception) {
            }
        }
    }

    // ------------------------------------------------------------------ sends

    /** One conversion per cache key at a time: a background pre-warm and a send
     *  racing for the same key share the work instead of doubling it. */
    private val gifConvertInFlight = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.CountDownLatch>()

    /** Disk cache of device-ready GIFs: a GIF sent before with the same source,
     *  panel size, fit mode, pixel scaling and color balance is re-sent
     *  instantly instead of re-converting every frame. */
    private fun convertGifCached(
        src: ByteArray,
        name: String?,
        width: Int,
        height: Int,
        mode: ImageConverter.ResizeMode,
        nearest: Boolean,
        correction: ColorCorrection,
    ): GifConverter.Result {
        val params = listOf(
            "v2", java.util.Arrays.hashCode(src).toLong(), src.size, name ?: "",
            "${width}x$height", mode.name, nearest.toString(), correction.toString(),
        ).joinToString("|")
        val key = java.lang.Integer.toHexString(java.util.Arrays.hashCode(params.toByteArray()))
        val dir = File(cacheDir, "gif-converted").apply { if (!exists()) mkdirs() }
        // The frame count rides in the filename so the status message stays accurate.
        fun readCached(): GifConverter.Result? {
            val cached = dir.listFiles()?.firstOrNull { it.name.startsWith("$key-") } ?: return null
            return try {
                val frames = cached.name.removePrefix("$key-").removeSuffix(".gif").toIntOrNull() ?: 0
                GifConverter.Result(cached.readBytes(), frames)
            } catch (_: Exception) {
                cached.delete()
                null
            }
        }
        fun writeCached(converted: GifConverter.Result) {
            try {
                val out = File(dir, "$key-${converted.frameCount}.gif")
                if (!out.exists()) out.writeBytes(converted.data)
                // Keep the cache bounded: drop oldest files past ~48 MB.
                val files = dir.listFiles()?.sortedBy { it.lastModified() } ?: emptyList()
                var total = files.sumOf { it.length() }
                for (f in files) {
                    if (total <= 48L * 1024 * 1024) break
                    total -= f.length()
                    f.delete()
                }
            } catch (_: Exception) {
            }
        }
        readCached()?.let { return it }
        val latch = java.util.concurrent.CountDownLatch(1)
        val owner = gifConvertInFlight.putIfAbsent(key, latch)
        if (owner != null) {
            // Someone is already converting this exact key (a pre-warm) — wait
            // for their result instead of burning the CPU a second time.
            owner.await(30, java.util.concurrent.TimeUnit.SECONDS)
            readCached()?.let { return it }
        }
        val converted = GifConverter.convert(src, width, height, mode, nearest, correction)
        writeCached(converted)
        if (owner == null) {
            gifConvertInFlight.remove(key, latch)
            latch.countDown()
        }
        return converted
    }

    /** Same disk-cache idea for pictures: converted upload bytes keyed by the
     *  source file and settings, so repeat sends skip decode + convert. */
    private fun convertPictureCached(
        file: File,
        width: Int,
        height: Int,
        mode: ImageConverter.ResizeMode,
        nearest: Boolean,
        correction: ColorCorrection,
        asPng: Boolean,
    ): ByteArray {
        val params = listOf(
            file.name, file.length(), file.lastModified(),
            "${width}x$height", mode.name, nearest.toString(), correction.toString(), asPng.toString(),
        ).joinToString("|")
        val key = java.lang.Integer.toHexString(java.util.Arrays.hashCode(params.toByteArray()))
        val dir = File(cacheDir, "pic-converted").apply { if (!exists()) mkdirs() }
        val cached = File(dir, "$key.bin")
        if (cached.exists()) {
            try {
                return cached.readBytes()
            } catch (_: Exception) {
                cached.delete()
            }
        }
        val bitmap = decodeSampledFromFile(file)
        try {
            val data = ImageConverter.convert(bitmap, width, height, mode, nearest, correction, asPng)
            try {
                if (!cached.exists()) cached.writeBytes(data)
                // Bounded like the GIF cache.
                val files = dir.listFiles()?.sortedBy { it.lastModified() } ?: emptyList()
                var total = files.sumOf { it.length() }
                for (f in files) {
                    if (total <= 24L * 1024 * 1024) break
                    total -= f.length()
                    f.delete()
                }
            } catch (_: Exception) {
            }
            return data
        } finally {
            bitmap.recycle()
        }
    }

    /** Pre-processes a freshly added library item in the background with the
     *  current editor settings, so its first Send (or the auto re-send after a
     *  color-balance change) is served from the conversion cache. */
    private fun preprocessLibraryFile(file: File) {
        try {
            val sz = currentScreenSize()
            val correction = getCorrection()
            val gifMode = fitMode(gifFitPos)
            val gifNearest = gifPixelToggle?.checked ?: true
            val picMode = fitMode(picFitPos)
            val picNearest = picPixelToggle?.checked ?: false
            val asPng = picPngToggle?.checked ?: false
            bg {
                try {
                    if (file.parentFile?.name == "audio") return@bg
                    if (file.extension.equals("gif", ignoreCase = true)) {
                        convertGifCached(file.readBytes(), file.name, sz.width, sz.height, gifMode, gifNearest, correction)
                    } else {
                        convertPictureCached(file, sz.width, sz.height, picMode, picNearest, correction, asPng)
                    }
                } catch (_: Exception) {
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun sendPicture() {
        val src = sourceBitmap
        if (src == null) {
            setStatus("Choose a picture first.")
            return
        }
        val size = currentScreenSize()
        val correction = getCorrection()
        val mode = fitMode(picFitPos)
        val nearest = picPixelToggle?.checked ?: false
        val asPng = picPngToggle?.checked ?: false
        val index = destinationIndex(picDestPos)
        if (index in 0..11) {
            val name = sourceName
            if (name != null) recordSlotItem(index, name)
        }
        beginProgress("Sending picture")
        bg {
            try {
                // Prefer the converted-bytes cache (keyed by the saved library
                // file) so repeat sends skip decode + convert; fall back to the
                // in-memory bitmap when the source never came from the library.
                val libraryFile = sourceName?.takeIf { it.indexOf('/') < 0 }?.let { File(libraryDir(), it) }
                val data = if (libraryFile != null && libraryFile.isFile) {
                    convertPictureCached(libraryFile, size.width, size.height, mode, nearest, correction, asPng)
                } else {
                    ImageConverter.convert(src, size.width, size.height, mode, nearest, correction, asPng)
                }
                val packets = Protocol.createStaticImagePackets(data, ble.blePacketSize, index)
                runOnUiThread { updateProgress(0, packets.size) }
                ble.io {
                    try {
                        if (!ble.isConnected) {
                            endProgress()
                            setStatus("Not connected — scan and connect first.")
                            return@io
                        }
                        val ok = ble.sendUploadPackets(packets) { done, total -> updateProgress(done, total) }
                        endProgress()
                        setStatus(
                            when {
                                ok -> "Picture sent."
                                ble.uploadCancelled -> "Picture upload cancelled."
                                else -> "Picture upload failed — the display did not confirm it."
                            }
                        )
                        if (ok) resendLast = { sendPicture() }
                    } catch (e: Exception) {
                        endProgress()
                        setStatus("Picture failed: ${e.message}")
                    }
                }
            } catch (e: Exception) {
                endProgress()
                setStatus("Picture failed: ${e.message}")
            }
        }
    }

    private fun sendGif() {
        val src = gifBytes
        if (src == null) {
            setStatus("Choose a GIF first.")
            return
        }
        val size = currentScreenSize()
        val correction = getCorrection()
        val mode = fitMode(gifFitPos)
        val nearest = gifPixelToggle?.checked ?: true
        val index = destinationIndex(gifDestPos)
        if (index in 0..11) {
            val name = gifSourceName
            if (name != null) recordSlotItem(index, name)
        }
        beginProgress("Sending GIF")
        bg {
            try {
                val converted = convertGifCached(src, gifSourceName, size.width, size.height, mode, nearest, correction)
                val packets = Protocol.createGifPackets(converted.data, ble.blePacketSize, index)
                runOnUiThread { updateProgress(0, packets.size) }
                ble.io {
                    try {
                        if (!ble.isConnected) {
                            endProgress()
                            setStatus("Not connected — scan and connect first.")
                            return@io
                        }
                        val ok = ble.sendUploadPackets(packets) { done, total -> updateProgress(done, total) }
                        endProgress()
                        setStatus(
                            when {
                                ok -> "GIF sent: ${converted.frameCount} frames, ${converted.data.size / 1024} KB."
                                ble.uploadCancelled -> "GIF upload cancelled."
                                else -> "GIF upload failed — the display did not confirm it."
                            }
                        )
                        if (ok) resendLast = { sendGif() }
                    } catch (e: Exception) {
                        endProgress()
                        setStatus("GIF failed: ${e.message}")
                    }
                }
            } catch (e: Exception) {
                endProgress()
                setStatus("GIF failed: ${e.message}")
            }
        }
    }

    private fun sendText() {
        val text = textInputView?.text?.toString() ?: ""
        if (text.isEmpty()) {
            setStatus("Type a text first.")
            return
        }
        val mode = textModePos
        val colorMode = textColorPos
        val speed = textSpeedRow?.value ?: 95
        val large = textLargeToggle?.checked ?: false
        val correction = getCorrection()
        val rgbColor = correctedChosenColor()
        val whiteBalanced = correction.applyToRgb(255, 255, 255)
        beginProgress("Sending text")
        bg {
            try {
                val bitmaps = TextRenderer.renderTextBitmaps(text, large)
                val color = if (colorMode == 1) rgbColor else whiteBalanced
                val packet = Protocol.textCommand(
                    bitmaps, text.length, mode, speed, colorMode, color,
                    textBgMode = 0, textBgColor = intArrayOf(0, 0, 0),
                )
                ble.io {
                    try {
                        if (!ble.isConnected) {
                            endProgress()
                            setStatus("Not connected — scan and connect first.")
                            return@io
                        }
                        val ok = ble.sendBytesBlocking(packet)
                        endProgress()
                        setStatus(if (ok) "Text sent." else "Text could not be sent.")
                        if (ok) resendLast = { sendText() }
                    } catch (e: Exception) {
                        endProgress()
                        setStatus("Text failed: ${e.message}")
                    }
                }
            } catch (e: Exception) {
                endProgress()
                setStatus("Text failed: ${e.message}")
            }
        }
    }

    private fun sendClock() {
        val style = clockStylePos
        val date = clockDateToggle?.checked ?: true
        val h24 = clock24Toggle?.checked ?: true
        val c = correctedChosenColor()
        if (!requireConnected()) return
        ble.io {
            try {
                ble.sendCommand(Protocol.setTimeCommand(), waitForAck = false)
                val ok = ble.sendCommand(Protocol.clockCommand(style, date, h24, c[0], c[1], c[2]))
                setStatus(if (ok) "Clock shown." else "Clock sent (no/rejected ack).")
            } catch (e: Exception) {
                setStatus("Clock failed: ${e.message}")
            }
        }
    }

    private fun sendDrawing(auto: Boolean = false) {
        val view = drawingView
        if (view == null) {
            if (!auto) setStatus("Canvas is not ready yet.")
            return
        }
        val byColor = mutableMapOf<Int, MutableList<Pair<Int, Int>>>()
        val cells = view.cells
        for (x in cells.indices) {
            for (y in cells[x].indices) {
                val color = cells[x][y]
                if (color != Color.BLACK) byColor.getOrPut(color) { mutableListOf() }.add(x to y)
            }
        }
        for ((x, y) in view.erasedCells.toList()) {
            byColor.getOrPut(Color.BLACK) { mutableListOf() }.add(x to y)
        }
        if (byColor.isEmpty()) {
            if (!auto) setStatus("Nothing to send — draw something first (or erase something that was sent).")
            return
        }
        if (auto) {
            if (!ble.isConnected) return
        } else if (!requireConnected()) return
        if (!auto) beginProgress("Sending drawing")
        ble.io {
            try {
                var ok = true
                var sent = 0
                val total = byColor.values.sumOf { it.size }
                for ((color, points) in byColor) {
                    val commands = Protocol.graffitiCommands(Color.red(color), Color.green(color), Color.blue(color), points)
                    for (cmd in commands) {
                        if (ble.uploadCancelled) {
                            endProgress()
                            setStatus("Drawing send cancelled.")
                            return@io
                        }
                        if (!ble.sendCommand(cmd)) ok = false
                        sent += points.size
                        runOnUiThread { updateProgress(sent.coerceAtMost(total), total) }
                    }
                }
                if (ok) runOnUiThread { drawingView?.erasedCells?.clear() }
                endProgress()
                setStatus(if (ok) "Drawing sent." else "Drawing sent with problems — see the status above.")
                if (ok) resendLast = { sendDrawing() }
            } catch (e: Exception) {
                endProgress()
                setStatus("Drawing failed: ${e.message}")
            }
        }
    }

    private fun saveDrawingToLibrary() {
        val view = drawingView ?: return
        val gridW = view.gridWidth
        val gridH = view.gridHeight
        val bmp = Bitmap.createBitmap(gridW, gridH, Bitmap.Config.ARGB_8888)
        val pixels = IntArray(gridW * gridH)
        for (x in 0 until gridW) {
            for (y in 0 until gridH) {
                pixels[y * gridW + x] = view.cells[x][y]
            }
        }
        bmp.setPixels(pixels, 0, gridW, 0, 0, gridW, gridH)
        bg {
            try {
                val out = ByteArrayOutputStream()
                bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
                val saved = saveToLibrary(out.toByteArray(), "drawing.png")
                refreshLibrary()
                preprocessLibraryFile(saved)
                setStatus("Drawing saved to My Material (Model tab).")
            } catch (e: Exception) {
                setStatus("Could not save the drawing: ${e.message}")
            } finally {
                bmp.recycle()
            }
        }
    }

    private fun sendAlarm() {
        val slot = alarmSlotPos
        val hour = alarmHourRow?.value ?: 7
        val minute = alarmMinRow?.value ?: 30
        val weekdays = alarmWeekdays.toSet()
        val ring = RING_DURATIONS[alarmRingPos]
        val buzzer = alarmBuzzerToggle?.checked ?: true
        val srcGif = gifBytes
        val srcBitmap = sourceBitmap
        if (srcGif == null && srcBitmap == null) {
            setStatus("Choose a picture or a GIF first (Picture / Animation editor).")
            return
        }
        val size = currentScreenSize()
        val correction = getCorrection()
        val nearest = gifPixelToggle?.checked ?: true
        if (!requireConnected()) return
        beginProgress("Setting alarm")
        bg {
            try {
                val gifData: ByteArray = when {
                    srcGif != null -> convertGifCached(
                        srcGif, gifSourceName, size.width, size.height,
                        ImageConverter.ResizeMode.FIT, nearest, correction,
                    ).data
                    else -> {
                        val corrected = ImageConverter.correctedBitmap(
                            srcBitmap!!, size.width, size.height,
                            ImageConverter.ResizeMode.FIT, nearest, correction,
                        )
                        try {
                            GifConverter.encodeStill(corrected)
                        } finally {
                            corrected.recycle()
                        }
                    }
                }
                val packets = Protocol.createAlarmPackets(
                    gifData, slot, Protocol.alarmFlags(true, weekdays), hour, minute, ring, buzzer, ble.blePacketSize,
                )
                runOnUiThread { updateProgress(0, packets.size) }
                ble.io {
                    try {
                        if (!ble.isConnected) {
                            endProgress()
                            setStatus("Not connected — scan and connect first.")
                            return@io
                        }
                        // the device only rings at the real time, and it loses it without power
                        ble.sendCommand(Protocol.setTimeCommand(), waitForAck = false)
                        val ok = ble.sendUploadPackets(packets) { done, total -> updateProgress(done, total) }
                        endProgress()
                        setStatus(
                            when {
                                ok -> "Alarm set for %02d:%02d (slot %d). It shows a preview now.".format(hour, minute, slot)
                                ble.uploadCancelled -> "Alarm upload cancelled."
                                else -> "Alarm upload failed — the display did not confirm it."
                            }
                        )
                    } catch (e: Exception) {
                        endProgress()
                        setStatus("Alarm failed: ${e.message}")
                    }
                }
            } catch (e: Exception) {
                endProgress()
                setStatus("Alarm failed: ${e.message}")
            }
        }
    }

    // ------------------------------------------------------------------ cloud

    private fun fetchCloudPage(pageToFetch: Int) {
        if (cloudFetching) {
            setStatus("A cloud fetch is already running…")
            return
        }
        val category = CloudGallery.CATEGORIES.getOrNull(cloudCategoryPos)?.first ?: return
        val sz = currentScreenSize()
        // Cached page (from an earlier visit or the background prefetch): instant, no progress bar.
        cloudListCache[cloudListKey(category, pageToFetch, sz.width, sz.height)]?.let { cached ->
            cloudItems = cached.items
            cloudPageNumber = cached.page
            cloudTotalPages = cached.totalPages
            cloudPageLabel?.text = "${cached.page}/${cached.totalPages} · ${cached.totalCount}"
            cloudAdapter?.notifyDataSetChanged()
            cloudGridView?.setSelection(0)
            loadCloudThumbnails(cached.items)
            maybeStartCloudPrefetch()
            return
        }
        // Not cached — fetch from vendor (rate-limited). The page label is the
        // only loading indicator; no progress strip for a list request.
        cloudFetching = true
        cloudPageLabel?.text = "…"
        bg {
            try {
                val result = CloudGallery.listItems(category, sz.width, sz.height, pageToFetch)
                cloudItems = result.items
                cloudPageNumber = result.page
                cloudTotalPages = result.totalPages
                cloudListCache[cloudListKey(category, pageToFetch, sz.width, sz.height)] = result
                runOnUiThread {
                    cloudPageLabel?.text = "${result.page}/${result.totalPages} · ${result.totalCount}"
                    cloudAdapter?.notifyDataSetChanged()
                    cloudGridView?.setSelection(0)
                    cloudFetching = false
                    if (result.items.isNotEmpty()) loadCloudThumbnails(result.items)
                    maybeStartCloudPrefetch()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    cloudFetching = false
                    cloudPageLabel?.text = "Could not load"
                }
                setStatus("Cloud gallery failed: ${e.message}")
            }
        }
    }

    private fun decodeCloudPreview(bytes: ByteArray): Bitmap? {
        val gif = bytes.size >= 6 && bytes[0] == 'G'.code.toByte() && bytes[1] == 'I'.code.toByte()
        var frame: Bitmap? = null
        if (gif) {
            try {
                GifDecoder.decode(bytes) { bitmap, _ ->
                    if (frame == null) frame = bitmap.copy(Bitmap.Config.ARGB_8888, false)
                }
            } catch (_: Exception) {
            }
        } else {
            frame = try {
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            } catch (_: Exception) {
                null
            }
        }
        val src = frame ?: return null
        // Square 96px thumbnail, nearest-neighbor to keep pixels crisp; bake a subtle grid
        // aligned to the animation's real pixel size so previews read as an LED matrix.
        val cols = src.width
        val rows = src.height
        val wanted = 96
        val out = Bitmap.createBitmap(wanted, wanted, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val paint = Paint().apply { isFilterBitmap = false }
        val scale = minOf(wanted.toFloat() / cols, wanted.toFloat() / rows)
        val drawW = (cols * scale).toInt().coerceAtLeast(1)
        val drawH = (rows * scale).toInt().coerceAtLeast(1)
        val left = (wanted - drawW) / 2
        val top = (wanted - drawH) / 2
        canvas.drawBitmap(src, null, Rect(left, top, left + drawW, top + drawH), paint)
        frame.recycle()
        return addCloudGrid(out, cols, rows, left.toFloat(), top.toFloat(), drawW, drawH)
    }

    /** Faint grid lines over the cached 96px thumbnail, aligned to the animation's pixel cells. */
    private fun addCloudGrid(bitmap: Bitmap, cols: Int, rows: Int, left: Float, top: Float, drawW: Int, drawH: Int): Bitmap {
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(28, 0, 0, 0)
            strokeWidth = 1f
        }
        val cell = minOf(drawW.toFloat() / cols, drawH.toFloat() / rows)
        // Skip lines when cells get too small to distinguish (64x64 -> every other cell).
        val skip = maxOf(1, (4f / cell).toInt())
        for (i in skip until cols step skip) {
            val x = left + i * cell
            canvas.drawLine(x, top, x, top + drawH, paint)
        }
        for (j in skip until rows step skip) {
            val y = top + j * cell
            canvas.drawLine(left, y, left + drawW, y, paint)
        }
        return bitmap
    }

    /** Disk cache for cloud preview thumbnails — survives restarts, so repeat
     *  visits of a category show previews instantly instead of re-downloading
     *  every animation (the vendor API is rate-limited to ~1 request/second).
     *  Versioned directory: previews with the old fixed grid are simply ignored
     *  and regenerated on the first visit; "Update previews" rebuilds them all. */
    private fun cloudThumbDir(): File = File(cacheDir, CLOUD_THUMB_DIR).apply { if (!exists()) mkdirs() }

    private fun cloudThumbFile(fileId: Long): File = File(cloudThumbDir(), "$fileId.png")

    private fun cloudCacheSummary(): String {
        val thumbs = File(cacheDir, CLOUD_THUMB_DIR).listFiles()?.size ?: 0
        val raw = File(cacheDir, "cloud-raw").listFiles()?.size ?: 0
        val legacy = File(cacheDir, CLOUD_THUMB_LEGACY_DIR).listFiles()?.size ?: 0
        return "$thumbs previews · $raw animation files" +
            if (legacy > 0) " · $legacy outdated previews" else ""
    }

    private fun refreshCloudCacheSummary() {
        runOnUiThread { settingsCloudCacheText?.text = cloudCacheSummary() }
    }

    /** Rebuilds every cached preview with the current grid using the cached vendor bytes — no network needed. */
    private fun updateCloudThumbCache() {
        setStatus("Updating cloud previews…")
        cloudPreviewExecutor.execute {
            var rebuilt = 0
            var failed = 0
            val dir = cloudThumbDir()
            val rawDir = File(cacheDir, "cloud-raw")
            for (file in rawDir.listFiles() ?: emptyArray()) {
                val dot = file.name.lastIndexOf('.')
                if (dot <= 0) continue
                val id = file.name.substring(0, dot).toLongOrNull() ?: continue
                try {
                    val preview = decodeCloudPreview(file.readBytes())
                    if (preview == null) {
                        failed++
                    } else {
                        java.io.FileOutputStream(File(dir, "$id.png")).use { out ->
                            preview.compress(Bitmap.CompressFormat.PNG, 100, out)
                        }
                        cloudThumbCache.put(id, preview)
                        rebuilt++
                    }
                } catch (_: Exception) {
                    failed++
                }
            }
            val legacy = File(cacheDir, CLOUD_THUMB_LEGACY_DIR)
            if (legacy.exists()) legacy.deleteRecursively()
            runOnUiThread {
                settingsCloudCacheText?.text = cloudCacheSummary()
                cloudAdapter?.notifyDataSetChanged()
                setStatus("Updated $rebuilt cloud previews${if (failed > 0) ", $failed failed" else ""}.")
            }
        }
    }

    /** Drops all on-disk and in-memory cloud caches; pages and previews re-download on demand. */
    private fun clearCloudCache() {
        for (name in listOf(CLOUD_THUMB_DIR, CLOUD_THUMB_LEGACY_DIR, "cloud-raw")) {
            File(cacheDir, name).deleteRecursively()
        }
        cloudThumbCache.evictAll()
        cloudRawCache.evictAll()
        cloudListCache.clear()
        cloudPrefetchStarted = false
        refreshCloudCacheSummary()
        cloudAdapter?.notifyDataSetChanged()
        setStatus("Cloud cache cleared.")
    }

    /** Vendor file bytes cached on disk so sends work offline/instantly. */
    private fun cloudRawFile(item: CloudGallery.Item): File {
        val dir = File(cacheDir, "cloud-raw")
        if (!dir.exists()) dir.mkdirs()
        return File(dir, "${item.fileId}.${item.format.ifEmpty { "gif" }}")
    }

    private fun saveCloudRaw(item: CloudGallery.Item, bytes: ByteArray) {
        try {
            cloudRawFile(item).writeBytes(bytes)
        } catch (_: Exception) {
        }
    }

    private fun cloudRawBytes(item: CloudGallery.Item): ByteArray? {
        val file = cloudRawFile(item)
        if (!file.exists()) return null
        return try {
            file.readBytes()
        } catch (_: Exception) {
            null
        }
    }

    private fun cloudListKey(category: String, page: Int, w: Int, h: Int) =
        "$category:$page:${w}x$h"

    /**
     * Walks every category and page in the background (rate-limited by the
     * vendor API), caching the lists and each animation's thumbnail + raw file
     * on disk — so browsing any category later is instant. Runs once per
     * app session; a fully cached library costs only a few list requests.
     */
    private fun maybeStartCloudPrefetch() {
        if (cloudPrefetchStarted) return
        cloudPrefetchStarted = true
        cloudPrefetchExecutor.execute {
            val sz = currentScreenSize()
            var consecutiveFailures = 0
            for ((_, categoryPair) in CloudGallery.CATEGORIES.withIndex()) {
                if (consecutiveFailures >= 5) return@execute
                val category = categoryPair.first
                var page = 1
                var totalPages = 1
                while (page <= totalPages && consecutiveFailures < 5) {
                    val key = cloudListKey(category, page, sz.width, sz.height)
                    val cached = cloudListCache[key]
                    val result = cached ?: try {
                        CloudGallery.listItems(category, sz.width, sz.height, page)
                    } catch (_: Exception) {
                        null
                    }
                    if (result == null) {
                        consecutiveFailures++
                        page++
                        continue
                    }
                    consecutiveFailures = 0
                    if (cached == null) cloudListCache[key] = result
                    totalPages = result.totalPages
                    for (item in result.items) {
                        if (cloudThumbFile(item.fileId).exists()) continue
                        try {
                            val bytes = cloudRawBytes(item) ?: CloudGallery.download(item)
                            saveCloudRaw(item, bytes)
                            val preview = decodeCloudPreview(bytes) ?: continue
                            cloudThumbCache.put(item.fileId, preview)
                            try {
                                java.io.FileOutputStream(cloudThumbFile(item.fileId)).use { out ->
                                    preview.compress(Bitmap.CompressFormat.PNG, 100, out)
                                }
                            } catch (_: Exception) {
                            }
                        } catch (_: Exception) {
                        }
                    }
                    page++
                }
            }
        }
    }

    private fun loadCloudThumbFromDisk(fileId: Long): Bitmap? {
        val file = cloudThumbFile(fileId)
        if (!file.exists()) return null
        return try {
            val bmp = BitmapFactory.decodeFile(file.absolutePath) ?: return null
            cloudThumbCache.put(fileId, bmp)
            bmp
        } catch (_: Exception) {
            null
        }
    }

    private fun loadCloudThumbnails(items: List<CloudGallery.Item>) {
        val generation = ++cloudThumbGeneration
        val pending = items.filter {
            cloudThumbCache.get(it.fileId) == null && !cloudThumbFile(it.fileId).exists()
        }
        if (pending.isEmpty()) return
        cloudPreviewExecutor.execute {
            for (item in pending) {
                if (generation != cloudThumbGeneration) return@execute
                try {
                    val cached = cloudRawCache.get(item.fileId)
                    val bytes = cached ?: cloudRawBytes(item) ?: CloudGallery.download(item)
                    if (cached == null) {
                        cloudRawCache.put(item.fileId, bytes)
                        saveCloudRaw(item, bytes)
                    }
                    val preview = decodeCloudPreview(bytes) ?: continue
                    cloudThumbCache.put(item.fileId, preview)
                    try {
                        java.io.FileOutputStream(cloudThumbFile(item.fileId)).use { out ->
                            preview.compress(Bitmap.CompressFormat.PNG, 100, out)
                        }
                    } catch (_: Exception) {
                    }
                    if (generation == cloudThumbGeneration) {
                        runOnUiThread { cloudAdapter?.notifyDataSetChanged() }
                    }
                } catch (_: Exception) {
                }
            }
        }
    }

    /** Draws frames with nearest-neighbor scaling so pixel art stays sharp. */
    private inner class CrispPixelView : ImageView(this) {
        private val paint = Paint().apply { isFilterBitmap = false }

        override fun onDraw(canvas: Canvas) {
            val bitmap = (drawable as? android.graphics.drawable.BitmapDrawable)?.bitmap ?: return
            val scale = minOf(width.toFloat() / bitmap.width, height.toFloat() / bitmap.height)
            val w = bitmap.width * scale
            val h = bitmap.height * scale
            val left = (width - w) / 2f
            val top = (height - h) / 2f
            canvas.drawBitmap(bitmap, null, RectF(left, top, left + w, top + h), paint)
        }
    }

    /** Item popup: crisp animated preview, prev/next, send, save. */
    private fun showCloudItemViewer(startIndex: Int) {
        if (cloudItems.isEmpty()) return
        val index = startIndex.coerceIn(0, cloudItems.lastIndex)
        cloudViewerIndex = index
        val item = cloudItems[index]
        val panel = dialogPanel(
            "Animation #${item.fileId}",
            "${item.width}x${item.height} · ${index + 1}/${cloudItems.size} on this page",
        )

        // Compact square pixel-crisp stage; all four controls share one row below it.
        val side = (resources.displayMetrics.widthPixels
            - 2 * PixelTheme.dp(this, 18)
            - 2 * PixelTheme.dp(this, 14))
            .coerceAtMost(PixelTheme.dp(this, 280))
            .coerceAtLeast(PixelTheme.dp(this, 150))
        val stage = FrameLayout(this).apply {
            background = PixelBevelDrawable(Color.rgb(22, 37, 62))
            clipToOutline = true
            layoutParams = LinearLayout.LayoutParams(side, side).apply {
                topMargin = PixelTheme.dp(this@MainActivity, 6)
                gravity = Gravity.CENTER_HORIZONTAL
            }
        }
        val image = CrispPixelView().apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        cloudViewerImage = image
        stage.addView(image)
        panel.addView(stage)

        val row = horizontalRow(this, 6)
        panel.addView(row)
        val btnHeight = PixelTheme.dp(this, 40)
        fun viewerButton(text: String, fill: Int, weight: Float, onClick: () -> Unit): PixelButton =
            PixelButton(this).apply {
                this.text = text
                contentDescription = text
                setStyle(fill, snow = false)
                textSize = PixelTheme.scaledSp(12.5f)
                isSingleLine = true
                setPadding(PixelTheme.dp(this@MainActivity, 5), 0, PixelTheme.dp(this@MainActivity, 5), 0)
                layoutParams = LinearLayout.LayoutParams(0, btnHeight, weight).apply {
                    leftMargin = PixelTheme.dp(this@MainActivity, 2)
                    rightMargin = PixelTheme.dp(this@MainActivity, 2)
                }
                setOnClickListener { onClick() }
            }
        row.addView(viewerButton("<", PixelTheme.BTN_SECONDARY, 0.55f) {
            showCloudItemViewer((cloudViewerIndex - 1 + cloudItems.size) % cloudItems.size)
        })
        row.addView(viewerButton(">", PixelTheme.BTN_SECONDARY, 0.55f) {
            showCloudItemViewer((cloudViewerIndex + 1) % cloudItems.size)
        })
        row.addView(viewerButton("Send…", PixelTheme.GREEN_DARK, 1.15f) {
            val current = cloudItems.getOrNull(cloudViewerIndex) ?: return@viewerButton
            showCloudItemActions(current)
        })
        row.addView(viewerButton("Save", PixelTheme.BTN_SECONDARY, 1f) {
            saveCloudItemToLibrary(item)
        })

        showOverlay(panel)
        val cachedFrames = cloudViewerFrameCache.get(item.fileId)
        if (cachedFrames != null) {
            playCloudFrames(image, cachedFrames, 0)
        } else {
            startCloudViewerAnimation(item)
        }
    }

    private fun stopCloudViewerAnimation() {
        cloudViewerPlayRunnable?.let { mainHandler.removeCallbacks(it) }
        cloudViewerPlayRunnable = null
    }

    private fun startCloudViewerAnimation(item: CloudGallery.Item) {
        stopCloudViewerAnimation()
        val image = cloudViewerImage ?: return
        val cachedFrames = cloudViewerFrameCache.get(item.fileId)
        if (cachedFrames != null) {
            playCloudFrames(image, cachedFrames, 0)
            return
        }
        image.setImageBitmap(null)
        val wantedId = item.fileId
        bg {
            try {
                val bytes = cloudRawCache.get(wantedId) ?: cloudRawBytes(item) ?: CloudGallery.download(item)
                cloudRawCache.put(wantedId, bytes)
                if (bytes.size >= 6 && bytes[0] == 'G'.code.toByte() && bytes[1] == 'I'.code.toByte()) {
                    val frames = mutableListOf<Pair<Bitmap, Int>>()
                    GifDecoder.decode(bytes) { bmp, delayMs ->
                        frames.add(bmp.copy(Bitmap.Config.ARGB_8888, false) to delayMs)
                    }
                    if (frames.isNotEmpty()) {
                        cloudViewerFrameCache.put(wantedId, frames)
                        runOnUiThread {
                            val current = cloudItems.getOrNull(cloudViewerIndex)
                            if (current?.fileId == wantedId && cloudViewerImage === image) {
                                playCloudFrames(image, frames, 0)
                            }
                        }
                        return@bg
                    }
                }
                val still = try {
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                } catch (_: Exception) {
                    null
                }
                if (still != null) {
                    runOnUiThread {
                        val current = cloudItems.getOrNull(cloudViewerIndex)
                        if (current?.fileId == wantedId && cloudViewerImage === image) {
                            image.setImageBitmap(still)
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun playCloudFrames(image: ImageView, frames: List<Pair<Bitmap, Int>>, startAt: Int) {
        if (frames.isEmpty()) return
        stopCloudViewerAnimation()
        val index = startAt % frames.size
        image.setImageBitmap(frames[index].first)
        val delayMs = frames[index].second.coerceIn(20, 1000).toLong()
        val next = Runnable { playCloudFrames(image, frames, index + 1) }
        cloudViewerPlayRunnable = next
        mainHandler.postDelayed(next, delayMs)
    }

    private fun saveCloudItemToLibrary(item: CloudGallery.Item) {
        setStatus("Saving animation #${item.fileId}…")
        bg {
            try {
                val bytes = cloudRawCache.get(item.fileId) ?: cloudRawBytes(item) ?: CloudGallery.download(item)
                cloudRawCache.put(item.fileId, bytes)
                val file = saveToLibrary(bytes, "cloud-${item.fileId}.${item.format.ifEmpty { "gif" }}")
                runOnUiThread {
                    refreshLibrary()
                    setStatus("Saved ${file.name} to My Material.")
                    preprocessLibraryFile(file)
                }
            } catch (e: Exception) {
                runOnUiThread { setStatus("Save failed: ${e.message}") }
            }
        }
    }

    private fun showCloudItemActions(item: CloudGallery.Item) {
        showChoiceDialog(
            "Animation #${item.fileId}",
            DEST_OPTIONS,
            0,
        ) { picked ->
            downloadCloudAndSend(item, picked)
        }
    }

    private fun downloadCloudAndSend(item: CloudGallery.Item, slotPos: Int) {
        val size = currentScreenSize()
        val correction = getCorrection()
        val index = destinationIndex(slotPos)
        if (index in 0..11) recordSlotItem(index, "c:${item.fileId}")
        beginProgress("Downloading cloud animation #${item.fileId}…")
        bg {
            try {
                val bytes = cloudRawCache.get(item.fileId) ?: cloudRawBytes(item) ?: CloudGallery.download(item)
                cloudRawCache.put(item.fileId, bytes)
                try {
                    saveToLibrary(bytes, "cloud-${item.fileId}.${item.format.ifEmpty { "gif" }}")
                    refreshLibrary()
                } catch (_: Exception) {
                }
                if (!ble.isConnected) {
                    endProgress()
                    setStatus("Downloaded, but not connected — scan and connect, then send it from My Material.")
                    return@bg
                }
                runOnUiThread {
                    progressLabelBase = "Sending cloud animation"
                    progressLabelView?.text = "Sending cloud animation…"
                }
                val converted = convertGifCached(
                    bytes, "cloud-${item.fileId}", size.width, size.height,
                    ImageConverter.ResizeMode.FIT, nearest = true, correction,
                )
                val packets = Protocol.createGifPackets(converted.data, ble.blePacketSize, index)
                runOnUiThread { updateProgress(0, packets.size) }
                ble.io {
                    try {
                        if (!ble.isConnected) {
                            endProgress()
                            setStatus("Not connected — scan and connect first.")
                            return@io
                        }
                        val ok = ble.sendUploadPackets(packets) { done, total -> updateProgress(done, total) }
                        endProgress()
                        setStatus(
                            when {
                                ok -> "Cloud animation sent: ${converted.frameCount} frames, ${converted.data.size / 1024} KB."
                                ble.uploadCancelled -> "Cloud upload cancelled."
                                else -> "Cloud animation upload failed — the display did not confirm it."
                            }
                        )
                        if (ok) resendLast = { downloadCloudAndSend(item, slotPos) }
                    } catch (e: Exception) {
                        endProgress()
                        setStatus("Cloud send failed: ${e.message}")
                    }
                }
            } catch (e: Exception) {
                endProgress()
                setStatus("Cloud send failed: ${e.message}")
            }
        }
    }

    // ------------------------------------------------------------------ library

    private fun libraryDir(): File {
        val dir = getExternalFilesDir("library") ?: File(filesDir, "library")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    private fun audioDir(): File {
        val dir = File(libraryDir(), "audio")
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

    private fun queryDisplayName(uri: Uri): String? {
        try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val name = cursor.getString(0)
                    if (!name.isNullOrBlank()) return name
                }
            }
        } catch (_: Exception) {
        }
        return null
    }

    private fun looksLikeSyntheticPickerName(name: String): Boolean =
        name.matches(Regex("^\\d+(\\.[A-Za-z0-9]+)?$"))

    private fun displayNameFor(uri: Uri): String {
        // The Android photo picker answers DISPLAY_NAME with a synthetic "<id>.png"
        // for picker URIs (content://media/picker/...). Resolve the backing MediaStore
        // URI / row first so picked files keep their real names in My Material and
        // in the editor.
        val direct = queryDisplayName(uri)
        val pickerUri = uri.path?.contains("/picker/") == true
        if (!pickerUri && !direct.isNullOrBlank() && !looksLikeSyntheticPickerName(direct)) {
            return direct
        }
        val mediaUri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && pickerUri) {
            try {
                MediaStore.getMediaUri(applicationContext, uri)
            } catch (_: Exception) {
                null
            }
        } else null
        if (mediaUri != null) {
            val name = queryDisplayName(mediaUri)
            if (!name.isNullOrBlank() && !looksLikeSyntheticPickerName(name)) return name
        }
        val id = (mediaUri ?: uri).lastPathSegment?.substringAfterLast('/')?.toLongOrNull()
        if (id != null) {
            val bases = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                listOf(
                    MediaStore.Files.getContentUri("external"),
                    MediaStore.Images.Media.getContentUri("external"),
                    MediaStore.Video.Media.getContentUri("external"),
                    MediaStore.Audio.Media.getContentUri("external"),
                )
            } else {
                listOf(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                )
            }
            for (base in bases) {
                try {
                    contentResolver.query(
                        android.content.ContentUris.withAppendedId(base, id),
                        arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null,
                    )?.use { cursor ->
                        if (cursor.moveToFirst()) {
                            val name = cursor.getString(0)
                            if (!name.isNullOrBlank()) return name
                        }
                    }
                } catch (_: Exception) {
                }
            }
        }
        if (!direct.isNullOrBlank()) return direct
        return uri.lastPathSegment?.substringAfterLast('/') ?: "media"
    }

    private fun classify(file: File): String {
        val inAudio = file.parentFile?.name == "audio"
        if (inAudio) return "AUDIO"
        return when {
            file.extension.equals("gif", ignoreCase = true) -> "GIF"
            file.name.contains("drawing", ignoreCase = true) -> "DRAWING"
            else -> "PICTURE"
        }
    }

    private fun refreshLibrary() {
        bg {
            val imageExts = setOf("png", "jpg", "jpeg", "gif", "webp", "bmp")
            val audioExts = setOf("mp3", "m4a", "aac", "ogg", "wav", "flac")
            val images = libraryDir().listFiles()
                ?.filter { it.isFile && it.extension.lowercase(Locale.ROOT) in imageExts }
                ?: emptyList()
            val audios = audioDir().listFiles()
                ?.filter { it.isFile && it.extension.lowercase(Locale.ROOT) in audioExts }
                ?: emptyList()
            val all = (images + audios).sortedByDescending { it.lastModified() }
            runOnUiThread {
                libraryItems = all
                applyLibraryFilter()
            }
        }
    }

    private fun applyLibraryFilter() {
        libraryShown = libraryItems
            .map { LibraryEntry(it, classify(it)) }
            .filter { libraryFilter == "ALL" || it.kind == libraryFilter }
        libraryAdapter?.notifyDataSetChanged()
        libraryCountText?.text = if (libraryFilter == "ALL") {
            "${libraryShown.size} item(s)"
        } else {
            "${libraryShown.size} of ${libraryItems.size} item(s)"
        }
        libraryEmptyText?.visibility = if (libraryShown.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun showLibraryItemActions(entry: LibraryEntry) {
        val items = mutableListOf<ActionItem>()
        when (entry.kind) {
            "AUDIO" -> items.add(ActionItem("Play in Rhythm") {
                loadAudioFile(entry.file)
                showTab(3)
            })
            "GIF" -> {
                items.add(ActionItem("Use as GIF") { useAsGif(entry.file) })
                items.add(ActionItem("Use as picture") { useAsPicture(entry.file) })
            }
            else -> items.add(ActionItem("Use as picture") { useAsPicture(entry.file) })
        }
        items.add(ActionItem("Delete", danger = true) {
            showConfirmDialog(
                "Delete ${entry.file.name}?",
                "This removes the file from My Material. The panel is not changed.",
                "Delete",
            ) {
                bg {
                    val deleted = entry.file.delete()
                    refreshLibrary()
                    setStatus(if (deleted) "Deleted ${entry.file.name}." else "Could not delete ${entry.file.name}.")
                }
            }
        })
        showActionSheet(
            entry.file.name,
            "${entry.kind.lowercase(Locale.ROOT)} · ${entry.file.length() / 1024} KB",
            items,
        )
    }

    private fun useAsPicture(file: File) {
        setStatus("Loading ${file.name}…")
        bg {
            try {
                val bmp = decodeSampledFromFile(file)
                preprocessLibraryFile(file)
                runOnUiThread {
                    sourceBitmap?.recycle()
                    sourceBitmap = bmp
                    sourceName = file.name
                    picInfoText?.text = "Picture: ${file.name} (${bmp.width}x${bmp.height})"
                    schedulePreviewRefresh()
                    openScreen(SCREEN_PICTURE)
                    setStatus("Loaded ${file.name} — Picture editor open, press Send picture.")
                }
            } catch (e: Exception) {
                setStatus("Could not load ${file.name}: ${e.message}")
            }
        }
    }

    private fun useAsGif(file: File) {
        setStatus("Loading ${file.name}…")
        gifSourceName = file.name
        bg {
            try {
                require(file.extension.equals("gif", ignoreCase = true)) { "that file is not a GIF" }
                val bytes = file.readBytes()
                require(bytes.size <= 20 * 1024 * 1024) { "GIF is larger than 20 MB" }
                loadGifBytes(bytes)
                runOnUiThread { openScreen(SCREEN_GIF) }
            } catch (e: Exception) {
                setStatus("Could not load ${file.name} as GIF: ${e.message}")
            }
        }
    }

    /** Disk cache of first-frame thumbnails shared by My Material and Slots. */
    private val libraryThumbInFlight = java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<String, Boolean>())

    private fun libraryThumbFile(file: File): File {
        val dir = File(cacheDir, "library-thumbs").apply { if (!exists()) mkdirs() }
        val key = Integer.toHexString("${file.absolutePath}|${file.length()}|${file.lastModified()}".hashCode())
        return File(dir, "$key.png")
    }

    private fun decodeThumbnailCached(file: File): Bitmap? {
        thumbCache[file.absolutePath]?.let { return it }
        val disk = libraryThumbFile(file)
        if (disk.exists()) {
            val bmp = try {
                BitmapFactory.decodeFile(disk.absolutePath)
            } catch (_: Exception) {
                null
            }
            if (bmp != null) {
                thumbCache.put(file.absolutePath, bmp)
                return bmp
            }
            disk.delete()
        }
        val bmp = decodeThumbnail(file) ?: return null
        thumbCache.put(file.absolutePath, bmp)
        try {
            java.io.FileOutputStream(disk).use { bmp.compress(Bitmap.CompressFormat.PNG, 90, it) }
            val files = disk.parentFile?.listFiles()?.sortedBy { it.lastModified() } ?: emptyList()
            var total = files.sumOf { it.length() }
            for (f in files) {
                if (total <= 32L * 1024 * 1024) break
                total -= f.length()
                f.delete()
            }
        } catch (_: Exception) {
        }
        return bmp
    }

    private fun decodeThumbnail(file: File): Bitmap? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= 144) sample *= 2
            val options = BitmapFactory.Options().apply { inSampleSize = sample }
            val decoded = BitmapFactory.decodeFile(file.absolutePath, options) ?: return null
            // Aspect-preserving downscale (a forced 144x144 stretches every
            // non-square picture, which showed as distorted grid thumbs).
            val side = maxOf(decoded.width, decoded.height)
            if (side <= 144) {
                decoded
            } else {
                val scale = 144f / side
                val scaled = Bitmap.createScaledBitmap(
                    decoded,
                    (decoded.width * scale).toInt().coerceAtLeast(1),
                    (decoded.height * scale).toInt().coerceAtLeast(1),
                    true,
                )
                if (scaled !== decoded) decoded.recycle()
                scaled
            }
        } catch (_: Exception) {
            null
        }
    }

    // ------------------------------------------------------------------ music player

    private fun loadAudio(uri: Uri) {
        setStatus("Loading music file…")
        bg {
            try {
                val name = displayNameFor(uri)
                val file = copyUriToLibrary(uri, name, audioDir())
                    ?: throw IllegalArgumentException("the music file could not be read")
                val (title, artist, durationMs) = audioMeta(file, name)
                runOnUiThread { setupMediaPlayer(file, title, artist, durationMs) }
            } catch (e: Exception) {
                setStatus("Could not load that music file: ${e.message}")
            }
        }
    }

    private fun loadAudioFile(file: File) {
        setStatus("Loading ${file.name}…")
        bg {
            try {
                val (title, artist, durationMs) = audioMeta(file, file.name)
                runOnUiThread { setupMediaPlayer(file, title, artist, durationMs) }
            } catch (e: Exception) {
                setStatus("Could not load ${file.name}: ${e.message}")
            }
        }
    }

    private fun audioMeta(file: File, fallback: String): Triple<String, String, Long> {
        var title = fallback
        var artist = ""
        var durationMs = 0L
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(file.absolutePath)
            title = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE) ?: fallback
            artist = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST) ?: ""
            durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        } catch (_: Exception) {
        } finally {
            retriever.release()
        }
        return Triple(title, artist, durationMs)
    }

    private data class DeviceTrack(val uri: Uri, val title: String, val artist: String, val durationMs: Long)

    private fun ensureMusicAccess() {
        if (deviceTracks.isNotEmpty() || musicAccessChecked) return
        musicAccessChecked = true
        val permission = if (Build.VERSION.SDK_INT >= 33) {
            Manifest.permission.READ_MEDIA_AUDIO
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }
        if (checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(permission), REQUEST_MUSIC)
            return
        }
        refreshDeviceMusic()
    }

    private fun refreshDeviceMusic() {
        bg {
            val found = mutableListOf<DeviceTrack>()
            try {
                val projection = arrayOf(
                    MediaStore.Audio.Media._ID,
                    MediaStore.Audio.Media.TITLE,
                    MediaStore.Audio.Media.ARTIST,
                    MediaStore.Audio.Media.DURATION,
                )
                contentResolver.query(
                    MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                    projection,
                    null,
                    null,
                    "${MediaStore.Audio.Media.TITLE} ASC",
                )?.use { cursor ->
                    while (cursor.moveToNext()) {
                        val id = cursor.getLong(0)
                        val uri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id)
                        found.add(
                            DeviceTrack(
                                uri,
                                cursor.getString(1)?.takeIf { it.isNotBlank() } ?: "Track",
                                cursor.getString(2) ?: "",
                                cursor.getLong(3),
                            )
                        )
                    }
                }
            } catch (_: Exception) {
            }
            runOnUiThread {
                deviceTracks = found
                musicCountLabel?.text = "${found.size} track(s)"
                musicEmptyText?.visibility = if (found.isEmpty()) View.VISIBLE else View.GONE
                musicAdapter?.notifyDataSetChanged()
            }
        }
    }

    private fun setupMediaPlayerUri(uri: Uri, title: String, artist: String, durationMs: Long) {
        try {
            mediaPlayer?.release()
            val player = MediaPlayer()
            player.setDataSource(this, uri)
            player.prepare()
            player.setOnCompletionListener {
                // A queued completion from an already-replaced player must not
                // overwrite the labels of the newly loaded track.
                if (mediaPlayer !== player) return@setOnCompletionListener
                setPlayerPlaying(false)
                playerSeek?.setValue(playerSeek?.maxValue ?: 0, notify = false)
                setPlayerTime(playerSeek?.maxValue ?: 0, playerSeek?.maxValue ?: 0)
                autoAdvanceMusic()
            }
            mediaPlayer = player
            val actualDuration = if (durationMs > 0) durationMs else player.duration.toLong()
            playerTitleView?.text = title
            playerSubView?.text = artist.ifBlank { title }
            playerSeek?.maxValue = actualDuration.toInt().coerceAtLeast(0)
            playerSeek?.setValue(0, notify = false)
            setPlayerPlaying(false)
            setPlayerTime(0, playerSeek?.maxValue ?: 0)
            schedulePlayerProgress()
            setStatus("Loaded: $title.")
        } catch (e: Exception) {
            setStatus("Could not play that track: ${e.message}")
        }
    }

    private fun playDeviceTrack(index: Int) {
        val track = deviceTracks.getOrNull(index) ?: return
        currentTrackIndex = index
        setupMediaPlayerUri(track.uri, track.title, track.artist, track.durationMs)
        togglePlayPause()
    }

    private fun autoAdvanceMusic() {
        if (deviceTracks.isEmpty()) return
        if (musicRepeat && currentTrackIndex >= 0) {
            playDeviceTrack(currentTrackIndex)
        } else if (musicShuffle && deviceTracks.size > 1) {
            playDeviceTrack((0 until deviceTracks.size).filter { it != currentTrackIndex }.random())
        } else if (currentTrackIndex >= 0 && currentTrackIndex + 1 < deviceTracks.size) {
            playDeviceTrack(currentTrackIndex + 1)
        }
    }

    private fun setupMediaPlayer(file: File, title: String, artist: String, durationMs: Long) {
        try {
            currentTrackIndex = -1
            mediaPlayer?.release()
            val player = MediaPlayer()
            player.setDataSource(file.absolutePath)
            player.prepare()
            player.setOnCompletionListener {
                if (mediaPlayer !== player) return@setOnCompletionListener
                setPlayerPlaying(false)
                playerSeek?.setValue(playerSeek?.maxValue ?: 0, notify = false)
                setPlayerTime(playerSeek?.maxValue ?: 0, playerSeek?.maxValue ?: 0)
                autoAdvanceMusic()
            }
            mediaPlayer = player
            val actualDuration = if (durationMs > 0) durationMs else player.duration.toLong()
            playerTitleView?.text = title
            playerSubView?.text = if (artist.isNotEmpty()) artist else file.name
            playerSeek?.maxValue = actualDuration.toInt().coerceAtLeast(0)
            playerSeek?.setValue(0, notify = false)
            setPlayerPlaying(false)
            setPlayerTime(0, playerSeek?.maxValue ?: 0)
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
                setPlayerPlaying(false)
            } else {
                player.start()
                setPlayerPlaying(true)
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
        setPlayerPlaying(false)
        playerSeek?.setValue(0, notify = false)
        setPlayerTime(0, playerSeek?.maxValue ?: 0)
        setStatus("Playback stopped. (The live mic rhythm keeps running if started.)")
    }

    private fun schedulePlayerProgress() {
        playerProgressRunnable?.let { playerHandler.removeCallbacks(it) }
        val runnable = object : Runnable {
            override fun run() {
                val player = mediaPlayer ?: return
                try {
                    if (playerSeek?.isScrubbing() != true) {
                        playerSeek?.setValue(player.currentPosition, notify = false)
                    }
                    setPlayerTime(player.currentPosition, player.duration)
                    playerHandler.postDelayed(this, if (player.isPlaying) 250 else 800)
                } catch (_: Exception) {
                    // player released concurrently (track change / destroy)
                }
            }
        }
        playerProgressRunnable = runnable
        playerHandler.post(runnable)
    }

    private fun setPlayerTime(positionMs: Int, durationMs: Int) {
        playerElapsedView?.text = formatTime(positionMs)
        playerTimeView?.text = formatTime(durationMs)
    }

    private fun setPlayerPlaying(playing: Boolean) {
        playerPlayIcon?.icon = if (playing) "pause" else "play"
        playerPlayIcon?.contentDescription = if (playing) "Pause" else "Play"
    }

    private fun prevDeviceTrack() {
        if (deviceTracks.isEmpty()) {
            setStatus("No device tracks yet — choose a music file or wait for the scan.")
            return
        }
        val next = if (currentTrackIndex <= 0) deviceTracks.lastIndex else currentTrackIndex - 1
        playDeviceTrack(next)
    }

    private fun nextDeviceTrack() {
        if (deviceTracks.isEmpty()) {
            setStatus("No device tracks yet — choose a music file or wait for the scan.")
            return
        }
        val next = if (musicShuffle && deviceTracks.size > 1) {
            (currentTrackIndex + 1 + (1 until deviceTracks.size).random()) % deviceTracks.size
        } else {
            (currentTrackIndex + 1) % deviceTracks.size
        }
        playDeviceTrack(next)
    }

    private fun showPlaylist() {
        if (deviceTracks.isEmpty()) {
            setStatus("No music found on this phone yet.")
            return
        }
        showActionSheet(
            "Playlist",
            "${deviceTracks.size} track(s)",
            deviceTracks.mapIndexed { index, track ->
                ActionItem("${track.title} — ${track.artist}") { playDeviceTrack(index) }
            },
        )
    }

    private fun startRhythmSpectrumTick() {
        rhythmTickRunnable?.let { playerHandler.removeCallbacks(it) }
        val tick = object : Runnable {
            override fun run() {
                rhythmPhase += 0.16f
                val level = if (micRunning || mediaPlayer?.isPlaying == true) rhythmMicLevel else 2
                rhythmSpectrums.forEach { it.update(level, rhythmPhase) }
                playerHandler.postDelayed(this, 100)
            }
        }
        rhythmTickRunnable = tick
        playerHandler.post(tick)
    }

    private fun formatTime(ms: Int): String {
        val totalSeconds = ms.coerceAtLeast(0) / 1000
        return "%d:%02d".format(totalSeconds / 60, totalSeconds % 60)
    }

    // ------------------------------------------------------------------ live mic rhythm

    private fun startMicRhythm() {
        if (micRunning) {
            setStatus("Phone mic rhythm is already running.")
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            pendingMicStart = true
            micToggleRow?.checked = true
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_MIC)
            setStatus("Allow microphone access to start the live rhythm.")
            return
        }
        startMicInternal()
    }

    private fun startMicInternal() {
        if (micRunning) return
        val sampleRate = 44100
        val minBuffer = AudioRecord.getMinBufferSize(
            sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuffer <= 0) {
            micToggleRow?.checked = false
            setStatus("Microphone recording is not supported on this device.")
            return
        }
        val record = try {
            AudioRecord(
                MediaRecorder.AudioSource.MIC, sampleRate,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, minBuffer * 2,
            )
        } catch (e: Exception) {
            micToggleRow?.checked = false
            setStatus("Microphone could not be opened: ${e.message}")
            return
        }
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            micToggleRow?.checked = false
            setStatus("Microphone could not be initialised on this device.")
            return
        }
        micRecord = record
        micRunning = true
        micToggleRow?.checked = true
        updateMicLevelBlocks(1)
        record.startRecording()
        setStatus("Phone mic rhythm running — make some noise!")
        Thread {
            try {
                val buffer = ShortArray(sampleRate / 16) // about 62 ms of audio per chunk
                var level = 1
                var lastShown = -1
                while (micRunning) {
                    @Suppress("KotlinConstantConditions")
                    val currentRecord = micRecord ?: break
                    val readCount = currentRecord.read(buffer, 0, buffer.size)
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
                    if (sendLevel != lastShown) {
                        lastShown = sendLevel
                        runOnUiThread { if (micRunning) updateMicLevelBlocks(sendLevel) }
                    }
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
                // recording stopped concurrently (toggle off / onDestroy) — loop just ends
            }
        }.start()
    }

    private fun stopMicRhythm(message: String? = "Phone mic rhythm stopped.") {
        val wasRunning = micRunning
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
        micToggleRow?.checked = false
        updateMicLevelBlocks(0)
        // Note: toggling the row programmatically does not fire its callback, so no loop.
        if (message != null && wasRunning) setStatus(message)
    }
    // ------------------------------------------------------------------ adapters

    private inner class DeviceAdapter : BaseAdapter() {
        override fun getCount(): Int = deviceObjects.size
        override fun getItem(position: Int): DisplayDevice = deviceObjects[position]
        override fun getItemId(position: Int): Long = deviceObjects[position].address.hashCode().toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val device = deviceObjects[position]
            return pixelEntryRow(
                this@MainActivity,
                "scan",
                ble.deviceNameOf(device),
                "${device.address} · tap to connect",
            ) { connectDevice(device) }
        }
    }

    private inner class MusicAdapter : BaseAdapter() {

        override fun getCount(): Int = deviceTracks.size
        override fun getItem(position: Int): Any = deviceTracks[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val track = deviceTracks[position]
            var holder: MusicHolder
            val row: LinearLayout
            if (convertView is LinearLayout && convertView.tag is MusicHolder) {
                row = convertView
                holder = convertView.tag as MusicHolder
            } else {
                row = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = pixelBevelStateList(PixelTheme.PANEL_DARK)
                    val pad = PixelTheme.dp(this@MainActivity, 10)
                    setPadding(pad, PixelTheme.dp(this@MainActivity, 7), pad, PixelTheme.dp(this@MainActivity, 7))
                    layoutParams = AbsListView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                }
                val icon = PixelIconView(this@MainActivity).apply {
                    icon = "music"
                    tint = PixelTheme.ACCENT
                    layoutParams = LinearLayout.LayoutParams(
                        PixelTheme.dp(this@MainActivity, 20), PixelTheme.dp(this@MainActivity, 20)
                    )
                }
                row.addView(icon)
                val texts = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        leftMargin = PixelTheme.dp(this@MainActivity, 9)
                    }
                }
                val title = pixelText(this@MainActivity, "", 13f, PixelTheme.TEXT, bold = true).apply {
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }
                val sub = pixelText(this@MainActivity, "", 11f, PixelTheme.TEXT_MUTED).apply {
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }
                texts.addView(title)
                texts.addView(sub)
                row.addView(texts)
                holder = MusicHolder(title, sub)
                row.tag = holder
            }
            holder.title.text = track.title
            val mins = track.durationMs / 60000
            val secs = (track.durationMs % 60000) / 1000
            holder.sub.text = "${track.artist.ifBlank { "Unknown artist" }} · ${mins}:${"%02d".format(secs)}"
            return row
        }
    }

    private inner class CloudAdapter : BaseAdapter() {
        override fun getCount(): Int = cloudItems.size
        override fun getItem(position: Int): CloudGallery.Item = cloudItems[position]
        override fun getItemId(position: Int): Long = cloudItems[position].fileId

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val item = cloudItems[position]
        val tile = FrameLayout(this@MainActivity).apply {
            background = PixelBevelDrawable(Color.rgb(22, 37, 62))
            clipToOutline = true
            layoutParams = AbsListView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, PixelTheme.dp(this@MainActivity, 160)
            )
        }
        val placeholder = PixelIconView(this@MainActivity).apply {
            icon = "cloud"
            tint = Color.argb(130, 255, 255, 255)
            layoutParams = FrameLayout.LayoutParams(
                PixelTheme.dp(this@MainActivity, 30), PixelTheme.dp(this@MainActivity, 30), Gravity.CENTER
            )
        }
        tile.addView(placeholder)
        val thumb = cloudThumbCache.get(item.fileId) ?: loadCloudThumbFromDisk(item.fileId)
        if (thumb != null) {
            placeholder.visibility = View.GONE
            val image = ImageView(this@MainActivity).apply {
                setImageBitmap(thumb)
                scaleType = ImageView.ScaleType.CENTER_CROP
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
                )
            }
            tile.addView(image)
        }
        // Square tile sized to the column width, with the 96px preview filling it edge-to-edge.
        tile.post {
            val size = tile.width
            if (size > 0 && tile.layoutParams.height != size) {
                tile.layoutParams = AbsListView.LayoutParams(size, size)
            }
        }
        tile.contentDescription = "Animation ${item.fileId}, ${item.width}x${item.height}"
        tile.setOnClickListener { showCloudItemViewer(position) }
        return tile
    }
    }

    /** Resolves a slot's thumbnail from cache; decodes big files off the UI thread on a miss. */
    private fun slotThumbnail(position: Int): Bitmap? {
        val entry = slotItems[position] ?: return null
        slotThumbCache[entry]?.let { return it }
        if (entry.startsWith("c:")) {
            val id = entry.substring(2).toLong()
            return cloudThumbCache.get(id) ?: loadCloudThumbFromDisk(id)
        }
        // Search the FULL library list — the filtered list misses items
        // whenever a filter chip other than "All" is active.
        val file = libraryItems.firstOrNull { it.name == entry } ?: return null
        thumbCache[file.absolutePath]?.let {
            slotThumbCache[entry] = it
            return it
        }
        if (libraryThumbInFlight.add(entry)) {
            bg {
                try {
                    val bmp = decodeThumbnailCached(file)
                    runOnUiThread {
                        libraryThumbInFlight.remove(entry)
                        if (bmp != null) {
                            slotThumbCache[entry] = bmp
                            (slotsGrid?.adapter as? BaseAdapter)?.notifyDataSetChanged()
                        }
                    }
                } catch (_: Exception) {
                    libraryThumbInFlight.remove(entry)
                }
            }
        }
        return null
    }

    private inner class SlotsAdapter : BaseAdapter() {
        override fun getCount(): Int = 12
        override fun getItem(position: Int): Int = position
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val selected = position == slotSelected
            val thumb = slotThumbnail(position)
            return FrameLayout(this@MainActivity).apply {
                background = PixelBevelDrawable(
                    if (selected) PixelTheme.PANEL else PixelTheme.SLOT,
                    recessed = !selected,
                    selected = selected,
                    snow = selected,
                    snowSeed = 40 + position,
                )
                clipToOutline = true
                layoutParams = AbsListView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, PixelTheme.dp(this@MainActivity, 96)
                )
                if (thumb != null) {
                    // Model-tab-style recessed black frame holding the whole
                    // item (fitted, not cropped), with the slot number as a
                    // white badge with a black shadow over its corner.
                    val frame = FrameLayout(this@MainActivity).apply {
                        background = PixelBevelDrawable(Color.BLACK)
                        clipToOutline = true
                        layoutParams = FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
                        ).apply {
                            val m = PixelTheme.dp(this@MainActivity, 4)
                            setMargins(m, m, m, m)
                        }
                    }
                    frame.addView(ImageView(this@MainActivity).apply {
                        setImageBitmap(thumb)
                        scaleType = ImageView.ScaleType.FIT_CENTER
                        layoutParams = FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
                        )
                    })
                    addView(frame)
                    addView(pixelText(this@MainActivity, "$position", 16f, Color.WHITE, bold = true).apply {
                        setShadowLayer(4f, 1f, 1f, Color.BLACK)
                        background = GradientDrawable().apply {
                            cornerRadius = PixelTheme.dp(this@MainActivity, 5).toFloat()
                            setColor(Color.argb(140, 10, 16, 28))
                        }
                        val p = PixelTheme.dp(this@MainActivity, 6)
                        setPadding(p, PixelTheme.dp(this@MainActivity, 1), p, PixelTheme.dp(this@MainActivity, 1))
                        layoutParams = FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                            Gravity.TOP or Gravity.START
                        ).apply {
                            val m = PixelTheme.dp(this@MainActivity, 5)
                            setMargins(m, m, m, m)
                        }
                    })
                } else {
                    addView(LinearLayout(this@MainActivity).apply {
                        orientation = LinearLayout.VERTICAL
                        gravity = Gravity.CENTER
                        layoutParams = FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
                        )
                        addView(pixelText(this@MainActivity, "$position", 22f, if (selected) PixelTheme.GOLD else PixelTheme.TEXT, bold = true).apply {
                            gravity = Gravity.CENTER
                            layoutParams = LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                            )
                        })
                        addView(pixelText(this@MainActivity, "SLOT", 10f, PixelTheme.TEXT_MUTED, bold = true).apply {
                            gravity = Gravity.CENTER
                            layoutParams = LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                            )
                        })
                    })
                }
            }
        }
    }

    private inner class LibraryAdapter : BaseAdapter() {

        override fun getCount(): Int = libraryShown.size
        override fun getItem(position: Int): LibraryEntry = libraryShown[position]
        override fun getItemId(position: Int): Long = libraryShown[position].file.absolutePath.hashCode().toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val entry = libraryShown[position]
            val holder: LibraryHolder
            val root: LinearLayout
            if (convertView is LinearLayout && convertView.tag is LibraryHolder) {
                root = convertView
                holder = convertView.tag as LibraryHolder
            } else {
                root = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    background = PixelBevelDrawable(PixelTheme.SLOT, recessed = true)
                    val p = PixelTheme.dp(this@MainActivity, 6)
                    setPadding(p, p, p, p)
                    layoutParams = AbsListView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                }
                // Square preview area (column width minus the card padding) so a
                // center-cropped thumbnail fills the frame edge to edge.
                val padPx = PixelTheme.dp(this@MainActivity, 12)
                val colUsable = if (parent.width > 0) {
                    (parent.width - PixelTheme.dp(this@MainActivity, 16)) / 3 - padPx
                } else {
                    PixelTheme.dp(this@MainActivity, 84)
                }
                val thumbBox = FrameLayout(this@MainActivity).apply {
                    background = PixelBevelDrawable(Color.BLACK)
                    clipToOutline = true
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, colUsable
                    )
                }
                val fallbackIcon = PixelIconView(this@MainActivity).apply {
                    layoutParams = FrameLayout.LayoutParams(
                        PixelTheme.dp(this@MainActivity, 36), PixelTheme.dp(this@MainActivity, 36), Gravity.CENTER
                    )
                }
                fallbackIcon.tag = "fallback-icon"
                thumbBox.addView(fallbackIcon)
                val imageView = ImageView(this@MainActivity).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    layoutParams = FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
                    )
                }
                thumbBox.addView(imageView)
                root.addView(thumbBox)
                val nameView = pixelBody(this@MainActivity, "", 12f, PixelTheme.TEXT).apply {
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.MIDDLE
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = PixelTheme.dp(this@MainActivity, 5) }
                }
                val metaView = pixelBody(this@MainActivity, "", 11f, PixelTheme.TEXT_MUTED)
                root.addView(nameView)
                root.addView(metaView)
                holder = LibraryHolder(imageView, nameView, metaView, fallbackIcon)
                root.tag = holder
            }

            holder.nameView.text = entry.file.name
            holder.metaView.text = "${entry.kind.lowercase(Locale.ROOT)} · ${entry.file.length() / 1024} KB"
            val path = entry.file.absolutePath
            holder.imageView.tag = path
            holder.fallbackIcon.icon = when (entry.kind) {
                "GIF" -> "play"
                "AUDIO" -> "music"
                "DRAWING" -> "pencil"
                else -> "picture"
            }
            val cached = thumbCache.get(path)
            if (cached != null) {
                holder.imageView.setImageBitmap(cached)
            } else {
                holder.imageView.setImageBitmap(null)
                if (entry.kind != "AUDIO") {
                    bg {
                        val bmp = decodeThumbnailCached(entry.file)
                        if (bmp != null) {
                            runOnUiThread {
                                if (holder.imageView.tag == path) {
                                    holder.imageView.setImageBitmap(bmp)
                                }
                            }
                        }
                    }
                }
            }
            return root
        }
    }

    companion object {
        private const val CLOUD_THUMB_DIR = "cloud-thumbs-v2"
        private const val CLOUD_THUMB_LEGACY_DIR = "cloud-thumbs"

        private const val REQUEST_IMAGE = 41
        private const val REQUEST_BLE_PERMISSIONS = 42
        private const val REQUEST_GIF = 43
        private const val REQUEST_MIC = 44
        private const val REQUEST_MUSIC = 46
        private const val REQUEST_AUDIO = 45

        private const val KIND_AUTO = -1
        private const val KIND_INFO = 0
        private const val KIND_ERROR = 1
        private const val KIND_SUCCESS = 2
        private const val KIND_PROGRESS = 3

        private const val SCREEN_PICTURE = "sub_picture"
        private const val SCREEN_GIF = "sub_gif"
        private const val SCREEN_TEXT = "sub_text"
        private const val SCREEN_GRAFFITI = "sub_graffiti"
        private const val SCREEN_TOOLS = "sub_tools"
        private const val SCREEN_COLOR_TOOLS = "sub_color_tools"
        private const val SCREEN_ALARMS = "sub_alarms"
        private const val SCREEN_SLOTS = "sub_slots"
        private const val SCREEN_MODEL = "tab_1"
        private const val SCREEN_CLOUD = "tab_2"
        private const val SCREEN_HOME = "tab_0"
        private const val SCREEN_SETTINGS = "tab_4"

        private val TAB_DEFS = listOf(
            Triple(0, "Home", "home"),
            Triple(1, "Model", "chest"),
            Triple(2, "Cloud", "cloud"),
            Triple(3, "Rhythm", "music"),
            Triple(4, "Settings", "gear"),
        )

        /** Short labels that fit the narrow hotbar slots at 10sp (full names stay in the header). */
        private val HOTBAR_LABELS = listOf("Home", "Model", "Cloud", "Audio", "Setup")

        private val PANEL_SIZE_OPTIONS = listOf(
            "Auto (from device)", "32x32", "64x64", "16x16", "24x48 (48 wide x 24 high)"
        )

        private val DEST_OPTIONS: List<String> =
            listOf("Show now") + (0..11).map { "Store in slot $it" }

        private val EFFECT_OPTIONS = listOf(
            "Horizontal rainbow gradient", "Random pixels on black", "White pixels, changing background",
            "Vertical rainbow", "Diagonal rainbow right", "Diagonal stripes on black", "Random colored pixels"
        )

        private val CLOCK_STYLE_OPTIONS = listOf(
            "RGB swipe outline", "Christmas tree", "Checkers", "Color", "Hourglass", "Alarm clock", "Outlines", "RGB corners"
        )

        private val TEXT_MODE_OPTIONS = listOf(
            "Replace", "Marquee (scroll)", "Reversed marquee", "Rising marquee", "Lowering marquee",
            "Blinking", "Fading", "Tetris", "Filling"
        )

        private val TEXT_COLOR_OPTIONS = listOf(
            "White (balanced)", "Own color (RGB, balanced)", "Rainbow 1", "Rainbow 2", "Rainbow 3"
        )

        private val RING_DURATIONS = listOf(10, 30, 60, 300, 900)
        private val WEEKDAY_NAMES = listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")
    }
}
