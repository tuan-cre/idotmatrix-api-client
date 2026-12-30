# AGENTS.md

Compact instruction file for this repo. Every line answers "Would an agent likely miss this without help?"

## Repo shape

- Fork of `derkalle4/python3-idotmatrix-library`. Two separate deliverables share this repo: the Python library in `idotmatrix/` and the Android app ("iDotMatrix Studio", `com.tuancr.idotmatrix`) in `android/`. Android work and releases happen on the `android-app` branch.
- Both implement the same reverse-engineered BLE wire protocol; the Android code is a port of the Python library. `docs/DEVICE-PROTOCOL.md` is the findings log — update it when you learn something new and tag certainty (`verified` / `app` / `claim` / `guess`).
- Python (`pyproject.toml`, static `3.0.0`) and Android versioning are independent — do not conflate them.

## Android app

- No local SDK assumed: the APK is built by GitHub Actions (`.github/workflows/android.yml`, Java 17, SDK 35). On CI, a push/PR touching `android/**` runs `./gradlew testDebugUnitTest lintDebug` then `assembleDebug assembleRelease`.
- With an SDK present, from `android/`: `./gradlew testDebugUnitTest lintDebug` for the CI gate; single test e.g. `./gradlew testDebugUnitTest --tests "com.tuancr.idotmatrix.ProtocolTest"`.
- Deliberately framework-only: no AndroidX/Compose dependencies (`android.useAndroidX=false`, only JUnit for tests) — smaller APK, faster CI, protocol code ports 1:1 from Python. UI is drawn in code; `MainActivity.kt` is the huge UI shell (screens lazily built, shown/hidden; decoding/conversion/network off the main thread). `android/README.md` (Layout + status sections) is the maintained feature map — read it before UI/protocol work.
- UI talks to devices only through the `DisplayClient` interface: `BleClient` (real BLE) or `DemoDisplay` (simulated 32x32, no hardware or Bluetooth permission needed; enable in Settings → Connection, or `adb shell am start -n com.tuancr.idotmatrix/.MainActivity --ez demo true`). Its `send*`/`request*` calls block — run them off the main thread (`io {}`).
- Manifest gotchas: the broad `configChanges` on `MainActivity` exists because recreating the activity drops the Bluetooth connection; `BLUETOOTH_SCAN` needs `neverForLocation` or Android 12+ returns no scan results when Location is off. Don't "clean these up".
- Protocol parity is test-enforced: Kotlin `ProtocolTest` compares against `android/app/src/test/resources/protocol_vectors.txt`, generated from the Python library (32x32 cases). After any Python protocol change, regenerate from the repo root and commit the regenerated files: `uv run --no-project --python 3.13 --with-editable . python android/tools/protocol_vectors.py`.
- `android/tools/livetest.py` drives a headless x86_64 emulator via adb (needs desktop Linux + KVM, JDK 17, Android SDK, Pillow) — not usable on Termux/aarch64; there, verify via demo mode on a device plus CI.
- Release builds minify/shrink with ProGuard (`app/build.gradle.kts`), so breakage can be release-only.
- Live games (Games tab) render by pixel diff over the graffiti command — read `android/GAME-RENDERING.md` first (measured ~30 ms per acked command on Linux/BlueZ: ~11 fps for a 3-colour-group frame; Android interval unmeasured). Colour groups per frame are the command budget; game logic/ticks stay in pure Kotlin (`SnakeGame.kt`, `PongGame.kt`, `TetrisGame.kt`) with unit tests, diffs sent sequentially on the BLE IO thread, never pipelined. The universal gamepad screen (`SCREEN_GAME_PAD`, target in `gamePadTarget`) is the exception to the portrait lock (`SCREEN_ORIENTATION_SENSOR` while shown, restored on exit) — keep its layout weight-based so rotating sideways just reflows it; stick direction changes are edge-triggered per game (Snake steering, Tetris move/rotate/soft-drop) while Pong uses continuous held-vertical travel; held Pong/Tetris stick directions and Tetris's Left/Right/Down buttons repeat after a short delay (Snake's latched queue needs none), and only Tetris shows the pad's Drop button.
- GIF conversion (`GifCodec.kt`): one shared palette, palette indices computed once per frame, delta sub-rectangle frames (changed pixels only, transparent elsewhere) assembled lazily — thinning trials re-assemble precomputed blocks instead of re-encoding. `GifConverter.convert(..., keepOriginalFps)` skips the 96-frame cap, 200 KB size thinning, and delay normalisation (≤10 ms → 100 ms) for original frame rate, at the cost of a larger upload (~0.1 s/KB). Toggle lives on the Animation screen; both modes cache separately. Round-trip encode/decode is unit-tested in `GifCodecTest.kt`.

## Releasing the APK (tag flow)

1. Bump **both** `versionCode` (must increase — the self-updater compares `versionCode` from the release's `version.json`) and `versionName` in `android/app/build.gradle.kts`, keeping the `versionCode = N` / `versionName = "X.Y.Z"` format: CI extracts them with `sed`. `AppUpdate.kt` hardcodes `api.github.com/repos/tuan-cre/idotmatrix-api-client/releases/latest`, verifies SHA-256 and that the APK is signed with the installed app's key, then hands off to the system installer.
2. Commit on `android-app` (`Android: X.Y.Z — <summary>` — the subject becomes the update notes in `version.json`), push the branch, and wait for the Android workflow to go green.
3. Tag `vX.Y.Z` matching `versionName` and push the tag **only when the user explicitly asks for a release**. The workflow then creates a GitHub Release with `idotmatrix-android-vX.Y.Z.apk` + `version.json`.
4. Signing secrets (`ANDROID_KEYSTORE_BASE64`, `ANDROID_KEY_ALIAS`, `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_PASSWORD`) were configured on GitHub (verify names with `gh secret list`; never print values), so tagged releases are signed. Without them the workflow publishes the debug-signed APK instead. Never commit the keystore/passwords, and keep a backup — losing the key means updates can't be installed over existing installs.
5. **Tag collision:** a `vX.Y.Z` Android tag also matches the `*.*.*` patterns in `docs.yml` and `python_publish.yaml`. It therefore also deploys that tag as the docs version/"latest", and attempts a PyPI publish, which currently fails on this fork (no PyPI trusted publisher configured — checked on the `v0.7.17`–`v0.8.0` tags). These are separate workflows: don't block an Android release on the PyPI failure, and don't rename Android tags without checking all three workflows.

## Python library

- Canonical runner is `just` (`make <target>` proxies to it): `just test` / `just test-core` (no TUI extra, matches CI), `just lint`, `just build` (`poetry build`), `just docs`. Just/uv/poetry all exist and are not interchangeable — tests run through uv, publishing through poetry.
- Tests run from `tests/` (`asyncio_mode = auto`, so plain `async def test_*`; modules extend `tests.TestBase`). Single test: `just test clock_module_test.py::TestClockModule::test_show`.
- No Bluetooth hardware needed: `tests.fake_device.FakeDeviceTestBase` + `FakeTransport` cover connection logic; `media_fixtures.py` generates media (set `IDM_TEST_MEDIA` for `real_media_sweep_test.py`).
- Entrypoint: `IDotMatrixClient` (`idotmatrix/client.py`); modules subclass `IDotMatrixModule`, take a `ConnectionManager`, and send via `_send_bytes` / `protocol.build_command`. The TUI (`idotmatrix/tui/`, optional `tui` extra) must never be imported from core code — `tests/dependencies_test.py` enforces that.
- Dependencies: update `pyproject.toml` and `poetry.lock` together (`poetry lock`); don't add deps without need. `just docs` is strict — a broken link/anchor fails the build, and `scripts/check-terms.py` validates `docs/javascripts/terms.js` anchors.

## Avoid

- Changing BLE payload bytes, UUIDs, or public Python signatures without updating `docs/DEVICE-PROTOCOL.md`, regenerating the Android protocol vectors, and testing both sides.
- Testing against real Bluetooth hardware from CI/unit tests — use the fake transport (Python) or demo display (Android).
- Committing generated outputs: `.venv/`, `.idea/`, `site/`, Android `build/`/`local.properties` (already gitignored).
