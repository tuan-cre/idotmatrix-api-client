# AGENTS.md

Compact instruction file for this repo. Every line answers "Would an agent likely miss this without help?"

## Repo

- Fork of `derkalle4/python3-idotmatrix-library` (reverse-engineered iDotMatrix BLE protocol)
- Python lib: `idotmatrix/` package, Python >=3.12,<3.15
- Android app in `android/` (gradle), **separate** from the Python package
- Origin: `git@github.com:tuan-cre/idotmatrix-api-client.git`

## Setup

- Runtime deps: `bleak`, `pillow`, `cryptography`, `watchdog`
- Install core lib: `poetry install` (or `pip install idotmatrix-api-client`)
- Install lib + TUI: `poetry install --with test --extras tui`
- Or via uv (used in CI/Justfile): `uv run --no-project --python 3.13 --with-editable . --with pytest ...`
- `.venv` at repo root for Poetry; uv projects also create venv in `.venv`

## Developer commands

- `just --list`          — show all just targets
- `just test`            — all tests (from tests/, runs pytest with `--n auto`, includes tui extras)
- `just test-core`       — tests without `tui` extra (matches CI main job); excludes textual-dependent tests
- `just test <name>`     — single test path, e.g. `just test clock_module_test.py::TestClockModule::test_show`
- `just lint`            — flake8: `--select=E9,F63,F7,F82` then `--max-complexity=10 --max-line-length=127`
- `just build`           — `poetry build`
- `just docs`            — build docs site into `site/`: `zensical build --clean --strict` + `scripts/check-terms.py site`
- `just docs-serve`      — preview docs on http://localhost:8002 (rebuilds on changes)
- `make <target>`        — proxy to `just <target>` (default runs `just --list`)

> Without `just`/`uv`: use `poetry install --with test` and `cd tests && pytest`.

## How to run tests

- Tests: `cd tests && pytest -n auto --cov=../idotmatrix --cov-report=term-missing:skip-covered`
- Without tui extras: `cd tests && uv_test_core python -m pytest -n auto --no-cov` (or `just test-core`)
- Fake-device unit tests: use `tests.fake_device.FakeDeviceTestBase` (with `tests.fake_transport.FakeTransport`) to test ConnectionManager logic without Bluetooth hardware.
- `media_fixtures.py` generates test pictures/animations; set env `IDM_TEST_MEDIA=<folder>` to run `just test real_media_sweep_test.py`
- Coverage report generated; upload via CI artifact.
- Each test module extends `tests.TestBase`; `asyncio_mode = auto` → write plain `async def test_*`.
- Mock transport: `connection_manager = AsyncMock()`, assert `connection_manager.send_bytes.assert_awaited_once_with(data=bytearray(b'...'), response=False)`.

> **Important**: Do not commit `.venv/` or `.idea/`. Do not add dependencies without need; update `pyproject.toml` and `poetry.lock` together (`poetry lock`).

## Architecture & entrypoints

- Client: `from idotmatrix import IDotMatrixClient, ScreenSize`
- `client.connect()` → discovers device (5 s) or connects by MAC; then `detect_screen_size()` if not given
- Modules: `client.text`, `client.image`, `client.gif`, `client.clock`, `client.countdown`, `client.chronograph`, `client.alarm`, `client.scoreboard`, `client.eco`, `client.materials`, `client.music_sync`, `client.system`, `client.effect`, `client.graffiti`
- Each module subclasses `IDotMatrixModule`, takes a `ConnectionManager`, sends via `self._send_bytes(data=..., response=...)`.
- Commands: `protocol.build_command(protocol.SOME_COMMAND, *payload)` — writes length bytes.
- Apps: `idotmatrix/apps/digital_picture_frame.py` (slideshow from folder)
- TUI: `python -m idotmatrix.tui [/path/to/pictures]` → `idotmatrix-tui` entry point
- BLE connection: `client.set_ble_device(ble_device)` for handover; `set_auto_reconnect`, `set_heartbeat`.

## Documentation

- Docs site: `docs/` built with Zensical (mkdocstrings plugin). Published to GitHub Pages via mike (dev → main, tag X.Y.Z → latest).
- `just docs` builds; `just docs-serve` previews at http://localhost:8002.
- A broken link or anchor fails `just docs` — fix docstrings or nav.
- `scripts/check-terms.py` validates `docs/javascripts/terms.js` term→anchor links after build.
- See `docs/index.md`, `docs/getting-started/`, `docs/configuration/`, `docs/guides/`, `docs/reference/`, `docs/development/`.
- README links to docs without version: `https://markusressel.github.io/idotmatrix-api-client/guides/pictures/`.

## Tooling & config

- Poetry core build backend: `[build-system] requires = ["poetry-core>=2.0.0,<3.0.0"]; build-backend = "poetry.core.masonry.api"`.
- `.github/workflows/pythonpackage.yml` uses `pip install poetry` + `poetry install --with test` + `poetry build`.
- `.github/workflows/docs.yml` publishes docs to gh-pages via mike per release tag.
- `.github/workflows/android.yml` builds APKs (debug + release) via Gradle; publishes to GitHub Release on tags.
- Python publish: `.github/workflows/python_publish.yaml` builds + uploads to PyPI via `pypa/gh-action-pypi-publish`.
- flake8: max-line-length=127, complexity=10, select=E9,F63,F7,F82; `--exit-zero` treats errors as warnings.
- uv.lock + poetry.lock both present; Justfile + CI use uv; pyproject.toml declares `[project]` + `[tool.poetry.group.test]`.
- `zensical.toml` configures mkdocstrings + mike version aliases; do not edit unless changing docs nav.

## What to avoid

- Do not assume `poetry` commands match `uv` or `just`; all three exist. Prefer `just` for task runner; use `uv run` for editable dev; use `poetry build` for publishing.
- Do not add dependencies without need; update both `pyproject.toml` and `poetry.lock` (`poetry lock`).
- Do not run TUI without `textual` and `textual-image` extras installed.
- Do not import `textual` from `idotmatrix/` — it is the optional TUI extra; `tests/dependencies_test.py` checks that nothing outside `tui/` imports it.
- Do not change BLE payload bytes, UUIDs, or public method signatures without verifying against protocol docs (`docs/DEVICE-PROTOCOL.md`).
- Do not commit `site/`, `site/` artifacts, or generated docs (they are build outputs).
- Do not test with real Bluetooth hardware; use `FakeDeviceTestBase` / `FakeTransport` for unit tests of connection logic.