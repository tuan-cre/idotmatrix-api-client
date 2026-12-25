# iDotMatrix Studio (Android)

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

Since v0.5.0 the UI is an original winter-Minecraft design (inspired by
minellion.io and Minecraft menus; all pixel art is drawn procedurally in code,
no Mojang assets): Silkscreen pixel font, beveled stone panels with snow caps,
drifting snow overlay (Settings → Winter Snow: Auto/Always/Off), a hotbar
bottom bar, Minecraft-tooltip dialogs, a framed LED preview, and always-visible
status + upload progress with Cancel. The five tabs remain Home / Model /
Cloud / Rhythm / Settings; editors (Graffiti, Animation, Text, Picture) and
tools (Clock & Timers, Color & Effects, Alarms, Device Slots) open as
full-screen sub-screens. Screens are built lazily once and only shown/hidden;
all decoding/conversion/network work runs off the main thread.

## Implemented (stock-app parity skeleton)

- BLE scan (`IDM-…`), connect, MTU negotiation, notification/ack handling,
  4096-byte-chunk uploads that wait for each chunk acknowledgement
- Device info (firmware, screen type) + clock sync via the set-time reply
- Brightness, power, flip, freeze, reset, eco mode
- Clock styles (with date / 24h flags), countdown, chronograph, scoreboard
- Fullscreen color, the 7 effects
- Scrolling text (modes, speed, color modes, 8x16 / 16x32 character cells)
- Music: device-microphone scenes, single phone-mic rhythm frames, a music
  player (pick a file, play/pause/seek with progress, like the stock Rhythm
  page) and a live loop that measures the phone microphone every ~60 ms and
  forwards the loudness (1-7) to the panel; pressing Play starts the loop
- My material library: pictures/GIFs picked from the file picker, downloaded
  from the cloud, and drawings saved from the editor are remembered in the
  app's own folder (no storage permission needed) and can be reused or
  deleted there; music files are remembered in its `audio` subfolder
- Pictures: fit/fill/stretch, pixel-art scaling, raw-RGB or PNG upload,
  "show now" or store into the 12 device slots; slot clearing
- GIF animations: decoded and recomposited by the app's own GIF codec,
  scaled and color-balanced **per frame**, re-encoded with one shared color
  table (the device drops frames whose tables differ in size)
- Alarms: picture/GIF behind the 24-byte alarm header, weekday repeats,
  ring duration and buzzer; disabling an alarm
- Cloud gallery: the vendor's animation list (signed/encrypted API, rate
  limited), downloaded, balanced per frame, and sent like any GIF
- Drawing (graffiti): pixel canvas, eraser, grouped per-color sends

## Extra beyond the stock app

- **Color balancing / white fixing**: per-channel Red/Green/Blue gains plus
  Saturation and Contrast (percent, 100 = unchanged), presets (Neutral,
  Warm white, Strong warm, Cool), saved in the app. Applied after scaling and
  before upload to pictures, the drawing canvas and chosen colors, with a live
  preview at panel size. Lower Blue (e.g. 50) when white looks blue. It cannot
  change colors the device firmware draws itself (built-in clock styles,
  effects) — only colors the phone sends.

## Next phases

1. Extras chosen after parity: schedules/automations first, then
   home-screen widgets and share-to-panel
2. Hardware verification of every mode on a real 32x32 panel

## Layout

- `Protocol.kt` — command table, packet builders, upload/device-info parsing
- `BleClient.kt` — scanning, GATT, write queue, ack waits, upload pacing
- `ColorCorrection.kt` — the balancing transform (port of
  `idotmatrix/util/color_correction.py`)
- `ImageConverter.kt` — scale/flatten/balance/encode, `TextRenderer.kt` —
  text cell packing, `DrawingView.kt` — the graffiti canvas, `MainActivity.kt` — UI shell + screens
- `PixelTheme.kt` / `PixelDrawable.kt` / `PixelWidgets.kt` / `PixelIcons.kt` —
  the winter pixel UI kit (theme, beveled snow-cap drawables, widgets, 16x16 icons),
  `SnowOverlayView.kt` — drifting snow, `PanelPreviewView.kt` — the framed LED preview
- `GifCodec.kt` — GIF decode/composite, median-cut palette + GIF/LZW encode,
  `CloudGallery.kt` — the vendor gallery client (AES/MD5 signing, rate limited)
