# PixelLab — Roadmap after 0.9.4

_Written 2026-12-31 on `android-app`, after v0.9.4 (versionCode 33)._
This is a living document: tick items, move them between releases, and keep
`docs/DEVICE-PROTOCOL.md` as the source of truth for anything protocol-related.

The "Next phases" in `README.md` (schedules/automations first, then widgets and
share-to-panel, plus hardware verification) are folded in below and expanded
with everything found while scanning the project.

---

## Where 0.9.4 stands

**Shipped and in good shape**

- 5 tabs (Home, Model [Local/Cloud], Rhythm, Games, Settings) + sub-screens
  (Picture, GIF, Text, Graffiti, Tools, Color & Effects, Alarms, Slots, Maintenance,
  Gamepad). Single activity, framework-only (no AndroidX/Compose), minSdk 26,
  target/compile 35, ported 1:1 from the Python protocol.
- BLE: scan (`IDM-…`), connect, MTU 512 → 509-byte packets, acked commands,
  4096-byte upload chunks with per-chunk ack, 20 ms pacing, cancel between
  chunks, auto-reconnect with backoff (in the activity).
- Media: pictures (raw RGB/PNG, fit/fill/stretch, pixel-art scaling), GIF
  recode (shared palette, delta frames, 96-frame/200 KB cap or original fps),
  disk/thumbnail cache, background pre-conversion, colour balancing.
- Cloud gallery (animations only), music player + MediaStore discovery, phone
  mic/player rhythm (5 level + 5 spectrum scenes), device-mic scenes 1–4.
- Live games: Snake, Pong, Tetris, and since v0.9.8 Doom (32×32 raycast FPS)
  on the pixel-diff graffiti channel, one eyes-free gamepad that rotates
  sideways, colour-balancing aware.
- Alarms (slots 0–9, weekday repeats, ring duration, buzzer), 12 device slots
  with remembered thumbnails, demo 32×32 display, self-update via GitHub
  release `version.json`.
- 7 JVM unit-test files (Protocol, GifCodec, games, FFT/spectrum, app logic),
  CI on every push/PR: `testDebugUnitTest lintDebug` + debug/release builds.

**Gaps found (grounded in code)**

| Area | Gap | Evidence |
|---|---|---|
| BLE liveness | No heartbeat / dead-link detection on Android (Python `ConnectionManager.set_heartbeat` reads the GATT device-name char; Android has no equivalent) | `BleClient.kt` has no heartbeat; `grep` finds none |
| BLE throughput | No `requestConnectionPriority(CONNECTION_PRIORITY_HIGH)`; Android game fps never measured | `GAME-RENDERING.md` checklist items 1–2; unused in `BleClient.kt` |
| Uploads | Chunk ack timeout fixed at 5 s, no retry/restart; Python notes a >~1 s gap between packets inside a chunk can make the device drop it | `BleClient.sendUploadPackets`; `TODO.md` §4 |
| Background | Connection lives in `MainActivity`; no foreground service, receiver or boot hook — backgrounding/killing the app drops the link and stops reconnects | `AndroidManifest.xml`: only `MainActivity` + `UpdateProvider` |
| Password | `DeviceInfo.passwordProtected` is parsed but ignored; no set/verify-password UI or protocol | `Protocol.kt:121`; `DEVICE-PROTOCOL.md` §Device info |
| Screen sizes | Types 2 (8×32) and 11 (16×64) missing from `ScreenSize` and the panel selector | `Protocol.kt:104`; `TODO.md` §4 |
| Slots | Slot cycle time hardcoded to 5 s (`DEFAULT_DISPLAY_TIME_SECONDS`); no UI, no per-slot metadata from device | callers of `create*Packets` never pass `displayTimeSeconds` |
| Alarms | One form at a time, only last hour/minute persisted; no list/edit of the 10 slots; picture always "last opened"; ring durations fixed to 10/30/60/300/900 s; raw-RGB/text picture types unsupported | `buildAlarms()` (`MainActivity.kt:4832`); `RING_DURATIONS` |
| Cloud | Animations only (`type=动画`), no `图片` pictures; 24×48 falls back to generic category where the server returns nothing | `CloudGallery.kt:38,46,148`; `TODO.md` §4 |
| Rhythm | Device mic scenes capped at 1–4 in UI though protocol allows 1–255; scene/visualizer choice not remembered per track | `buildRhythm()` |
| Games | No high-score/best persistence; four games (Snake/Pong/Tetris/Doom); game fps unmeasured on device (benchmark tool exists) | no score prefs; `GAME-RENDERING.md` |
| Integration | No share-to-panel, no Quick Settings tile, no home-screen widget, no app shortcuts, no notification | none in manifest/code; `README.md` Next phases |
| Multi-device | One remembered address, global prefs for panel size/balance/slots — a second panel would overwrite the first | `last_device_address`, `panel_size`, `slot_items` prefs |
| i18n/a11y | All UI strings hardcoded in Kotlin; no `strings.xml`, no RTL, sparse content descriptions; portrait-locked except gamepad | `res/values` has only colours/styles |
| Tests | Nothing covers `BleClient`, `MainActivity`, `CloudGallery`, `ImageConverter`, `DrawingView`, `MusicPlayer`; `media`/`livetest` not usable on Termux | `android/app/src/test` listing |
| Maintainability | `MainActivity.kt` is 6,936 lines (state + UI + BLE orchestration + upload flows); total Android ~13.6k lines | `wc -l` |
| Updates | Update notes are only the commit subject; tag collision with Python docs/PyPI workflows documented | `.github/workflows/android.yml`; `AGENTS.md` |

**Protocol questions still open in `docs/DEVICE-PROTOCOL.md` / `TODO.md` that
also affect the app**

- Password set/verify flow (`07 00 05 02 p1 p2 p3` → `05 00 05 02 01`), untried.
- Chunk-gap restart behaviour (>1 s between packets of a chunk).
- Appeal statuses of eco, graffiti, etc. not yet in the ack table; text/time/
  speed/joint/freeze behave differently.
- Effect styles 1, 2, 6 and diagonal stripe width; countdown pause/resume payload;
  graffiti >255 px and mirror modes 1–4.
- Alarm details: slots 1–9, ring >255 s, other ack statuses, power-cycle
  persistence, how many items fit, uploads on 16×16/32×32.
- 64×64 self-reboot after a cancelled upload (unconfirmed); heartbeat waking a
  turned-off screen (avoid brightness ping; the GATT read is the safe ping).
- Cloud API beyond the animation list (pictures, own-image upload, firmware info);
  location request (AES key unknown); OTA firmware (encrypted, not a goal).
- 8×32 and 16×64 support needs an owner with such a display.

---

## Guiding order

1. **Reliability before more features** — background link, heartbeat, upload
   retries, throughput on the phone. Fast feature releases (0.9.0→0.9.4 in two
   days) outpaced device verification; stabilise what exists.
2. **Deliver the promised next phase** — schedules/automations, then Android
   integration (share, widget, tile).
3. **Every panel size, verified on hardware** — no hardcoded 32; build a check
   matrix and record results in `DEVICE-PROTOCOL.md`.
4. **Pay down structure and test debt before 1.0** — break up `MainActivity`,
   add JVM tests around logic that is currently untestable.
5. **Finish protocol parity** — password flow, 8×32/16×64, mirror modes, cloud
   pictures.

Effort key: **S** ≈ hours, **M** ≈ a day or two, **L** ≈ several days+.

---

## v0.9.5 — Hardening & BLE reliability (do next)

Small, high-leverage, no new UI concepts.

_Implemented for v0.9.5 on `android-app` (local `kotlinc` compile of the whole
app against Android 35 + all 90 JVM tests pass; GitHub CI and real-phone
verification are still pending — check those before treating the sprint as
fully verified)._

- [x] **Heartbeat / dead-link detection (M)** — port the Python approach: after
      N s of silence read the standard GATT device-name characteristic
      (`0x2A00` on `0x1800`); any answer or notification counts as alive; close
      and auto-reconnect on timeout. Never use the brightness-255 ping (it wakes
      a screen that was switched off). Make interval configurable, off by default
      or on with auto-reconnect.
      - Done: `BleClient.setHeartbeatInterval` / `readDeviceName` (3 s read
        timeout, any notification or successful write/read counts as activity,
        failed read → `onLinkLost`), default **20 s** with Off/10/20/30/60 s in
        Settings → Connection, scheduled in `finishSetup`, cancelled in
        `closeGatt`. Demo “Simulate drop” + 1 s demo auto-reconnect test the
        reconnect path end to end.
      - Pending: real-hardware dead-link check (especially screen off) and
        confirm that closing/reconnecting does not wake a dark panel.
- [x] **Connection priority + game benchmark (S)** — try
      `requestConnectionPriority(CONNECTION_PRIORITY_HIGH)` while connected/
      during games; add a hidden/diagnostics benchmark (1-pixel toggle ops/s,
      3-group frame fps) so `GAME-RENDERING.md` checklist items 1, 2 and 5 can
      be filled in for a real phone.
      - Done: HIGH requested when Snake/Pong/Tetris/Doom start, BALANCED restored on
        stop/game over; Maintenance → “BLE benchmark” measures 40 acked writes
        and 3-group frames at balanced vs HIGH, reports ops/s, ms/write and fps,
        and restores the game priority. It draws three test pixels that stay on
        the panel.
      - Pending: run the benchmark on a real 32×32 and fill the Android table in
        `GAME-RENDERING.md` (currently marked pending).
- [x] **Chunk-ack retry (M)** — if a chunk is not acknowledged within ~1 s of its
      last write, restart that chunk (or the upload) instead of failing after 5 s;
      only after confirming the gap behaviour on a device (see `TODO.md` §4).
      Keep cancel strictly between chunks.
      - Done: per-attempt ack wait 1500 ms, whole chunk resent up to 3 times,
        cancel checked only at chunk boundaries, clearer progress message.
      - Pending: confirm the >~1 s chunk-gap hypothesis on hardware (the retry
        is safe whether or not the gap is the cause, but the 1500 ms window is
        unverified there).
- [x] **Slot display time (S)** — expose the existing `displayTimeSeconds`
      parameter in the destination picker when storing to a slot (show now stays
      immediate); persist the chosen default.
      - Done: destination picker asks “Slot display time” (5/10/15/30/60/120/
        300/600 s, plus any saved custom value) for any non-“Show now” target on
        pictures, GIFs and cloud animations; persisted as `slot_display_time`;
        used in static/GIF upload headers for all three flows.
- [x] **Small correctness wins (S–M)**
  - Show a password-protected warning / disable "connect" gracefully when
    `DeviceInfo.passwordProtected` is true (until the verify flow lands).
    - Done: warning dialog + status; sends, uploads, live draw and game starts
      are disabled with a clear message while connected read-only. Real verify
      flow remains v1.0.0 protocol work.
  - Persist the full alarm form (slot, weekdays, duration, buzzer) and show
    which slots have been configured from this app; keep the "slot 0 first"
    hint.
    - Done: all form fields and the configured-slot set are restored/saved;
      label shows “Set from this app: slot …”; slot-0 hint unchanged.
  - Persist rhythm scene + use device mic scenes up to what actually works
    once tested.
    - Done: phone scene (level/spectrum + index) and device mic scene/
      sensitivity are restored/saved. Device-mic UI still capped at 1–4 until
      the protocol's 1–255 range is tested on hardware.
- [x] **Test debt down payment (M)** — unit tests for `GameDiff` (colour
      grouping, erase-to-black, failure resync), `ImageConverter` (fit/fill/
      stretch/PNG bytes), `TextRenderer` packet layout, `CloudGallery` request
      signing/decryption vectors, and extract pure helpers from `MainActivity`
      where cheap.
      - Done: `GameDiffTest`, `ImageConverterTest`, `TextRendererTest`,
        `CloudGalleryTest` (+ display-time header assertions in `ProtocolTest`);
        extracted `LiveFrameState` (used by all four games), `ImageConverter.
        placement`/`rgbBytes`, `TextRenderer.packCell`/`separator`, and made
        `CloudGallery` signing/encoding helpers `internal` for tests.
      - `build`/`lint` still only run in CI; local verification used `kotlinc`
        with the Android 35 `android.jar` and JUnit 4.

**Exit:** CI green, heartbeat + reconnect survives a simulated drop in demo
mode, benchmark numbers recorded in `GAME-RENDERING.md`.
_Not yet met: CI run and real-phone benchmark/heartbeat/chunk-gap checks are
pending; the demo drop path is implemented._

---

## v0.10.0 — Background service + schedules/automations

The README's first promised extra; also the structural fix for background BLE.

- [ ] **Foreground service for the display link (L)** — own the GATT connection,
      heartbeat and auto-reconnect in a foreground service with a small
      persistent notification (state + Disconnect; optional "keep alive only
      while app open/open or always"). Activity binds to it; uploads and games
      keep working when the UI is backgrounded. Respect Android 12+ foreground
      service rules and BLE background limits; test with screen off.
- [ ] **Schedule/automation engine (L)** — phone-side routines stored locally
      (JSON in prefs/file): trigger by time/days (and optionally "when connected"),
      one or more actions: power on/off, brightness, show a picture/GIF/text from
      My Material, show a device slot, effect, clock, fullscreen colour, eco.
      Scheduler via `AlarmManager` exact/inexact (with permission prompt for
      exact where needed) or a service timer; `BOOT_COMPLETED` receiver to re-arm;
      next-run + last-result in UI. Clearly distinguish phone schedules from the
      device's own Alarms (device clock resets on power loss).
- [ ] **Mode presets (M)** — "Night", "Movie", "Clock" bundles (brightness +
      power + content + eco) saved and runnable from Home or a schedule; this is
      the reusable action model the schedules need anyway.
- [ ] **Power-cycle behaviour (S)** — on reconnect, re-read device info/time and
      (optionally) restore the last content/mode or re-sync the panel clock.

**Exit:** a timed routine runs with the app backgrounded; connection recovers
after the panel loses power; schedule survives reboot.

---

## v0.11.0 — Android integration: share, tile, widget, shortcuts

Second promised extra; mostly small independent pieces, framework-only.

- [ ] **Share-to-panel (M)** — add `ACTION_SEND` / `ACTION_SEND_MULTIPLE` for
      `image/*` (and GIF): export a share target activity (or handle in
      `MainActivity`) that takes the incoming URI(s), runs the existing
      picture/GIF conversion, and offers destination picker (show now / slot) or
      sends straight to the remembered display. Include "Open in iDotMatrix
      Studio" flow into the library.
- [ ] **Quick Settings tile(s) (S)** — e.g. "Panel on/off" or "Freeze" plus
      "Show clock"; reflect connected state, open app when unavailable.
- [ ] **Home-screen widget (M)** — framework-only `AppWidgetProvider` with 1–3
      one-tap presets / quick actions (power, clock, a saved mode) and link to
      app; no AndroidX gloss needed. Keep configuration inside the app.
- [ ] **App shortcuts (S)** — long-press launcher shortcuts: Show clock, Turn
      off, Open library, Start game last played.
- [ ] **Optional automation surface (S–M)** — explicit, permission-guarded
      intents (e.g. Tasker) for send-mode/action; document in `README.md`.

**Exit:** share sheet shows the app for images/GIFs; tile/widget/shortcuts work
on a clean install and release (minified) build.

---

## v0.12.0 — Multi-panel, library maturity, picture-frame mode

- [ ] **Multi-panel support (L)** — list of remembered displays (address + name +
      panel size + per-device colour balance + per-device slot map), rename,
      switch active panel from Home; migrate existing single-device prefs.
      Needed as soon as a user owns two panels (all current keys are global).
- [ ] **Digital picture-frame mode (M)** — batch "upload these N pictures/GIFs to
      slots with interval X" (mirrors Python `apps/digital_picture_frame.py` and
      the slots feature of the stock app); show a preview of the cycle order;
      replaces the manual slot-by-slot flow.
- [ ] **Slot manager polish (M)** — per-slot detail sheet (what was stored, when,
      source file, send again, clear); slot metadata beyond the current JSON
      string; warn before overwriting a slot; match what the panel actually
      cycles.
- [ ] **Library polish (M)** — rename/search/folders or tags for My Material,
      remove files in bulk, replace-in-place keeping slot references; remember
      music folders/favourites; show file sizes; export/share.
- [ ] **Cloud gallery breadth (M)** — add pictures (`type=图片`) tab/segment if
      the API returns usable formats, investigate 24×48 categories, more
      categories if the vendor supports them; keep the 1 req/s courtesy limit;
      cache per panel size; show total pages.
- [ ] **Backup & restore (S–M)** — export/import settings, schedules, colour
      balance, slots map and library index via SAF; review `allowBackup` rules.

**Exit:** two panels configured side by side; a 10-image cycle stored into slots
with a chosen interval in one flow.

---

## v0.13.0 — Games & Rhythm expansion

- [x] **Doom-style raycast FPS (L)** — delivered early as v0.9.8: pure-Kotlin
      `DoomGame` with 3 hand-authored 16×16 maps, hitscan shooting, demon LOS
      and melee AI, health/ammo pickups, locked exits, 10-colour palette,
      universal-gamepad controls (stick moves/turns, Fire action button) and
      JVM unit tests. Phone fps still to measure with the benchmark.
- [ ] **More live games (M each)** — candidates from `GAME-RENDERING.md` sized
      to the command budget: Breakout, Tron, Space Invaders, 2048 (turn-based),
      Minesweeper/Sokoban; pick 2–3 with the palette budget in mind.
- [ ] **Game polish (S–M)** — persist high scores per game/panel size; pause on
      screen-off/leave; difficulty settings; haptics toggle; left-handed pad;
      external gamepad/keyboard input through the same dispatch path; layouts
      verified on 16×16/24×48/64×64 (no hardcoded 32).
- [ ] **Rhythm polish (S–M)** — find the real range of device-mic scenes
      (protocol allows 1–255, UI offers 1–4) and sensitivity curve; remember
      scene per track if useful; improve player-tap capture reliability; only
      add 28-band streaming if confirmed on hardware (`TODO.md` §5).
- [ ] **Demo display sizes (S)** — let DemoDisplay simulate 16×16 / 64×64 /
      24×48 too, so games/conversions/screens can be exercised without hardware
      (and for CI screenshots later).

**Exit:** at least two new games playable at measured fps; best scores survive
restart; demo can emulate each panel size.

---

## v1.0.0 — Verified, localised, accessible, maintainable

- [ ] **Hardware verification matrix (M–L)** — run the full feature list on
      16×16, 32×32, 64×64, 24×48 (and 8×32 / 16×64 if an owner appears): uploads
      (raw/PNG/GIF/alarm), slots + power-cycle persistence, alarms (slot 0 and
      others, ring >255 s, ack statuses), countdown/chronograph/scoreboard
      limits, effects, drawing (>255 px, mirror modes 1–4), games fps, rhythm,
      colour, heartbeat. Record every result with a certainty tag in
      `docs/DEVICE-PROTOCOL.md`.
- [ ] **Protocol parity leftovers (M–L)**
  - Password flow: implement `set_password` + `verify_password`, prompt on
    connect when flagged, allow clearing (with a loud "can lock the device"
    warning).
  - Screen types 2 (8×32) and 11 (16×64): `ScreenSize` entries, selector,
    text/scoreboard/image/GIF layout handling.
  - Expand `ACKNOWLEDGED_COMMANDS` as statuses are verified (eco, graffiti, …).
  - Effect styles 1/2/6 previews and diagonal stripe width; countdown
    pause/resume payload; graffiti mirroring.
  - Regenerate `android/tools/protocol_vectors.py` vectors after any Python
    protocol change and keep both test suites green.
- [ ] **i18n & accessibility (M–L)** — move UI strings to `strings.xml`
      (Kotlin string constants are the current bottleneck); add RTL support;
      complete content descriptions, 48dp touch targets, contrast, TalkBack
      pass; consider landscape/tablet layouts for all tabs (gamepad already
      rotates).
- [ ] **Architecture & test coverage (L)** — split `MainActivity` into feature
      screens/controllers and a connection/upload coordinator; keep
      framework-only; raise JVM tests over BLE state machine (fake GATT),
      upload pipeline, converters, cloud client, scheduler; add an emulator
      smoke test in CI if the runner permits (or at least a headless demo-mode
      test).
- [ ] **Release hygiene (S–M)** — show real update notes/changelog in the
      update dialog; scope tag workflows so Android tags don't trigger Python
      PyPI/docs jobs (or accept and document); Gradle dependency updates
      (dependabot for gradle if desired); keep signing key backup documented;
      add F-Droid/Play readiness only if that is a goal.
- [ ] **Docs (S)** — README screenshots/GIF of the current glass UI, updated
      feature list, privacy note (no analytics; vendor cloud key note), this
      roadmap linked from `android/README.md`.

**Exit:** checklist verified on at least 32×32 and 64×64; no untested
`MainActivity`-only business logic; release notes readable in-app.

---

## Parallel protocol / Python-library track

From `TODO.md` §4–5, relevant to both implementations:

- 8×32 and 16×64 screen types (2, 11) — needs an owner with the hardware.
- Cloud gallery for 24×48 (server returns none today) and cloud pictures.
- Chunk-gap restart confirmation (>1 s between packets of a chunk).
- Password set/verify flow, alarm details, mirror modes, >255-pixel drawings.
- Heartbeat verification on another platform / out-of-range device; keep the
  GATT read, never a brightness ping.
- 64×64 self-reboot after cancelled uploads (watch `tui.log` / add upload logs
  in Android diagnostics).
- Upload-time estimates for other sizes; ESPHome proxy behaviour (Python only).

---

## Explicitly out of scope for now

- OTA firmware updates (`ae00`, encrypted, "not a goal for now").
- Location request (AES key/mode unknown).
- Cloud upload of own images / cloud firmware info (API undocumented).
- iPixelColor / non-iDotMatrix hardware.

---

## Suggested first sprint (1–2 days)

1. Heartbeat + `CONNECTION_PRIORITY_HIGH` + benchmark screen (`v0.9.5`).
2. Slot display-time selector and alarm form persistence (small wins that reuse
   existing protocol parameters).
3. Extract `GameDiff`/upload-flow helpers and add the missing pure unit tests.
4. Start the foreground-service design note (state machine + notification +
   binding surface) before writing `v0.10.0`.
