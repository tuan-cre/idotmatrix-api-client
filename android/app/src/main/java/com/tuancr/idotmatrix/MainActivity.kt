package com.tuancr.idotmatrix

import android.Manifest
import android.annotation.SuppressLint
import android.app.TimePickerDialog
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.net.ConnectivityManager
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.provider.Settings
import android.content.ContentUris
import android.text.TextUtils
import android.util.LruCache
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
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

    /** Thumbnails and conversions ahead of time: never in the way of what the user waits for. */
    private val idleExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ui-idle").apply { priority = Thread.MIN_PRIORITY }
    }
    private lateinit var gifCache: MediaCache
    private lateinit var pictureCache: MediaCache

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
    private var currentTab = TAB_HOME
    private var modelSubtab = MODEL_SUBTAB_LOCAL
    private var modelLocalChip: PixelChip? = null
    private var modelCloudChip: PixelChip? = null
    private var modelLocalView: View? = null
    private var modelCloudView: View? = null
    private val screenStack = mutableListOf<String>()
    private val screensBuilt = mutableMapOf<String, View>()

    // ---- connection state ----
    private var scanning = false
    private var connecting = false
    private var pendingReconnect: String? = null
    private var reconnectTries = 0
    private val autoReconnectRunnable = Runnable {
        val address = if (ble.isDemo) DemoDisplay.ADDRESS else prefs.getString("last_device_address", null)
        if (address != null) tryReconnect(address)
    }
    private var connectedName: String? = null
    private var deviceStatusDetail: String? = null
    private var deviceInfoSummary: String? = null
    private var pendingScan = false
    private var pendingMicStart = false
    private var passwordProtected = false
    private var homeDisconnectButton: PixelButton? = null
    private var settingsDemoToggle: PixelToggleRow? = null
    private var settingsHeartbeatSelector: PixelSelectorField? = null
    private var settingsBenchmarkText: TextView? = null

    // ---- diagnostics ----
    private val logEntries = mutableListOf<String>()

    // ---- shared media state ----
    private var sourceBitmap: Bitmap? = null
    private var sourceName: String? = null
    private var previewBitmap: Bitmap? = null
    private var gifBytes: ByteArray? = null
    private var gifSourceName: String? = null
    private var gifFirstFrame: Bitmap? = null
    private var gifInfo: String? = null
    private var gifPreviewFrames: List<Pair<Bitmap, Int>> = emptyList()
    @Volatile private var gifPreviewGeneration = 0
    /** Which of the two was loaded last; alarms use that one. */
    private var lastMediaIsGif = false
    /** What the panel shows as far as we know, for the preview on Home. */
    private var shownFrames: List<Pair<Bitmap, Int>> = emptyList()

    /** One upload at a time; a second tap must not queue behind the first. */
    private val uploadBusy = AtomicBoolean(false)
    private var liveDrawBusy = false
    private var systemInsets = Rect()
    private var shownFontScale = 1f
    private var shownDensity = 0
    private var snackView: TextView? = null
    private val hideSnackRunnable = Runnable { snackView?.visibility = View.GONE }

    private val chosenRgb = intArrayOf(255, 255, 255)
    private var flipped = false
    private var frozen = false
    private var freezeButton: PixelButton? = null
    private var balanceAdvanced: LinearLayout? = null
    private var balanceAdvancedToggle: PixelButton? = null
    private var lastCountdownMinutes = 0
    private var lastCountdownSeconds = 0
    private var powerOn = false

    // ---- home view refs ----
    private var homePreview: PanelPreviewView? = null
    private var homeDeviceName: TextView? = null
    private var homeDeviceSub: TextView? = null
    private var homeScanButton: PixelButton? = null
    private var homeReconnectButton: PixelButton? = null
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
    private var cloudTotalCount = 0
    private var cloudCategoryPos = 0
    /** Identifies the newest page request; answers to older ones are only cached. */
    private var cloudRequest = 0
    private var cloudFetching = false
    private var cloudAutoTried = false
    private var cloudAdapter: CloudAdapter? = null
    @Volatile private var cloudThumbGeneration = 0
    private val cloudListCache = java.util.concurrent.ConcurrentHashMap<String, CloudGallery.Page>()
    private var cloudPrefetchStarted = false
    private var cloudViewerIndex = -1
    private var cloudViewerImage: ImageView? = null
    private var cloudViewerPlayRunnable: Runnable? = null
    private val cloudViewerFrameCache = object : LruCache<Long, List<Pair<Bitmap, Int>>>(8 * 1024) {
        override fun sizeOf(key: Long, value: List<Pair<Bitmap, Int>>): Int =
            (value.sumOf { it.first.byteCount } / 1024).coerceAtLeast(1)
    }
    private val cloudPrefetchExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "cloud-prefetch") }
    private val cloudThumbCache = object : LruCache<Long, Bitmap>(48 * 1024) {
        override fun sizeOf(key: Long, value: Bitmap): Int = (value.byteCount / 1024).coerceAtLeast(1)
    }
    private val cloudRawCache = object : LruCache<Long, ByteArray>(8 * 1024) {
        override fun sizeOf(key: Long, value: ByteArray): Int = (value.size / 1024).coerceAtLeast(1)
    }
    private val cloudPreviewExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "cloud-preview") }

    // ---- games (Snake live pixel-diff rendering) ----
    private var snakeGame: SnakeGame? = null
    private val snakeFrame = LiveFrameState()
    private var snakeRunning = false
    private var snakeGeneration = 0
    private val snakeSendBusy = AtomicBoolean(false)
    private var snakePreview: PanelPreviewView? = null
    private val snakeStatusViews = mutableListOf<TextView>()
    private val snakePlayButtons = mutableListOf<PixelButton>()
    private var snakeLastMs = 0L
    private var snakeLastCommands = 0
    private var snakeFramesSent = 0
    private val snakeTickRunnable = object : Runnable {
        override fun run() = snakeTick()
    }

    // ---- games (Pong live pixel-diff rendering) ----
    private var pongGame: PongGame? = null
    private val pongFrame = LiveFrameState()
    private var pongRunning = false
    private var pongGeneration = 0
    private val pongSendBusy = AtomicBoolean(false)
    private var pongPreview: PanelPreviewView? = null
    private val pongStatusViews = mutableListOf<TextView>()
    private val pongPlayButtons = mutableListOf<PixelButton>()
    private var pongLastMs = 0L
    private var pongLastCommands = 0
    private var pongFramesSent = 0
    private val pongTickRunnable = object : Runnable {
        override fun run() = pongTick()
    }

    // ---- games (Tetris live pixel-diff rendering) ----
    private var tetrisGame: TetrisGame? = null
    private val tetrisFrame = LiveFrameState()
    private var tetrisRunning = false
    private var tetrisGeneration = 0
    private val tetrisSendBusy = AtomicBoolean(false)
    private var tetrisPreview: PanelPreviewView? = null
    private val tetrisStatusViews = mutableListOf<TextView>()
    private val tetrisPlayButtons = mutableListOf<PixelButton>()
    private var tetrisLastMs = 0L
    private var tetrisLastCommands = 0
    private var tetrisFramesSent = 0
    private val tetrisTickRunnable = object : Runnable {
        override fun run() = tetrisTick()
    }

    // ---- games (Doom-style raycast FPS, live pixel-diff rendering) ----
    private var doomGame: DoomGame? = null
    private val doomFrame = LiveFrameState()
    private var doomRunning = false
    private var doomGeneration = 0
    private val doomSendBusy = AtomicBoolean(false)
    private var doomPreview: PanelPreviewView? = null
    private val doomStatusViews = mutableListOf<TextView>()
    private val doomPlayButtons = mutableListOf<PixelButton>()
    private var doomLastMs = 0L
    private var doomLastCommands = 0
    private var doomFramesSent = 0
    private val doomTickRunnable = object : Runnable {
        override fun run() = doomTick()
    }

    // ---- universal gamepad (one pad screen for every live game) ----
    /** Which game screen [SCREEN_GAME_PAD] currently controls. */
    private var gamePadTarget: String = SCREEN_SNAKE
    private var padStatusView: TextView? = null
    private var padPlayButton: PixelButton? = null
    private var padDropButton: PixelButton? = null
    private var padHintView: TextView? = null
    private var padRepeatDir: SnakeGame.Direction? = null
    private var padRepeatSteps: Int = 1
    private val padRepeatRunnable = object : Runnable {
        override fun run() = padRepeatTick()
    }

    // ---- rhythm / player / mic ----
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
    private var playerSeek: PixelSliderView? = null
    private var playerPlayButton: PixelButton? = null
    private lateinit var player: MusicPlayer
    private val playerHandler = Handler(Looper.getMainLooper())
    private var playerProgressRunnable: Runnable? = null
    private var micToggleRow: PixelToggleRow? = null
    private val micLevelBlocks = mutableListOf<View>()
    private var micSceneRow: PixelSliderRow? = null
    private var micSensRow: PixelSliderRow? = null
    private var micCapture: MicCapture? = null
    private var micLevel = 1
    private val micSendBusy = AtomicBoolean(false)

    // ---- rhythm scenes (phone mic) ----
    private val rhythmSceneChips = mutableListOf<PixelChip>()
    private var spectrumPreview: SpectrumBarsView? = null
    /** false = level scenes (1..5), true = FFT spectrum scenes (0..4). */
    @Volatile private var rhythmUseSpectrum = false
    @Volatile private var rhythmScene = 0
    /** While a track plays, the player's own audio drives the rhythm (not the mic). */
    private var playerVisualizer: PlayerVisualizer? = null
    @Volatile private var playerRhythmActive = false

    // ---- picture editor ----
    private var picPreview: PanelPreviewView? = null
    private var picInfoText: TextView? = null
    private val picFitChips = mutableListOf<PixelChip>()
    private var picFitPos = 0
    private var picCrop = ImageConverter.CropRect.FULL
    private var picPixelToggle: PixelToggleRow? = null
    private var picPngToggle: PixelToggleRow? = null
    private var picDestSelector: PixelSelectorField? = null
    private var picDestPos = 0

    // ---- gif editor ----
    private var gifPreview: PanelPreviewView? = null
    private var gifInfoText: TextView? = null
    private val gifFitChips = mutableListOf<PixelChip>()
    private var gifFitPos = 0
    private var gifCrop = ImageConverter.CropRect.FULL
    private var gifPixelToggle: PixelToggleRow? = null
    private var gifKeepFpsToggle: PixelToggleRow? = null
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
    private var alarmTimeSelector: PixelSelectorField? = null
    private var alarmHour = 7
    private var alarmMinute = 30
    private val alarmWeekdayChips = mutableListOf<PixelChip>()
    private val alarmWeekdays = mutableSetOf<Int>()
    private var alarmRingSelector: PixelSelectorField? = null
    private var alarmRingPos = 0
    private var alarmBuzzer = true
    private var alarmBuzzerToggle: PixelToggleRow? = null
    private var alarmConfiguredLabel: TextView? = null
    private val alarmConfiguredSlots = mutableSetOf<Int>()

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
            setStatus(message)
        }

        override fun onLinkState(scanning: Boolean, connecting: Boolean) {
            this@MainActivity.scanning = scanning
            this@MainActivity.connecting = connecting
            refreshConnectionUi()
        }

        override fun onDevicesFound(devices: List<DisplayDevice>) {
            deviceObjects = devices
            deviceAdapter?.notifyDataSetChanged()
            homeEmptyText?.visibility = if (devices.isEmpty() && !ble.isConnected) View.VISIBLE else View.GONE
            homeDeviceList?.visibility = if (devices.isEmpty()) View.GONE else View.VISIBLE
            fitDeviceList()
            if (devices.isNotEmpty()) {
                setStatus("Found ${devices.size} display(s) — tap yours to connect.")
            }
        }

        override fun onConnected(device: DisplayDevice) {
            val name = ble.deviceNameOf(device)
            connectedName = name
            passwordProtected = false
            connecting = false
            scanning = false
            ble.stopScan()
            reconnectTries = 0
            deviceStatusDetail = "Connected"
            deviceInfoSummary = null
            if (!ble.isDemo) {
                prefs.edit()
                    .putString("last_device_address", device.address)
                    .putString("last_device_name", name)
                    .apply()
            }
            refreshConnectionUi()
            if (player.isPlaying) startPlayerRhythm()
            setStatus("Connected to $name${if (ble.isDemo) " (demo)" else ""}. Reading device info…")
            val client = ble
            client.io {
                val info = client.requestDeviceInfo()
                if (!client.isConnected) return@io
                runOnUiThread {
                    if (info != null) {
                        val sizeText = info.screenSize?.toString() ?: "type ${info.screenType}"
                        settingsValues["firmware"]?.text = info.firmwareVersion
                        settingsValues["panel"]?.text = sizeText
                        passwordProtected = info.passwordProtected
                        deviceStatusDetail = if (info.passwordProtected) {
                            "Connected · password protected (sending disabled)"
                        } else {
                            "Connected"
                        }
                        deviceInfoSummary = "$sizeText · firmware ${info.firmwareVersion}" +
                            if (info.passwordProtected) " · password protected" else ""
                        if (panelSizeIndex() == 0 && info.screenSize != null) {
                            settingsPanelSelector?.setValue(panelSizeLabel(0))
                        }
                        if (info.passwordProtected) {
                            setStatus(
                                "Connected: $sizeText — this display is password-protected; sending is disabled until password support lands.",
                                KIND_ERROR,
                            )
                            showConfirmDialog(
                                "Password-protected display",
                                "The display reports that a password is set. The app can read its info but does not support the password verification flow yet, so pictures, clocks, alarms and games cannot be sent. Disconnect and clear the password with the official app, or keep the connection read-only.",
                                "Disconnect",
                                danger = true,
                            ) { disconnectFromDevice() }
                        } else {
                            setStatus("Connected: $sizeText, firmware ${info.firmwareVersion}")
                        }
                    } else {
                        passwordProtected = false
                        deviceStatusDetail = "Connected (no info reply)"
                        deviceInfoSummary = "Connected · no device info reply"
                        setStatus("Connected, but the device info did not answer — pick the panel size manually.")
                    }
                    refreshConnectionUi()
                    onPanelSizeKnown()
                }
            }
        }

        override fun onDisconnected(reason: String, wasConnected: Boolean) {
            connectedName = null
            passwordProtected = false
            deviceStatusDetail = null
            deviceInfoSummary = null
            // Games keep their local state but the next frame after a reconnect must be a full
            // redraw: the panel may have reset or missed the frames sent while the link was down.
            snakeFrame.onFailed()
            pongFrame.onFailed()
            tetrisFrame.onFailed()
            doomFrame.onFailed()
            refreshConnectionUi()
            setStatus(reason, KIND_ERROR)
            scheduleAutoReconnect(wasConnected)
        }
    }

    // ------------------------------------------------------------------ setup

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        @Suppress("DEPRECATION") // ignored from Android 15 on, where the bars are always transparent
        window.statusBarColor = Color.TRANSPARENT
        @Suppress("DEPRECATION")
        window.navigationBarColor = Color.TRANSPARENT
        prefs = getSharedPreferences("idotmatrix", MODE_PRIVATE)
        gifCache = MediaCache(File(cacheDir, "gif-converted-v3"), 48L * 1024 * 1024)
        pictureCache = MediaCache(File(cacheDir, "pic-converted-v3"), 24L * 1024 * 1024)
        player = MusicPlayer(this, playerEvents)
        idle { // caches of earlier versions, which nothing reads or limits any more
            val current = setOf("gif-converted-v3", "pic-converted-v3", CLOUD_THUMB_DIR, "library-thumbs-v5")
            cacheDir.listFiles()?.filter { dir ->
                dir.isDirectory && dir.name !in current &&
                    listOf("gif-", "pic-", "cloud-thumbs", "library-thumbs").any { dir.name.startsWith(it) }
            }?.forEach { it.deleteRecursively() }
        }
        // follows the phone until the user picks a theme
        PixelTheme.setDark(prefs.getBoolean("dark_theme", isSystemDark(resources.configuration)))
        shownFontScale = resources.configuration.fontScale
        shownDensity = resources.configuration.densityDpi
        applySystemUiTheme()
        loadSlotItems()
        // The panel cannot be queried for its power state; default to on (the
        // panels boot showing content) and remember what the app last set.
        powerOn = prefs.getBoolean("power_on", true)
        flipped = prefs.getBoolean("flipped", false)
        loadAlarmForm()
        val savedRhythmChip = prefs.getInt("rhythm_scene_chip", 0).coerceIn(0, 9)
        rhythmUseSpectrum = savedRhythmChip >= 5
        rhythmScene = if (savedRhythmChip >= 5) savedRhythmChip - 5 else savedRhythmChip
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
        ble.setHeartbeatInterval(heartbeatIntervalMs())

        buildShell()
        modelSubtab = if (prefs.getString("model_subtab", MODEL_SUBTAB_LOCAL) == MODEL_SUBTAB_CLOUD) {
            MODEL_SUBTAB_CLOUD
        } else {
            MODEL_SUBTAB_LOCAL
        }
        showTab(initialTabId())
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

    /** Builds everything around the screens. Runs again when the theme changes. */
    private fun buildShell() {
        hotbarSlots.clear()
        hotbarLabels.clear()
        hotbarIcons.clear()
        snakeStatusViews.clear()
        snakePlayButtons.clear()
        pongStatusViews.clear()
        pongPlayButtons.clear()
        tetrisStatusViews.clear()
        tetrisPlayButtons.clear()
        doomStatusViews.clear()
        doomPlayButtons.clear()
        screensBuilt.clear()
        val shell = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = StoneBackgroundDrawable(PixelTheme.dp(this@MainActivity, 18).toFloat())
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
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
        headerTitleView = pixelText(this, "PixelLab", 20f, PixelTheme.TEXT, bold = true).apply {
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
            setOnClickListener { showTab(TAB_HOME) }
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
            progressLabelView?.text = "Cancelling…"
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
                setOnClickListener { showTab(def.first) }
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
        snackView = pixelText(this, "", 13f, Color.WHITE, bold = true).apply {
            visibility = View.GONE
            maxLines = 4
            val p = PixelTheme.dp(this@MainActivity, 14)
            setPadding(p, PixelTheme.dp(this@MainActivity, 10), p, PixelTheme.dp(this@MainActivity, 10))
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            elevation = PixelTheme.dp(this@MainActivity, 4).toFloat()
            setOnClickListener { visibility = View.GONE }
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
            )
        }
        root.addView(snackView)
        // Draws behind the system bars on every Android version and keeps the content clear of
        // the bars, camera cutouts and the keyboard.
        root.setOnApplyWindowInsetsListener { _, insets ->
            systemInsets = contentInsets(insets)
            shell.setPadding(systemInsets.left, systemInsets.top, systemInsets.right, systemInsets.bottom)
            placeSnack()
            insets
        }
        setContentView(root)
        root.requestApplyInsets()
        pendingUpdateInfo?.let { showUpdateBanner(it) }
    }

    private fun contentInsets(insets: WindowInsets): Rect {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val i = insets.getInsets(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime()
            )
            return Rect(i.left, i.top, i.right, i.bottom)
        }
        @Suppress("DEPRECATION")
        return Rect(
            insets.systemWindowInsetLeft, insets.systemWindowInsetTop,
            insets.systemWindowInsetRight, insets.systemWindowInsetBottom,
        )
    }

    private fun placeSnack() {
        (snackView?.layoutParams as? FrameLayout.LayoutParams)?.let {
            val side = PixelTheme.dp(this, 20)
            it.setMargins(side, side, side, systemInsets.bottom + PixelTheme.dp(this, 72))
            snackView?.layoutParams = it
        }
    }

    /** A short message above the navigation bar: what a tap did, or why it did not work. */
    private fun showSnack(message: String, error: Boolean) {
        val view = snackView ?: return
        view.text = message
        view.background = GradientDrawable().apply {
            cornerRadius = PixelTheme.dp(this@MainActivity, 14).toFloat()
            setColor(if (error) Color.rgb(176, 48, 54) else Color.rgb(38, 52, 78))
        }
        placeSnack()
        view.visibility = View.VISIBLE
        mainHandler.removeCallbacks(hideSnackRunnable)
        mainHandler.postDelayed(hideSnackRunnable, if (error) 5000L else 2200L)
    }

    private fun isSystemDark(config: Configuration): Boolean =
        config.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES

    /** The activity is not recreated (that would drop the connection), so sizes and colors follow here. */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val dark = prefs.getBoolean("dark_theme", isSystemDark(newConfig))
        if (dark == PixelTheme.isDark && newConfig.fontScale == shownFontScale && newConfig.densityDpi == shownDensity) return
        shownFontScale = newConfig.fontScale
        shownDensity = newConfig.densityDpi
        rebuildUi(dark)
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
        // work queued on the old client is gone, and nobody else ends its progress bar
        uploadBusy.set(false)
        liveDrawBusy = false
        micSendBusy.set(false)
        endProgress()
        cancelAutoReconnect()
        scanning = false
        connecting = false
        connectedName = null
        deviceStatusDetail = null
        deviceInfoSummary = null
        deviceObjects = emptyList()
        deviceAdapter?.notifyDataSetChanged()
        homeEmptyText?.visibility = View.VISIBLE
        homeDeviceList?.visibility = View.GONE
        lastConnectAddress = null
        lastConnectMs = 0L
        if (!enabled) clearRememberedDemo()
        ble = createDisplayClient(enabled)
        ble.listener = bleListener
        ble.setHeartbeatInterval(heartbeatIntervalMs())
        passwordProtected = false
        settingsDemoToggle?.checked = enabled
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
        mainHandler.removeCallbacksAndMessages(null)
        playerHandler.removeCallbacksAndMessages(null)
        stopPlayerRhythm()
        stopMicRhythm(message = null)
        player.release()
        listOf(bgExecutor, idleExecutor, cloudPreviewExecutor, cloudPrefetchExecutor).forEach { it.shutdownNow() }
        ble.listener = null
        ble.shutdown()
        super.onDestroy()
    }

    override fun onStop() {
        super.onStop()
        // Android mutes the microphone of an app in the background anyway
        stopMicRhythm(message = null)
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

    @Deprecated("Deprecated in API 33, kept because the app has no AndroidX dependency")
    override fun onBackPressed() {
        if (overlayRoot.childCount > 0) {
            dismissOverlay()
            return
        }
        if (!goBack()) {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }

    private fun goBack(): Boolean {
        if (screenStack.size > 1) {
            screenStack.removeAt(screenStack.lastIndex)
            displayCurrent()
            return true
        }
        if (currentTab != TAB_HOME) {
            showTab(TAB_HOME)
            return true
        }
        return false
    }

    // ------------------------------------------------------------------ navigation

    private fun tabScreenId(tabId: String): String = "tab_$tabId"

    /** The saved tab as a stable id; migrates the numeric `last_tab` of versions up to 0.8.0 (0 Home, 1 Model, 2 Cloud, 3 Rhythm, 4 Settings). */
    private fun initialTabId(): String {
        prefs.getString("last_tab_id", null)?.let { saved ->
            if (TAB_DEFS.any { it.first == saved }) return saved
        }
        return when (prefs.getInt("last_tab", 0)) {
            1 -> TAB_MODEL
            2 -> {
                modelSubtab = MODEL_SUBTAB_CLOUD
                prefs.edit().putString("model_subtab", MODEL_SUBTAB_CLOUD).apply()
                TAB_MODEL
            }
            3 -> TAB_RHYTHM
            4 -> TAB_SETTINGS
            else -> TAB_HOME
        }
    }

    private fun showTab(tabId: String) {
        currentTab = tabId
        screenStack.clear()
        screenStack.add(tabScreenId(tabId))
        prefs.edit().putString("last_tab_id", tabId).apply()
        hotbar.visibility = View.VISIBLE
        displayCurrent()
    }

    /** Opens the merged Model tab on the given subtab (used by the Home Cloud tile). */
    private fun showModelTab(subtab: String) {
        showTab(TAB_MODEL)
        showModelSubtab(subtab)
    }

    private fun openScreen(id: String) {
        if (screenStack.lastOrNull() == id) return
        screenStack.add(id)
        hotbar.visibility = View.GONE
        displayCurrent()
    }

    private fun displayCurrent() {
        val id = screenStack.lastOrNull() ?: tabScreenId(TAB_HOME)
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

    /** Light status/nav icons on the dark theme, dark icons on the light theme; content behind the bars. */
    @Suppress("DEPRECATION") // the replacement needs Android 11
    private fun applySystemUiTheme() {
        var flags = View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
            View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        if (!PixelTheme.isDark) {
            flags = flags or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        }
        window.decorView.systemUiVisibility = flags
    }

    /**
     * Rebuilds the interface in the new colors. The builders read the values of the views they
     * replace, so nothing the user entered is lost, and the page stays where it was scrolled to.
     */
    private fun applyTheme(dark: Boolean) {
        prefs.edit().putBoolean("dark_theme", dark).apply()
        rebuildUi(dark)
    }

    private fun rebuildUi(dark: Boolean) {
        val scrollY = (screensBuilt[screenStack.last()] as? ScrollView)?.scrollY ?: 0
        PixelTheme.setDark(dark)
        applySystemUiTheme()
        buildShell()
        displayCurrent()
        refreshConnectionUi()
        (screensBuilt[screenStack.last()] as? ScrollView)?.let { page -> page.post { page.scrollTo(0, scrollY) } }
    }

    private fun updateHotbar() {
        hotbarSlots.forEachIndexed { i, slot ->
            val selected = TAB_DEFS.getOrNull(i)?.first == currentTab && screenStack.size == 1
            slot.isSelected = selected
            hotbarLabels.getOrNull(i)?.setTextColor(if (selected) PixelTheme.ACCENT else PixelTheme.TEXT_MUTED)
            hotbarIcons.getOrNull(i)?.tint = if (selected) PixelTheme.ACCENT else PixelTheme.TEXT_MUTED
        }
    }

    private fun onScreenShown(id: String) {
        // The gamepad screen may be rotated sideways; everywhere else stays portrait (the manifest lock).
        requestedOrientation = if (id == SCREEN_GAME_PAD) {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR
        } else {
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
        // Leaving a game screen stops its loop (and puts the clock back on the panel).
        // The gamepad is an extension of its target game's screen, so it never stops that game.
        if (id != SCREEN_SNAKE && !(id == SCREEN_GAME_PAD && gamePadTarget == SCREEN_SNAKE)) stopSnakeOnLeave()
        if (id != SCREEN_PONG && !(id == SCREEN_GAME_PAD && gamePadTarget == SCREEN_PONG)) stopPongOnLeave()
        if (id != SCREEN_TETRIS && !(id == SCREEN_GAME_PAD && gamePadTarget == SCREEN_TETRIS)) stopTetrisOnLeave()
        if (id != SCREEN_DOOM && !(id == SCREEN_GAME_PAD && gamePadTarget == SCREEN_DOOM)) stopDoomOnLeave()
        if (id != SCREEN_GAME_PAD) stopPadRepeat()
        when (id) {
            SCREEN_MODEL -> onModelSubtabShown()
            SCREEN_RHYTHM -> ensureMusicAccess()
            SCREEN_SNAKE -> updateSnakeUi()
            SCREEN_PONG -> updatePongUi()
            SCREEN_TETRIS -> updateTetrisUi()
            SCREEN_DOOM -> updateDoomUi()
            SCREEN_GAME_PAD -> updateGamePadUi()
            SCREEN_GRAFFITI -> ensureDrawingSize()
            SCREEN_ALARMS -> {
                alarmSourceLabel?.text = alarmSourceText()
                refreshAlarmConfiguredLabel()
            }
            SCREEN_MAINTENANCE -> {
                settingsDiagnosticsText?.text = recentLogText()
                refreshCloudCacheSummary()
            }
            SCREEN_SETTINGS -> {
                settingsValues["panel"]?.text = currentScreenSize().toString()
                settingsDiagnosticsText?.text = recentLogText()
            }
            SCREEN_HOME -> refreshConnectionUi()
        }
    }

    private fun screenTitle(id: String): String = when (id) {
        SCREEN_HOME -> "PixelLab"
        SCREEN_MODEL -> if (modelSubtab == MODEL_SUBTAB_CLOUD) "Cloud Gallery" else "My Material"
        SCREEN_RHYTHM -> "Rhythm"
        SCREEN_GAMES -> "Games"
        SCREEN_SNAKE -> "Snake"
        SCREEN_GAME_PAD -> gamePadTitle()
        SCREEN_PONG -> "Pong"
        SCREEN_TETRIS -> "Tetris"
        SCREEN_DOOM -> "Doom"
        SCREEN_SETTINGS -> "Settings"
        SCREEN_PICTURE -> "Picture"
        SCREEN_GIF -> "Animation"
        SCREEN_TEXT -> "Text"
        SCREEN_GRAFFITI -> "Graffiti"
        SCREEN_TOOLS -> "Clock & Timers"
        SCREEN_COLOR_TOOLS -> "Color & Effects"
        SCREEN_ALARMS -> "Alarms"
        SCREEN_SLOTS -> "Device Slots"
        SCREEN_MAINTENANCE -> "Cache & Diagnostics"
        else -> "PixelLab"
    }

    // ------------------------------------------------------------------ status & progress

    private fun setStatus(message: String, forceKind: Int = KIND_AUTO) {
        runOnUiThread {
            if (isDestroyed) return@runOnUiThread
            val time = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
            synchronized(logEntries) {
                logEntries.add("[$time] $message")
                while (logEntries.size > 120) logEntries.removeAt(0)
            }
            val kind = if (forceKind != KIND_AUTO) forceKind else classify(message)
            if (kind == KIND_ERROR || kind == KIND_SUCCESS) showSnack(message, error = kind == KIND_ERROR)
            settingsDiagnosticsText?.text = recentLogText()
        }
    }

    /** Which messages are worth interrupting for. Callers that know better pass the kind themselves. */
    private fun classify(message: String): Int {
        val m = message.lowercase(Locale.ROOT)
        return when {
            listOf(
                "fail", "error", "denied", "not connected", "rejected", "refused", "timed out", "could not",
                "not found", "no display", "is off", "not supported", "not available", "missing", " first.",
            ).any { m.contains(it) } -> KIND_ERROR
            listOf("sent.", "shown.", "saved ", "added ", "deleted ", "cleared.", "copied.", "alarm set", "screen o")
                .any { m.contains(it) } -> KIND_SUCCESS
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
            progressLabelView?.text = "$progressLabelBase — ${(fraction * 100).toInt()}%"
            listOfNotNull(homePreview, picPreview, gifPreview).forEach { it.setProgress(fraction) }
        }
    }

    private fun endProgress() {
        runOnUiThread {
            progressContainer?.visibility = View.GONE
            progressView?.fraction = -1f
            listOfNotNull(homePreview, picPreview, gifPreview).forEach { it.setProgress(-1f) }
        }
    }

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
                        showUpdateBanner(info)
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

    private fun showUpdateBanner(info: AppUpdate.Info) {
        updateBanner?.visibility = View.VISIBLE
        updateBannerText?.text = "Version ${info.versionName} available"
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
        val folder = File(cacheDir, "updates")
        val dest = File(folder, "idotmatrix-${sanitizeFileName(info.versionName)}.apk")
        beginProgress("Downloading update ${info.versionName}…", cancellable = false)
        bg {
            try {
                folder.listFiles()?.forEach { it.delete() } // downloads of earlier updates
                val sha = AppUpdate.download(info.apkUrl, dest) { pct ->
                    if (pct >= 0) runOnUiThread { updateProgress(pct, 100) }
                }
                val expected = info.sha256
                if (!expected.isNullOrBlank() && !sha.equals(expected, ignoreCase = true)) {
                    dest.delete()
                    runOnUiThread {
                        endProgress()
                        updateDownloading = false
                        setStatus("Update failed: the download is damaged. Try again.")
                    }
                    return@bg
                }
                if (!isUpdateOfThisApp(dest)) {
                    dest.delete()
                    runOnUiThread {
                        endProgress()
                        updateDownloading = false
                        setStatus("Update rejected: it is signed with a different key. Install it manually from the release page.")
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

    /** Same app and same signing key: anything else would be refused by the installer, or not be ours. */
    private fun isUpdateOfThisApp(apk: File): Boolean {
        return try {
            val flags = if (Build.VERSION.SDK_INT >= 28) {
                PackageManager.GET_SIGNING_CERTIFICATES
            } else {
                @Suppress("DEPRECATION") PackageManager.GET_SIGNATURES
            }
            val archive = packageManager.getPackageArchiveInfo(apk.absolutePath, flags) ?: return false
            if (archive.packageName != packageName) return false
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

    // ------------------------------------------------------------------ dialogs

    private fun dismissOverlay() {
        stopCloudViewerAnimation()
        cloudViewerImage = null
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
            setPadding(p + systemInsets.left, p + systemInsets.top, p + systemInsets.right, p + systemInsets.bottom)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        panel.isClickable = true
        // long lists (the 12 slots) do not fit on small phones or with large fonts
        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER
            )
            addView(panel, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        holder.addView(scroll)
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

    private fun panelSizeIndex(): Int = prefs.getInt("panel_size", 0)

    private fun panelSizeLabel(index: Int): String {
        val detected = ble.discoveredScreenSize
        return if (index == 0 && detected != null) "Auto — $detected"
        else PANEL_SIZE_OPTIONS[index.coerceIn(0, PANEL_SIZE_OPTIONS.lastIndex)]
    }

    /** The panel size may have changed: everything that was made for the old one is stale. */
    private fun onPanelSizeKnown() {
        settingsValues["panel"]?.text = currentScreenSize().toString()
        schedulePreviewRefresh()
        refreshGifPreview()
        ensureDrawingSize()
    }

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

    private fun refreshConnectionUi(connectingOverride: Boolean? = null) {
        runOnUiThread {
            val connected = ble.isConnected
            val demo = ble.isDemo
            val busy = connectingOverride ?: connecting
            val dotColor = when {
                connected && demo -> PixelTheme.ACCENT
                connected -> PixelTheme.SUCCESS
                scanning -> PixelTheme.ACCENT
                busy -> PixelTheme.AQUA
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
                busy && demo -> "DEMO…"
                busy -> "CONNECTING"
                else -> "OFFLINE"
            }
            pillTextView?.setTextColor(dotColor)
            listOfNotNull(homePreview, picPreview, gifPreview, snakePreview, pongPreview, tetrisPreview, doomPreview).forEach { it.setConnected(connected) }
            val scanLabel = if (scanning) "Stop scan" else "Scan for displays"
            homeScanButton?.text = scanLabel
            // Scanning while connected is pointless and made the button/state contradictory.
            homeScanButton?.visibility = if (connected) View.GONE else View.VISIBLE
            settingsDemoToggle?.checked = demo
            homeEmptyText?.visibility = if (!connected && deviceObjects.isEmpty()) View.VISIBLE else View.GONE
            homeEmptyText?.text = if (scanning) "Looking for displays…" else "No displays yet — tap Scan."
            homeDisconnectButton?.visibility = if (connected) View.VISIBLE else View.GONE
            val (lastName, lastAddr) = rememberedDevice()
            val canReconnect = !connected && !busy && !lastAddr.isNullOrBlank()
            homeReconnectButton?.visibility = if (canReconnect) View.VISIBLE else View.GONE
            settingsRememberedText?.text = when {
                lastName != null -> "$lastName · $lastAddr"
                !lastAddr.isNullOrBlank() -> lastAddr
                else -> "None saved yet — connect once and it is remembered."
            }
            homeDeviceName?.text = if (connected && connectedName != null) connectedName else "Not connected"
            homeDeviceSub?.text = when {
                connected -> deviceInfoSummary ?: if (demo) "Demo display — no Bluetooth hardware needed." else "Connected · reading device info…"
                busy -> "Connecting…"
                scanning -> "Scanning for displays…"
                else -> "Not connected — scan and tap your display."
            }
            settingsValues["name"]?.text = connectedName ?: "Not connected"
            settingsValues["status"]?.text = deviceStatusDetail
                ?: if (busy) "Connecting…" else "Not connected"
        }
    }

    private fun connectDevice(device: DisplayDevice) {
        val now = System.currentTimeMillis()
        if (device.address == lastConnectAddress && now - lastConnectMs < 3000 && connecting) return
        lastConnectAddress = device.address
        lastConnectMs = now
        cancelAutoReconnect()
        connecting = true
        scanning = false
        deviceStatusDetail = null
        deviceInfoSummary = null
        setStatus("Connecting to ${ble.deviceNameOf(device)}…")
        refreshConnectionUi()
        ble.connect(device)
    }

    private fun tryReconnect(address: String) {
        if (ble.isConnected || connecting) return
        if (ble.isDemo) {
            connecting = true
            val name = ble.deviceNameOf(DemoDisplay.DEVICE)
            deviceStatusDetail = null
            deviceInfoSummary = null
            setStatus("Reconnecting to $name…")
            refreshConnectionUi()
            ble.connect(DemoDisplay.DEVICE)
            return
        }
        if (!ble.isBluetoothAvailable) {
            setStatus("Bluetooth LE is not available on this device.")
            return
        }
        if (!ble.isBluetoothEnabled) {
            askToEnableBluetooth()
            return
        }
        pendingReconnect = address // continues when the permission dialog is answered
        if (!ensureBlePermissions()) return
        pendingReconnect = null
        val name = prefs.getString("last_device_name", null)
        val device = DisplayDevice(address, name)
        connecting = true
        deviceStatusDetail = null
        deviceInfoSummary = null
        setStatus("Reconnecting to ${ble.deviceNameOf(device)}…")
        refreshConnectionUi()
        ble.connect(device)
    }

    /** Explicit user disconnect: clears status and remembered intent so auto-retry never fights it. */
    private fun disconnectFromDevice() {
        val name = connectedName
        cancelAutoReconnect()
        ble.disconnect()
        connectedName = null
        passwordProtected = false
        connecting = false
        scanning = false
        deviceStatusDetail = null
        deviceInfoSummary = null
        lastConnectAddress = null
        lastConnectMs = 0L
        settingsValues["status"]?.text = "Not connected"
        refreshConnectionUi()
        setStatus("Disconnected from ${name ?: "the display"}.")
    }

    /** After a lost connection (not after a wanted disconnect) tries again, less and less often. */
    private fun scheduleAutoReconnect(wasConnected: Boolean) {
        if (ble.isDemo) {
            // Demo mode always reconnects itself, so a simulated drop can be tested end to end.
            if (!wasConnected) return
            reconnectTries = 0
            setStatus("Trying to reconnect in 1 s…")
            mainHandler.removeCallbacks(autoReconnectRunnable)
            mainHandler.postDelayed(autoReconnectRunnable, 1000)
            return
        }
        if (!prefs.getBoolean("auto_reconnect", false)) return
        if (!wasConnected && reconnectTries == 0) return // the user's own attempt failed, they decide
        if (reconnectTries >= RECONNECT_DELAYS_MS.size || !ble.isBluetoothEnabled) {
            reconnectTries = 0
            return
        }
        val delay = RECONNECT_DELAYS_MS[reconnectTries++]
        setStatus("Trying to reconnect in ${delay / 1000} s…")
        mainHandler.removeCallbacks(autoReconnectRunnable)
        mainHandler.postDelayed(autoReconnectRunnable, delay)
    }

    private fun cancelAutoReconnect() {
        reconnectTries = 0
        mainHandler.removeCallbacks(autoReconnectRunnable)
    }

    @SuppressLint("MissingPermission") // ensureBlePermissions is the check
    private fun askToEnableBluetooth() {
        // the system dialog itself needs the "Nearby devices" permission since Android 12
        if (!ensureBlePermissions()) return
        try {
            startActivity(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
        } catch (_: Exception) {
            setStatus("Bluetooth is off — turn it on, then try again.")
        }
    }

    // ------------------------------------------------------------------ background helpers

    private fun bg(task: () -> Unit) = runOn(bgExecutor, task)

    /** Work nobody waits for: failures only go to the log. */
    private fun idle(task: () -> Unit) = runOn(idleExecutor) {
        try {
            task()
        } catch (e: Exception) {
            setStatus("Background work skipped: ${e.message ?: e.javaClass.simpleName}", KIND_INFO)
        }
    }

    private fun runOn(executor: java.util.concurrent.Executor, task: () -> Unit) {
        try {
            executor.execute {
                try {
                    task()
                } catch (e: Exception) {
                    if (!isDestroyed) setStatus("Error: ${e.message ?: e.javaClass.simpleName}")
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            // the activity is closing
        }
    }

    private fun requireConnected(): Boolean {
        if (!ble.isConnected) {
            setStatus("Not connected — scan and connect first.")
            return false
        }
        if (passwordProtected) {
            setStatus("This display is password-protected — password verification is not supported yet.", KIND_ERROR)
            return false
        }
        return true
    }

    /** Persisted index into [HEARTBEAT_OPTIONS] (0 = off). */
    private fun heartbeatIndex(): Int =
        prefs.getInt("heartbeat_interval_index", DEFAULT_HEARTBEAT_INDEX).coerceIn(0, HEARTBEAT_OPTIONS.lastIndex)

    /** Heartbeat period in milliseconds; 0 keeps dead-link detection off. */
    private fun heartbeatIntervalMs(): Long =
        HEARTBEAT_INTERVALS_MS.getOrElse(heartbeatIndex()) { 0L }

    /** Sends a command. [onSent] runs on the main thread once the panel has it. */
    private fun sendCommandUi(data: ByteArray, successMessage: String, onSent: () -> Unit = {}): Boolean {
        if (!requireConnected()) return false
        val client = ble
        client.io {
            try {
                if (client.sendCommand(data)) {
                    setStatus(successMessage)
                    runOnUiThread(onSent)
                } else {
                    setStatus("The display did not confirm that — it may have failed.")
                }
            } catch (e: Exception) {
                setStatus("Send failed: ${e.message}")
            }
        }
        return true
    }

    private class CancelledException : Exception()

    /** A prepared upload: [send] runs on the BLE thread, [frames] is what the panel shows afterwards. */
    private class Upload(
        val success: String,
        val frames: List<Pair<Bitmap, Int>> = emptyList(),
        val send: (DisplayClient) -> Boolean,
    )

    private fun packetUpload(
        packets: List<List<ByteArray>>, success: String, frames: List<Pair<Bitmap, Int>> = emptyList(),
        before: (DisplayClient) -> Unit = {},
    ) = Upload(success, frames) { client ->
        updateProgress(0, packets.size)
        before(client)
        client.sendUploadPackets(packets) { done, total -> updateProgress(done, total) }
    }

    /**
     * The way every picture, animation, text and alarm takes to the panel: [prepare] converts on
     * a background thread, then the BLE thread sends. Cancel works during both. [onSuccess] runs
     * on the main thread, only when the panel confirmed the upload.
     */
    private fun startUpload(label: String, prepare: () -> Upload, onSuccess: () -> Unit) {
        if (!requireConnected()) return
        if (!uploadBusy.compareAndSet(false, true)) {
            setStatus("Something is still being sent — wait for it, or tap Cancel first.")
            return
        }
        val client = ble
        client.prepareUpload()
        beginProgress(label)
        fun finish(message: String, kind: Int) {
            if (client !== ble) return // demo mode was switched meanwhile, which already cleaned up
            uploadBusy.set(false)
            endProgress()
            setStatus(message, kind)
        }
        fun guarded(step: () -> Unit) {
            try {
                step()
            } catch (_: CancelledException) {
                finish("Sending cancelled.", KIND_INFO)
            } catch (e: Exception) {
                finish("$label failed: ${e.message ?: e.javaClass.simpleName}", KIND_ERROR)
            }
        }
        bg {
            guarded {
                val upload = prepare()
                val queued = client.io {
                    guarded {
                        if (client.uploadCancelled) throw CancelledException()
                        if (upload.send(client)) {
                            finish(upload.success, KIND_SUCCESS)
                            runOnUiThread {
                                if (upload.frames.isNotEmpty()) {
                                    shownFrames = upload.frames
                                    homePreview?.setFrames(shownFrames)
                                }
                                onSuccess()
                            }
                        } else if (client.uploadCancelled) {
                            throw CancelledException()
                        } else {
                            finish("$label failed — the display did not confirm it.", KIND_ERROR)
                        }
                    }
                }
                if (!queued) finish("Not connected — scan and connect first.", KIND_ERROR)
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
        if (!ble.isConnected) return@Runnable
        if (uploadBusy.get()) { // comes back when the running upload is through
            scheduleAutoResend()
            return@Runnable
        }
        setStatus("Applying the new color balancing…")
        action()
    }

    /** Live draw: send what changed after each finished stroke (when enabled + connected). */
    private fun maybeAutoSendDrawing() {
        if (!(liveDrawToggle?.checked ?: true) || !ble.isConnected || passwordProtected || liveDrawBusy) return
        val view = drawingView ?: return
        if (!view.hasUnsent) return
        val pixels = view.takeUnsent(everything = false)
        liveDrawBusy = true
        val client = ble
        val queued = client.io {
            val ok = try {
                sendPixels(client, pixels, cancellable = false) { }
            } catch (_: Exception) {
                false
            }
            runOnUiThread {
                if (client !== ble) return@runOnUiThread
                liveDrawBusy = false
                if (ok) {
                    resendLast = { sendDrawing() }
                    maybeAutoSendDrawing() // strokes made in the meantime
                } else {
                    view.markUnsent(pixels.values.flatten())
                    setStatus("A stroke could not be sent.")
                }
            }
        }
        if (!queued) liveDrawBusy = false
    }

    /** Runs on the BLE thread. One command carries one color. */
    private fun sendPixels(
        client: DisplayClient, byColor: Map<Int, List<Pair<Int, Int>>>, cancellable: Boolean, onProgress: (Int) -> Unit,
    ): Boolean {
        val perCommand = Protocol.graffitiPixelsPerCommand(client.blePacketSize)
        var sent = 0
        for ((color, pixels) in byColor) {
            for (part in pixels.chunked(perCommand)) {
                if (cancellable && client.uploadCancelled) return false
                val command = Protocol.graffitiCommands(
                    Color.red(color), Color.green(color), Color.blue(color), part, perCommand,
                ).single()
                if (!client.sendCommand(command)) return false
                sent += part.size
                onProgress(sent)
            }
        }
        return true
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
        val gif = gifBytes
        if (lastMediaIsGif && gif != null) prewarmGif(gif)
        else sourceName?.let { File(libraryDir(), it) }?.takeIf { it.isFile }?.let { preprocessLibraryFile(it) }
    }

    /** Converts with the current settings, so that Send only has to send. */
    private fun prewarmGif(bytes: ByteArray) {
        val size = currentScreenSize()
        val mode = fitMode(gifFitPos)
        val nearest = gifPixelToggle?.checked ?: true
        val correction = getCorrection()
        val crop = gifCrop
        idle { convertGifCached(bytes, size.width, size.height, mode, nearest, correction, crop) }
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
        val crop = picCrop
        bg {
            val corrected = ImageConverter.correctedBitmap(
                src, size.width, size.height, mode, nearest, correction, crop = crop,
            )
            runOnUiThread {
                previewBitmap = corrected
                picPreview?.setBitmap(corrected)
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

    /** How long each stored item stays on screen in the panel's slot cycle (persisted default). */
    private fun slotDisplayTimeSeconds(): Int =
        prefs.getInt("slot_display_time", Protocol.DEFAULT_DISPLAY_TIME_SECONDS).coerceIn(1, 0xFFFF)

    private fun slotDisplayTimeOptions(): List<Int> =
        (SLOT_DISPLAY_TIME_OPTIONS + slotDisplayTimeSeconds()).distinct().sorted()

    /**
     * Destination picker shared by pictures, GIFs and cloud items: "Show now" sends directly,
     * a slot asks for the display time of the stored item's cycle and remembers the choice.
     * Cancelling the time dialog keeps the previous destination.
     */
    private fun chooseDestination(currentPos: Int, onChosen: (pos: Int, displayTimeSeconds: Int) -> Unit) {
        showChoiceDialog("Destination", DEST_OPTIONS, currentPos) { picked ->
            if (picked == 0) {
                onChosen(0, slotDisplayTimeSeconds())
            } else {
                val options = slotDisplayTimeOptions()
                val labels = options.map { "Each item shows for $it seconds" }
                showChoiceDialog("Slot display time", labels, options.indexOf(slotDisplayTimeSeconds())) { timeIndex ->
                    val seconds = options[timeIndex]
                    prefs.edit().putInt("slot_display_time", seconds).apply()
                    onChosen(picked, seconds)
                }
            }
        }
    }

    // ------------------------------------------------------------------ screen builders

    private fun buildScreen(id: String): View = when (id) {
        SCREEN_HOME -> buildHome()
        SCREEN_MODEL -> buildModel()
        SCREEN_RHYTHM -> buildRhythm()
        SCREEN_GAMES -> buildGames()
        SCREEN_SNAKE -> buildSnake()
        SCREEN_GAME_PAD -> buildGamePad()
        SCREEN_PONG -> buildPong()
        SCREEN_TETRIS -> buildTetris()
        SCREEN_DOOM -> buildDoom()
        SCREEN_SETTINGS -> buildSettings()
        SCREEN_PICTURE -> buildPictureEditor()
        SCREEN_GIF -> buildGifEditor()
        SCREEN_TEXT -> buildTextEditor()
        SCREEN_GRAFFITI -> buildGraffitiEditor()
        SCREEN_TOOLS -> buildTools()
        SCREEN_COLOR_TOOLS -> buildColorTools()
        SCREEN_ALARMS -> buildAlarms()
        SCREEN_SLOTS -> buildSlots()
        SCREEN_MAINTENANCE -> buildMaintenance()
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

    /** Two label/value pairs side by side, keeping the Device card half as tall. */
    private fun settingValuePair(
        parent: LinearLayout,
        left: Pair<String, Pair<String, String>>,
        right: Pair<String, Pair<String, String>>,
    ) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = PixelTheme.dp(this@MainActivity, 4) }
        }
        fun cell(entry: Pair<String, Pair<String, String>>): LinearLayout {
            val (key, pair) = entry
            val (label, initial) = pair
            val cell = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    rightMargin = PixelTheme.dp(this@MainActivity, 6)
                }
            }
            cell.addView(pixelText(this, label, 11f, PixelTheme.TEXT_MUTED))
            val valueView = pixelText(this, initial, 12.5f, PixelTheme.TEXT, bold = true).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            cell.addView(valueView)
            settingsValues[key] = valueView
            return cell
        }
        row.addView(cell(left))
        row.addView(cell(right))
        parent.addView(row)
    }

    private fun refreshChips(chips: List<PixelChip>, selectedIndex: Int) {
        chips.forEachIndexed { i, chip -> chip.setChipSelected(i == selectedIndex) }
    }

    private fun fitChipsRow(parent: LinearLayout, chips: MutableList<PixelChip>, isGif: Boolean) {
        val row = horizontalRow(this, 6)
        parent.addView(row)
        val labels = listOf("Fit", "Fill", "Stretch")
        chips.clear()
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
            gravity = Gravity.CENTER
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
            setFrames(shownFrames)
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
        info.addView(panelToggle("Power", powerOn, { Protocol.screenOnOffCommand(it) }, "Screen on.", "Screen off.") { on ->
            powerOn = on
            prefs.edit().putBoolean("power_on", on).apply()
        })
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
                Triple("cloud", "Cloud") { showModelTab(MODEL_SUBTAB_CLOUD) },
            ),
        )
        for ((rowIndex, rowTiles) in tiles.withIndex()) {
            val row = horizontalRow(this, if (rowIndex == 0) 0 else 5)
            gridCard.addView(row)
            for ((icon, label, action) in rowTiles) {
                quickTile(row, icon, label, action)
            }
        }

        // compact connection card: one row of actions + discovered displays
        page.addView(sectionHeader(this, "Connection"))
        val connCard = pixelCard(this)
        page.addView(connCard)
        val actionRow = horizontalRow(this, 0).also { connCard.addView(it) }
        homeScanButton = stackedButton(actionRow, this, "Scan", fill = PixelTheme.GREEN_DARK, weight = 1f) {
            toggleScan()
        }
        homeReconnectButton = stackedButton(actionRow, this, "Reconnect", fill = PixelTheme.BTN_SECONDARY, weight = 1f) {
            val addr = rememberedDevice().second
            if (addr.isNullOrBlank()) setStatus("No remembered display yet — scan and connect once.") else tryReconnect(addr)
        }
        homeDisconnectButton = stackedButton(actionRow, this, "Disconnect", danger = true, weight = 1f) {
            disconnectFromDevice()
        }.apply { visibility = View.GONE }
        homeEmptyText = pixelText(this, "No displays yet — tap Scan.", 12f, PixelTheme.TEXT_DIM).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = PixelTheme.dp(this@MainActivity, 6) }
        }
        connCard.addView(homeEmptyText)
        deviceAdapter = DeviceAdapter()
        homeDeviceList = ListView(this).apply {
            adapter = deviceAdapter
            divider = null
            dividerHeight = 0
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, PixelTheme.dp(this@MainActivity, 96)
            ).apply { topMargin = PixelTheme.dp(this@MainActivity, 6) }
            setOnItemClickListener { _, _, position, _ ->
                deviceObjects.getOrNull(position)?.let { connectDevice(it) }
            }
        }
        connCard.addView(homeDeviceList)
        if (deviceObjects.isNotEmpty()) {
            homeEmptyText?.visibility = View.GONE
            homeDeviceList?.visibility = View.VISIBLE
            fitDeviceList()
        }
        return scroll
    }

    /**
     * A switch that mirrors something on the panel: it only stays flipped, and [onApplied] is
     * only called, when the panel was told.
     */
    private fun panelToggle(
        label: String, initial: Boolean, command: (Boolean) -> ByteArray,
        onMessage: String, offMessage: String, onApplied: (Boolean) -> Unit,
    ): PixelToggleRow {
        lateinit var row: PixelToggleRow
        row = PixelToggleRow(this, label, initial) { on ->
            val queued = sendCommandUi(command(on), if (on) onMessage else offMessage) { onApplied(on) }
            if (!queued) row.checked = !on
        }
        return row
    }

    /** Every found display is visible; the page scrolls, not a small list inside it. */
    private fun fitDeviceList() {
        val list = homeDeviceList ?: return
        list.layoutParams = list.layoutParams.apply {
            height = PixelTheme.dp(this@MainActivity, 66) * deviceObjects.size.coerceIn(1, 6)
        }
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
            !ble.isBluetoothEnabled -> askToEnableBluetooth()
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

    // ---- Model (merged: Local library + Cloud Gallery subtabs) ----

    /** The Model tab: a Local | Cloud segmented row over the two files-in-a-grid screens, kept built and shown/hidden like every screen. */
    private fun buildModel(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        val subtabRow = horizontalRow(this, 4).apply {
            val p = PixelTheme.dp(this@MainActivity, 12)
            setPadding(p, 0, p, 0)
        }
        val localChip = PixelChip(this, "Local") { showModelSubtab(MODEL_SUBTAB_LOCAL) }
        val cloudChip = PixelChip(this, "Cloud") { showModelSubtab(MODEL_SUBTAB_CLOUD) }
        modelLocalChip = localChip
        modelCloudChip = cloudChip
        subtabRow.addView(localChip)
        subtabRow.addView(cloudChip)
        root.addView(subtabRow)

        val content = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            ).apply { topMargin = PixelTheme.dp(this@MainActivity, 2) }
        }
        val localView = buildLibrary()
        val cloudView = buildCloud()
        modelLocalView = localView
        modelCloudView = cloudView
        content.addView(localView)
        content.addView(cloudView)
        root.addView(content)
        applyModelSubtab()
        return root
    }

    private fun applyModelSubtab() {
        val cloud = modelSubtab == MODEL_SUBTAB_CLOUD
        modelLocalChip?.setChipSelected(!cloud)
        modelCloudChip?.setChipSelected(cloud)
        modelLocalView?.visibility = if (cloud) View.GONE else View.VISIBLE
        modelCloudView?.visibility = if (cloud) View.VISIBLE else View.GONE
        if (currentTab == TAB_MODEL && screenStack.size == 1) {
            headerTitleView?.text = screenTitle(SCREEN_MODEL)
        }
    }

    private fun showModelSubtab(subtab: String) {
        modelSubtab = if (subtab == MODEL_SUBTAB_CLOUD) MODEL_SUBTAB_CLOUD else MODEL_SUBTAB_LOCAL
        prefs.edit().putString("model_subtab", modelSubtab).apply()
        applyModelSubtab()
        if (currentTab == TAB_MODEL && screenStack.size == 1) onModelSubtabShown()
    }

    /** Runs when the Model tab (or its Cloud subtab) becomes visible: refresh the library, or fetch the first cloud page once. */
    private fun onModelSubtabShown() {
        if (modelSubtab == MODEL_SUBTAB_CLOUD) {
            if (!cloudAutoTried && cloudItems.isEmpty() && !cloudFetching) {
                cloudAutoTried = true
                fetchCloudPage(1)
            }
        } else {
            refreshLibrary()
        }
    }

    /** Horizontally scrollable chip row: chips keep their natural width instead of squeezing into equal slots. */
    private fun chipScrollRow(): Pair<HorizontalScrollView, LinearLayout> {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val scroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
            addView(row)
        }
        return scroll to row
    }

    /** PixelChip fills its row by default; in a scrollable row it should take its natural width. */
    private fun naturalChip(chip: PixelChip): PixelChip {
        chip.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            val m = PixelTheme.dp(this@MainActivity, 2)
            leftMargin = m
            rightMargin = m
            topMargin = m
        }
        return chip
    }

    /** Borderless icon tap target for floating bars (no bevel box of its own). */
    private fun nakedIconButton(icon: String, desc: String, sizeDp: Int, onClick: () -> Unit): FrameLayout {
        val s = PixelTheme.dp(this, sizeDp)
        return FrameLayout(this).apply {
            layoutParams = ViewGroup.LayoutParams(s, s)
            contentDescription = desc
            isClickable = true
            isFocusable = true
            addView(PixelIconView(this@MainActivity).apply {
                this.icon = icon
                tint = PixelTheme.ACCENT
                val inner = PixelTheme.dp(this@MainActivity, sizeDp * 2 / 3)
                layoutParams = FrameLayout.LayoutParams(inner, inner, Gravity.CENTER)
            })
            setOnClickListener { onClick() }
        }
    }

    // ---- Model / Local (My Material) ----

    private fun buildLibrary(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val p = PixelTheme.dp(this@MainActivity, 12)
            setPadding(p, PixelTheme.dp(this@MainActivity, 4), p, PixelTheme.dp(this@MainActivity, 10))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        val (chipScroll, chipRow) = chipScrollRow()
        root.addView(chipScroll)
        val filters = listOf("ALL" to "All", "PICTURE" to "Pics", "GIF" to "GIFs", "DRAWING" to "Draw", "AUDIO" to "Audio")
        libraryChips.clear()
        for ((key, label) in filters) {
            val chip = naturalChip(PixelChip(this, label) { })
            chip.setOnClickListener {
                libraryFilter = key
                refreshLibraryChips()
                applyLibraryFilter()
            }
            libraryChips.add(chip)
            chipRow.addView(chip)
        }
        refreshLibraryChips()

        val listBox = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            ).apply { topMargin = PixelTheme.dp(this@MainActivity, 4) }
        }
        libraryAdapter = LibraryAdapter()
        libraryGrid = GridView(this).apply {
            numColumns = 3
            verticalSpacing = PixelTheme.dp(this@MainActivity, 8)
            horizontalSpacing = PixelTheme.dp(this@MainActivity, 8)
            stretchMode = GridView.STRETCH_COLUMN_WIDTH
            selector = android.graphics.drawable.ColorDrawable(Color.TRANSPARENT)
            adapter = libraryAdapter
            // Room at the bottom so the last row scrolls clear of the + button.
            clipToPadding = false
            setPadding(0, 0, 0, PixelTheme.dp(this@MainActivity, 72))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
            setOnItemClickListener { _, _, position, _ ->
                libraryShown.getOrNull(position)?.let { showLibraryItemActions(it) }
            }
        }
        listBox.addView(libraryGrid)
        libraryEmptyText = pixelText(this, "Nothing here yet — tap + to add a picture or GIF, or save one from Cloud.", 12.5f, PixelTheme.TEXT_DIM).apply {
            gravity = Gravity.CENTER
            isClickable = true
            setOnClickListener { showModelSubtab(MODEL_SUBTAB_CLOUD) }
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER
            )
        }
        listBox.addView(libraryEmptyText)

        // One floating + button instead of a full-width import row: it offers both pickers.
        val fabSize = PixelTheme.dp(this, 52)
        val fab = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(PixelTheme.GREEN_DARK)
            }
            elevation = PixelTheme.dp(this@MainActivity, 6).toFloat()
            contentDescription = "Add a picture or GIF"
            isClickable = true
            isFocusable = true
            addView(PixelIconView(this@MainActivity).apply {
                icon = "plus"
                tint = Color.WHITE
                layoutParams = FrameLayout.LayoutParams(
                    PixelTheme.dp(this@MainActivity, 26), PixelTheme.dp(this@MainActivity, 26), Gravity.CENTER
                )
            })
            setOnClickListener {
                showActionSheet(
                    "Add to My Material", null,
                    listOf(
                        ActionItem("Add picture") { launchImagePicker() },
                        ActionItem("Add GIF") { launchGifPicker() },
                    ),
                )
            }
        }
        listBox.addView(fab, FrameLayout.LayoutParams(
            fabSize, fabSize, Gravity.BOTTOM or Gravity.END
        ).apply {
            val m = PixelTheme.dp(this@MainActivity, 14)
            setMargins(0, 0, m, m)
        })
        root.addView(listBox)
        applyLibraryFilter()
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
        val (chipScroll, chipRow) = chipScrollRow()
        root.addView(chipScroll)
        cloudChips.clear()
        for ((index, category) in CloudGallery.CATEGORIES.withIndex()) {
            val chip = naturalChip(PixelChip(this, category.second) {
                cloudCategoryPos = index
                refreshChips(cloudChips, cloudCategoryPos)
                cloudPageNumber = 1
                fetchCloudPage(1)
            })
            cloudChips.add(chip)
            chipRow.addView(chip)
        }
        refreshChips(cloudChips, cloudCategoryPos)

        // Grid with a floating paging pill over its bottom edge instead of a separate button row.
        val listBox = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            ).apply { topMargin = PixelTheme.dp(this@MainActivity, 4) }
        }
        root.addView(listBox)

        cloudAdapter = CloudAdapter()
        cloudGridView = GridView(this).apply {
            numColumns = 3
            verticalSpacing = PixelTheme.dp(this@MainActivity, 8)
            horizontalSpacing = PixelTheme.dp(this@MainActivity, 8)
            stretchMode = GridView.STRETCH_COLUMN_WIDTH
            selector = android.graphics.drawable.ColorDrawable(Color.TRANSPARENT)
            adapter = cloudAdapter
            clipToPadding = false
            // Room at the bottom so the last row scrolls clear of the paging pill.
            setPadding(0, 0, 0, PixelTheme.dp(this@MainActivity, 64))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
            setOnItemClickListener { _, _, position, _ -> showCloudItemViewer(position) }
        }
        listBox.addView(cloudGridView)

        val pill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = PixelTheme.dp(this@MainActivity, 24).toFloat()
                setColor(PixelTheme.TOOLTIP_FILL)
                setStroke(PixelTheme.dp(this@MainActivity, 1), PixelTheme.TOOLTIP_BORDER)
            }
            elevation = PixelTheme.dp(this@MainActivity, 4).toFloat()
            val hp = PixelTheme.dp(this@MainActivity, 6)
            setPadding(hp, PixelTheme.dp(this@MainActivity, 4), hp, PixelTheme.dp(this@MainActivity, 4))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            ).apply { bottomMargin = PixelTheme.dp(this@MainActivity, 12) }
        }
        pill.addView(nakedIconButton("chevron_left", "Previous page", 30) {
            if (cloudPageNumber > 1) fetchCloudPage(cloudPageNumber - 1)
        })
        cloudPageLabel = pixelText(this, cloudPageText(), 11.5f, PixelTheme.TEXT_MUTED, bold = true).apply {
            gravity = Gravity.CENTER
            minWidth = PixelTheme.dp(this@MainActivity, 92)
            val hp = PixelTheme.dp(this@MainActivity, 6)
            setPadding(hp, 0, hp, 0)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        pill.addView(cloudPageLabel)
        pill.addView(nakedIconButton("chevron_right", "Next page", 30) {
            if (cloudPageNumber < cloudTotalPages) fetchCloudPage(cloudPageNumber + 1)
        })
        pill.addView(nakedIconButton("refresh", "Refresh cloud gallery", 30) {
            fetchCloudPage(cloudPageNumber, reload = true)
        }, LinearLayout.LayoutParams(
            PixelTheme.dp(this, 30), PixelTheme.dp(this, 30)
        ).apply { leftMargin = PixelTheme.dp(this@MainActivity, 6) })
        listBox.addView(pill)
        return root
    }

    // ---- Games (live pixel-diff rendering, see android/GAME-RENDERING.md) ----

    private fun buildGames(): View {
        val (scroll, page) = scrollPage()
        page.addView(sectionHeader(this, "Playable"))
        page.addView(gameCard("Snake", "Live pixel-diff over BLE · about 10 fps on the panel", SCREEN_SNAKE))
        page.addView(gameCard("Pong", "You (cyan) vs the panel (magenta) · first to 7", SCREEN_PONG))
        page.addView(gameCard("Tetris", "Falling blocks · gravity speeds up as you level", SCREEN_TETRIS))
        page.addView(gameCard("Doom", "32×32 raycast FPS · clear the demons, reach the cyan exit", SCREEN_DOOM))
        page.addView(pixelBody(this, "Games run on the phone and stream pixel diffs to the panel — the panel itself has no input.", 12f).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = PixelTheme.dp(this@MainActivity, 12) }
        })
        return scroll
    }

    /** One tappable row on the Games tab: game title, one-line description, chevron. */
    private fun gameCard(title: String, description: String, screen: String): View {
        val card = pixelCard(this).apply {
            isClickable = true
            isFocusable = true
            contentDescription = title
            setOnClickListener { openScreen(screen) }
        }
        val row = horizontalRow(this, 0).apply { gravity = Gravity.CENTER_VERTICAL }
        card.addView(row)
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        row.addView(texts)
        texts.addView(pixelText(this, title, 16f, PixelTheme.TEXT, bold = true))
        texts.addView(pixelBody(this, description, 12f))
        row.addView(PixelIconView(this).apply {
            icon = "chevron_right"
            tint = PixelTheme.TEXT_MUTED
            layoutParams = LinearLayout.LayoutParams(
                PixelTheme.dp(this@MainActivity, 22), PixelTheme.dp(this@MainActivity, 22)
            )
        })
        return card
    }

    private fun buildSnake(): View {
        val (scroll, page) = scrollPage()
        page.addView(sectionHeader(this, "Snake"))
        val preview = PanelPreviewView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, PixelTheme.dp(this@MainActivity, 300)
            )
            setConnected(ble.isConnected)
            var downX = 0f
            var downY = 0f
            setOnTouchListener { _, event ->
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = event.x
                        downY = event.y
                        parent?.requestDisallowInterceptTouchEvent(true)
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        val dx = event.x - downX
                        val dy = event.y - downY
                        if (Math.abs(dx) > Math.abs(dy) && Math.abs(dx) > 24) {
                            snakeQueue(if (dx > 0) SnakeGame.Direction.RIGHT else SnakeGame.Direction.LEFT)
                        } else if (Math.abs(dy) > 24) {
                            snakeQueue(if (dy > 0) SnakeGame.Direction.DOWN else SnakeGame.Direction.UP)
                        }
                        true
                    }
                    else -> false
                }
            }
        }
        snakePreview = preview
        page.addView(preview)

        val status = pixelText(this, "Score 0", 14f, PixelTheme.TEXT, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = PixelTheme.dp(this@MainActivity, 10) }
        }
        snakeStatusViews.add(status)
        page.addView(status)

        val buttonRow = horizontalRow(this, 8)
        page.addView(buttonRow)
        val play = pixelButton(this, "Start", fill = PixelTheme.GREEN_DARK) { toggleSnake() }.apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                topMargin = PixelTheme.dp(this@MainActivity, 6)
                leftMargin = PixelTheme.dp(this@MainActivity, 2)
                rightMargin = PixelTheme.dp(this@MainActivity, 2)
            }
        }
        snakePlayButtons.add(play)
        buttonRow.addView(play)
        stackedButton(buttonRow, this, "Restart", fill = PixelTheme.BTN_SECONDARY, weight = 1f) { restartSnake() }
        stackedButton(buttonRow, this, "Gamepad", weight = 1f) { openGamePad(SCREEN_SNAKE) }

        val upRow = horizontalRow(this, 10)
        page.addView(upRow)
        upRow.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        stackedButton(upRow, this, "Up", weight = 1f) { snakeQueue(SnakeGame.Direction.UP) }.apply {
            minimumHeight = PixelTheme.dp(this@MainActivity, 48)
        }
        upRow.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        val padRow = horizontalRow(this, 6)
        page.addView(padRow)
        stackedButton(padRow, this, "Left", weight = 1f) { snakeQueue(SnakeGame.Direction.LEFT) }.apply {
            minimumHeight = PixelTheme.dp(this@MainActivity, 48)
        }
        stackedButton(padRow, this, "Down", weight = 1f) { snakeQueue(SnakeGame.Direction.DOWN) }.apply {
            minimumHeight = PixelTheme.dp(this@MainActivity, 48)
        }
        stackedButton(padRow, this, "Right", weight = 1f) { snakeQueue(SnakeGame.Direction.RIGHT) }.apply {
            minimumHeight = PixelTheme.dp(this@MainActivity, 48)
        }

        page.addView(pixelBody(this, "Swipe the preview or use the keys. Gamepad mode is eyes-free: joystick steering while you watch the panel — rotate sideways and the layout follows. Leaving stops the game and puts the clock back on the panel.", 12f).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = PixelTheme.dp(this@MainActivity, 12) }
        })
        newSnakeGame()
        return scroll
    }

    /**
     * Universal eyes-free gamepad screen for every live game (see [gamePadTarget]):
     * no preview, a thumb joystick at the bottom left and the action buttons at the
     * right, so the player watches the panel. The layout is purely
     * fixed-size plus weights, so rotating the phone sideways (allowed here, see
     * [onScreenShown]) simply reflows it — joystick left, buttons right.
     */
    private fun buildGamePad(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val p = PixelTheme.dp(this@MainActivity, 16)
            setPadding(p, p, p, p)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val topRow = horizontalRow(this, 0).apply { gravity = Gravity.CENTER_VERTICAL }
        root.addView(topRow)
        topRow.addView(pixelIconButton(this, "back", "Exit gamepad", sizeDp = 44) { goBack() })
        val status = pixelText(this, "Score 0", 14f, PixelTheme.TEXT, bold = true).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        padStatusView = status
        topRow.addView(status)
        topRow.addView(pixelIconButton(this, "refresh", "Restart", sizeDp = 44) { gamePadRestart() })

        // Empty middle: the player's eyes are on the panel, not the phone.
        root.addView(View(this), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        root.addView(controls)

        val joySize = PixelTheme.dp(this, 176)
        val joystick = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(joySize, joySize)
            contentDescription = "Joystick — drag to steer"
            isClickable = true
            isFocusable = true
            val base = View(this@MainActivity).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(PixelTheme.PANEL)
                    setStroke(PixelTheme.dp(this@MainActivity, 2), PixelTheme.ACCENT)
                }
                val baseSize = PixelTheme.dp(this@MainActivity, 144)
                layoutParams = FrameLayout.LayoutParams(baseSize, baseSize, Gravity.CENTER)
            }
            addView(base)
            val knob = View(this@MainActivity).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(PixelTheme.GREEN_DARK)
                    setStroke(PixelTheme.dp(this@MainActivity, 1), PixelTheme.TOOLTIP_BORDER)
                }
                elevation = PixelTheme.dp(this@MainActivity, 4).toFloat()
                val knobSize = PixelTheme.dp(this@MainActivity, 64)
                layoutParams = FrameLayout.LayoutParams(knobSize, knobSize, Gravity.CENTER)
            }
            addView(knob)
            var lastDir: SnakeGame.Direction? = null
            setOnTouchListener { v, event ->
                val cx = v.width / 2f
                val cy = v.height / 2f
                when (event.action) {
                    MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                        var dx = event.x - cx
                        var dy = event.y - cy
                        val len = Math.hypot(dx.toDouble(), dy.toDouble()).toFloat()
                        val maxTravel = PixelTheme.dp(this@MainActivity, 48).toFloat()
                        if (len > maxTravel) {
                            dx *= maxTravel / len
                            dy *= maxTravel / len
                        }
                        knob.translationX = dx
                        knob.translationY = dy
                        val deadZone = PixelTheme.dp(this@MainActivity, 26).toFloat()
                        if (len > deadZone) {
                            val dir = if (Math.abs(dx) > Math.abs(dy)) {
                                if (dx > 0) SnakeGame.Direction.RIGHT else SnakeGame.Direction.LEFT
                            } else {
                                if (dy > 0) SnakeGame.Direction.DOWN else SnakeGame.Direction.UP
                            }
                            if (dir != lastDir) {
                                lastDir = dir
                                gamePadDirectionChanged(dir)
                                buzz(12)
                            }
                            gamePadStickHeld(dir, dy)
                        } else {
                            gamePadStickReleased()
                        }
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        knob.translationX = 0f
                        knob.translationY = 0f
                        lastDir = null
                        gamePadStickReleased()
                        v.performClick()
                        true
                    }
                    else -> false
                }
            }
        }
        controls.addView(joystick)

        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                leftMargin = PixelTheme.dp(this@MainActivity, 16)
            }
        }
        controls.addView(actions)
        val play = pixelButton(this, "Start", fill = PixelTheme.GREEN_DARK) { gamePadToggle() }.apply {
            minimumHeight = PixelTheme.dp(this@MainActivity, 56)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        padPlayButton = play
        actions.addView(play)
        val restart = pixelButton(this, "Restart", fill = PixelTheme.BTN_SECONDARY) { gamePadRestart() }.apply {
            minimumHeight = PixelTheme.dp(this@MainActivity, 56)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = PixelTheme.dp(this@MainActivity, 12) }
        }
        actions.addView(restart)
        // Action button: locks the Tetris piece, fires in Doom (hidden for the other games).
        val drop = pixelButton(this, "Drop", fill = PixelTheme.BTN_SECONDARY) { gamePadAction() }.apply {
            minimumHeight = PixelTheme.dp(this@MainActivity, 56)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = PixelTheme.dp(this@MainActivity, 12) }
            visibility = View.GONE
        }
        padDropButton = drop
        actions.addView(drop)
        val hint = pixelText(this, "Drag the stick · eyes on the panel", 11.5f, PixelTheme.TEXT_MUTED).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = PixelTheme.dp(this@MainActivity, 10) }
        }
        padHintView = hint
        actions.addView(hint)

        updateGamePadUi()
        return root
    }

    /** Opens the universal gamepad controlling [target] (a game screen id). */
    private fun openGamePad(target: String) {
        stopPadRepeat()
        gamePadTarget = target
        openScreen(SCREEN_GAME_PAD)
    }

    private fun gamePadTitle(): String = when (gamePadTarget) {
        SCREEN_PONG -> "Pong — Gamepad"
        SCREEN_TETRIS -> "Tetris — Gamepad"
        SCREEN_DOOM -> "Doom — Gamepad"
        else -> "Snake — Gamepad"
    }

    /** Stick direction *changes* (edge-triggered): steering for Snake, discrete moves for Tetris/Doom. */
    private fun gamePadDirectionChanged(dir: SnakeGame.Direction) {
        when (gamePadTarget) {
            SCREEN_PONG -> Unit // the paddle is continuous, handled in gamePadStickHeld
            SCREEN_TETRIS -> when (dir) {
                SnakeGame.Direction.LEFT -> tetrisMove(-1)
                SnakeGame.Direction.RIGHT -> tetrisMove(1)
                SnakeGame.Direction.DOWN -> tetrisSoftDrop()
                SnakeGame.Direction.UP -> tetrisRotate()
            }
            SCREEN_DOOM -> when (dir) {
                SnakeGame.Direction.LEFT -> doomTurn(-1)
                SnakeGame.Direction.RIGHT -> doomTurn(1)
                SnakeGame.Direction.UP -> doomMove(1)
                SnakeGame.Direction.DOWN -> doomMove(-1)
            }
            else -> snakeQueue(dir)
        }
    }

    /**
     * Stick held beyond the dead zone, on every move event. Pong moves the
     * paddle proportionally to vertical travel; both Pong and Tetris then
     * keep repeating while the stick stays held ([startPadRepeat]), so a
     * stationary held finger still moves — touch-move events alone would
     * stall the moment the finger stops. Snake needs neither (its queued
     * direction latches until the next change).
     */
    private fun gamePadStickHeld(dir: SnakeGame.Direction, dy: Float) {
        when (gamePadTarget) {
            SCREEN_PONG -> {
                if (dir == SnakeGame.Direction.UP || dir == SnakeGame.Direction.DOWN) {
                    val stepPx = PixelTheme.dp(this, 10).toFloat()
                    val steps = if (stepPx > 0f) maxOf(1, (Math.abs(dy) / stepPx).toInt()) else 1
                    pongMovePlayer(if (dy > 0) steps else -steps)
                    startPadRepeat(dir, steps)
                } else {
                    stopPadRepeat()
                }
            }
            SCREEN_TETRIS -> {
                if (dir == SnakeGame.Direction.LEFT || dir == SnakeGame.Direction.RIGHT || dir == SnakeGame.Direction.DOWN) {
                    startPadRepeat(dir, 1)
                } else {
                    stopPadRepeat()
                }
            }
            SCREEN_DOOM -> startPadRepeat(dir, 1)
            else -> Unit
        }
    }

    private fun gamePadStickReleased() = stopPadRepeat()

    private fun startPadRepeat(dir: SnakeGame.Direction, steps: Int) {
        if (padRepeatDir == dir) {
            padRepeatSteps = steps
            return
        }
        stopPadRepeat()
        padRepeatDir = dir
        padRepeatSteps = steps
        mainHandler.postDelayed(padRepeatRunnable, padRepeatDelayMs())
    }

    private fun stopPadRepeat() {
        padRepeatDir = null
        mainHandler.removeCallbacks(padRepeatRunnable)
    }

    private fun padRepeatDelayMs(): Long = when (gamePadTarget) {
        SCREEN_PONG -> 90L
        SCREEN_DOOM -> 140L
        else -> 160L
    }

    private fun padRepeatTick() {
        val dir = padRepeatDir ?: return
        when (gamePadTarget) {
            SCREEN_PONG -> when (dir) {
                SnakeGame.Direction.UP -> pongMovePlayer(-padRepeatSteps)
                SnakeGame.Direction.DOWN -> pongMovePlayer(padRepeatSteps)
                else -> Unit
            }
            SCREEN_TETRIS -> when (dir) {
                SnakeGame.Direction.LEFT -> tetrisMove(-1)
                SnakeGame.Direction.RIGHT -> tetrisMove(1)
                SnakeGame.Direction.DOWN -> tetrisSoftDrop()
                else -> Unit
            }
            SCREEN_DOOM -> when (dir) {
                SnakeGame.Direction.LEFT -> doomTurn(-1)
                SnakeGame.Direction.RIGHT -> doomTurn(1)
                SnakeGame.Direction.UP -> doomMove(1)
                SnakeGame.Direction.DOWN -> doomMove(-1)
            }
            else -> Unit
        }
        if (padRepeatDir == dir) mainHandler.postDelayed(padRepeatRunnable, padRepeatDelayMs())
    }

    private fun gamePadToggle() {
        when (gamePadTarget) {
            SCREEN_PONG -> togglePong()
            SCREEN_TETRIS -> toggleTetris()
            SCREEN_DOOM -> toggleDoom()
            else -> toggleSnake()
        }
    }

    private fun gamePadRestart() {
        when (gamePadTarget) {
            SCREEN_PONG -> restartPong()
            SCREEN_TETRIS -> restartTetris()
            SCREEN_DOOM -> restartDoom()
            else -> restartSnake()
        }
    }

    /** Extra action button: Drop locks a Tetris piece, Fire shoots in Doom. */
    private fun gamePadAction() {
        when (gamePadTarget) {
            SCREEN_DOOM -> doomFire()
            else -> tetrisHardDrop()
        }
    }

    /** Refreshes the pad from its target game: status/label via that game's update, action button per game. */
    private fun updateGamePadUi() {
        when (gamePadTarget) {
            SCREEN_PONG -> updatePongUi()
            SCREEN_TETRIS -> updateTetrisUi()
            SCREEN_DOOM -> updateDoomUi()
            else -> updateSnakeUi()
        }
        val showAction = gamePadTarget == SCREEN_TETRIS || gamePadTarget == SCREEN_DOOM
        padDropButton?.visibility = if (showAction) View.VISIBLE else View.GONE
        padDropButton?.text = if (gamePadTarget == SCREEN_DOOM) "Fire" else "Drop"
        padHintView?.text = when (gamePadTarget) {
            SCREEN_TETRIS -> "Stick: move · rotate · soft-drop — Drop locks"
            SCREEN_PONG -> "Drag the stick up/down · eyes on the panel"
            SCREEN_DOOM -> "Stick: move/turn · Fire shoots · eyes on the panel"
            else -> "Drag the stick · eyes on the panel"
        }
    }

    /** The pad mirrors its target game's status text (set from each game's update function). */
    private fun setPadStatus(status: String, screen: String) {
        if (gamePadTarget == screen) padStatusView?.text = status
    }

    private fun setPadPlayLabel(label: String, screen: String) {
        if (gamePadTarget == screen) padPlayButton?.text = label
    }

    /** Game frames follow the same balancing as pictures/drawing: raw game colours through the correction, pure black stays black (erase). */
    private fun correctedGameFrame(frame: IntArray): IntArray {
        val correction = getCorrection()
        if (correction.isIdentity) return frame
        val cache = mutableMapOf<Int, Int>()
        return IntArray(frame.size) { i ->
            val raw = frame[i]
            if (raw == SnakeGame.BLACK) {
                raw
            } else {
                cache.getOrPut(raw) {
                    val c = correction.applyToRgb(Color.red(raw), Color.green(raw), Color.blue(raw))
                    Color.rgb(c[0], c[1], c[2])
                }
            }
        }
    }

    private fun frameBitmap(frame: IntArray, width: Int, height: Int): Bitmap =
        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply {
            setPixels(frame, 0, width, 0, 0, width, height)
        }

    private fun newSnakeGame() {
        stopSnakeLoop()
        val size = currentScreenSize()
        snakeGame = SnakeGame(size.width, size.height)
        snakeGeneration++
        snakeFrame.reset()
        snakeSendBusy.set(false)
        snakeLastMs = 0
        snakeLastCommands = 0
        snakeFramesSent = 0
        val game = snakeGame!!
        snakePreview?.setBitmap(frameBitmap(correctedGameFrame(game.frame()), game.width, game.height))
        updateSnakeUi()
    }

    private fun snakeQueue(direction: SnakeGame.Direction) {
        snakeGame?.queueDirection(direction)
    }

    private fun toggleSnake() {
        val game = snakeGame ?: return
        if (snakeRunning) {
            stopSnakeLoop()
            updateSnakeUi()
            return
        }
        if (!game.alive || game.won) newSnakeGame()
        startSnakeLoop()
    }

    private fun restartSnake() {
        newSnakeGame()
        startSnakeLoop()
    }

    private fun startSnakeLoop() {
        if (!requireConnected()) return
        snakeRunning = true
        ble.setHighPriority(true)
        mainHandler.removeCallbacks(snakeTickRunnable)
        mainHandler.postDelayed(snakeTickRunnable, 0)
        updateSnakeUi()
    }

    private fun stopSnakeLoop() {
        if (snakeRunning) ble.setHighPriority(false)
        snakeRunning = false
        mainHandler.removeCallbacks(snakeTickRunnable)
    }

    /** Leaving the Snake screen: stop ticking and put the clock back on the panel (a frozen game frame is a dead end). */
    private fun stopSnakeOnLeave() {
        if (snakeGame == null) return
        stopSnakeLoop()
        snakeGeneration++
        if (snakeFrame.everSent && ble.isConnected) {
            val client = ble
            client.io {
                client.sendCommand(Protocol.setTimeCommand(), waitForAck = false)
                val c = correctedChosenColor()
                client.sendCommand(
                    Protocol.clockCommand(
                        clockStylePos, clockDateToggle?.checked ?: true, clock24Toggle?.checked ?: true,
                        c[0], c[1], c[2],
                    ),
                )
            }
        }
        snakeFrame.reset()
        snakeSendBusy.set(false)
    }

    private fun snakeTick() {
        if (!snakeRunning) return
        val game = snakeGame ?: return
        val generation = snakeGeneration
        val scoreBefore = game.score
        game.step()
        if (game.score > scoreBefore && game.alive && !game.won) buzz(35)
        val frame = correctedGameFrame(game.frame())
        snakePreview?.setBitmap(frameBitmap(frame, game.width, game.height))
        sendSnakeFrame(frame, generation)
        if (!game.alive || game.won) {
            snakeRunning = false
            ble.setHighPriority(false)
            buzz(160)
            if (game.won) {
                setStatus("Snake complete — board filled. Score ${game.score}.", KIND_SUCCESS)
            } else {
                setStatus("Game over — score ${game.score}.", KIND_ERROR)
            }
            updateSnakeUi()
            return
        }
        updateSnakeUi()
        mainHandler.postDelayed(snakeTickRunnable, game.tickMs())
    }

    /**
     * Sends one frame as a colour-grouped pixel diff on the BLE thread (serialised there).
     * At most one frame is in flight: while a send runs, later frames are dropped and the
     * next diff is taken against the last fully acked frame, so the panel catches up to the
     * latest state instead of playing back a stale queue.
     */
    private fun sendSnakeFrame(frame: IntArray, generation: Int) {
        val game = snakeGame ?: return
        if (!ble.isConnected) return
        if (!snakeSendBusy.compareAndSet(false, true)) return
        val client = ble
        val plan = snakeFrame.begin(frame.size, SnakeGame.BLACK)
        val clear = plan.clear
        val diff = GameDiff.diff(plan.baseline, frame, game.width, game.height)
        val perCommand = Protocol.graffitiPixelsPerCommand(client.blePacketSize)
        val commands = (if (clear) 1 else 0) + diff.values.sumOf { (it.size + perCommand - 1) / perCommand }
        val queued = client.io {
            if (snakeGeneration != generation) return@io
            val started = System.nanoTime()
            var ok = true
            try {
                if (clear) ok = client.sendCommand(Protocol.fullscreenColorCommand(0, 0, 0))
                if (ok) ok = sendPixels(client, diff, cancellable = false) { }
            } catch (_: Exception) {
                ok = false
            }
            val ms = (System.nanoTime() - started) / 1_000_000
            runOnUiThread {
                if (snakeGeneration != generation) return@runOnUiThread
                snakeSendBusy.set(false)
                snakeLastMs = ms
                snakeLastCommands = commands
                if (ok) {
                    snakeFrame.onSent(frame)
                    snakeFramesSent++
                } else {
                    // Partial frame on the panel: force a full resync next frame.
                    snakeFrame.onFailed()
                    setStatus("A game frame could not be sent — resyncing.")
                }
                updateSnakeUi()
            }
        }
        if (!queued) {
            snakeSendBusy.set(false)
            snakeFrame.onFailed()
        }
    }

    private fun updateSnakeUi() {
        val game = snakeGame
        val label = when {
            game == null -> "Start"
            snakeRunning -> "Pause"
            !game.alive || game.won -> "Play again"
            snakeFramesSent > 0 -> "Resume"
            else -> "Start"
        }
        snakePlayButtons.forEach { it.text = label }
        setPadPlayLabel(label, SCREEN_SNAKE)
        val fps = if (snakeLastMs > 0) 1000.0 / snakeLastMs else 0.0
        val status = when {
            game == null -> ""
            !game.alive -> "Game over · Score ${game.score} · ${snakeFramesSent} frames sent"
            game.won -> "Board filled · Score ${game.score}"
            else -> "Score ${game.score} · ${String.format(Locale.US, "%.1f", fps)} fps · " +
                "${snakeLastCommands} cmd · ${snakeLastMs} ms" + if (snakeRunning) "" else " · paused"
        }
        snakeStatusViews.forEach { it.text = status }
        setPadStatus(status, SCREEN_SNAKE)
    }

    private fun buildPong(): View {
        val (scroll, page) = scrollPage()
        page.addView(sectionHeader(this, "Pong"))
        val preview = PanelPreviewView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, PixelTheme.dp(this@MainActivity, 300)
            )
            setConnected(ble.isConnected)
            var lastY = 0f
            var carry = 0f
            setOnTouchListener { v, event ->
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        lastY = event.y
                        carry = 0f
                        parent?.requestDisallowInterceptTouchEvent(true)
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val panelHeight = (pongGame?.height ?: currentScreenSize().height).toFloat()
                        if (v.height > 0) {
                            val rows = (event.y - lastY) * panelHeight / v.height + carry
                            val step = rows.toInt()
                            carry = rows - step
                            if (step != 0) {
                                pongMovePlayer(step)
                            }
                        }
                        lastY = event.y
                        true
                    }
                    else -> false
                }
            }
        }
        pongPreview = preview
        page.addView(preview)

        val status = pixelText(this, "Player 0 · AI 0", 14f, PixelTheme.TEXT, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = PixelTheme.dp(this@MainActivity, 10) }
        }
        pongStatusViews.add(status)
        page.addView(status)

        val buttonRow = horizontalRow(this, 8)
        page.addView(buttonRow)
        val play = pixelButton(this, "Start", fill = PixelTheme.GREEN_DARK) { togglePong() }.apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                topMargin = PixelTheme.dp(this@MainActivity, 6)
                leftMargin = PixelTheme.dp(this@MainActivity, 2)
                rightMargin = PixelTheme.dp(this@MainActivity, 2)
            }
        }
        pongPlayButtons.add(play)
        buttonRow.addView(play)
        stackedButton(buttonRow, this, "Restart", fill = PixelTheme.BTN_SECONDARY, weight = 1f) { restartPong() }
        stackedButton(buttonRow, this, "Gamepad", weight = 1f) { openGamePad(SCREEN_PONG) }

        // Hold-to-move paddle buttons: one step on press, then repeat while held.
        fun paddleButton(row: LinearLayout, label: String, dy: Int) {
            val button = stackedButton(row, this, label, weight = 1f) { }
            button.minimumHeight = PixelTheme.dp(this, 48)
            val repeat = object : Runnable {
                override fun run() {
                    pongMovePlayer(dy)
                    mainHandler.postDelayed(this, 90)
                }
            }
            button.setOnTouchListener { v, event ->
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        v.isPressed = true
                        pongMovePlayer(dy)
                        mainHandler.postDelayed(repeat, 140)
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        mainHandler.removeCallbacks(repeat)
                        v.isPressed = false
                        v.performClick()
                        true
                    }
                    else -> false
                }
            }
        }
        val paddleRow = horizontalRow(this, 6)
        page.addView(paddleRow)
        paddleButton(paddleRow, "Up", -1)
        paddleButton(paddleRow, "Down", 1)

        page.addView(pixelBody(this, "Drag the preview or hold Up/Down to move the cyan paddle (left). First to 7 wins. The Gamepad button is the eyes-free stick — drag it up/down while you watch the panel. Leaving stops the game and puts the clock back on the panel.", 12f).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = PixelTheme.dp(this@MainActivity, 12) }
        })
        newPongGame()
        return scroll
    }

    private fun newPongGame() {
        stopPongLoop()
        val size = currentScreenSize()
        pongGame = PongGame(size.width, size.height)
        pongGeneration++
        pongFrame.reset()
        pongSendBusy.set(false)
        pongLastMs = 0
        pongLastCommands = 0
        pongFramesSent = 0
        val game = pongGame!!
        pongPreview?.setBitmap(frameBitmap(correctedGameFrame(game.frame()), game.width, game.height))
        updatePongUi()
    }

    private fun pongMovePlayer(dy: Int) {
        pongGame?.movePlayer(dy)
        renderPongNow()
    }

    private fun renderPongNow() {
        val game = pongGame ?: return
        val frame = correctedGameFrame(game.frame())
        pongPreview?.setBitmap(frameBitmap(frame, game.width, game.height))
        sendPongFrame(frame, pongGeneration)
    }

    private fun togglePong() {
        val game = pongGame ?: return
        if (pongRunning) {
            stopPongLoop()
            updatePongUi()
            return
        }
        if (game.finished) newPongGame()
        startPongLoop()
    }

    private fun restartPong() {
        newPongGame()
        startPongLoop()
    }

    private fun startPongLoop() {
        if (!requireConnected()) return
        pongRunning = true
        ble.setHighPriority(true)
        mainHandler.removeCallbacks(pongTickRunnable)
        mainHandler.postDelayed(pongTickRunnable, 0)
        updatePongUi()
    }

    private fun stopPongLoop() {
        if (pongRunning) ble.setHighPriority(false)
        pongRunning = false
        mainHandler.removeCallbacks(pongTickRunnable)
    }

    /** Leaving the Pong screen: stop ticking and put the clock back on the panel. */
    private fun stopPongOnLeave() {
        if (pongGame == null) return
        stopPongLoop()
        pongGeneration++
        if (pongFrame.everSent && ble.isConnected) {
            val client = ble
            client.io {
                client.sendCommand(Protocol.setTimeCommand(), waitForAck = false)
                val c = correctedChosenColor()
                client.sendCommand(
                    Protocol.clockCommand(
                        clockStylePos, clockDateToggle?.checked ?: true, clock24Toggle?.checked ?: true,
                        c[0], c[1], c[2],
                    ),
                )
            }
        }
        pongFrame.reset()
        pongSendBusy.set(false)
    }

    private fun pongTick() {
        if (!pongRunning) return
        val game = pongGame ?: return
        val generation = pongGeneration
        val goalsBefore = game.playerScore + game.aiScore
        game.step()
        if (game.playerScore + game.aiScore > goalsBefore && !game.finished) buzz(35)
        val frame = correctedGameFrame(game.frame())
        pongPreview?.setBitmap(frameBitmap(frame, game.width, game.height))
        sendPongFrame(frame, generation)
        if (game.finished) {
            pongRunning = false
            ble.setHighPriority(false)
            buzz(160)
            if (game.playerWon) {
                setStatus("Pong match won — ${game.playerScore}:${game.aiScore}.", KIND_SUCCESS)
            } else {
                setStatus("Pong match lost — ${game.playerScore}:${game.aiScore}.", KIND_ERROR)
            }
            updatePongUi()
            return
        }
        updatePongUi()
        mainHandler.postDelayed(pongTickRunnable, game.tickMs())
    }

    /** Same send contract as [sendSnakeFrame]: at most one frame in flight, diffed against the last acked frame. */
    private fun sendPongFrame(frame: IntArray, generation: Int) {
        val game = pongGame ?: return
        if (!ble.isConnected) return
        if (!pongSendBusy.compareAndSet(false, true)) return
        val client = ble
        val plan = pongFrame.begin(frame.size, PongGame.BLACK)
        val clear = plan.clear
        val diff = GameDiff.diff(plan.baseline, frame, game.width, game.height)
        val perCommand = Protocol.graffitiPixelsPerCommand(client.blePacketSize)
        val commands = (if (clear) 1 else 0) + diff.values.sumOf { (it.size + perCommand - 1) / perCommand }
        val queued = client.io {
            if (pongGeneration != generation) return@io
            val started = System.nanoTime()
            var ok = true
            try {
                if (clear) ok = client.sendCommand(Protocol.fullscreenColorCommand(0, 0, 0))
                if (ok) ok = sendPixels(client, diff, cancellable = false) { }
            } catch (_: Exception) {
                ok = false
            }
            val ms = (System.nanoTime() - started) / 1_000_000
            runOnUiThread {
                if (pongGeneration != generation) return@runOnUiThread
                pongSendBusy.set(false)
                pongLastMs = ms
                pongLastCommands = commands
                if (ok) {
                    pongFrame.onSent(frame)
                    pongFramesSent++
                } else {
                    // Partial frame on the panel: force a full resync next frame.
                    pongFrame.onFailed()
                    setStatus("A game frame could not be sent — resyncing.")
                }
                updatePongUi()
            }
        }
        if (!queued) {
            pongSendBusy.set(false)
            pongFrame.onFailed()
        }
    }

    private fun updatePongUi() {
        val game = pongGame
        val label = when {
            game == null -> "Start"
            pongRunning -> "Pause"
            game.finished -> "Play again"
            pongFramesSent > 0 -> "Resume"
            else -> "Start"
        }
        pongPlayButtons.forEach { it.text = label }
        setPadPlayLabel(label, SCREEN_PONG)
        val fps = if (pongLastMs > 0) 1000.0 / pongLastMs else 0.0
        val status = when {
            game == null -> ""
            game.finished -> "Match over · Player ${game.playerScore} · AI ${game.aiScore}"
            else -> "Player ${game.playerScore} · AI ${game.aiScore} · ${String.format(Locale.US, "%.1f", fps)} fps · " +
                "${pongLastCommands} cmd · ${pongLastMs} ms" + if (pongRunning) "" else " · paused"
        }
        pongStatusViews.forEach { it.text = status }
        setPadStatus(status, SCREEN_PONG)
    }

    private fun buildTetris(): View {
        val (scroll, page) = scrollPage()
        page.addView(sectionHeader(this, "Tetris"))
        val preview = PanelPreviewView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, PixelTheme.dp(this@MainActivity, 300)
            )
            setConnected(ble.isConnected)
            var downX = 0f
            var downY = 0f
            setOnTouchListener { _, event ->
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = event.x
                        downY = event.y
                        parent?.requestDisallowInterceptTouchEvent(true)
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        val dx = event.x - downX
                        val dy = event.y - downY
                        when {
                            Math.abs(dx) > Math.abs(dy) && Math.abs(dx) > 24 -> tetrisMove(if (dx > 0) 1 else -1)
                            dy > 24 -> tetrisSoftDrop()
                            else -> tetrisRotate()
                        }
                        true
                    }
                    else -> false
                }
            }
        }
        tetrisPreview = preview
        page.addView(preview)

        val status = pixelText(this, "Score 0", 14f, PixelTheme.TEXT, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = PixelTheme.dp(this@MainActivity, 10) }
        }
        tetrisStatusViews.add(status)
        page.addView(status)

        val buttonRow = horizontalRow(this, 8)
        page.addView(buttonRow)
        val play = pixelButton(this, "Start", fill = PixelTheme.GREEN_DARK) { toggleTetris() }.apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                topMargin = PixelTheme.dp(this@MainActivity, 6)
                leftMargin = PixelTheme.dp(this@MainActivity, 2)
                rightMargin = PixelTheme.dp(this@MainActivity, 2)
            }
        }
        tetrisPlayButtons.add(play)
        buttonRow.addView(play)
        stackedButton(buttonRow, this, "Restart", fill = PixelTheme.BTN_SECONDARY, weight = 1f) { restartTetris() }
        stackedButton(buttonRow, this, "Gamepad", weight = 1f) { openGamePad(SCREEN_TETRIS) }

        // Hold-to-repeat buttons (same pattern as Pong's paddle buttons): one
        // step on press, a short delay, then repeat while held, so sliding a
        // piece across or soft-dropping several cells is one hold, not many taps.
        fun holdButton(row: LinearLayout, label: String, action: () -> Unit) {
            val button = stackedButton(row, this, label, weight = 1f) { }
            button.minimumHeight = PixelTheme.dp(this, 48)
            val repeat = object : Runnable {
                override fun run() {
                    action()
                    mainHandler.postDelayed(this, 110)
                }
            }
            button.setOnTouchListener { v, event ->
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        v.isPressed = true
                        action()
                        mainHandler.postDelayed(repeat, 320)
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        mainHandler.removeCallbacks(repeat)
                        v.isPressed = false
                        v.performClick()
                        true
                    }
                    else -> false
                }
            }
        }

        val moveRow = horizontalRow(this, 6)
        page.addView(moveRow)
        holdButton(moveRow, "Left") { tetrisMove(-1) }
        stackedButton(moveRow, this, "Rotate", weight = 1f) { tetrisRotate() }.apply {
            minimumHeight = PixelTheme.dp(this@MainActivity, 48)
        }
        holdButton(moveRow, "Right") { tetrisMove(1) }
        val dropRow = horizontalRow(this, 6)
        page.addView(dropRow)
        holdButton(dropRow, "Down") { tetrisSoftDrop() }
        stackedButton(dropRow, this, "Drop", fill = PixelTheme.BTN_SECONDARY, weight = 1f) { tetrisHardDrop() }.apply {
            minimumHeight = PixelTheme.dp(this@MainActivity, 48)
        }

        page.addView(pixelBody(this, "Buttons or swipes on the preview: sideways moves, swipe down (or Down) drops one cell, tap/swipe up rotates, Drop locks the piece. The grey piece is where it will land. The Gamepad button is the eyes-free stick (move, rotate, soft-drop, plus a Drop button). Leaving stops the game and puts the clock back on the panel.", 12f).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = PixelTheme.dp(this@MainActivity, 12) }
        })
        newTetrisGame()
        return scroll
    }

    private fun newTetrisGame() {
        stopTetrisLoop()
        val size = currentScreenSize()
        tetrisGame = TetrisGame(size.width, size.height)
        tetrisGeneration++
        tetrisFrame.reset()
        tetrisSendBusy.set(false)
        tetrisLastMs = 0
        tetrisLastCommands = 0
        tetrisFramesSent = 0
        val game = tetrisGame!!
        tetrisPreview?.setBitmap(frameBitmap(correctedGameFrame(game.frame()), game.width, game.height))
        updateTetrisUi()
    }

    private fun tetrisMove(dx: Int) {
        val game = tetrisGame ?: return
        if (game.move(dx)) renderTetrisNow()
    }

    private fun tetrisRotate() {
        val game = tetrisGame ?: return
        if (game.rotate()) renderTetrisNow()
    }

    private fun tetrisSoftDrop() {
        val game = tetrisGame ?: return
        game.softDrop()
        renderTetrisNow()
    }

    private fun tetrisHardDrop() {
        val game = tetrisGame ?: return
        if (game.gameOver) return
        game.hardDrop()
        buzz(20)
        renderTetrisNow()
    }

    private fun renderTetrisNow() {
        val game = tetrisGame ?: return
        val frame = correctedGameFrame(game.frame())
        tetrisPreview?.setBitmap(frameBitmap(frame, game.width, game.height))
        sendTetrisFrame(frame, tetrisGeneration)
        updateTetrisUi()
    }

    private fun toggleTetris() {
        val game = tetrisGame ?: return
        if (tetrisRunning) {
            stopTetrisLoop()
            updateTetrisUi()
            return
        }
        if (game.gameOver) newTetrisGame()
        startTetrisLoop()
    }

    private fun restartTetris() {
        newTetrisGame()
        startTetrisLoop()
    }

    private fun startTetrisLoop() {
        if (!requireConnected()) return
        tetrisRunning = true
        ble.setHighPriority(true)
        mainHandler.removeCallbacks(tetrisTickRunnable)
        mainHandler.postDelayed(tetrisTickRunnable, 0)
        updateTetrisUi()
    }

    private fun stopTetrisLoop() {
        if (tetrisRunning) ble.setHighPriority(false)
        tetrisRunning = false
        mainHandler.removeCallbacks(tetrisTickRunnable)
    }

    /** Leaving the Tetris screen: stop ticking and put the clock back on the panel. */
    private fun stopTetrisOnLeave() {
        if (tetrisGame == null) return
        stopTetrisLoop()
        tetrisGeneration++
        if (tetrisFrame.everSent && ble.isConnected) {
            val client = ble
            client.io {
                client.sendCommand(Protocol.setTimeCommand(), waitForAck = false)
                val c = correctedChosenColor()
                client.sendCommand(
                    Protocol.clockCommand(
                        clockStylePos, clockDateToggle?.checked ?: true, clock24Toggle?.checked ?: true,
                        c[0], c[1], c[2],
                    ),
                )
            }
        }
        tetrisFrame.reset()
        tetrisSendBusy.set(false)
    }

    private fun tetrisTick() {
        if (!tetrisRunning) return
        val game = tetrisGame ?: return
        val generation = tetrisGeneration
        val scoreBefore = game.score
        game.step()
        if (game.score > scoreBefore && !game.gameOver) buzz(35)
        val frame = correctedGameFrame(game.frame())
        tetrisPreview?.setBitmap(frameBitmap(frame, game.width, game.height))
        sendTetrisFrame(frame, generation)
        if (game.gameOver) {
            tetrisRunning = false
            ble.setHighPriority(false)
            buzz(160)
            setStatus("Tetris game over — score ${game.score}, ${game.lines} lines.", KIND_ERROR)
            updateTetrisUi()
            return
        }
        updateTetrisUi()
        mainHandler.postDelayed(tetrisTickRunnable, game.tickMs())
    }

    /** Same send contract as [sendSnakeFrame]: at most one frame in flight, diffed against the last acked frame. */
    private fun sendTetrisFrame(frame: IntArray, generation: Int) {
        val game = tetrisGame ?: return
        if (!ble.isConnected) return
        if (!tetrisSendBusy.compareAndSet(false, true)) return
        val client = ble
        val plan = tetrisFrame.begin(frame.size, TetrisGame.BLACK)
        val clear = plan.clear
        val diff = GameDiff.diff(plan.baseline, frame, game.width, game.height)
        val perCommand = Protocol.graffitiPixelsPerCommand(client.blePacketSize)
        val commands = (if (clear) 1 else 0) + diff.values.sumOf { (it.size + perCommand - 1) / perCommand }
        val queued = client.io {
            if (tetrisGeneration != generation) return@io
            val started = System.nanoTime()
            var ok = true
            try {
                if (clear) ok = client.sendCommand(Protocol.fullscreenColorCommand(0, 0, 0))
                if (ok) ok = sendPixels(client, diff, cancellable = false) { }
            } catch (_: Exception) {
                ok = false
            }
            val ms = (System.nanoTime() - started) / 1_000_000
            runOnUiThread {
                if (tetrisGeneration != generation) return@runOnUiThread
                tetrisSendBusy.set(false)
                tetrisLastMs = ms
                tetrisLastCommands = commands
                if (ok) {
                    tetrisFrame.onSent(frame)
                    tetrisFramesSent++
                } else {
                    // Partial frame on the panel: force a full resync next frame.
                    tetrisFrame.onFailed()
                    setStatus("A game frame could not be sent — resyncing.")
                }
                updateTetrisUi()
            }
        }
        if (!queued) {
            tetrisSendBusy.set(false)
            tetrisFrame.onFailed()
        }
    }

    private fun updateTetrisUi() {
        val game = tetrisGame
        val label = when {
            game == null -> "Start"
            tetrisRunning -> "Pause"
            game.gameOver -> "Play again"
            tetrisFramesSent > 0 -> "Resume"
            else -> "Start"
        }
        tetrisPlayButtons.forEach { it.text = label }
        setPadPlayLabel(label, SCREEN_TETRIS)
        val fps = if (tetrisLastMs > 0) 1000.0 / tetrisLastMs else 0.0
        val status = when {
            game == null -> ""
            game.gameOver -> "Game over · Score ${game.score} · ${game.lines} lines"
            else -> "Score ${game.score} · ${game.lines} lines · level ${game.level} · " +
                "${String.format(Locale.US, "%.1f", fps)} fps · ${tetrisLastCommands} cmd · ${tetrisLastMs} ms" +
                if (tetrisRunning) "" else " · paused"
        }
        tetrisStatusViews.forEach { it.text = status }
        setPadStatus(status, SCREEN_TETRIS)
    }

    private fun buildDoom(): View {
        val (scroll, page) = scrollPage()
        page.addView(sectionHeader(this, "Doom"))
        val preview = PanelPreviewView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, PixelTheme.dp(this@MainActivity, 300)
            )
            setConnected(ble.isConnected)
            var downX = 0f
            var downY = 0f
            setOnTouchListener { _, event ->
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = event.x
                        downY = event.y
                        parent?.requestDisallowInterceptTouchEvent(true)
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        val dx = event.x - downX
                        val dy = event.y - downY
                        if (Math.abs(dx) > Math.abs(dy) && Math.abs(dx) > 24) {
                            doomTurn(if (dx > 0) 1 else -1)
                        } else if (Math.abs(dy) > 24) {
                            doomMove(if (dy < 0) 1 else -1)
                        }
                        true
                    }
                    else -> false
                }
            }
        }
        doomPreview = preview
        page.addView(preview)

        val status = pixelText(this, "HP 100 · Ammo 24 · Demons 4", 14f, PixelTheme.TEXT, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = PixelTheme.dp(this@MainActivity, 10) }
        }
        doomStatusViews.add(status)
        page.addView(status)

        val buttonRow = horizontalRow(this, 8)
        page.addView(buttonRow)
        val play = pixelButton(this, "Start", fill = PixelTheme.GREEN_DARK) { toggleDoom() }.apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                topMargin = PixelTheme.dp(this@MainActivity, 6)
                leftMargin = PixelTheme.dp(this@MainActivity, 2)
                rightMargin = PixelTheme.dp(this@MainActivity, 2)
            }
        }
        doomPlayButtons.add(play)
        buttonRow.addView(play)
        stackedButton(buttonRow, this, "Restart", fill = PixelTheme.BTN_SECONDARY, weight = 1f) { restartDoom() }
        stackedButton(buttonRow, this, "Gamepad", weight = 1f) { openGamePad(SCREEN_DOOM) }

        fun holdButton(row: LinearLayout, label: String, action: () -> Unit) {
            val button = stackedButton(row, this, label, weight = 1f) { }
            button.minimumHeight = PixelTheme.dp(this, 48)
            val repeat = object : Runnable {
                override fun run() {
                    action()
                    mainHandler.postDelayed(this, 140)
                }
            }
            button.setOnTouchListener { v, event ->
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        v.isPressed = true
                        action()
                        mainHandler.postDelayed(repeat, 300)
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        mainHandler.removeCallbacks(repeat)
                        v.isPressed = false
                        v.performClick()
                        true
                    }
                    else -> false
                }
            }
        }

        val turnRow = horizontalRow(this, 6)
        page.addView(turnRow)
        holdButton(turnRow, "Turn L") { doomTurn(-1) }
        holdButton(turnRow, "Forward") { doomMove(1) }
        holdButton(turnRow, "Turn R") { doomTurn(1) }
        val walkRow = horizontalRow(this, 6)
        page.addView(walkRow)
        holdButton(walkRow, "Back") { doomMove(-1) }
        stackedButton(walkRow, this, "Fire", fill = PixelTheme.RED_DARK_FILL, weight = 1f) { doomFire() }.apply {
            minimumHeight = PixelTheme.dp(this@MainActivity, 48)
        }

        page.addView(pixelBody(this, "Swipe the preview: up/down walks, left/right turns. Clear every red demon, then step into the cyan exit to move to the next of 3 maps. The HUD on the panel shows health (green bar, red when low) and ammo (yellow bar); green crosses heal and yellow crates refill ammo. Gamepad: stick moves/turns, Fire shoots. Leaving stops the game and puts the clock back on the panel.", 12f).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = PixelTheme.dp(this@MainActivity, 12) }
        })
        newDoomGame()
        return scroll
    }

    private fun newDoomGame() {
        stopDoomLoop()
        val size = currentScreenSize()
        doomGame = DoomGame(size.width, size.height)
        doomGeneration++
        doomFrame.reset()
        doomSendBusy.set(false)
        doomLastMs = 0
        doomLastCommands = 0
        doomFramesSent = 0
        val game = doomGame!!
        doomPreview?.setBitmap(frameBitmap(correctedGameFrame(game.frame()), game.width, game.height))
        updateDoomUi()
    }

    private fun doomMove(direction: Int) {
        val game = doomGame ?: return
        if (game.finished) return
        val healthBefore = game.health
        val ammoBefore = game.ammo
        val levelBefore = game.level
        if (direction > 0) game.moveForward() else game.moveBackward()
        if (game.health > healthBefore || game.ammo > ammoBefore) buzz(20)
        if (game.level != levelBefore) buzz(60)
        if (game.finished) finishDoom() else renderDoomNow()
    }

    private fun doomTurn(direction: Int) {
        val game = doomGame ?: return
        if (game.finished) return
        if (direction < 0) game.turnLeft() else game.turnRight()
        renderDoomNow()
    }

    private fun doomFire() {
        val game = doomGame ?: return
        if (game.finished) return
        val killsBefore = game.kills
        val levelBefore = game.level
        if (!game.fire()) {
            setStatus("Out of ammo — find a yellow ammo crate.", KIND_ERROR)
            return
        }
        if (game.kills > killsBefore) buzz(40) else buzz(12)
        if (game.level != levelBefore) buzz(60)
        if (game.finished) finishDoom() else renderDoomNow()
    }

    private fun renderDoomNow() {
        val game = doomGame ?: return
        val frame = correctedGameFrame(game.frame())
        doomPreview?.setBitmap(frameBitmap(frame, game.width, game.height))
        sendDoomFrame(frame, doomGeneration)
        updateDoomUi()
    }

    private fun toggleDoom() {
        val game = doomGame ?: return
        if (doomRunning) {
            stopDoomLoop()
            updateDoomUi()
            return
        }
        if (game.finished) newDoomGame()
        startDoomLoop()
    }

    private fun restartDoom() {
        newDoomGame()
        startDoomLoop()
    }

    private fun startDoomLoop() {
        if (!requireConnected()) return
        doomRunning = true
        ble.setHighPriority(true)
        mainHandler.removeCallbacks(doomTickRunnable)
        mainHandler.postDelayed(doomTickRunnable, 0)
        updateDoomUi()
    }

    private fun stopDoomLoop() {
        if (doomRunning) ble.setHighPriority(false)
        doomRunning = false
        mainHandler.removeCallbacks(doomTickRunnable)
    }

    /** Leaving the Doom screen: stop ticking and put the clock back on the panel. */
    private fun stopDoomOnLeave() {
        if (doomGame == null) return
        stopDoomLoop()
        doomGeneration++
        if (doomFrame.everSent && ble.isConnected) {
            val client = ble
            client.io {
                client.sendCommand(Protocol.setTimeCommand(), waitForAck = false)
                val c = correctedChosenColor()
                client.sendCommand(
                    Protocol.clockCommand(
                        clockStylePos, clockDateToggle?.checked ?: true, clock24Toggle?.checked ?: true,
                        c[0], c[1], c[2],
                    ),
                )
            }
        }
        doomFrame.reset()
        doomSendBusy.set(false)
    }

    private fun finishDoom() {
        val game = doomGame ?: return
        stopDoomLoop()
        buzz(180)
        if (game.won) {
            setStatus("Doom complete — ${game.levelCount} maps cleared, ${game.kills} demons killed.", KIND_SUCCESS)
        } else {
            setStatus("Doom over — killed ${game.kills} demons on map ${game.level}/${game.levelCount}.", KIND_ERROR)
        }
        renderDoomNow()
    }

    private fun doomTick() {
        if (!doomRunning) return
        val game = doomGame ?: return
        val generation = doomGeneration
        val healthBefore = game.health
        game.step()
        if (game.health < healthBefore) buzz(35)
        if (game.finished) {
            finishDoom()
            return
        }
        val frame = correctedGameFrame(game.frame())
        doomPreview?.setBitmap(frameBitmap(frame, game.width, game.height))
        sendDoomFrame(frame, generation)
        updateDoomUi()
        mainHandler.postDelayed(doomTickRunnable, game.tickMs())
    }

    /** Same send contract as [sendSnakeFrame]: at most one frame in flight, diffed against the last acked frame. */
    private fun sendDoomFrame(frame: IntArray, generation: Int) {
        val game = doomGame ?: return
        if (!ble.isConnected) return
        if (!doomSendBusy.compareAndSet(false, true)) return
        val client = ble
        val plan = doomFrame.begin(frame.size, DoomGame.BLACK)
        val clear = plan.clear
        val diff = GameDiff.diff(plan.baseline, frame, game.width, game.height)
        val perCommand = Protocol.graffitiPixelsPerCommand(client.blePacketSize)
        val commands = (if (clear) 1 else 0) + diff.values.sumOf { (it.size + perCommand - 1) / perCommand }
        val queued = client.io {
            if (doomGeneration != generation) return@io
            val started = System.nanoTime()
            var ok = true
            try {
                if (clear) ok = client.sendCommand(Protocol.fullscreenColorCommand(0, 0, 0))
                if (ok) ok = sendPixels(client, diff, cancellable = false) { }
            } catch (_: Exception) {
                ok = false
            }
            val ms = (System.nanoTime() - started) / 1_000_000
            runOnUiThread {
                if (doomGeneration != generation) return@runOnUiThread
                doomSendBusy.set(false)
                doomLastMs = ms
                doomLastCommands = commands
                if (ok) {
                    doomFrame.onSent(frame)
                    doomFramesSent++
                } else {
                    // Partial frame on the panel: force a full resync next frame.
                    doomFrame.onFailed()
                    setStatus("A game frame could not be sent — resyncing.")
                }
                updateDoomUi()
            }
        }
        if (!queued) {
            doomSendBusy.set(false)
            doomFrame.onFailed()
        }
    }

    private fun updateDoomUi() {
        val game = doomGame
        val label = when {
            game == null -> "Start"
            doomRunning -> "Pause"
            game.finished -> "Play again"
            doomFramesSent > 0 -> "Resume"
            else -> "Start"
        }
        doomPlayButtons.forEach { it.text = label }
        setPadPlayLabel(label, SCREEN_DOOM)
        val fps = if (doomLastMs > 0) 1000.0 / doomLastMs else 0.0
        val status = when {
            game == null -> ""
            game.finished && game.won -> "Maps cleared ${game.levelCount}/${game.levelCount} · Kills ${game.kills}"
            game.finished -> "Dead on map ${game.level}/${game.levelCount} · Kills ${game.kills}"
            else -> "HP ${game.health} · Ammo ${game.ammo} · Demons ${game.enemiesLeft()} · Map ${game.level}/${game.levelCount} · " +
                "${String.format(Locale.US, "%.1f", fps)} fps · ${doomLastCommands} cmd · ${doomLastMs} ms" +
                if (doomRunning) "" else " · paused"
        }
        doomStatusViews.forEach { it.text = status }
        setPadStatus(status, SCREEN_DOOM)
    }

    /** Short haptic tick for gamepad/joystick feedback; silently does nothing without a vibrator. */
    private fun buzz(ms: Long) {
        try {
            val vibrator = getSystemService(Vibrator::class.java) ?: return
            vibrator.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
        } catch (_: Exception) {
        }
    }

    // ---- Rhythm ----

    private fun buildRhythm(): View {
        val (scroll, page) = scrollPage()

        page.addView(sectionHeader(this, "Music player"))
        val playerCard = pixelCard(this)
        page.addView(playerCard)
        val infoRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val noteSlot = FrameLayout(this).apply {
            background = PixelBevelDrawable(PixelTheme.SLOT, recessed = true)
            layoutParams = LinearLayout.LayoutParams(
                PixelTheme.dp(this@MainActivity, 44), PixelTheme.dp(this@MainActivity, 44)
            )
        }
        noteSlot.addView(PixelIconView(this).apply {
            icon = "music"
            layoutParams = FrameLayout.LayoutParams(
                PixelTheme.dp(this@MainActivity, 24), PixelTheme.dp(this@MainActivity, 24), Gravity.CENTER
            )
        })
        infoRow.addView(noteSlot)
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                leftMargin = PixelTheme.dp(this@MainActivity, 10)
            }
        }
        playerTitleView = pixelText(this, player.title ?: "No track chosen", 15f, PixelTheme.TEXT, bold = true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
        playerSubView = pixelText(this, player.artist.ifBlank { "Choose a track below, or add a file." }, 12f, PixelTheme.TEXT_MUTED).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
        texts.addView(playerTitleView)
        texts.addView(playerSubView)
        infoRow.addView(texts)
        playerCard.addView(infoRow)

        playerSeek = PixelSliderView(this).apply {
            minValue = 0
            maxValue = player.durationMs
            contentDescription = "Position in the track"
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, PixelTheme.dp(this@MainActivity, 32)
            ).apply { topMargin = PixelTheme.dp(this@MainActivity, 6) }
            onChanged = { v -> playerTimeView?.text = timeLabel(v, maxValue) }
            onStop = { v -> player.seekTo(v) }
        }
        playerCard.addView(playerSeek)
        playerTimeView = pixelText(this, timeLabel(player.positionMs, player.durationMs), 12f, PixelTheme.AQUA, bold = true).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        playerCard.addView(playerTimeView)
        val playerRow = horizontalRow(this, 2).also { playerCard.addView(it) }
        playerPlayButton = stackedButton(playerRow, this, if (player.isPlaying) "Pause" else "Play", fill = PixelTheme.GREEN_DARK, weight = 1f) { togglePlayPause() }
        stackedButton(playerRow, this, "Stop", fill = PixelTheme.BTN_SECONDARY, weight = 1f) { stopPlayer() }
        stackedButton(playerRow, this, "Add file", fill = PixelTheme.BTN_SECONDARY, weight = 1f) { launchAudioPicker() }

        page.addView(sectionHeader(this, "Device music"))
        val musicCard = pixelCard(this)
        page.addView(musicCard)
        musicCountLabel = pixelText(this, if (deviceTracks.isEmpty()) "Looking for music…" else trackCountText(), 12f, PixelTheme.AQUA, bold = true)
        musicCard.addView(musicCountLabel)
        musicEmptyText = pixelText(this, "No music found on this phone yet.", 12.5f, PixelTheme.TEXT_DIM).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = PixelTheme.dp(this@MainActivity, 4) }
            visibility = View.GONE // only once the phone was searched
        }
        musicCard.addView(musicEmptyText)
        val musicBox = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, PixelTheme.dp(this@MainActivity, 210)
            ).apply { topMargin = PixelTheme.dp(this@MainActivity, 6) }
        }
        musicAdapter = MusicAdapter()
        musicListView = ListView(this).apply {
            adapter = musicAdapter
            divider = null
            dividerHeight = 0
            selector = android.graphics.drawable.ColorDrawable(Color.TRANSPARENT)
            isNestedScrollingEnabled = true // it scrolls inside a scrolling page
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
            setOnItemClickListener { _, _, position, _ -> playDeviceTrack(position) }
        }
        musicBox.addView(musicListView)
        musicCard.addView(musicBox)
        fitMusicList()

        // The scene picker and its preview are global, not microphone settings: the same
        // scene is driven by the playing track (player tap) or by the live phone mic,
        // so they get their own section above Microphone instead of living in the mic card.
        page.addView(sectionHeader(this, "Panel scene"))
        val sceneCard = pixelCard(this)
        page.addView(sceneCard)

        // Live preview of exactly what the panel shows: spectrum bars for FFT scenes, 7-LED loudness meter for level scenes.
        spectrumPreview = SpectrumBarsView(this).apply {
            visibility = if (rhythmUseSpectrum) View.VISIBLE else View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, PixelTheme.dp(this@MainActivity, 120)
            ).apply { topMargin = PixelTheme.dp(this@MainActivity, 6) }
        }
        sceneCard.addView(spectrumPreview)
        val meterRow = horizontalRow(this, 6).also { sceneCard.addView(it) }
        meterRow.visibility = if (rhythmUseSpectrum) View.GONE else View.VISIBLE
        micLevelBlocks.clear()
        for (i in 0 until 7) {
            val block = View(this).apply {
                background = PixelBevelDrawable(PixelTheme.SLOT, recessed = true)
                layoutParams = LinearLayout.LayoutParams(0, PixelTheme.dp(this@MainActivity, 22), 1f).apply {
                    leftMargin = PixelTheme.dp(this@MainActivity, 3)
                    rightMargin = PixelTheme.dp(this@MainActivity, 3)
                }
            }
            micLevelBlocks.add(block)
            meterRow.addView(block)
        }

        // Scene picker: 5 level animations + 5 FFT spectrum animations (stock-app set).
        sceneCard.addView(pixelLabel(this, "Scene (the playing track or the mic drives it):"))
        rhythmSceneChips.clear()
        val scenes = listOf(
            "Dancer", "Heart", "Bars", "Face", "Lips",
            "Center bars", "Row colors", "Pulse heart", "Spectrum", "Top+bottom",
        )
        for ((index, name) in scenes.withIndex()) {
            val chip = PixelChip(this, name) { }
            chip.setOnClickListener {
                rhythmUseSpectrum = index >= 5
                rhythmScene = if (index >= 5) index - 5 else index
                prefs.edit().putInt("rhythm_scene_chip", index).apply()
                refreshRhythmChips()
                // switch the in-app preview and level meter to match the new scene
                spectrumPreview?.visibility = if (rhythmUseSpectrum) View.VISIBLE else View.GONE
                meterRow.visibility = if (rhythmUseSpectrum) View.GONE else View.VISIBLE
                // Clear both previews on every switch: no stale bars or lit meter blocks carry into the new scene.
                spectrumPreview?.clear()
                updateMicLevelBlocks(0)
                setStatus("Rhythm scene: $name.")
            }
            chip.textSize = PixelTheme.scaledSp(10f)
            rhythmSceneChips.add(chip)
            val chipRow = sceneCard.findViewWithTag<LinearLayout>("scene-row-${index / 5}") ?: run {
                horizontalRow(this, 2).also {
                    it.tag = "scene-row-${index / 5}"
                    sceneCard.addView(it)
                }
            }
            chipRow.addView(chip)
        }
        refreshRhythmChips()

        page.addView(sectionHeader(this, "Microphone"))
        val micCard = pixelCard(this)
        page.addView(micCard)
        micToggleRow = PixelToggleRow(this, "Live phone mic rhythm", micCapture != null) { on ->
            if (on) startMicRhythm() else stopMicRhythm()
        }
        micCard.addView(micToggleRow)
        micCard.addView(pixelLabel(this, "Panel's own microphone (reacts to sound by itself):"))
        micSceneRow = PixelSliderRow(
            this, "Scene", 1, 4, prefs.getInt("mic_scene", 1).coerceIn(1, 4),
            onStop = { v -> prefs.edit().putInt("mic_scene", v).apply() },
        )
        micSensRow = PixelSliderRow(
            this, "Sensitivity", 0, 100, prefs.getInt("mic_sensitivity", 50).coerceIn(0, 100), percent = true,
            onStop = { v -> prefs.edit().putInt("mic_sensitivity", v).apply() },
        )
        micCard.addView(micSceneRow)
        micCard.addView(micSensRow)
        stackedButton(micCard, this, "Start microphone mode", fill = PixelTheme.GREEN_DARK) {
            sendCommandUi(
                Protocol.microphoneCommand(micSceneRow?.value ?: 1, micSensRow?.value ?: 50),
                "Microphone mode started."
            )
        }
        return scroll
    }

    private fun refreshRhythmChips() {
        val selected = if (rhythmUseSpectrum) rhythmScene + 5 else rhythmScene
        rhythmSceneChips.forEachIndexed { i, chip -> chip.setChipSelected(i == selected) }
    }

    private fun updateMicLevelBlocks(level: Int) {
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
            settingsPanelSelector?.setValue(panelSizeLabel(picked))
            onPanelSizeKnown()
            setStatus("Panel size: ${panelSizeLabel(picked)}.")
        }
    }

    private fun buildSettings(): View {
        val (scroll, page) = scrollPage()

        // display: brightness + theme in one compact card
        page.addView(sectionHeader(this, "Display"))
        val displayCard = pixelCard(this)
        page.addView(displayCard)
        displayCard.addView(PixelSliderRow(
            this, "Brightness", 5, 100, prefs.getInt("brightness", 80), percent = true,
            onChanged = { v -> prefs.edit().putInt("brightness", v).apply() },
            onStop = { v -> sendCommandUi(Protocol.brightnessCommand(v), "Brightness $v% sent.") },
        ))
        displayCard.addView(PixelToggleRow(this, "Dark theme", PixelTheme.isDark) { on ->
            applyTheme(on)
        })

        // device info — two values per row to keep this card short
        page.addView(sectionHeader(this, "Device"))
        val deviceCard = pixelCard(this)
        page.addView(deviceCard)
        settingValuePair(
            deviceCard,
            "name" to ("Display" to (connectedName ?: "Not connected")),
            "status" to ("Status" to (deviceStatusDetail ?: "Not connected")),
        )
        settingValuePair(
            deviceCard,
            "firmware" to ("Firmware" to (ble.deviceInfo?.firmwareVersion ?: "—")),
            "panel" to ("Panel" to currentScreenSize().toString()),
        )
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

        // panel controls — size selector + flip + one row of two actions
        page.addView(sectionHeader(this, "Panel"))
        val panelCard = pixelCard(this)
        page.addView(panelCard)
        settingsPanelSelector = PixelSelectorField(this, "Panel size", panelSizeLabel(panelSizeIndex())) {
            pickPanelSize()
        }
        panelCard.addView(settingsPanelSelector)
        panelCard.addView(panelToggle(
            "Flip screen 180°", flipped, { Protocol.flipCommand(it) }, "Picture shown upside down.", "Picture shown upright.",
        ) { on ->
            flipped = on
            prefs.edit().putBoolean("flipped", on).apply()
        })
        val panelActions = horizontalRow(this, 4).also { panelCard.addView(it) }
        freezeButton = stackedButton(panelActions, this, if (frozen) "Unfreeze" else "Freeze", fill = PixelTheme.BTN_SECONDARY, snow = false, weight = 1f) {
            sendCommandUi(Protocol.freezeCommand(), if (frozen) "Unfreeze sent." else "Freeze sent.") {
                frozen = !frozen
                freezeButton?.text = if (frozen) "Unfreeze" else "Freeze"
            }
        }
        stackedButton(panelActions, this, "Reset…", danger = true, weight = 1f) {
            showConfirmDialog(
                "Reset display?",
                "The panel reboots to its defaults. This changes the display for everyone using it.",
                "Reset",
            ) {
                sendCommandUi(Protocol.resetCommand(), "Reset sent.") {
                    frozen = false
                    freezeButton?.text = "Freeze"
                }
            }
        }

        // connection (demo lives here, not on Home)
        page.addView(sectionHeader(this, "Connection"))
        val connCard = pixelCard(this)
        page.addView(connCard)
        settingsRememberedText = pixelText(this, "None saved yet.", 12f, PixelTheme.TEXT_MUTED).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        connCard.addView(settingsRememberedText)
        val connectActions = horizontalRow(this, 4).also { connCard.addView(it) }
        stackedButton(connectActions, this, "Reconnect", fill = PixelTheme.GREEN_DARK, weight = 1f) {
            val addr = rememberedDevice().second
            if (addr.isNullOrBlank()) setStatus("No remembered display yet — scan and connect once.") else tryReconnect(addr)
        }
        stackedButton(connectActions, this, "Forget", fill = PixelTheme.BTN_SECONDARY, snow = false, weight = 1f) {
            prefs.edit().remove("last_device_address").remove("last_device_name").apply()
            settingsRememberedText?.text = "None saved yet — connect once and it is remembered."
            setStatus("Saved display forgotten.")
        }
        connCard.addView(PixelToggleRow(this, "Reconnect automatically", prefs.getBoolean("auto_reconnect", false)) { on ->
            prefs.edit().putBoolean("auto_reconnect", on).apply()
            if (!on) cancelAutoReconnect()
            setStatus(if (on) "Reconnects on launch and after a lost connection." else "Automatic reconnect off.")
        })
        settingsHeartbeatSelector = PixelSelectorField(
            this, "Dead-link heartbeat", HEARTBEAT_OPTIONS[heartbeatIndex()]
        ) {
            showChoiceDialog("Heartbeat", HEARTBEAT_OPTIONS, heartbeatIndex()) { picked ->
                prefs.edit().putInt("heartbeat_interval_index", picked).apply()
                settingsHeartbeatSelector?.setValue(HEARTBEAT_OPTIONS[picked])
                ble.setHeartbeatInterval(heartbeatIntervalMs())
                setStatus(
                    if (heartbeatIntervalMs() > 0) {
                        "Heartbeat: check the link after ${HEARTBEAT_OPTIONS[picked]} of silence."
                    } else {
                        "Heartbeat off."
                    }
                )
            }
        }
        connCard.addView(settingsHeartbeatSelector)
        connCard.addView(pixelLabel(this, "When idle, reads the GATT device name (safe for a dark screen); a dead link is closed so Reconnect can restore it."))
        settingsDemoToggle = PixelToggleRow(this, "Demo display (no hardware)", ble.isDemo) { on ->
            setDemoMode(on)
        }
        connCard.addView(settingsDemoToggle)
        refreshConnectionUi()

        // color balancing: presets up front, sliders tucked under "Advanced"
        page.addView(sectionHeader(this, "Color Balancing"))
        val colorCard = pixelCard(this)
        page.addView(colorCard)
        val presetRow = horizontalRow(this, 6)
        colorCard.addView(presetRow)
        fun presetButton(label: String, action: () -> Unit) {
            stackedButton(presetRow, this, label, fill = PixelTheme.BTN_SECONDARY, snow = false, weight = 1f, onClick = action).apply {
                textSize = PixelTheme.scaledSp(11.5f)
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.END
                val p = PixelTheme.dp(this@MainActivity, 4)
                setPadding(p, PixelTheme.dp(this@MainActivity, 2), p, PixelTheme.dp(this@MainActivity, 2))
                minHeight = PixelTheme.dp(this@MainActivity, 34)
            }
        }
        presetButton("Neutral") { setCorrectionValues(100, 100, 100, 100, 100) }
        presetButton("Warm") { setCorrectionValues(100, 100, 50, 120, 110) }
        presetButton("Strong warm") { setCorrectionValues(110, 95, 30, 140, 115) }
        presetButton("Cool") { setCorrectionValues(95, 100, 110, 100, 100) }
        val balanceAdvanced = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        this.balanceAdvanced = balanceAdvanced
        colorCard.addView(balanceAdvanced)
        balanceAdvanced.addView(pixelLabel(this, "100 = unchanged. Lower Blue when white looks blue."))
        for ((key, name) in listOf(
            "red" to "Red", "green" to "Green", "blue" to "Blue",
            "saturation" to "Saturation", "contrast" to "Contrast",
        )) {
            ccRows[key] = PixelSliderRow(
                this, name, 0, 200, prefs.getInt("cc_$key", 100), percent = true,
                onChanged = {
                    saveCorrectionPrefs()
                    showNewBalance()
                },
                onStop = {
                    prewarmForBalanceChange()
                    scheduleAutoResend()
                },
            ).also { balanceAdvanced.addView(it) }
        }
        balanceAdvancedToggle = stackedButton(colorCard, this, "Advanced ▾", fill = PixelTheme.BTN_SECONDARY, snow = false) {
            val show = balanceAdvanced.visibility != View.VISIBLE
            balanceAdvanced.visibility = if (show) View.VISIBLE else View.GONE
            balanceAdvancedToggle?.text = if (show) "Advanced ▴" else "Advanced ▾"
        }

        // eco mode
        page.addView(sectionHeader(this, "Eco mode"))
        val ecoCard = pixelCard(this)
        page.addView(ecoCard)
        ecoToggleRow = PixelToggleRow(this, "Eco mode enabled", prefs.getBoolean("eco_enabled", false)) { on ->
            prefs.edit().putBoolean("eco_enabled", on).apply()
            ecoGroupView?.visibility = if (on) View.VISIBLE else View.GONE
            // hiding the settings is not enough, the panel has to be told
            if (!on) sendCommandUi(
                Protocol.ecoCommand(
                    false, prefs.getInt("eco_start_h", 22), 0, prefs.getInt("eco_end_h", 6), 0, prefs.getInt("eco_brightness", 10),
                ),
                "Eco mode off, sent.",
            )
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
                Protocol.ecoCommand(true, ecoStart.value, 0, ecoEnd.value, 0, ecoBright.value), "Eco settings sent.",
            )
        }

        // maintenance (cache + diagnostics) on its own screen
        page.addView(sectionHeader(this, "Maintenance"))
        val maintenanceCard = pixelCard(this)
        page.addView(maintenanceCard)
        stackedButton(maintenanceCard, this, "Cache & diagnostics", fill = PixelTheme.BTN_SECONDARY, snow = false) {
            openScreen(SCREEN_MAINTENANCE)
        }

        // updates & about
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
        updatesCard.addView(pixelLabel(this, "PixelLab $appVersion · GPL-3.0 · Android port of the Python library."))
        return scroll
    }

    /** Cloud cache and diagnostics log, kept off the main Settings screen. */
    private fun buildMaintenance(): View {
        val (scroll, page) = scrollPage()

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

        page.addView(sectionHeader(this, "Diagnostics"))
        val diagCard = pixelCard(this)
        page.addView(diagCard)
        settingsDiagnosticsText = pixelBody(this, recentLogText(), 12f, PixelTheme.TEXT_MUTED).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        diagCard.addView(settingsDiagnosticsText)
        settingsBenchmarkText = pixelBody(
            this, "BLE benchmark not run yet (needs a connected real display).", 12f, PixelTheme.TEXT_MUTED,
        )
        diagCard.addView(settingsBenchmarkText)
        val benchRow = horizontalRow(this, 4).also { diagCard.addView(it) }
        stackedButton(benchRow, this, "BLE benchmark", fill = PixelTheme.GREEN_DARK, snow = false, weight = 1f) {
            if (ble.isDemo) {
                setStatus("BLE benchmark needs a real display — demo mode has no radio.", KIND_INFO)
                return@stackedButton
            }
            if (!requireConnected()) return@stackedButton
            val client = ble
            settingsBenchmarkText?.text = "Measuring acked writes (balanced vs high priority)…"
            val queued = client.io {
                val report = try {
                    client.runWriteBenchmark(40)
                } catch (e: Exception) {
                    "Benchmark failed: ${e.message ?: e.javaClass.simpleName}"
                }
                runOnUiThread {
                    settingsBenchmarkText?.text = report
                    setStatus(report, KIND_INFO)
                }
            }
            if (!queued) setStatus("Not connected — scan and connect first.", KIND_ERROR)
        }
        stackedButton(benchRow, this, "Simulate drop", fill = PixelTheme.BTN_SECONDARY, snow = false, weight = 1f) {
            if (ble.isDemo) {
                ble.simulateLinkDrop()
            } else {
                setStatus("Simulate drop is only available in demo mode.", KIND_INFO)
            }
        }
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
        showNewBalance()
        prewarmForBalanceChange()
        scheduleAutoResend()
        setStatus("Color balancing preset applied.", KIND_SUCCESS)
    }

    /** Everything on the phone that shows balanced colors. */
    private fun showNewBalance() {
        schedulePreviewRefresh()
        refreshGifPreview()
        applyDrawingBalance()
        refreshPaletteSelection()
        updateColorToolSwatches()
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
        picPreview?.setBitmap(previewBitmap)
        previewCard.addView(picPreview)
        picInfoText = pixelLabel(this, pictureInfo())
        previewCard.addView(picInfoText)

        val card = pixelCard(this)
        page.addView(card)
        stackedButton(card, this, "Choose a picture", fill = PixelTheme.GREEN_DARK) { launchImagePicker() }
        stackedButton(card, this, "Crop picture", fill = PixelTheme.BTN_SECONDARY, snow = false) {
            openCropDialog(isGif = false)
        }
        fitChipsRow(card, picFitChips, isGif = false)
        picPixelToggle = PixelToggleRow(this, "Pixel art scaling", picPixelToggle?.checked ?: false) { schedulePreviewRefresh() }
        card.addView(picPixelToggle)
        picPngToggle = PixelToggleRow(this, "Send as PNG (instead of raw RGB)", picPngToggle?.checked ?: false) { }
        card.addView(picPngToggle)
        picDestSelector = PixelSelectorField(this, "Destination", DEST_OPTIONS[picDestPos]) {
            chooseDestination(picDestPos) { picked, seconds ->
                picDestPos = picked
                picDestSelector?.setValue(DEST_OPTIONS[picked])
                if (picked != 0) {
                    setStatus("Slot ${destinationIndex(picked)}: each stored item shows for $seconds seconds.")
                }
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
        gifPreview?.setFrames(gifPreviewFrames)
        previewCard.addView(gifPreview)
        gifInfoText = pixelLabel(this, gifInfoLabel())
        previewCard.addView(gifInfoText)

        val card = pixelCard(this)
        page.addView(card)
        stackedButton(card, this, "Choose a GIF", fill = PixelTheme.GREEN_DARK) { launchGifPicker() }
        stackedButton(card, this, "Crop GIF", fill = PixelTheme.BTN_SECONDARY, snow = false) {
            openCropDialog(isGif = true)
        }
        fitChipsRow(card, gifFitChips, isGif = true)
        gifPixelToggle = PixelToggleRow(this, "Pixel art scaling", gifPixelToggle?.checked ?: true) { refreshGifPreview() }
        card.addView(gifPixelToggle)
        gifKeepFpsToggle = PixelToggleRow(this, "Keep original frame rate (larger upload)", gifKeepFpsToggle?.checked ?: false) { refreshGifPreview() }
        card.addView(gifKeepFpsToggle)
        gifDestSelector = PixelSelectorField(this, "Destination", DEST_OPTIONS[gifDestPos]) {
            chooseDestination(gifDestPos) { picked, seconds ->
                gifDestPos = picked
                gifDestSelector?.setValue(DEST_OPTIONS[picked])
                if (picked != 0) {
                    setStatus("Slot ${destinationIndex(picked)}: each stored item shows for $seconds seconds.")
                }
            }
        }
        card.addView(gifDestSelector)
        card.addView(pixelLabel(this, "The preview plays exactly what is sent. Long GIFs are shortened to 96 frames at the same speed, unless original frame rate is on."))
        return root
    }

    // ---- Text editor ----

    private fun buildTextEditor(): View {
        val (root, page, _) = editorScreen("Send text") { sendText() }
        val card = pixelCard(this)
        page.addView(card)
        val typed = textInputView?.text?.toString()
        textInputView = pixelTextField(this, "Type the text to show", multiline = true) {
            sendText()
        }
        textInputView?.setText(typed ?: prefs.getString("last_text", ""))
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
        textSpeedRow = PixelSliderRow(this, "Speed", 5, 100, textSpeedRow?.value ?: 95, percent = true)
        card.addView(textSpeedRow)
        textLargeToggle = PixelToggleRow(this, "Large characters (16x32 cells)", textLargeToggle?.checked ?: false) { }
        card.addView(textLargeToggle)
        card.addView(pixelLabel(this, "\"Own color\" is the one chosen in Color & Effects or Graffiti. Large characters need a panel of 32 rows or more."))
        return root
    }

    // ---- Graffiti editor ----

    private fun buildGraffitiEditor(): View {
        val (root, page, _) = editorScreen("Send drawing") { sendDrawing() }
        val card = pixelCard(this)
        page.addView(card)
        card.addView(pixelLabel(this, "Live draw sends each stroke. \"Send drawing\" sends the whole picture again."))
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
                isFocusable = true
                setOnClickListener {
                    chosenRgb[0] = rgb[0]; chosenRgb[1] = rgb[1]; chosenRgb[2] = rgb[2]
                    eraserToggle?.checked = false // picking a color means painting with it
                    drawingView?.erasing = false
                    refreshPaletteSelection()
                    updateColorToolSwatches()
                    for ((key, index) in listOf("r" to 0, "g" to 1, "b" to 2)) colorRows[key]?.setValue(rgb[index])
                    // Raw color: the canvas balances it live (see DrawingView).
                    drawingView?.paintColor = Color.rgb(chosenRgb[0], chosenRgb[1], chosenRgb[2])
                }
            }
            paletteSwatches.add(swatch to rgb)
            paletteRow.addView(swatch)
        }
        refreshPaletteSelection()

        eraserToggle = PixelToggleRow(this, "Eraser", eraserToggle?.checked ?: false) { on -> drawingView?.erasing = on }
        card.addView(eraserToggle)
        liveDrawToggle = PixelToggleRow(this, "Live draw (send each stroke)", liveDrawToggle?.checked ?: true) { }
        card.addView(liveDrawToggle)
        val buttonRow = horizontalRow(this, 4).also { card.addView(it) }
        stackedButton(buttonRow, this, "Undo", fill = PixelTheme.BTN_SECONDARY, weight = 1f) {
            if (drawingView?.canUndo == true) drawingView?.undo() else setStatus("Nothing to undo.", KIND_SUCCESS)
        }
        stackedButton(buttonRow, this, "Clear", danger = true, weight = 1f) { drawingView?.clearAll() }
        stackedButton(buttonRow, this, "Save", fill = PixelTheme.BTN_SECONDARY, snow = false, weight = 1f) { saveDrawingToLibrary() }
        ensureDrawingSize()
        return root
    }

    private fun refreshPaletteSelection() {
        for ((view, rgb) in paletteSwatches) {
            val selected = rgb.contentEquals(chosenRgb)
            val c = getCorrection().applyToRgb(rgb[0], rgb[1], rgb[2])
            view.background = swatchBackground(c, selected)
            view.isSelected = selected
        }
    }

    /** A color sample with an outline, so white is visible on a white card; a strong ring marks the chosen one. */
    private fun swatchBackground(rgb: IntArray, selected: Boolean) = GradientDrawable().apply {
        setColor(Color.rgb(rgb[0], rgb[1], rgb[2]))
        cornerRadius = PixelTheme.dp(this@MainActivity, 12).toFloat()
        setStroke(
            PixelTheme.dp(this@MainActivity, if (selected) 3 else 1),
            if (selected) PixelTheme.ACCENT else PixelTheme.TRACK,
        )
    }

    private fun ensureDrawingSize() {
        val host = drawingHost ?: return
        val size = currentScreenSize()
        val existing = drawingView
        if (existing != null && existing.gridWidth == size.width && existing.gridHeight == size.height) {
            existing.paintColor = Color.rgb(chosenRgb[0], chosenRgb[1], chosenRgb[2])
            existing.erasing = eraserToggle?.checked ?: false
            if (existing.parent !== host) { // the screen was rebuilt around it
                (existing.parent as? ViewGroup)?.removeView(existing)
                host.removeAllViews()
                host.addView(existing)
            }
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
        applyDrawingBalance()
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
        clockDateToggle = PixelToggleRow(this, "Show date", clockDateToggle?.checked ?: true) { }
        clock24Toggle = PixelToggleRow(this, "24-hour", clock24Toggle?.checked ?: true) { }
        clockCard.addView(clockDateToggle)
        clockCard.addView(clock24Toggle)
        stackedButton(clockCard, this, "Show clock", fill = PixelTheme.GREEN_DARK) { sendClock() }

        page.addView(sectionHeader(this, "Countdown"))
        val countdownCard = pixelCard(this)
        page.addView(countdownCard)
        cdMinRow = PixelSliderRow(this, "Minutes", 0, 59, cdMinRow?.value ?: 5)
        cdSecRow = PixelSliderRow(this, "Seconds", 0, 59, cdSecRow?.value ?: 0)
        countdownCard.addView(cdMinRow)
        countdownCard.addView(cdSecRow)
        stackedButton(countdownCard, this, "Start countdown", fill = PixelTheme.GREEN_DARK) {
            lastCountdownMinutes = cdMinRow?.value ?: 0
            lastCountdownSeconds = cdSecRow?.value ?: 0
            if (lastCountdownMinutes + lastCountdownSeconds == 0) {
                setStatus("Choose a time first.")
                return@stackedButton
            }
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
        score1Row = PixelSliderRow(this, "Counter 1", 0, 999, score1Row?.value ?: 0)
        score2Row = PixelSliderRow(this, "Counter 2", 0, 999, score2Row?.value ?: 0)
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
        colorRawSwatch?.background = swatchBackground(chosenRgb, selected = false)
        val c = correctedChosenColor()
        colorBalancedSwatch?.background = swatchBackground(c, selected = false)
        colorBalancedLabel?.text = "Balanced: RGB ${c[0]}, ${c[1]}, ${c[2]}"
    }

    // ---- Alarms ----

    /** Restores the whole alarm form, not only the last time. */
    private fun loadAlarmForm() {
        alarmSlotPos = prefs.getInt("alarm_slot", 0).coerceIn(0, 9)
        alarmHour = prefs.getInt("alarm_hour", 7).coerceIn(0, 23)
        alarmMinute = prefs.getInt("alarm_minute", 30).coerceIn(0, 59)
        alarmWeekdays.clear()
        prefs.getString("alarm_weekdays", "").orEmpty().split(',').forEach { part ->
            part.trim().toIntOrNull()?.takeIf { it in 0..6 }?.let { alarmWeekdays.add(it) }
        }
        val savedRing = prefs.getInt("alarm_ring_seconds", RING_DURATIONS[0])
        alarmRingPos = RING_DURATIONS.indexOf(savedRing).let { if (it >= 0) it else 0 }
        alarmBuzzer = prefs.getBoolean("alarm_buzzer", true)
        alarmConfiguredSlots.clear()
        prefs.getString("alarm_configured_slots", "").orEmpty().split(',').forEach { part ->
            part.trim().toIntOrNull()?.takeIf { it in 0..9 }?.let { alarmConfiguredSlots.add(it) }
        }
    }

    private fun saveAlarmForm() {
        prefs.edit()
            .putInt("alarm_slot", alarmSlotPos)
            .putInt("alarm_hour", alarmHour)
            .putInt("alarm_minute", alarmMinute)
            .putString("alarm_weekdays", alarmWeekdays.sorted().joinToString(","))
            .putInt("alarm_ring_seconds", RING_DURATIONS[alarmRingPos])
            .putBoolean("alarm_buzzer", alarmBuzzer)
            .apply()
    }

    private fun saveAlarmConfigured() {
        prefs.edit().putString("alarm_configured_slots", alarmConfiguredSlots.sorted().joinToString(",")).apply()
    }

    private fun alarmConfiguredText(): String =
        if (alarmConfiguredSlots.isEmpty()) "No alarm slots set from this app yet."
        else "Set from this app: " + alarmConfiguredSlots.sorted().joinToString(", ") { "slot $it" }

    private fun refreshAlarmConfiguredLabel() {
        alarmConfiguredLabel?.text = alarmConfiguredText()
    }

    private fun alarmTimeText(): String = android.text.format.DateFormat.getTimeFormat(this).format(
        java.util.GregorianCalendar(2000, 0, 1, alarmHour, alarmMinute).time
    )

    private fun pickAlarmTime() {
        val theme = if (PixelTheme.isDark) R.style.PickerDark else R.style.PickerLight
        TimePickerDialog(this, theme, { _, hour, minute ->
            alarmHour = hour
            alarmMinute = minute
            saveAlarmForm()
            alarmTimeSelector?.setValue(alarmTimeText())
        }, alarmHour, alarmMinute, android.text.format.DateFormat.is24HourFormat(this)).show()
    }

    private fun alarmSourceText(): String {
        val gif = gifSourceName?.let { displayName(it) }
        val picture = sourceName?.let { displayName(it) }
        return when {
            lastMediaIsGif && gifBytes != null -> "Shows the GIF ${gif ?: ""} you opened last."
            sourceBitmap != null -> "Shows the picture ${picture ?: ""} you opened last."
            else -> "Open a picture or GIF first (Home or Model) — the alarm shows it."
        } + " The panel must stay powered; its clock is set together with the alarm."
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
                saveAlarmForm()
            }
        }
        card.addView(alarmSlotSelector)
        alarmConfiguredLabel = pixelLabel(this, alarmConfiguredText())
        card.addView(alarmConfiguredLabel)
        alarmTimeSelector = PixelSelectorField(this, "Time", alarmTimeText()) { pickAlarmTime() }
        card.addView(alarmTimeSelector)
        card.addView(pixelLabel(this, "Repeat on (none = once):"))
        val weekdayRow = horizontalRow(this, 2).also { card.addView(it) }
        alarmWeekdayChips.clear()
        for ((index, dayName) in WEEKDAY_NAMES.withIndex()) {
            val chip = PixelChip(this, dayName) { }
            chip.setOnClickListener {
                if (alarmWeekdays.contains(index)) alarmWeekdays.remove(index) else alarmWeekdays.add(index)
                alarmWeekdayChips.forEachIndexed { i, c -> c.setChipSelected(alarmWeekdays.contains(i)) }
                saveAlarmForm()
            }
            chip.setChipSelected(alarmWeekdays.contains(index))
            chip.textSize = PixelTheme.scaledSp(10f)
            alarmWeekdayChips.add(chip)
            weekdayRow.addView(chip)
        }
        val ringOptions = RING_DURATIONS.map { "$it seconds" }
        alarmRingSelector = PixelSelectorField(this, "Ring duration", ringOptions[alarmRingPos]) {
            showChoiceDialog("Ring duration", ringOptions, alarmRingPos) { picked ->
                alarmRingPos = picked
                alarmRingSelector?.setValue(ringOptions[picked])
                saveAlarmForm()
            }
        }
        card.addView(alarmRingSelector)
        alarmBuzzerToggle = PixelToggleRow(this, "Buzzer beep", alarmBuzzer) { on ->
            alarmBuzzer = on
            saveAlarmForm()
        }
        card.addView(alarmBuzzerToggle)
        stackedButton(card, this, "Disable alarm", danger = true) {
            val slot = alarmSlotPos
            sendCommandUi(
                Protocol.disableAlarmCommand(
                    slot, alarmHour, alarmMinute,
                    RING_DURATIONS[alarmRingPos], alarmBuzzer, alarmWeekdays.toSet(),
                ),
                "Alarm disabled."
            ) {
                alarmConfiguredSlots.remove(slot)
                saveAlarmConfigured()
                refreshAlarmConfiguredLabel()
            }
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
        (slotsGrid?.adapter as? BaseAdapter)?.notifyDataSetChanged()
    }

    private fun clearSlotRecords(slots: List<Int>) {
        slots.forEach { slotItems.remove(it) }
        saveSlotItems()
        slotThumbCache.clear()
        (slotsGrid?.adapter as? BaseAdapter)?.notifyDataSetChanged()
    }

    private fun buildSlots(): View {
        val (scroll, page) = scrollPage()
        val card = pixelCard(this)
        page.addView(card)
        card.addView(pixelLabel(this, "Stored items cycle on the panel automatically. Tap a slot to select it."))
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
                val slot = slotSelected
                sendCommandUi(Protocol.deleteMaterialsCommand(listOf(slot)), "Slot $slot cleared.") {
                    clearSlotRecords(listOf(slot))
                }
            }
        }
        stackedButton(card, this, "Clear ALL slots…", danger = true) {
            showConfirmDialog(
                "Clear all slots?",
                "Every stored picture/animation on the panel is deleted. This cannot be undone.",
                "Clear all",
            ) {
                val all = (0..11).toList()
                sendCommandUi(Protocol.deleteMaterialsCommand(all), "All slots cleared.") { clearSlotRecords(all) }
            }
        }
        return scroll
    }

    // ------------------------------------------------------------------ pickers & permissions

    private fun pick(type: String, multiple: Boolean, request: Int) {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            this.type = type
            addCategory(Intent.CATEGORY_OPENABLE)
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, multiple)
        }
        try {
            @Suppress("DEPRECATION") // the replacement needs AndroidX
            startActivityForResult(intent, request)
        } catch (_: android.content.ActivityNotFoundException) {
            setStatus("Could not open a file picker on this phone.")
        }
    }

    private fun launchImagePicker() = pick("image/*", multiple = true, REQUEST_IMAGE)

    private fun launchGifPicker() = pick("image/gif", multiple = true, REQUEST_GIF)

    private fun launchAudioPicker() = pick("audio/*", multiple = false, REQUEST_AUDIO)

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
                    pendingReconnect = null
                    setStatus("Permission denied — enable Nearby devices in Settings > Apps > PixelLab > Permissions, then tap Scan.")
                } else {
                    setStatus("Permissions granted.")
                    if (pendingScan) {
                        pendingScan = false
                        if (ble.isBluetoothEnabled) ble.startScan() else askToEnableBluetooth()
                    }
                    pendingReconnect?.let {
                        pendingReconnect = null
                        tryReconnect(it)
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
                        if (player.isPlaying && ble.isConnected) {
                            // The player tap drives the rhythm now and the mic never started:
                            // don't leave its toggle on (startMicRhythm flipped it for the request).
                            micToggleRow?.checked = false
                            startPlayerRhythm()
                        } else {
                            startMicRhythm()
                        }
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
                        runOnUiThread { preprocessLibraryFile(saved) }
                    } catch (_: Exception) {
                    }
                }
                val ok = added
                runOnUiThread {
                    refreshLibrary()
                    // delayed so the editor's own "Loaded…" status is not the last word
                    mainHandler.postDelayed({
                        setStatus("Added ${ok + 1} of ${uris.size} items to My Material.", KIND_SUCCESS)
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
                val bitmap = PictureLoader.decode(MAX_PICTURE_SIDE) { contentResolver.openInputStream(uri) }
                // The library file gets a timestamp prefix — remember that real name, so
                // the slots find its thumbnail again.
                val saved = copyUriToLibrary(uri, displayNameFor(uri))
                runOnUiThread { showPicture(bitmap, saved) }
            } catch (e: Exception) {
                setStatus("Could not load that picture: ${e.message}")
            }
        }
    }

    /** Makes [bitmap] the picture of the editor. */
    private fun showPicture(bitmap: Bitmap, file: File?) {
        sourceBitmap = bitmap
        sourceName = file?.name
        picCrop = ImageConverter.CropRect.FULL
        lastMediaIsGif = false
        picInfoText?.text = pictureInfo()
        schedulePreviewRefresh()
        refreshLibrary()
        file?.let { preprocessLibraryFile(it) }
        openEditor(SCREEN_PICTURE)
        setStatus("Picture ready.")
    }

    private fun pictureInfo(): String {
        val bitmap = sourceBitmap ?: return "No picture chosen yet."
        val base = "${sourceName?.let { displayName(it) } ?: "Picture"} (${bitmap.width}x${bitmap.height})"
        if (picCrop.isFull) return base
        val crop = picCrop.pixelRect(bitmap.width, bitmap.height)
        return "$base · crop ${crop.width}x${crop.height}"
    }

    private fun gifInfoLabel(): String {
        val base = gifInfo ?: "No GIF chosen yet."
        val first = gifFirstFrame ?: return base
        if (gifCrop.isFull) return base
        val crop = gifCrop.pixelRect(first.width, first.height)
        return "$base · crop ${crop.width}x${crop.height}"
    }

    /** Opens the interactive crop dialog for the loaded picture or GIF first frame. */
    private fun openCropDialog(isGif: Boolean) {
        val bitmap = if (isGif) gifFirstFrame else sourceBitmap
        if (bitmap == null) {
            setStatus(if (isGif) "Choose a GIF first." else "Choose a picture first.")
            return
        }
        val initialStored = if (isGif) gifCrop else picCrop
        val initialAspect = if (initialStored.isFull) {
            ImageConverter.CropAspect.SQUARE
        } else {
            ImageConverter.CropAspect.match(initialStored, bitmap.width, bitmap.height)
        }
        val initialCrop = if (initialStored.isFull) {
            ImageConverter.CropRect.FULL.fittedToAspect(initialAspect, bitmap.width, bitmap.height)
        } else {
            initialStored
        }
        var selectedAspect = initialAspect
        val panel = dialogPanel(
            if (isGif) "Crop GIF" else "Crop picture",
            "Pick a ratio, drag corners to resize and drag inside the crop to move it. The crop is applied before scaling, colour balance and encoding.",
        )
        val view = CropView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, PixelTheme.dp(this@MainActivity, 280),
            ).apply { topMargin = PixelTheme.dp(this@MainActivity, 8) }
            setSource(bitmap)
            aspect = selectedAspect
            crop = initialCrop
        }
        panel.addView(view)
        val sizeLabel = pixelLabel(this, "")
        panel.addView(sizeLabel)
        fun describe(c: ImageConverter.CropRect): String {
            val px = c.pixelRect(bitmap.width, bitmap.height)
            return "Crop ${px.width}x${px.height} of ${bitmap.width}x${bitmap.height} · ${selectedAspect.label}"
        }
        sizeLabel.text = describe(view.crop)
        view.onCropChanged = { c -> sizeLabel.text = describe(c) }

        val aspectOptions = ImageConverter.CropAspect.values().toList()
        val aspectChips = mutableListOf<PixelChip>()
        fun refreshAspectChips() {
            refreshChips(aspectChips, aspectOptions.indexOf(selectedAspect))
        }
        fun selectAspect(option: ImageConverter.CropAspect) {
            selectedAspect = option
            view.aspect = option
            if (option.ratio != null) {
                view.crop = view.crop.fittedToAspect(option, bitmap.width, bitmap.height)
            }
            sizeLabel.text = describe(view.crop)
            refreshAspectChips()
        }
        panel.addView(pixelBody(this, "Aspect ratio", 12f, PixelTheme.TEXT_MUTED).apply {
            setPadding(0, PixelTheme.dp(this@MainActivity, 10), 0, 0)
        })
        val firstAspectRow = horizontalRow(this, 4)
        val secondAspectRow = horizontalRow(this, 2)
        for ((index, option) in aspectOptions.withIndex()) {
            val chip = PixelChip(this, option.label) { selectAspect(option) }
            aspectChips.add(chip)
            (if (index < 3) firstAspectRow else secondAspectRow).addView(chip)
        }
        panel.addView(firstAspectRow)
        panel.addView(secondAspectRow)
        refreshAspectChips()

        val row = horizontalRow(this, 6)
        panel.addView(row)
        stackedButton(row, this, "Reset", fill = PixelTheme.BTN_SECONDARY, snow = false, weight = 1f) {
            view.crop = if (selectedAspect.ratio == null) {
                ImageConverter.CropRect.FULL
            } else {
                ImageConverter.CropRect.FULL.fittedToAspect(selectedAspect, bitmap.width, bitmap.height)
            }
            sizeLabel.text = describe(view.crop)
        }
        stackedButton(row, this, "Cancel", fill = PixelTheme.BTN_SECONDARY, snow = false, weight = 1f) {
            dismissOverlay()
        }
        stackedButton(row, this, "Apply", fill = PixelTheme.GREEN_DARK, snow = false, weight = 1f) {
            val chosen = view.crop.normalized()
            dismissOverlay()
            applyCrop(isGif, chosen)
        }
        showOverlay(panel)
    }

    private fun applyCrop(isGif: Boolean, crop: ImageConverter.CropRect) {
        val normalized = crop.normalized()
        if (isGif) {
            gifCrop = normalized
            gifInfoText?.text = gifInfoLabel()
            refreshGifPreview()
            gifBytes?.let { prewarmGif(it) }
        } else {
            picCrop = normalized
            picInfoText?.text = pictureInfo()
            schedulePreviewRefresh()
            sourceName?.let { File(libraryDir(), it) }?.takeIf { it.isFile }?.let { preprocessLibraryFile(it) }
        }
        setStatus(if (normalized.isFull) "Crop reset." else "Crop applied.")
    }

    /** From wherever something was picked: straight to where it can be sent. */
    private fun openEditor(screen: String) {
        if (screenStack.lastOrNull() in listOf(SCREEN_PICTURE, SCREEN_GIF)) screenStack.removeAt(screenStack.lastIndex)
        openScreen(screen)
    }

    private fun loadGifUri(uri: Uri) {
        setStatus("Loading GIF…")
        bg {
            try {
                val saved = copyUriToLibrary(uri, displayNameFor(uri), maxBytes = MAX_GIF_BYTES)
                loadGif(saved)
            } catch (e: Exception) {
                setStatus("Could not load that GIF: ${e.message}")
            }
        }
    }

    /** Reads and checks a GIF of the library and makes it the one of the editor. Runs on a bg thread. */
    private fun loadGif(file: File) {
        require(file.length() <= MAX_GIF_BYTES) { "it is larger than ${MAX_GIF_BYTES / (1024 * 1024)} MB" }
        val bytes = file.readBytes()
        var frames = 0
        var totalMs = 0L
        var size = ""
        val first = GifDecoder.firstFrame(bytes)
        GifDecoder.decodePixels(bytes) { _, width, height, delayMs ->
            frames++
            totalMs += GifEncoder.normalizeDelayMs(delayMs)
            size = "${width}x$height"
            true
        }
        val info = "${displayName(file.name)}: $frames frames, $size, %.1f s, ${sizeText(bytes.size)}".format(totalMs / 1000.0)
        runOnUiThread {
            gifBytes = bytes
            gifSourceName = file.name
            gifFirstFrame = first
            gifInfo = info
            gifCrop = ImageConverter.CropRect.FULL
            gifPreviewFrames = emptyList()
            lastMediaIsGif = true
            gifInfoText?.text = gifInfoLabel()
            refreshLibrary()
            openEditor(SCREEN_GIF)
            refreshGifPreview()
            setStatus("GIF ready.")
        }
    }

    /**
     * Shows the first frame right away, then plays the converted animation: the same bytes
     * that Send takes from the cache.
     */
    private fun refreshGifPreview() {
        mainHandler.removeCallbacks(gifPreviewRunnable)
        mainHandler.postDelayed(gifPreviewRunnable, 120) // sliders call this many times a second
    }

    private val gifPreviewRunnable = Runnable {
        val first = gifFirstFrame ?: return@Runnable
        val bytes = gifBytes ?: return@Runnable
        val generation = ++gifPreviewGeneration
        val size = currentScreenSize()
        val correction = getCorrection()
        val mode = fitMode(gifFitPos)
        val nearest = gifPixelToggle?.checked ?: true
        val crop = gifCrop
        fun show(frames: List<Pair<Bitmap, Int>>) = runOnUiThread {
            if (generation != gifPreviewGeneration) return@runOnUiThread
            gifPreviewFrames = frames
            gifPreview?.setFrames(frames)
        }
        bg {
            show(
                listOf(
                    ImageConverter.correctedBitmap(
                        first, size.width, size.height, mode, nearest, correction, crop = crop,
                    ) to 0,
                )
            )
            idle {
                if (generation == gifPreviewGeneration) {
                    show(framesOf(convertGifCached(bytes, size.width, size.height, mode, nearest, correction, crop)))
                }
            }
        }
    }

    /** The frames of a small (already converted) GIF, for the previews. */
    private fun framesOf(gif: ByteArray): List<Pair<Bitmap, Int>> {
        val frames = mutableListOf<Pair<Bitmap, Int>>()
        GifDecoder.decode(gif) { bitmap, delayMs -> frames.add(bitmap.copy(Bitmap.Config.ARGB_8888, false) to delayMs) }
        return frames
    }

    // ------------------------------------------------------------------ sends

    /** The device-ready version of a GIF; sent before with the same settings, it comes from the disk. */
    private fun convertGifCached(
        src: ByteArray, width: Int, height: Int,
        mode: ImageConverter.ResizeMode, nearest: Boolean, correction: ColorCorrection,
        crop: ImageConverter.CropRect = ImageConverter.CropRect.FULL,
    ): ByteArray {
        val keepOriginalFps = gifKeepFpsToggle?.checked ?: false
        val normalized = crop.normalized()
        return gifCache.getOrPut(
            MediaCache.keyOf(
                "gif", width, height, mode, nearest, correction, keepOriginalFps,
                normalized.left, normalized.top, normalized.right, normalized.bottom,
                content = src,
            ) + ".gif"
        ) {
            GifConverter.convert(src, width, height, mode, nearest, correction, keepOriginalFps, normalized).data
        }
    }

    /** The same for pictures. The key is the file and its settings, so a hit does not even decode it. */
    private fun convertPictureCached(
        file: File, width: Int, height: Int,
        mode: ImageConverter.ResizeMode, nearest: Boolean, correction: ColorCorrection, asPng: Boolean,
        crop: ImageConverter.CropRect = ImageConverter.CropRect.FULL,
    ): ByteArray {
        val normalized = crop.normalized()
        return pictureCache.getOrPut(
            MediaCache.keyOf(
                "pic", file.name, file.length(), file.lastModified(), width, height, mode, nearest, correction, asPng,
                normalized.left, normalized.top, normalized.right, normalized.bottom,
            )
        ) {
            val bitmap = PictureLoader.decode(MAX_PICTURE_SIDE) { file.inputStream() }
            ImageConverter.convert(bitmap, width, height, mode, nearest, correction, asPng, normalized)
        }
    }

    /** Pre-processes a freshly added library item in the background with the
     *  current editor settings, so its first Send (or the auto re-send after a
     *  color-balance change) is served from the conversion cache. */
    private fun preprocessLibraryFile(file: File) {
        if (file.parentFile?.name == "audio") return
        val size = currentScreenSize()
        val correction = getCorrection()
        val gifMode = fitMode(gifFitPos)
        val gifNearest = gifPixelToggle?.checked ?: true
        val picMode = fitMode(picFitPos)
        val picNearest = picPixelToggle?.checked ?: false
        val asPng = picPngToggle?.checked ?: false
        val gifCropForFile = if (file.name == gifSourceName) gifCrop else ImageConverter.CropRect.FULL
        val picCropForFile = if (file.name == sourceName) picCrop else ImageConverter.CropRect.FULL
        idle {
            if (file.extension.equals("gif", ignoreCase = true)) {
                convertGifCached(file.readBytes(), size.width, size.height, gifMode, gifNearest, correction, gifCropForFile)
            } else {
                convertPictureCached(file, size.width, size.height, picMode, picNearest, correction, asPng, picCropForFile)
            }
        }
    }

    private fun sendPicture() {
        val src = sourceBitmap
        if (src == null) {
            setStatus("Choose a picture first.")
            return
        }
        val name = sourceName
        val size = currentScreenSize()
        val correction = getCorrection()
        val mode = fitMode(picFitPos)
        val nearest = picPixelToggle?.checked ?: false
        val asPng = picPngToggle?.checked ?: false
        val index = destinationIndex(picDestPos)
        val displayTime = slotDisplayTimeSeconds()
        val crop = picCrop
        startUpload("Sending picture", prepare = {
            val file = name?.let { File(libraryDir(), it) }?.takeIf { it.isFile }
            val data = if (file != null) {
                convertPictureCached(file, size.width, size.height, mode, nearest, correction, asPng, crop)
            } else {
                ImageConverter.convert(src, size.width, size.height, mode, nearest, correction, asPng, crop)
            }
            val shown = ImageConverter.correctedBitmap(
                src, size.width, size.height, mode, nearest, correction, crop = crop,
            )
            packetUpload(
                Protocol.createStaticImagePackets(data, ble.blePacketSize, index, displayTime),
                sentMessage("Picture", index), listOf(shown to 0),
            )
        }) {
            if (index in 0..11 && name != null) recordSlotItem(index, name)
            resendLast = { sendPicture() }
        }
    }

    private fun sentMessage(what: String, index: Int): String =
        if (index in 0..11) "$what saved in slot $index." else "$what sent."

    private fun sendGif() {
        val src = gifBytes
        if (src == null) {
            setStatus("Choose a GIF first.")
            return
        }
        val name = gifSourceName
        val size = currentScreenSize()
        val correction = getCorrection()
        val mode = fitMode(gifFitPos)
        val nearest = gifPixelToggle?.checked ?: true
        val index = destinationIndex(gifDestPos)
        val displayTime = slotDisplayTimeSeconds()
        val crop = gifCrop
        startUpload("Sending GIF", prepare = {
            gifUpload(convertGifCached(src, size.width, size.height, mode, nearest, correction, crop), "GIF", index, displayTime)
        }) {
            if (index in 0..11 && name != null) recordSlotItem(index, name)
            resendLast = { sendGif() }
        }
    }

    private fun gifUpload(converted: ByteArray, what: String, index: Int, displayTimeSeconds: Int): Upload = packetUpload(
        Protocol.createGifPackets(converted, ble.blePacketSize, index, displayTimeSeconds),
        sentMessage(what, index), framesOf(converted),
    )

    private fun sendText() {
        val text = textInputView?.text?.toString().orEmpty()
        if (text.isBlank()) {
            setStatus("Type a text first.")
            return
        }
        prefs.edit().putString("last_text", text).apply()
        val mode = textModePos
        val colorMode = textColorPos
        val speed = textSpeedRow?.value ?: 95
        // panels with fewer than 32 rows show nothing with the large cells, a 16x16 even crashes
        val large = (textLargeToggle?.checked ?: false) && currentScreenSize().height >= 32
        val color = if (colorMode == 1) correctedChosenColor() else getCorrection().applyToRgb(255, 255, 255)
        startUpload("Sending text", prepare = {
            val glyphs = TextRenderer.glyphs(text)
            val packet = Protocol.textCommand(
                TextRenderer.renderTextBitmaps(glyphs, large), glyphs.size, mode, speed, colorMode, color,
                textBgMode = 0, textBgColor = intArrayOf(0, 0, 0),
            )
            Upload("Text sent.") { client -> client.sendBytesBlocking(packet) }
        }) {
            resendLast = { sendText() }
        }
    }

    private fun sendClock() {
        val c = correctedChosenColor()
        val command = Protocol.clockCommand(
            clockStylePos, clockDateToggle?.checked ?: true, clock24Toggle?.checked ?: true, c[0], c[1], c[2],
        )
        if (!requireConnected()) return
        val client = ble
        client.io { client.sendCommand(Protocol.setTimeCommand(), waitForAck = false) }
        sendCommandUi(command, "Clock shown.") { resendLast = { sendClock() } }
    }

    private fun sendDrawing() {
        val view = drawingView ?: return
        if (!requireConnected()) return
        if (uploadBusy.get()) {
            setStatus("Something is still being sent — wait for it, or tap Cancel first.")
            return
        }
        val pixels = view.takeUnsent(everything = true)
        val total = pixels.values.sumOf { it.size }
        if (total == 0) {
            setStatus("Draw something first.")
            return
        }
        startUpload("Sending drawing", prepare = {
            Upload("Drawing sent.") { client ->
                val ok = try {
                    sendPixels(client, pixels, cancellable = true) { sent -> updateProgress(sent, total) }
                } catch (_: IllegalStateException) {
                    false // the connection was lost
                }
                if (!ok) runOnUiThread { view.markUnsent(pixels.values.flatten()) }
                ok
            }
        }) {
            resendLast = { sendDrawing() }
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
                setStatus("Drawing saved to My Material (Model tab, Local).")
            } catch (e: Exception) {
                setStatus("Could not save the drawing: ${e.message}")
            } finally {
                bmp.recycle()
            }
        }
    }

    private fun sendAlarm() {
        val slot = alarmSlotPos
        val hour = alarmHour
        val minute = alarmMinute
        val weekdays = alarmWeekdays.toSet()
        val ring = RING_DURATIONS[alarmRingPos]
        val buzzer = alarmBuzzer
        val gif = gifBytes.takeIf { lastMediaIsGif }
        val picture = sourceBitmap
        if (gif == null && picture == null) {
            setStatus("Open a picture or a GIF first — the alarm shows it.")
            return
        }
        val size = currentScreenSize()
        val correction = getCorrection()
        val fit = ImageConverter.ResizeMode.FIT
        startUpload("Setting alarm", prepare = {
            val data = if (gif != null) {
                convertGifCached(
                    gif, size.width, size.height, fit, gifPixelToggle?.checked ?: true, correction,
                    crop = gifCrop,
                )
            } else {
                GifConverter.encodeStill(
                    ImageConverter.correctedBitmap(
                        picture!!, size.width, size.height, fit, picPixelToggle?.checked ?: false, correction,
                        crop = picCrop,
                    )
                )
            }
            packetUpload(
                Protocol.createAlarmPackets(
                    data, slot, Protocol.alarmFlags(true, weekdays), hour, minute, ring, buzzer, ble.blePacketSize,
                ),
                "Alarm set for %02d:%02d. The panel shows a preview now.".format(hour, minute),
                // the device only rings at the real time, and it loses it without power
                before = { client -> client.sendCommand(Protocol.setTimeCommand(), waitForAck = false) },
            )
        }) {
            alarmConfiguredSlots.add(slot)
            saveAlarmConfigured()
            refreshAlarmConfiguredLabel()
        }
    }

    // ------------------------------------------------------------------ cloud

    private fun cloudPageText(): String =
        if (cloudTotalCount > 0) "Page $cloudPageNumber of $cloudTotalPages · $cloudTotalCount items" else ""

    /** Shows a page of the current category. Only the newest request may change the screen. */
    private fun fetchCloudPage(pageToFetch: Int, reload: Boolean = false, afterLoad: ((Int) -> Unit)? = null) {
        val category = CloudGallery.CATEGORIES.getOrNull(cloudCategoryPos)?.first ?: return
        val size = currentScreenSize()
        val key = cloudListKey(category, pageToFetch, size.width, size.height)
        val request = ++cloudRequest
        val cached = cloudListCache[key]
        if (cached != null && !reload) {
            cloudFetching = false
            showCloudPage(cached, afterLoad)
            return
        }
        cloudFetching = true
        cloudPageLabel?.text = "Loading…"
        bg {
            try {
                val page = CloudGallery.listItems(category, size.width, size.height, pageToFetch)
                cloudListCache[key] = page
                runOnUiThread { if (request == cloudRequest) showCloudPage(page, afterLoad) }
            } catch (e: Exception) {
                runOnUiThread {
                    if (request != cloudRequest) return@runOnUiThread
                    cloudFetching = false
                    cloudPageLabel?.text = "Could not load — tap refresh"
                    setStatus("Cloud gallery failed: ${e.message}")
                }
            }
        }
    }

    private fun showCloudPage(page: CloudGallery.Page, afterLoad: ((Int) -> Unit)?) {
        cloudFetching = false
        cloudItems = page.items
        cloudPageNumber = page.page
        cloudTotalPages = page.totalPages
        cloudTotalCount = page.totalCount
        cloudPageLabel?.text = if (page.items.isEmpty()) "Nothing here for this panel size" else cloudPageText()
        cloudAdapter?.notifyDataSetChanged()
        cloudGridView?.setSelection(0)
        loadCloudThumbnails(page.items)
        maybeStartCloudPrefetch()
        afterLoad?.invoke(page.items.size)
    }

    private fun isGif(bytes: ByteArray): Boolean =
        bytes.size >= 6 && bytes[0] == 'G'.code.toByte() && bytes[1] == 'I'.code.toByte() && bytes[2] == 'F'.code.toByte()

    private fun decodeCloudPreview(bytes: ByteArray): Bitmap? {
        val src = try {
            if (isGif(bytes)) GifDecoder.posterFrame(bytes) else BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        } catch (_: Exception) {
            null
        } ?: return null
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
        src.recycle()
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
        runOn(cloudPreviewExecutor) {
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
                setStatus("Updated $rebuilt cloud previews${if (failed > 0) ", $failed unreadable" else ""}.", KIND_SUCCESS)
            }
        }
    }

    /** Drops all on-disk and in-memory cloud caches; pages and previews re-download on demand. */
    private fun clearCloudCache() {
        cloudThumbGeneration++ // a loader that is still running would bring files back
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
            MediaCache.writeAtomically(cloudRawFile(item), bytes)
            MediaCache.trim(File(cacheDir, "cloud-raw"), MAX_CLOUD_RAW_BYTES)
        } catch (_: Exception) {
        }
    }

    /** The bytes of an item from memory, disk or the server, in this order. Blocks. */
    private fun cloudBytes(item: CloudGallery.Item): ByteArray {
        cloudRawCache.get(item.fileId)?.let { return it }
        val bytes = cloudRawBytes(item) ?: CloudGallery.download(item).also { saveCloudRaw(item, it) }
        cloudRawCache.put(item.fileId, bytes)
        return bytes
    }

    /** Makes the preview of an item, in memory and on disk. Blocks. */
    private fun makeCloudThumb(item: CloudGallery.Item) {
        val preview = decodeCloudPreview(cloudBytes(item)) ?: return
        cloudThumbCache.put(item.fileId, preview)
        val png = ByteArrayOutputStream().also { preview.compress(Bitmap.CompressFormat.PNG, 100, it) }
        MediaCache.writeAtomically(cloudThumbFile(item.fileId), png.toByteArray())
        MediaCache.trim(cloudThumbDir(), MAX_CLOUD_THUMB_BYTES)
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
     * Fetches the first pages of every category with their previews in the background, so
     * switching categories is instant. Only on Wi-Fi: this is some megabytes the user did not
     * ask for. And only a few pages: the server belongs to someone else.
     */
    private fun maybeStartCloudPrefetch() {
        if (cloudPrefetchStarted) return
        val network = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        if (network == null || network.isActiveNetworkMetered) return
        cloudPrefetchStarted = true
        val size = currentScreenSize()
        runOn(cloudPrefetchExecutor) {
            var failures = 0
            for (page in 1..PREFETCH_PAGES) {
                for ((category, _) in CloudGallery.CATEGORIES) {
                    val key = cloudListKey(category, page, size.width, size.height)
                    try {
                        val list = cloudListCache[key]
                            ?: CloudGallery.listItems(category, size.width, size.height, page).also { cloudListCache[key] = it }
                        for (item in list.items) {
                            if (isDestroyed || network.isActiveNetworkMetered) return@runOn
                            if (!cloudThumbFile(item.fileId).exists()) makeCloudThumb(item)
                        }
                        failures = 0
                    } catch (_: Exception) {
                        if (isDestroyed || ++failures >= 3) return@runOn
                    }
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
        runOn(cloudPreviewExecutor) {
            for (item in items) {
                if (generation != cloudThumbGeneration || isDestroyed) return@runOn
                if (cloudThumbCache.get(item.fileId) != null) continue
                try {
                    loadCloudThumbFromDisk(item.fileId) ?: makeCloudThumb(item)
                    runOnUiThread { if (generation == cloudThumbGeneration) cloudAdapter?.notifyDataSetChanged() }
                } catch (_: Exception) {
                    // keeps its placeholder; opening the item says what is wrong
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
        val canPrev = cloudViewerIndex > 0 || cloudPageNumber > 1
        val canNext = cloudViewerIndex < cloudItems.lastIndex || cloudPageNumber < cloudTotalPages
        row.addView(viewerButton("‹", PixelTheme.BTN_SECONDARY, 0.55f) {
            if (cloudViewerIndex > 0) {
                showCloudItemViewer(cloudViewerIndex - 1)
            } else if (cloudPageNumber > 1) {
                fetchCloudPage(cloudPageNumber - 1) { count -> if (count > 0) showCloudItemViewer(count - 1) }
            }
        }.apply {
            isEnabled = canPrev
            alpha = if (canPrev) 1f else 0.4f
            contentDescription = "Previous animation"
        })
        row.addView(viewerButton("›", PixelTheme.BTN_SECONDARY, 0.55f) {
            if (cloudViewerIndex < cloudItems.lastIndex) {
                showCloudItemViewer(cloudViewerIndex + 1)
            } else if (cloudPageNumber < cloudTotalPages) {
                fetchCloudPage(cloudPageNumber + 1) { count -> if (count > 0) showCloudItemViewer(0) }
            }
        }.apply {
            isEnabled = canNext
            alpha = if (canNext) 1f else 0.4f
            contentDescription = "Next animation"
        })
        row.addView(viewerButton("Send…", PixelTheme.GREEN_DARK, 1.15f) {
            val current = cloudItems.getOrNull(cloudViewerIndex) ?: return@viewerButton
            showCloudItemActions(current)
        })
        row.addView(viewerButton("Save", PixelTheme.BTN_SECONDARY, 1f) {
            saveCloudItemToLibrary(item)
        })

        showOverlay(panel) // closes the previous item, so the new image is set after it
        cloudViewerImage = image
        startCloudViewerAnimation(item)
    }

    private fun stopCloudViewerAnimation() {
        cloudViewerPlayRunnable?.let { mainHandler.removeCallbacks(it) }
        cloudViewerPlayRunnable = null
    }

    private fun startCloudViewerAnimation(item: CloudGallery.Item) {
        val image = cloudViewerImage ?: return
        val wantedId = item.fileId
        cloudViewerFrameCache.get(wantedId)?.let {
            playCloudFrames(image, it, 0)
            return
        }
        image.setImageBitmap(cloudThumbCache.get(wantedId)) // until the animation is there
        bg {
            try {
                val bytes = cloudBytes(item)
                val frames = if (isGif(bytes)) framesOf(bytes) else listOf(
                    (BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: throw IllegalArgumentException("not a picture")) to 1000
                )
                cloudViewerFrameCache.put(wantedId, frames)
                runOnUiThread {
                    if (cloudViewerImage === image && image.isAttachedToWindow) playCloudFrames(image, frames, 0)
                }
            } catch (e: Exception) {
                setStatus("Could not load animation #$wantedId: ${e.message}")
            }
        }
    }

    private fun playCloudFrames(image: ImageView, frames: List<Pair<Bitmap, Int>>, startAt: Int) {
        if (frames.isEmpty()) return
        stopCloudViewerAnimation()
        val index = startAt % frames.size
        image.setImageBitmap(frames[index].first)
        if (frames.size == 1) return
        val delayMs = GifEncoder.normalizeDelayMs(frames[index].second).toLong()
        val next = Runnable { playCloudFrames(image, frames, index + 1) }
        cloudViewerPlayRunnable = next
        mainHandler.postDelayed(next, delayMs)
    }

    private fun saveCloudItemToLibrary(item: CloudGallery.Item) {
        setStatus("Saving animation #${item.fileId}…")
        bg {
            try {
                val file = keepCloudItem(item)
                runOnUiThread {
                    refreshLibrary()
                    preprocessLibraryFile(file)
                    // Land on Local, where the saved item now is; back from the viewer returns here.
                    showModelSubtab(MODEL_SUBTAB_LOCAL)
                    setStatus("Animation saved to My Material.", KIND_SUCCESS)
                }
            } catch (e: Exception) {
                setStatus("Save failed: ${e.message}")
            }
        }
    }

    /** The item as a file of My Material; saved once, however often it is sent. Blocks. */
    private fun keepCloudItem(item: CloudGallery.Item): File {
        val name = "cloud-${item.fileId}.${item.format.ifEmpty { "gif" }}"
        return libraryDir().listFiles()?.firstOrNull { displayName(it.name) == name } ?: saveToLibrary(cloudBytes(item), name)
    }

    private fun showCloudItemActions(item: CloudGallery.Item) {
        chooseDestination(0) { picked, seconds ->
            downloadCloudAndSend(item, picked, seconds)
        }
    }

    private fun downloadCloudAndSend(item: CloudGallery.Item, slotPos: Int, displayTimeSeconds: Int) {
        val size = currentScreenSize()
        val correction = getCorrection()
        val index = destinationIndex(slotPos)
        val fit = ImageConverter.ResizeMode.FIT
        startUpload("Sending animation", prepare = {
            val file = keepCloudItem(item)
            if (isGif(cloudBytes(item))) {
                gifUpload(
                    convertGifCached(cloudBytes(item), size.width, size.height, fit, true, correction),
                    "Animation", index, displayTimeSeconds,
                )
            } else {
                val picture = PictureLoader.decode(MAX_PICTURE_SIDE) { file.inputStream() }
                val shown = ImageConverter.correctedBitmap(picture, size.width, size.height, fit, true, correction)
                packetUpload(
                    Protocol.createStaticImagePackets(
                        ImageConverter.bitmapToRgbBytes(shown), ble.blePacketSize, index, displayTimeSeconds,
                    ),
                    sentMessage("Picture", index), listOf(shown to 0),
                )
            }
        }) {
            refreshLibrary()
            if (index in 0..11) recordSlotItem(index, "c:${item.fileId}")
            resendLast = { downloadCloudAndSend(item, slotPos, displayTimeSeconds) }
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

    private fun sizeText(bytes: Number): String = when (val n = bytes.toLong()) {
        in 0 until 1024 -> "$n B"
        in 1024 until 1024 * 1024 -> "${n / 1024} KB"
        else -> String.format(Locale.getDefault(), "%.1f MB", n / 1048576.0)
    }

    /** The name the user knows: without the time stamp that keeps the files apart. */
    private fun displayName(fileName: String): String = fileName.replace(Regex("^\\d{13}-"), "")

    private fun saveToLibrary(bytes: ByteArray, suggestedName: String, folder: File = libraryDir()): File {
        if (!folder.exists()) folder.mkdirs()
        val file = File(folder, "${System.currentTimeMillis()}-${sanitizeFileName(suggestedName)}")
        MediaCache.writeAtomically(file, bytes)
        return file
    }

    private fun copyUriToLibrary(
        uri: Uri, suggestedName: String, folder: File = libraryDir(), maxBytes: Long = MAX_LIBRARY_FILE_BYTES,
    ): File {
        val file = File(folder, "${System.currentTimeMillis()}-${sanitizeFileName(suggestedName)}")
        val input = contentResolver.openInputStream(uri) ?: throw IllegalArgumentException("the file could not be opened")
        try {
            input.use { source ->
                FileOutputStream(file).use { out ->
                    val buffer = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        val read = source.read(buffer)
                        if (read < 0) break
                        total += read
                        require(total <= maxBytes) { "it is larger than ${maxBytes / (1024 * 1024)} MB" }
                        out.write(buffer, 0, read)
                    }
                }
            }
        } catch (e: Exception) {
            file.delete() // half a file would show up in My Material
            throw e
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
                showTab(TAB_RHYTHM)
                playLibraryTrack(entry.file)
            })
            "GIF" -> {
                items.add(ActionItem("Use as GIF") { useAsGif(entry.file) })
                items.add(ActionItem("Use as picture") { useAsPicture(entry.file) })
            }
            else -> items.add(ActionItem("Use as picture") { useAsPicture(entry.file) })
        }
        items.add(ActionItem("Delete", danger = true) {
            showConfirmDialog(
                "Delete ${displayName(entry.file.name)}?",
                "This removes the file from My Material. The panel is not changed.",
                "Delete",
            ) {
                bg {
                    val deleted = entry.file.delete()
                    refreshLibrary()
                    val name = displayName(entry.file.name)
                    setStatus(if (deleted) "Deleted $name." else "Could not delete $name.")
                }
            }
        })
        showActionSheet(
            displayName(entry.file.name),
            "${entry.kind.lowercase(Locale.ROOT)} · ${sizeText(entry.file.length())}",
            items,
        )
    }

    private fun useAsPicture(file: File) {
        bg {
            try {
                val bitmap = PictureLoader.decode(MAX_PICTURE_SIDE) { file.inputStream() }
                runOnUiThread { showPicture(bitmap, file) }
            } catch (e: Exception) {
                setStatus("Could not load ${displayName(file.name)}: ${e.message}")
            }
        }
    }

    private fun useAsGif(file: File) {
        bg {
            try {
                loadGif(file)
            } catch (e: Exception) {
                setStatus("Could not load ${displayName(file.name)}: ${e.message}")
            }
        }
    }

    /** Disk cache of first-frame thumbnails shared by My Material and Slots. */
    private val libraryThumbInFlight = java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<String, Boolean>())

    private fun libraryThumbFile(file: File): File {
        val dir = File(cacheDir, "library-thumbs-v5").apply { if (!exists()) mkdirs() }
        val key = MediaCache.keyOf(file.absolutePath, file.length(), file.lastModified())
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
            val png = ByteArrayOutputStream().also { bmp.compress(Bitmap.CompressFormat.PNG, 90, it) }
            MediaCache.writeAtomically(disk, png.toByteArray())
            disk.parentFile?.let { MediaCache.trim(it, 32L * 1024 * 1024) }
        } catch (_: Exception) {
        }
        return bmp
    }

    private fun decodeThumbnail(file: File): Bitmap? {
        return try {
            val decoded = if (file.extension.equals("gif", ignoreCase = true) && file.length() <= MAX_GIF_BYTES) {
                GifDecoder.posterFrame(file.readBytes())
            } else {
                PictureLoader.decode(144) { file.inputStream() }
            }
            // Aspect-preserving downscale (a forced 144x144 stretches every
            // non-square picture, which showed as distorted grid thumbs).
            val scale = 144f / maxOf(decoded.width, decoded.height)
            if (scale >= 1f) return decoded
            Bitmap.createScaledBitmap(
                decoded,
                (decoded.width * scale).toInt().coerceAtLeast(1),
                (decoded.height * scale).toInt().coerceAtLeast(1),
                true,
            )
        } catch (_: Exception) {
            null
        }
    }

    // ------------------------------------------------------------------ music player

    private val playerEvents = object : MusicPlayer.Events {
        override fun onLoaded(title: String, artist: String, durationMs: Int) {
            playerTitleView?.text = title
            playerSubView?.text = artist.ifBlank { "Unknown artist" }
            playerSeek?.maxValue = durationMs
            playerSeek?.setValue(0)
            playerTimeView?.text = timeLabel(0, durationMs)
        }

        override fun onPlayingChanged(playing: Boolean) {
            playerPlayButton?.text = if (playing) "Pause" else "Play"
            updateKeepScreenOn()
            if (playing) {
                schedulePlayerProgress()
                if (ble.isConnected) startPlayerRhythm()
                else setStatus("Playing. Connect the panel to see the rhythm on it.", KIND_SUCCESS)
            } else {
                stopPlayerRhythm()
            }
        }

        override fun onCompleted() {
            if (currentTrackIndex >= 0 && currentTrackIndex + 1 < deviceTracks.size) playDeviceTrack(currentTrackIndex + 1)
        }

        override fun onError(message: String) = setStatus(message, KIND_ERROR)
    }

    private fun loadAudio(uri: Uri) {
        setStatus("Loading music file…")
        bg {
            try {
                val file = copyUriToLibrary(uri, displayNameFor(uri), audioDir())
                refreshLibrary()
                runOnUiThread { playLibraryTrack(file) }
            } catch (e: Exception) {
                setStatus("Could not load that music file: ${e.message}")
            }
        }
    }

    private fun playLibraryTrack(file: File) {
        bg {
            val (title, artist) = audioMeta(file, displayName(file.name))
            runOnUiThread {
                currentTrackIndex = -1
                player.load(Uri.fromFile(file), title, artist, playWhenReady = true)
            }
        }
    }

    private fun audioMeta(file: File, fallback: String): Pair<String, String> {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            val title = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)
            val artist = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
            (title?.takeIf { it.isNotBlank() } ?: fallback) to artist.orEmpty()
        } catch (_: Exception) {
            fallback to ""
        } finally {
            retriever.release()
        }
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
                    "${MediaStore.Audio.Media.IS_MUSIC} != 0", // no ringtones and alarms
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
                                cursor.getString(2)?.takeIf { it != MediaStore.UNKNOWN_STRING } ?: "",
                                cursor.getLong(3),
                            )
                        )
                    }
                }
            } catch (_: Exception) {
            }
            runOnUiThread {
                deviceTracks = found
                musicCountLabel?.text = trackCountText()
                fitMusicList()
                musicEmptyText?.visibility = if (found.isEmpty()) View.VISIBLE else View.GONE
                musicAdapter?.notifyDataSetChanged()
            }
        }
    }

    private fun trackCountText(): String =
        if (deviceTracks.size == 1) "1 track" else "${deviceTracks.size} tracks"

    /** As high as its tracks, up to four; more scroll inside. */
    private fun fitMusicList() {
        val box = musicListView?.parent as? View ?: return
        box.layoutParams = box.layoutParams.apply {
            height = (PixelTheme.dp(this@MainActivity, 53) * maxOf(1f, resources.configuration.fontScale)).toInt() * deviceTracks.size.coerceAtMost(4)
        }
    }

    private fun playDeviceTrack(index: Int) {
        val track = deviceTracks.getOrNull(index) ?: return
        currentTrackIndex = index
        player.load(track.uri, track.title, track.artist, playWhenReady = true)
    }

    private fun togglePlayPause() {
        when {
            player.isPlaying -> player.pause()
            player.isLoaded -> player.play()
            else -> setStatus("Choose a track first.")
        }
    }

    private fun stopPlayer() {
        player.stop()
        playerSeek?.setValue(0)
        playerTimeView?.text = timeLabel(0, player.durationMs)
    }

    private fun schedulePlayerProgress() {
        playerProgressRunnable?.let { playerHandler.removeCallbacks(it) }
        val runnable = object : Runnable {
            override fun run() {
                if (!player.isPlaying) return
                if (playerSeek?.isScrubbing() != true) {
                    playerSeek?.setValue(player.positionMs)
                    playerTimeView?.text = timeLabel(player.positionMs, player.durationMs)
                }
                playerHandler.postDelayed(this, 250)
            }
        }
        playerProgressRunnable = runnable
        playerHandler.post(runnable)
    }

    private fun timeLabel(positionMs: Int, durationMs: Int): String =
        "${formatTime(positionMs)} / ${formatTime(durationMs)}"

    private fun formatTime(ms: Int): String {
        val totalSeconds = ms.coerceAtLeast(0) / 1000
        return "%d:%02d".format(totalSeconds / 60, totalSeconds % 60)
    }

    // ------------------------------------------------------------------ live mic rhythm

    private fun startMicRhythm() {
        if (micCapture != null) return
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
        val capture = MicCapture(
            onFrame = { rms, bands ->
                // While a track plays, the player's own audio drives the rhythm.
                if (!playerRhythmActive) {
                    val target = (1 + (rms * 22).toInt()).coerceIn(1, 7)
                    micLevel = if (target > micLevel) target else maxOf(1, micLevel - 1) // falls slowly
                    sendRhythm(bands, micLevel)
                }
            },
            onFailed = {
                runOnUiThread {
                    stopMicRhythm(message = null)
                    setStatus("Could not go on listening: another app took the microphone.")
                }
            },
        )
        if (!capture.start()) {
            micToggleRow?.checked = false
            setStatus("Could not open the microphone — another app may be using it.")
            return
        }
        micCapture = capture
        micLevel = 1
        micToggleRow?.checked = true
        updateKeepScreenOn()
        setStatus(if (ble.isConnected) "Listening — make some noise!" else "Listening. Connect the panel to see it there.", KIND_SUCCESS)
    }

    private fun stopMicRhythm(message: String? = "Stopped listening.") {
        val wasRunning = micCapture != null
        micCapture?.stop()
        micCapture = null
        // Note: toggling the row programmatically does not fire its callback, so no loop.
        micToggleRow?.checked = false
        updateMicLevelBlocks(0)
        spectrumPreview?.clear()
        updateKeepScreenOn()
        if (message != null && wasRunning) setStatus(message, KIND_SUCCESS)
    }

    /** The panel follows the sound, so the phone should not lock in the middle of a song. */
    private fun updateKeepScreenOn() {
        if (micCapture != null || player.isPlaying) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    /** Shows one frame (16 bands of 0..12, loudness 1..7) here and sends it, unless the last one is still on its way. */
    private fun sendRhythm(bands: IntArray, level: Int) {
        val spectrum = rhythmUseSpectrum
        val scene = rhythmScene
        runOnUiThread { if (spectrum) spectrumPreview?.update(bands) else updateMicLevelBlocks(level) }
        val client = ble
        if (!client.isConnected || uploadBusy.get() || !micSendBusy.compareAndSet(false, true)) return
        val queued = client.io {
            try {
                if (client.isConnected) client.sendCommand(
                    if (spectrum) Protocol.rhythmWaveCommand(scene, bands) else Protocol.imageRhythmCommand(level, scene + 1),
                    waitForAck = false,
                )
            } finally {
                micSendBusy.set(false)
            }
        }
        if (!queued) micSendBusy.set(false)
    }

    /** Rhythm from the playing track itself; falls back to the phone mic when unavailable. */
    private fun startPlayerRhythm() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            // Android guards the player's sound with the same permission as the microphone.
            startMicRhythm()
            return
        }
        stopPlayerRhythm()
        val visualizer = PlayerVisualizer(player.audioSessionId) { bands ->
            if (playerRhythmActive) sendRhythm(bands, (bands.max() * 7 / BandScaler.MAX_LEVEL).coerceAtLeast(1))
        }
        if (visualizer.start()) {
            playerVisualizer = visualizer
            playerRhythmActive = true
        } else {
            startMicRhythm() // hears the speaker instead
        }
    }

    private fun stopPlayerRhythm() {
        playerRhythmActive = false
        playerVisualizer?.stop()
        playerVisualizer = null
        if (micCapture == null) {
            spectrumPreview?.clear()
            updateMicLevelBlocks(0)
        }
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
            val holder: MusicHolder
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
            val tile = convertView as? SquareFrame ?: SquareFrame(this@MainActivity).apply {
                background = PixelBevelDrawable(Color.rgb(22, 37, 62))
                clipToOutline = true
                layoutParams = AbsListView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                )
                addView(PixelIconView(this@MainActivity).apply {
                    icon = "cloud"
                    tint = Color.argb(130, 255, 255, 255)
                    layoutParams = FrameLayout.LayoutParams(
                        PixelTheme.dp(this@MainActivity, 30), PixelTheme.dp(this@MainActivity, 30), Gravity.CENTER
                    )
                })
                addView(ImageView(this@MainActivity).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    layoutParams = FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
                    )
                })
            }
            // loaded in the background by loadCloudThumbnails, which reports back here
            val thumb = cloudThumbCache.get(item.fileId)
            tile.getChildAt(0).visibility = if (thumb == null) View.VISIBLE else View.GONE
            (tile.getChildAt(1) as ImageView).setImageBitmap(thumb)
            tile.contentDescription = "Animation ${item.fileId}, ${item.width}x${item.height}"
            return tile
        }
    }

    /** Resolves a slot's thumbnail from cache; decodes big files off the UI thread on a miss. */
    private fun slotThumbnail(position: Int): Bitmap? {
        val entry = slotItems[position] ?: return null
        slotThumbCache[entry]?.let { return it }
        if (entry.startsWith("c:")) {
            val id = entry.substring(2).toLongOrNull() ?: return null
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
                    val p = PixelTheme.dp(this@MainActivity, 4)
                    setPadding(p, p, p, p)
                    layoutParams = AbsListView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                }
                // Square preview area (column width minus the card padding) so a
                // center-cropped thumbnail fills the frame edge to edge.
                val padPx = PixelTheme.dp(this@MainActivity, 8)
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
                    ).apply { topMargin = PixelTheme.dp(this@MainActivity, 3) }
                }
                val metaView = pixelBody(this@MainActivity, "", 11f, PixelTheme.TEXT_MUTED)
                root.addView(nameView)
                root.addView(metaView)
                holder = LibraryHolder(imageView, nameView, metaView, fallbackIcon)
                root.tag = holder
            }

            holder.nameView.text = displayName(entry.file.name)
            root.contentDescription = "${displayName(entry.file.name)}, ${entry.kind.lowercase(Locale.ROOT)}"
            holder.metaView.text = "${entry.kind.lowercase(Locale.ROOT)} · ${sizeText(entry.file.length())}"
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
                    idle {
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
        private const val MAX_PICTURE_SIDE = 1024
        private const val MAX_GIF_BYTES = 20L * 1024 * 1024
        private const val MAX_LIBRARY_FILE_BYTES = 100L * 1024 * 1024
        private const val MAX_CLOUD_RAW_BYTES = 64L * 1024 * 1024
        private const val MAX_CLOUD_THUMB_BYTES = 32L * 1024 * 1024
        private const val PREFETCH_PAGES = 3
        private val RECONNECT_DELAYS_MS = listOf(2000L, 5000L, 10000L, 20000L, 40000L)

        private const val CLOUD_THUMB_DIR = "cloud-thumbs-v5"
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

        private const val SCREEN_PICTURE = "sub_picture"
        private const val SCREEN_GIF = "sub_gif"
        private const val SCREEN_TEXT = "sub_text"
        private const val SCREEN_GRAFFITI = "sub_graffiti"
        private const val SCREEN_TOOLS = "sub_tools"
        private const val SCREEN_COLOR_TOOLS = "sub_color_tools"
        private const val SCREEN_ALARMS = "sub_alarms"
        private const val SCREEN_SLOTS = "sub_slots"
        private const val SCREEN_MAINTENANCE = "sub_maintenance"
        private const val TAB_HOME = "home"
        private const val TAB_MODEL = "model"
        private const val TAB_RHYTHM = "rhythm"
        private const val TAB_GAMES = "games"
        private const val TAB_SETTINGS = "settings"

        private const val MODEL_SUBTAB_LOCAL = "local"
        private const val MODEL_SUBTAB_CLOUD = "cloud"

        private const val SCREEN_HOME = "tab_home"
        private const val SCREEN_MODEL = "tab_model"
        private const val SCREEN_RHYTHM = "tab_rhythm"
        private const val SCREEN_GAMES = "tab_games"
        private const val SCREEN_SNAKE = "sub_snake"
        private const val SCREEN_GAME_PAD = "sub_game_pad"
        private const val SCREEN_PONG = "sub_pong"
        private const val SCREEN_TETRIS = "sub_tetris"
        private const val SCREEN_DOOM = "sub_doom"
        private const val SCREEN_SETTINGS = "tab_settings"

        /** Tabs by stable id (label, icon name); the id is also the saved-tab key, so inserting a tab never shifts saved positions. */
        private val TAB_DEFS = listOf(
            Triple(TAB_HOME, "Home", "home"),
            Triple(TAB_MODEL, "Model", "chest"),
            Triple(TAB_RHYTHM, "Rhythm", "music"),
            Triple(TAB_GAMES, "Games", "play"),
            Triple(TAB_SETTINGS, "Settings", "gear"),
        )

        /** Short labels that fit the narrow hotbar slots at 10sp (full names stay in the header). */
        private val HOTBAR_LABELS = listOf("Home", "Model", "Rhythm", "Games", "Settings")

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

        /** Values behind the heartbeat selector; 0 disables dead-link detection. */
        private val HEARTBEAT_OPTIONS = listOf("Off", "10 seconds", "20 seconds", "30 seconds", "60 seconds")
        private val HEARTBEAT_INTERVALS_MS = longArrayOf(0L, 10_000L, 20_000L, 30_000L, 60_000L)
        private const val DEFAULT_HEARTBEAT_INDEX = 2

        /** Display times offered when storing a picture/GIF into a device slot (seconds). */
        private val SLOT_DISPLAY_TIME_OPTIONS = listOf(5, 10, 15, 30, 60, 120, 300, 600)
    }
}
