# PixelLab (Android)

An Android app for iDotMatrix BLE pixel displays, built to match the official
`com.tech.idotmatrix` app and go further. The wire protocol, command payloads and
conversion rules are ported from the Python library in the parent repository
(reverse engineered from the official app's `BleProtocolN.java`); the behaviour
notes live in `../docs/DEVICE-PROTOCOL.md`. First target device: **32x32**;
other sizes (16x16, 64x64, 24x48) can be picked manually and are read from the
device-info reply when available.

No Android SDK is needed on your machine: GitHub Actions builds the APK
(`.github/workflows/android.yml`). Every push to `android-app`/`main` attaches
APKs to the workflow run; pushing a `v*` tag creates a GitHub Release with the
APK attached for sideloading. If the signing secrets described in the workflow
are not set, the debug-signed (installable) APK is published.

Since v0.6.0 the UI is a clean light blue/white glass design drawn entirely in
code (no image assets): a soft sky gradient background, translucent rounded
glass cards and pills, blue accents and primary buttons, clean line icons,
a floating glass bottom navigation bar, frosted dialog panels, a rounded dark
LED preview, and upload progress with Cancel. Settings → Display switches to
a neutral charcoal dark theme live (without reconnecting the display); screen
brightness also lives there. Home → Connection has a compact Scan / Reconnect /
Disconnect row, demo mode is a Settings → Connection switch, and the connection
pill tracks connecting, scanning, demo and connected states.
Sizes and spacing were compacted in v0.7.0, and the app now self-updates from
its GitHub releases (a banner appears when a newer release exists; Settings →
Updates checks on demand; the APK is downloaded, checksum-verified, checked
against the installed signing certificate, then handed to the system installer). The five
tabs are Home / Model / Rhythm / Games / Settings — Model holds the Local (My
Material) and Cloud subtabs, and Games holds live-rendered panel games (Snake
is playable, and since 0.9.2 Pong — you vs the panel's AI paddle, first to 7 —
and Tetris — gravity, ghost piece and next-piece preview — are playable too.
v0.9.8 adds Doom, a 32×32 raycast FPS with three hand-built maps: clear the
demons, grab health/ammo, then step into the cyan exit. All four games share
one eyes-free joystick gamepad screen (works rotated sideways; since 0.9.3 it
dispatches to whichever game opened it; in Doom the stick moves/turns and the
action button fires); see `GAME-RENDERING.md` for the measured pixel-diff
rates); editors (Graffiti,
Animation, Text, Picture) and tools (Clock & Timers, Color & Effects, Alarms,
Device Slots) open as full-screen sub-screens. Screens are built lazily once
and only shown/hidden; all decoding/conversion/network work runs off the main
thread.

## Implemented (stock-app parity skeleton)

- BLE scan (`IDM-…`), connect, MTU negotiation, notification/ack handling,
  4096-byte-chunk uploads that wait for each chunk acknowledgement and retry a
  chunk up to 3 times (1.5 s per try, cancel between chunks)
- Dead-link heartbeat (Settings → Connection, Off/10/20/30/60 s, default 20 s):
  after silence it reads the standard GATT device-name characteristic (`0x2A00`)
  — never the brightness ping — and drops a dead link for auto-reconnect
- Device info (firmware, screen type) + clock sync via the set-time reply; a
  password-protected panel is shown read-only with a warning and sends disabled
  until the password verify flow exists
- Brightness, power, flip, freeze, reset, eco mode
- Clock styles (with date / 24h flags), countdown, chronograph, scoreboard
- Fullscreen color, the 7 effects
- Scrolling text (modes, speed, color modes, 8x16 / 16x32 character cells)
- Music: device-microphone scenes, a music player (pick a file, play/pause/seek
  with progress, like the stock Rhythm page), **auto-discovery of all audio on
  the phone** (MediaStore listing; tap a track to play, the next one follows
  automatically) and a live loop that forwards sound to the panel every ~60 ms —
  **while a track plays it taps the player's own audio session** (so it works
  with headphones too), otherwise the phone microphone. Either the loudness for
  the 5 "level" scenes (dancer, heart, bars, face, lips) or 16 FFT frequency
  bands for the 5 "spectrum" scenes (center bars, row colors, pulsing heart,
  center spectrum, top+bottom bars), like the stock app's visualizer. The Rhythm
  tab picks the scene and shows a live spectrum preview; the chosen phone
  scene and the panel's own mic scene/sensitivity are remembered across launches
- My material library: pictures/GIFs picked from the file picker (**multiple
  at once** — every selection lands in the library, the first loads into the
  editor), downloaded from the cloud, and drawings saved from the editor are
  remembered in the app's own folder (no storage permission needed) and can
  be reused or deleted there; music files are remembered in its `audio` subfolder
- Pictures: fit/fill/stretch, pixel-art scaling, raw-RGB or PNG upload,
  optional crop with aspect ratio presets (1:1 default, plus Free, 4:3, 3:4,
  16:9 and 9:16); drag inside the box to reposition and drag corners to resize
  (edges too in Free), applied before scaling, colour balance and encoding;
  "show now" or store into the 12 device slots; storing asks for the slot
  display time (5–600 s, remembered; applies to pictures, GIFs and cloud
  animations); slot clearing. Slots that
  hold a stored item show it full-bleed on the Slots screen (number as a
  corner badge) — the app remembers what it stored in each slot (the panel
  cannot be asked), so items stored **before** version 0.7.6 or by the
  official app show a number only until re-stored once from this app
- GIF animations: decoded and recomposited by the app's own GIF codec,
  optional crop (same ratio presets, 1:1 default) applied to every frame
  before scaling/balancing,
  scaled and color-balanced **per frame**, re-encoded with one shared color
  table (the device drops frames whose tables differ in size). Long GIFs are
  temporally downsampled to at most 96 frames / 200 KB while preserving total
  loop duration, so big files upload quickly. The device-ready result is
  pre-processed **in the background the moment a picture or GIF is added to
  My Material** (and again on load/balance changes), and cached on disk, so
  sending is instant (per source, panel size, fit mode, pixel scaling and
  color balance). Input GIFs can be up to 4 megapixels (e.g. 1920×1080 or
  2048×2048), 20 MB and 4096 frames; the output is always scaled to the panel
  size. My Material and Slots share a bounded disk thumbnail cache
  of first frames, so opening Slots never decodes a full GIF on the UI thread
- Color balancing: sliders re-render the open previews live; on release
  the last content sent to the panel (picture, GIF, cloud animation, text
  or drawing) is re-sent automatically with the new balance, after a
  background pre-conversion so the re-send itself is instant
- Power: the Home power toggle remembers the last state it set (panels
  boot showing content, so it starts "on"); the panel cannot report its
  actual state
- Alarms: picture/GIF behind the 24-byte alarm header, weekday repeats,
  ring duration and buzzer; disabling an alarm; the whole form (slot, time,
  weekdays, ring duration, buzzer) and the set of slots configured from this
  app are remembered
- Cloud gallery: the vendor's animation list (signed/encrypted API, rate
  limited), shown as a 3-column grid of live GIF preview thumbnails as soon as
  the page loads. Previews fill their tiles and carry a faint pixel grid aligned
  to the animation's real dimensions; Settings → Cloud cache can rebuild those
  previews from cached files or clear all cloud downloads. On Wi-Fi the first
  3 pages of every category are **prefetched in the background**, so switching
  categories is instant (never on metered connections; at most 64 MB of files
  are kept). A cached animation works offline; color-balanced on send. Tapping an item opens a viewer with the
  **animation playing**, prev/next through the page, Send (show now / store in a
  slot) and Save to My Material
- Drawing (graffiti): pixel canvas, eraser, grouped per-color sends — **live
  draw** sends each finished stroke to the panel in real time (like the stock
  app), and the canvas stores raw colors so the color balancing re-tints it
- Reliability: the connection setup runs one Bluetooth operation at a time,
  failed writes are reported, cancelling an upload stops between two chunks (a
  chunk cut short makes the device swallow the next upload), unacknowledged
  chunks are retried, a dead link is detected by the GATT heartbeat, and with
  "Reconnect automatically" on, a lost connection is re-established with
  growing pauses. Live games request a HIGH connection priority and restore
  balanced when stopped; Settings → Maintenance has a BLE benchmark (1-pixel
  ops/s and 3-group frame fps, balanced vs high priority) for real phones
- Color balancing applies live: previews, the graffiti canvas and the last
  picture/GIF/drawing sent to the panel re-render (and re-send) the moment a
  slider changes — no re-picking needed


## Extra beyond the stock app

- **Color balancing / white fixing**: per-channel Red/Green/Blue gains plus
  Saturation and Contrast (percent, 100 = unchanged), presets (Neutral,
  Warm white, Strong warm, Cool), saved in the app. Applied after scaling and
  before upload to pictures, the drawing canvas and chosen colors, with a live
  preview at panel size. Lower Blue (e.g. 50) when white looks blue. It cannot
  change colors the device firmware draws itself (built-in clock styles,
  effects) — only colors the phone sends.

## Testing without a physical display

### Demo display mode

The app can use a built-in simulated panel instead of Bluetooth hardware — useful on an
emulator, a spare phone, or for UI work without a panel nearby.

- Enable it with the **"Demo display (no hardware)"** switch under Settings →
  Connection. The header pill shows `DEMO` and the device is named
  **iDotMatrix Demo (32x32)**. A fresh install starts disconnected and never
  auto-connects the demo until you switch it on.
- It simulates a 32x32 panel: scans find it after a moment, connecting answers the info
  request with firmware `1.00-demo`, commands are acknowledged, and uploads show chunk
  progress and respect the Cancel button. No Bluetooth permission is needed.
- Packet building, image/GIF conversion, colour correction and every screen are still
  the real code — only the BLE transport and device replies are simulated.
- Settings → Maintenance → "Simulate drop" (demo mode only) drops the simulated
  link as if the panel vanished; demo mode reconnects itself after 1 s so the
  heartbeat/reconnect UI path can be exercised without hardware.
- For automation, launch straight into demo mode (it connects automatically):

  ```sh
  adb shell am start -n com.tuancr.idotmatrix/.MainActivity --ez demo true
  ```

  `--ez demo false` leaves demo mode again (also works when the app is already running).
  The launch-extra choice is remembered in the app preferences; leaving demo mode
  clears the demo device from the reconnect slot.

### Headless emulator live-test helper

`tools/livetest.py` boots a headless Android emulator, builds/installs the APK and gives
you adb-driven UI inspection and input for live testing while building. Requirements:
Android SDK (default `~/Android/Sdk`), JDK 17, Python 3 (Pillow for `media`) and an
emulator-capable CPU (KVM works well; the emulator runs with `-no-window` and SwiftShader,
so no display server is needed).

```sh
tools/livetest.py setup                      # once: install emulator + API 35 image, create AVD
tools/livetest.py start                      # boot the emulator (keep it running while you work)
tools/livetest.py build                      # ./gradlew :app:assembleDebug
tools/livetest.py install
tools/livetest.py launch --fresh             # fresh app data, demo mode, auto-connected
tools/livetest.py screenshot home            # prints a PNG path; latest.png is always the last one
tools/livetest.py ui                         # list visible text/content-desc nodes, bounds and tap centers
tools/livetest.py type "Hello" && tools/livetest.py tap "Send text"
tools/livetest.py swipe 360 1000 360 300
tools/livetest.py media                      # generate + push a sample PNG and animated GIF
tools/livetest.py logcat 80
tools/livetest.py stop
```

The helper also supports `tap-xy X Y`, `key back|home|enter|...`, `wait-text "Connected"`,
and `--index N` on `tap` when several nodes match. Screenshots land in
`/tmp/opencode/idotmatrix-live/` (or `$IDM_SHOT_DIR`). Typical loop: `build`, `install`,
`launch --fresh`, `screenshot`, inspect, `tap`/`swipe`, repeat.

### Unit tests

`./gradlew testDebugUnitTest lintDebug` (also run by CI) covers the protocol (including
upload display-time headers), the GIF codec, the games and frame diff/resync state, image
placement/RGB conversion, text cell packing, cloud signing/decryption vectors, the spectrum
and the caches. The expected bytes in `app/src/test/resources/protocol_vectors.txt`
come from the Python library; `tools/protocol_vectors.py` writes them again after a protocol change.

## Next phases

1. Extras chosen after parity: schedules/automations first, then
   home-screen widgets and share-to-panel
2. Hardware verification of every mode on a real 32x32 panel

## Layout

- `Protocol.kt` — command table, packet builders, upload/device-info parsing
- `BleClient.kt` — scanning, GATT, write queue, ack waits, upload pacing
- `DisplayClient.kt` — the connection interface the UI talks to (real or simulated);
  `DemoDisplay.kt` — the simulated 32x32 display for testing without hardware
- `tools/livetest.py` — headless emulator + adb live-test helper
- `MusicPlayer.kt`, `PlayerVisualizer.kt`, `MicCapture.kt`, `Fft.kt` — music and the rhythm
- `MediaCache.kt` — bounded cache of converted files, `PictureLoader.kt` — decoding with
  EXIF rotation, `AppUpdate.kt` / `UpdateProvider.kt` — the self-update
- `ColorCorrection.kt` — the balancing transform (port of
  `idotmatrix/util/color_correction.py`)
- `ImageConverter.kt` — scale/flatten/balance/encode, `TextRenderer.kt` —
  text cell packing, `DrawingView.kt` — the graffiti canvas, `MainActivity.kt` — UI shell + screens
- `PixelTheme.kt` / `PixelDrawable.kt` / `PixelWidgets.kt` / `PixelIcons.kt` —
  the light glass UI kit (theme, rounded glass/sky drawables, widgets, line icons),
  `PanelPreviewView.kt` — the framed LED preview
- `GifCodec.kt` — GIF decode/composite, median-cut palette + GIF/LZW encode,
  `CloudGallery.kt` — the vendor gallery client (AES/MD5 signing, rate limited)
- `SnakeGame.kt`, `PongGame.kt`, `TetrisGame.kt`, `DoomGame.kt` + `GameDiff` —
  pure game logic (Snake, Pong vs AI, Tetris, Doom-style raycast FPS) and the
  colour-grouped frame diff for live games; `GAME-RENDERING.md` documents the
  measured rates and Doom's palette/command budget
