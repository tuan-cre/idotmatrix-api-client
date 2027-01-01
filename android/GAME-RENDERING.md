# Rendering live games on the panel

How to render a moving game on an iDotMatrix display over BLE, measured live
on a real 32×32 panel (firmware 4.15, 2026-12-27, driven from the Python
library; the same commands exist here in `Protocol.graffitiCommands` and
`BleClient.writePacket`).

## TL;DR

- Live games are possible and proven (Pong, Snake and Tetris ran on the panel;
  a Doom-style raycaster ships in v0.9.8 on the same channel).
- The live channel is the **graffiti pixel command**: one colour per command,
  up to 255 pixels, write-with-response.
- The frame rate ceiling is the BLE write round trip, not the app:
  **~30 ms per acked command on Linux/BlueZ** → ~11 fps for a typical
  3-colour-group frame, ~16 fps for 2 groups, ~33 fps for 1 group.
  Rust/bluer measured the same payload at 11/s single-command — slower than
  Python's 33/s — so it is the link/device, not the language or CPU.
- Design games as **tick-based** (logic steps at the render rate) or
  **turn-based** (render only on moves). Slow the logic to the display;
  don't fight for 60 fps.

## The two rendering paths

### A. Device-side playback (GIF / image / slots)

Upload once (GIF or image, optionally into a slot 0–11 that the device then
cycles through by itself, `display_time` default 5 s per item); the firmware
plays it with **no BLE traffic during playback** at the frame durations
encoded in the file (library allows 20 ms frames).

Measured: a 128×96, 2191-frame, 10 fps, 1 MB GIF converted to **229,557
bytes** for 32×32 (palette + changed-area crops per frame) and uploaded in
57 acked packets in 29.9 s. Aspect 4:3 is fitted into the square with black
bars. Use this path for pre-rendered attract animations and decorative loops.

### B. Live pixel channel (graffiti) — for games

The panel is a framebuffer you update pixel-by-pixel over BLE. Everything
below is about this path.

## Wire format

Command `GRAFFITI = (opcode 5, subcommand 1)`, built by the usual
`buildCommand`: 2-byte little-endian length, opcode, subcommand, payload:

```
payload = mode(0) | r g b | x0 y0 x1 y1 ... xn yn
```

- One colour per command. (The official app's drawing can mirror, modes
  1–4; mode 0 = draw as given. Mirroring is not implemented.)
- Coordinates are absolute panel pixels, `(0, 0)` top-left; validate against
  the detected panel size (16×16, 32×32, 64×64, 24×48 — ask the device via
  the set-time reply before first use).
- At most **255 pixels per command** (518 bytes total) — more than one
  512-byte MTU write. Cap with the existing helper:
  `Protocol.graffitiPixelsPerCommand(512)` = **252 pixels/write**.
  `Protocol.graffitiCommands(...)` already splits longer lists.

## Frame production algorithm (proven)

Keep the previous frame as a `pos → colour` map. Per frame:

1. Compute the new frame map (game state → pixels).
2. **Diff:** changed/new pixels grouped by colour; pixels that disappeared
   are grouped under black `(0,0,0)` (erase). Unchanged pixels are not sent.
3. Send each colour group as one or more graffiti commands, **sequentially,
   awaiting each write's completion** (`BleClient.writePacket` /
   `WRITE_TYPE_DEFAULT`). Groups are independent — order between colours
   doesn't matter, but never pipeline: Android allows one outstanding GATT
   write, and the panel applies pixels as commands arrive.
4. Only replace the "previous frame" map after every group is acked. If a
   write fails mid-frame, the panel shows a partial frame: resync next frame
   by diffing against the last *fully acked* frame (or redraw fully).
5. First frame: clear to black (1024 px on 32×32 = 5 commands at 252 px) or
   send fullscreen black first, then draw.

Rule of thumb: **colour groups per frame = command budget.** Static scenery
costs commands only on the first frame (diff), then one command per moving
object colour. A Pong frame (erase + ball + 2 paddles, paddles recolour the
erase group) is 3 commands ≈ 90 ms ≈ **11 fps** acked on Linux.

## Measured rates (Linux host, BlueZ, 32×32, 2026-12-27)

| Mode | Rate | Notes |
|---|---|---|
| 1 acked command, no sleep (Python/bleak) | 33.3/s | ~30 ms per ATT write-response round trip |
| Same payload via Rust/bluer | 11.0/s | Stack/interval dependent; not CPU |
| Pong-style frame, 3 acked commands, no sleep | **11.1 fps** | 111 frames in 10 s |
| Playable Pong demo (30 ms pacing sleep added) | 8.3 fps | as played with keyboard |
| Unacked `set_pixel` (20 ms built-in pacing) | 46.8/s | sleep-bound; writes accepted immediately |
| Raw unacked flood, no pacing | 7,400/s *submitted* | **Not rendered fps** — host queue absorbs them; see pitfalls |

Frame-budget formula (acked, Linux): `fps ≈ 1000 / (30 ms × groups)`.
Android's connection interval may differ from BlueZ's — **measure on the
phone**: run a 1-pixel toggle benchmark with `writePacket` and count/sec,
and A/B `BluetoothGatt.requestConnectionPriority(CONNECTION_PRIORITY_HIGH)`
before trusting the 30 ms figure.

**Android implementation (v0.9.5):** Snake, Pong, Tetris and Doom request
`CONNECTION_PRIORITY_HIGH` while a game is running and restore
`CONNECTION_PRIORITY_BALANCED` when it stops. For measurements, Settings →
Maintenance → Diagnostics has a **BLE benchmark** button: it runs 40 acked
1-pixel toggles and 3-group dummy frames once at balanced priority and once at
high priority, then restores the current game priority and shows ops/s,
ms/write and frame fps. It needs a connected real display (demo mode has no
radio) and leaves three test pixels on the panel (black/white top-left, cyan
top-right, magenta bottom-right). Android numbers are **pending a real-phone
run** — do not assume the Linux 30 ms figure.

Unacked writes (`WRITE_TYPE_NO_RESPONSE`) accept instantly and *might*
render faster, but drops are invisible and the rendered ceiling is
unverified. If used: pace them (e.g. 5–20 ms), bound the queue to the latest
frame, and resync with an acked full frame periodically. **Never flood** —
see pitfalls.

## Game loop shape (Android)

```
background thread (never the UI thread):
  while playing:
    tick logic at fixed dt (e.g. 120 ms; turn-based: on input only)
    frame = render(state)
    for (colour, pixels) in diff(prevFrame, frame) grouped by colour:
        for packet in Protocol.graffitiCommands(colour, pixels, mtuCap):
            BleClient.writePacket(packet)   // sequential, acked
    prevFrame = frame (only if all writes succeeded)
    if frame production overruns the budget: drop intermediate states,
    render the latest state next loop (coalesce, don't queue stale frames)
```

Input (touch on `DrawingView`, buttons, gamepad) only updates pending game
state (e.g. an atomic direction queue); it never writes BLE itself. Score,
lives and menus go in the app UI — panel text at 32 px is only decorative
(tiny 3×5 digits are possible but expensive in commands if animated).

Tick/rendering separation matters: Tetris above ran gravity at 800→120 ms
per row and only re-rendered on change; Snake ticked at 150→70 ms; Pong
stepped physics per rendered frame. All felt playable at ≤11 fps.

## Layouts that worked on 32×32

- **Pong:** ball 2×2 white, paddles 1×7 cyan/magenta at x=1/x=30, dashed
  centre line. AI-vs-AI attract demo and keyboard play (`W`/`S`/↑/↓).
- **Snake:** body green, head yellow, food red, lethal grey border.
  Diff per tick ≈ erase tail + head/body recolours (2–3 commands).
- **Tetris:** board 10×20 cells at **2×1 px per cell** (x 4..23, y 4..23)
  with a grey border, grey ghost piece, next-piece preview at 1 px/cell
  top-right. Wide-brick cells are the price of fitting 10:20 in a square;
  the alternative is 1×1 px cells (10×20 px board, square but tiny).
- **Doom (v0.9.8):** 32×32 raycast FPS with three 16×16 hand-authored maps.
  The renderer uses a fixed 10-colour palette (black, dark-blue ceiling,
  brown floor, two grey-blue wall shades, white crosshair, red demons/damage,
  green health, yellow ammo/muzzle, cyan exit) and renders on player actions;
  the 220 ms AI tick only sends when a demon moves or attacks. Ceiling, floor,
  HUD and gun are static between turns, so a turn/move diffs to ~1–6 colour
  groups (unit-tested at ≤6 on the opening view) and a normal tick to 1–2
  groups. Maps use `#` walls, `P` spawn, `E` demons, `H` health, `A` ammo and
  `X` exit; the exit stays locked until every demon on the map is dead.
  Gamepad: stick moves/turns (hold repeats), Fire action button shoots.

Good fits for the frame budget: Tron (two trails, 2 colours), Space
Invaders (swarm steps on a timer), Breakout, Sokoban/Minesweeper/2048 and
other turn-based games (render on move only), top-down scrollers.
Avoid: smooth analog physics and anything needing >15 fps.

## Other live channels worth knowing

- **Device-generated modes** (clock, text marquee, effects, countdown…)
  are single commands; the firmware animates them. Sending any mode command
  replaces graffiti content — use one to exit a game back to the clock.
- **Music sync:** two mechanisms. (1) Built-in mic scenes
  (`MICROPHONE_MODE`, mode 1–5, sensitivity 0–100): the panel reacts to
  sound/knocks locally; **no audio ever returns over BLE** — the mic cannot
  be read as an input device, and knocks produce no host event.
  (2) Host-mic loudness frames (`IMAGE_RHYTHM`, level + variant 1) every
  ~60 ms; single frames verified, paced streaming works. The app's own
  `MicCapture`/`Fft` path is the host-mic source for this.
- **Buzzer:** the only beep source is an alarm ringing with its buzzer flag
  set (byte 11 of the alarm header). No pitch/volume/melody control exists,
  no standalone beep command, minute granularity only. The boot beep is
  firmware-internal. Countdown expiry beep was tested live on 2026-12-27;
  no beep was confirmed by the listener yet — treat as unverified.

## Pitfalls (all hit live)

- **One central at a time.** A second BLE client polling connections every
  ~26 s (a waybar hotspot-indicator script on the test laptop) starved the
  controller (`LE Create Connection … EBUSY` in the kernel log) and blocked
  display connections for hours while scans still worked. Before a game
  session: close the official app and anything else connecting to the panel.
- **Flooding unacked writes poisons the queue.** 59k submitted writes took
  ~100 s to drain; the next acked command waited behind them. Pace and bound
  every write path; depth-1 frame queue, latest frame wins.
- **Device cache expiry.** Connect-by-address fails when BlueZ has dropped
  the device object; scan/discover first. Advertising intervals can exceed
  a 5 s discovery window — retry/lengthen the scan.
- **Partial frames on failure** are visible; resync by full redraw.
- **Mode persistence:** graffiti stays until another mode command replaces
  it. Restoring the clock at game exit avoids leaving a stale frame.
- **Panel lost on power cycle:** device clock (and thus alarms) resets when
  unpowered; re-detect screen size/time on (re)connect before drawing.

## Verification checklist for the Android implementation

Status as of v0.9.5 (2026-12-31): items 1, 2 and 5 have code/tooling in place;
the real-phone run is still pending.

1. 1-pixel toggle benchmark via `writePacket`: ops/sec (acked ceiling).
   **Tool ready:** Maintenance → BLE benchmark reports this. **Result: pending.**
2. 3-group dummy frame benchmark: fps; compare with `CONNECTION_PRIORITY_HIGH`.
   **Tool ready:** the same benchmark reports balanced vs high priority.
   **Result: pending.**
3. Playable Pong/Snake at 1-px-per-tick movement; input latency feel.
   **Still to test on the phone** (Linux/BlueZ numbers above only).
4. MTU cap: 252 px/command at MTU 512; full command ≤ negotiated MTU.
   **Still to test on the phone** (protocol vectors cover packet sizes).
5. Disconnect mid-frame → reconnect → full redraw resyncs cleanly.
   **Implemented:** `LiveFrameState` discards the baseline on a failed frame
   or disconnect, so the next frame is a full-frame diff (and a fresh game
   clears first). **Still to watch on hardware.**
6. Other panel sizes (16×16, 64×64, 24×48): coordinates and layouts scale
   by `screen_size`, no hardcoded 32. **Still to test on hardware.**
7. Unacked variant (optional): paced, rendered-fps verified on screen,
   not just submitted count. **Not implemented.**
