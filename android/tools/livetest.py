#!/usr/bin/env python3
"""Live-test helper for iDotMatrix Studio (the Android app in ../app).

Boots a headless Android emulator, builds/installs the debug APK, launches the app
in demo-display mode (no physical BLE display needed) and lets an agent or developer
inspect screenshots / UI hierarchy and drive the app with adb in a loop.

Usage:
    tools/livetest.py setup                 # one-time: SDK packages + AVD
    tools/livetest.py start                 # boot the headless emulator (KVM)
    tools/livetest.py build                 # assembleDebug
    tools/livetest.py install               # install on the emulator
    tools/livetest.py launch [--fresh] [--real]
    tools/livetest.py ui                    # dump visible text/desc nodes + bounds
    tools/livetest.py tap "Try demo display" [--index N]
    tools/livetest.py tap-xy X Y
    tools/livetest.py type "hello"
    tools/livetest.py key back
    tools/livetest.py swipe X1 Y1 X2 Y2 [duration_ms]
    tools/livetest.py wait-text "Connected" [--timeout S]
    tools/livetest.py screenshot [name]
    tools/livetest.py media                 # generate + push sample picture/GIF
    tools/livetest.py logcat [lines]
    tools/livetest.py stop

Environment:
    ANDROID_HOME / ANDROID_SDK_ROOT   Android SDK (default: ~/Android/Sdk)
    JAVA_HOME                         JDK 17 for Gradle (auto-detects local JDK 17)
    IDM_AVD                           AVD name (default: idm_live)
    IDM_SERIAL                        adb serial (default: emulator-5554)
    IDM_SHOT_DIR                      screenshot directory (default: /tmp/opencode/idotmatrix-live
                                      when /tmp/opencode exists, else <tmp>/idotmatrix-live)
    IDM_SYSTEM_IMAGE                  system image (default: system-images;android-35;default;x86_64)
"""

from __future__ import annotations

import argparse
import os
import re
import shutil
import subprocess
import sys
import tempfile
import time
import xml.etree.ElementTree as ET
from pathlib import Path

PKG = "com.tuancr.idotmatrix"
ACTIVITY = f"{PKG}/.MainActivity"
AVD = os.environ.get("IDM_AVD", "idm_live")
SERIAL = os.environ.get("IDM_SERIAL", "emulator-5554")
SYSTEM_IMAGE = os.environ.get("IDM_SYSTEM_IMAGE", "system-images;android-35;default;x86_64")
ANDROID_DIR = Path(__file__).resolve().parents[1]
APK = ANDROID_DIR / "app" / "build" / "outputs" / "apk" / "debug" / "app-debug.apk"


def sdk_root() -> Path:
    env = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
    if env:
        return Path(env).expanduser()
    return Path.home() / "Android" / "Sdk"


SDK = sdk_root()
ADB = str(SDK / "platform-tools" / "adb")
EMULATOR = str(SDK / "emulator" / "emulator")
SDKMANAGER = str(SDK / "cmdline-tools" / "latest" / "bin" / "sdkmanager")
AVDMANAGER = str(SDK / "cmdline-tools" / "latest" / "bin" / "avdmanager")

SHOT_DIR = Path(
    os.environ.get(
        "IDM_SHOT_DIR",
        "/tmp/opencode/idotmatrix-live" if Path("/tmp/opencode").is_dir() else str(Path(tempfile.gettempdir()) / "idotmatrix-live"),
    )
)


def adb(*args: str, check: bool = True, timeout: float | None = 60) -> subprocess.CompletedProcess[str]:
    cmd = [ADB, "-s", SERIAL, *args]
    return subprocess.run(cmd, text=True, capture_output=True, check=check, timeout=timeout)


def run(cmd: list[str], *, cwd: Path | None = None, env: dict[str, str] | None = None, check: bool = True) -> None:
    print("+", " ".join(str(c) for c in cmd), flush=True)
    subprocess.run(cmd, cwd=str(cwd) if cwd else None, env=env, check=check)


def device_online() -> bool:
    if not Path(ADB).exists():
        return False
    try:
        out = subprocess.run([ADB, "devices"], text=True, capture_output=True, timeout=10).stdout
    except Exception:
        return False
    for line in out.splitlines():
        parts = line.split()
        if len(parts) >= 2 and parts[0] == SERIAL and parts[1] == "device":
            return True
    return False


def require_device() -> None:
    if not device_online():
        sys.exit(f"{SERIAL} is not running. Run: {sys.argv[0]} start")


def find_java_home() -> str | None:
    if os.environ.get("JAVA_HOME"):
        return os.environ["JAVA_HOME"]
    candidates = [
        Path("/usr/lib/jvm/java-17-openjdk"),
        Path("/usr/lib/jvm/java-17-openjdk-amd64"),
        Path("/usr/lib/jvm/temurin-17-jdk-amd64"),
    ]
    for c in candidates:
        if (c / "bin" / "java").exists():
            return str(c)
    return None


def patch_avd_config(config: Path) -> None:
    values = {
        "hw.lcd.width": "720",
        "hw.lcd.height": "1280",
        "hw.lcd.density": "320",
        "hw.ramSize": "2048",
        "vm.heapSize": "256",
        "hw.keyboard": "yes",
        "hw.gpu.enabled": "yes",
        "hw.gpu.mode": "swiftshader_indirect",
        "showDeviceFrame": "no",
        "disk.dataPartition.size": "2048M",
        "hw.camera.back": "none",
        "hw.camera.front": "none",
    }
    lines = config.read_text().splitlines() if config.exists() else []
    seen = set()
    out = []
    for line in lines:
        key = line.split("=", 1)[0].strip()
        if key in values:
            out.append(f"{key}={values[key]}")
            seen.add(key)
        else:
            out.append(line)
    for key, val in values.items():
        if key not in seen:
            out.append(f"{key}={val}")
    config.write_text("\n".join(out) + "\n")


# --------------------------------------------------------------------------- setup / start / stop


def cmd_setup(_args: argparse.Namespace) -> None:
    need = []
    if not Path(EMULATOR).exists():
        need.append("emulator")
    if not (SDK / SYSTEM_IMAGE.replace(";", "/")).is_dir() or not list((SDK / SYSTEM_IMAGE.replace(";", "/")).rglob("system.img")):
        need.append(SYSTEM_IMAGE)
    if not (SDK / "platform-tools" / "adb").exists():
        need.append("platform-tools")
    if need:
        if not Path(SDKMANAGER).exists():
            sys.exit(f"sdkmanager not found at {SDKMANAGER}; install Android command-line tools first")
        print("Installing SDK packages:", ", ".join(need), flush=True)
        env = dict(os.environ, ANDROID_HOME=str(SDK), ANDROID_SDK_ROOT=str(SDK))
        proc = subprocess.run(
            [SDKMANAGER, "--install", *need],
            input="y\n" * 200,
            text=True,
            env=env,
        )
        if proc.returncode != 0:
            sys.exit("sdkmanager failed")
    avd_home = Path.home() / ".android" / "avd"
    avd_dir = avd_home / f"{AVD}.avd"
    if not avd_dir.is_dir():
        if not Path(AVDMANAGER).exists():
            sys.exit(f"avdmanager not found at {AVDMANAGER}")
        env = dict(os.environ, ANDROID_HOME=str(SDK), ANDROID_SDK_ROOT=str(SDK))
        run(
            [AVDMANAGER, "create", "avd", "-n", AVD, "-k", SYSTEM_IMAGE, "--device", "pixel_5", "--force"],
            env=env,
        )
    patch_avd_config(avd_home / f"{AVD}.avd" / "config.ini")
    print(f"AVD ready: {AVD} ({avd_dir})")


def cmd_start(_args: argparse.Namespace) -> None:
    if not Path(EMULATOR).exists():
        sys.exit("Emulator is not installed. Run: tools/livetest.py setup")
    if device_online():
        print(f"{SERIAL} is already running")
        return
    avd_dir = Path.home() / ".android" / "avd" / f"{AVD}.avd"
    if not avd_dir.is_dir():
        sys.exit(f"AVD {AVD} not found. Run: tools/livetest.py setup")
    SHOT_DIR.mkdir(parents=True, exist_ok=True)
    log_path = SHOT_DIR / "emulator.log"
    port = SERIAL.rsplit("-", 1)[-1] if SERIAL.startswith("emulator-") else "5554"
    cmd = [
        EMULATOR,
        "-avd", AVD,
        "-port", port,
        "-no-window",
        "-no-audio",
        "-no-boot-anim",
        "-no-snapshot",
        "-no-snapshot-save",
        "-gpu", "swiftshader_indirect",
        "-memory", "2048",
        "-cores", "2",
        "-accel", "on",
    ]
    print("Starting emulator:", " ".join(cmd), flush=True)
    with open(log_path, "w") as log:
        subprocess.Popen(cmd, stdout=log, stderr=subprocess.STDOUT, stdin=subprocess.DEVNULL, start_new_session=True)
    started = time.time()
    print("Waiting for adb...", flush=True)
    for _ in range(120):
        if device_online():
            break
        if time.time() - started > 180:
            break
        time.sleep(1)
    if not device_online():
        print(log_path.read_text()[-2000:] if log_path.exists() else "", file=sys.stderr)
        sys.exit("Emulator did not appear in adb")
    print("Waiting for Android boot...", flush=True)
    booted = False
    while time.time() - started < 420:
        try:
            if adb("shell", "getprop", "sys.boot_completed", timeout=10, check=False).stdout.strip() == "1":
                booted = True
                break
        except Exception:
            pass
        time.sleep(2)
    if not booted:
        print(log_path.read_text()[-2000:] if log_path.exists() else "", file=sys.stderr)
        sys.exit("Android did not finish booting within 420s")
    print(f"Booted in {time.time() - started:.1f}s")
    adb("shell", "input", "keyevent", "82", check=False)
    adb("shell", "wm", "dismiss-keyguard", check=False)
    adb("shell", "settings", "put", "global", "stay_on_while_plugged_in", "3", check=False)
    print(f"Ready: {SERIAL}")


def cmd_stop(_args: argparse.Namespace) -> None:
    if not device_online():
        print("No emulator running")
        return
    adb("emu", "kill", check=False)
    print("Stopped")


# --------------------------------------------------------------------------- build / install / launch


def cmd_build(args: argparse.Namespace) -> None:
    env = dict(os.environ)
    java_home = find_java_home()
    if java_home:
        env["JAVA_HOME"] = java_home
    env.setdefault("ANDROID_HOME", str(SDK))
    env.setdefault("ANDROID_SDK_ROOT", str(SDK))
    flags = ["--console=plain"]
    if args.daemon:
        flags.append("--daemon")
    else:
        flags.append("--no-daemon")
    run([str(ANDROID_DIR / "gradlew"), ":app:assembleDebug", *flags], cwd=ANDROID_DIR, env=env)
    print(f"APK: {APK}")


def cmd_install(_args: argparse.Namespace) -> None:
    require_device()
    if not APK.exists():
        sys.exit(f"{APK} not found — run build first")
    adb("install", "-r", str(APK), timeout=180)
    print("Installed", PKG)


def dismiss_anr_dialog() -> None:
    """Slow software-rendered emulators sometimes show "System UI isn't responding"."""
    try:
        root = dump_xml(retries=1)
    except SystemExit:
        return
    texts = [(n.get("text") or "") for n in root.iter("node")]
    if any("isn't responding" in t for t in texts) and any(t == "Wait" for t in texts):
        for n in ui_nodes(root):
            if n["text"] == "Wait":
                tap_node(n)
                time.sleep(1.0)
                return


def cmd_launch(args: argparse.Namespace) -> None:
    require_device()
    adb("shell", "am", "force-stop", PKG, check=False)
    if args.fresh:
        adb("shell", "pm", "clear", PKG, check=False)
    extras = ["--ez", "demo", "false" if args.real else "true"]
    out = adb("shell", "am", "start", "-W", "-n", ACTIVITY, *extras, timeout=60)
    print(out.stdout.strip())
    time.sleep(1.5)
    dismiss_anr_dialog()


# --------------------------------------------------------------------------- UI automation


def dump_xml(retries: int = 3) -> ET.Element:
    last = ""
    for _ in range(retries):
        adb("shell", "uiautomator", "dump", "/sdcard/window.xml", check=False, timeout=30)
        out = adb("exec-out", "cat", "/sdcard/window.xml", check=False, timeout=30)
        if out.stdout.strip().startswith("<?xml") or out.stdout.strip().startswith("<hierarchy"):
            try:
                return ET.fromstring(out.stdout)
            except ET.ParseError as e:
                last = str(e)
        last = out.stdout[:300]
        time.sleep(0.5)
    sys.exit(f"Could not dump UI hierarchy: {last}")


def bounds_of(node: ET.Element) -> tuple[int, int, int, int] | None:
    m = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", node.get("bounds", ""))
    if not m:
        return None
    return tuple(int(v) for v in m.groups())  # type: ignore[return-value]


def screen_size() -> tuple[int, int]:
    out = adb("shell", "wm", "size", check=False).stdout
    m = re.search(r"Override size: (\d+)x(\d+)|Physical size: (\d+)x(\d+)", out)
    if not m:
        return 720, 1280
    if m.group(1):
        return int(m.group(1)), int(m.group(2))
    return int(m.group(3)), int(m.group(4))


def ui_nodes(root: ET.Element) -> list[dict]:
    sw, sh = screen_size()
    nodes = []
    for node in root.iter("node"):
        text = node.get("text", "") or ""
        desc = node.get("content-desc", "") or ""
        if not text and not desc:
            continue
        b = bounds_of(node)
        if not b:
            continue
        x1, y1, x2, y2 = b
        cx, cy = (x1 + x2) // 2, (y1 + y2) // 2
        visible = x2 > 0 and y2 > 0 and x1 < sw and y1 < sh and cx >= 0 and cy >= 0 and cx <= sw and cy <= sh
        nodes.append(
            {
                "text": text,
                "desc": desc,
                "cls": node.get("class", "").rsplit(".", 1)[-1],
                "clickable": node.get("clickable", "false") == "true",
                "bounds": b,
                "center": (cx, cy),
                "visible": visible,
            }
        )
    return nodes


def label_of(n: dict) -> str:
    if n["text"] and n["desc"] and n["text"] != n["desc"]:
        return f"{n['text']}  [{n['desc']}]"
    return n["text"] or n["desc"]


def cmd_ui(_args: argparse.Namespace) -> None:
    require_device()
    root = dump_xml()
    nodes = ui_nodes(root)
    if not nodes:
        print("(no text/content-desc nodes; try screenshot)")
        return
    for n in nodes:
        b = n["bounds"]
        mark = "" if n["visible"] else " (offscreen)"
        click = " *" if n["clickable"] else "  "
        print(f"{click} {b[0]:4},{b[1]:4} {b[2]:4},{b[3]:4}  center={n['center'][0]:4},{n['center'][1]:4}  {n['cls']:<12} {label_of(n)}{mark}")


def find_matches(nodes: list[dict], query: str, exact: bool = False) -> list[dict]:
    q = query.lower()
    exact_matches = []
    partial = []
    for n in nodes:
        labels = [n["text"].lower(), n["desc"].lower()]
        if any(l == q for l in labels if l):
            exact_matches.append(n)
        elif any(q in l for l in labels if l):
            partial.append(n)
    matches = exact_matches if exact_matches else partial
    return [n for n in matches if n["visible"]] or matches


def tap_node(node: dict) -> None:
    cx, cy = node["center"]
    adb("shell", "input", "tap", str(cx), str(cy))
    print(f"Tapped ({cx},{cy}): {label_of(node)}")


def cmd_tap(args: argparse.Namespace) -> None:
    require_device()
    nodes = ui_nodes(dump_xml())
    matches = find_matches(nodes, args.query, exact=args.exact)
    if not matches:
        sys.exit(f"No node matches {args.query!r}. Run `ui` to see what is on screen.")
    if args.index >= len(matches):
        print(f"Only {len(matches)} match(es):")
        for i, n in enumerate(matches):
            print(f"  [{i}] {label_of(n)} @ {n['bounds']}")
        sys.exit(1)
    if len(matches) > 1 and args.index == 0 and args.verbose:
        for i, n in enumerate(matches):
            print(f"  [{i}] {label_of(n)} @ {n['bounds']}")
    tap_node(matches[args.index])


def cmd_tap_xy(args: argparse.Namespace) -> None:
    require_device()
    adb("shell", "input", "tap", str(args.x), str(args.y))
    print(f"Tapped ({args.x},{args.y})")


def cmd_type(args: argparse.Namespace) -> None:
    require_device()
    text = args.text.replace(" ", "%s")
    adb("shell", "input", "text", text)
    print(f"Typed: {args.text}")


def cmd_key(args: argparse.Namespace) -> None:
    require_device()
    keys = {
        "back": "4",
        "home": "3",
        "enter": "66",
        "tab": "61",
        "delete": "67",
        "menu": "82",
        "power": "26",
        "escape": "111",
    }
    code = keys.get(args.key.lower(), args.key)
    adb("shell", "input", "keyevent", code)
    print(f"Key {args.key} ({code})")


def cmd_swipe(args: argparse.Namespace) -> None:
    require_device()
    adb("shell", "input", "swipe", str(args.x1), str(args.y1), str(args.x2), str(args.y2), str(args.duration_ms))
    print("Swiped")


def cmd_wait_text(args: argparse.Namespace) -> None:
    require_device()
    deadline = time.time() + args.timeout
    seen = []
    while True:
        nodes = ui_nodes(dump_xml())
        seen = [label_of(n) for n in nodes]
        if any(args.query.lower() in label_of(n).lower() for n in nodes):
            print(f"Found {args.query!r}")
            return
        if time.time() > deadline:
            print("Timed out waiting for:", args.query, file=sys.stderr)
            print("Visible text:", " | ".join(seen[:30]), file=sys.stderr)
            sys.exit(1)
        time.sleep(0.7)


def cmd_screenshot(args: argparse.Namespace) -> None:
    require_device()
    SHOT_DIR.mkdir(parents=True, exist_ok=True)
    name = args.name or "shot"
    if not name.endswith(".png"):
        name += ".png"
    out_path = SHOT_DIR / name
    proc = subprocess.run([ADB, "-s", SERIAL, "exec-out", "screencap", "-p"], capture_output=True, timeout=60)
    if proc.returncode != 0 or not proc.stdout.startswith(b"\x89PNG"):
        sys.exit(f"screencap failed: {proc.stderr.decode(errors='replace')[:300]}")
    out_path.write_bytes(proc.stdout)
    latest = SHOT_DIR / "latest.png"
    try:
        shutil.copyfile(out_path, latest)
    except Exception:
        pass
    print(out_path)


# --------------------------------------------------------------------------- media / logs


def cmd_media(_args: argparse.Namespace) -> None:
    require_device()
    try:
        from PIL import Image, ImageDraw
    except Exception:
        sys.exit("Pillow (python3 -m pip install pillow) is needed to generate sample media")
    tmp = Path(tempfile.mkdtemp(prefix="idm-media-"))
    # A colourful test picture with recognisable shapes.
    img = Image.new("RGB", (480, 320), (20, 40, 80))
    d = ImageDraw.Draw(img)
    for y in range(320):
        d.line([(0, y), (480, y)], fill=(20 + y // 4, 40 + y // 3, 120 - y // 4))
    d.ellipse([300, 40, 430, 170], fill=(255, 210, 40))
    d.polygon([(40, 270), (150, 110), (260, 270)], fill=(60, 190, 110))
    d.text((12, 12), "iDotMatrix demo picture", fill=(255, 255, 255))
    photo = tmp / "sample-photo.png"
    img.save(photo)
    # A small 6-frame animated GIF.
    frames = []
    for i in range(6):
        f = Image.new("RGB", (64, 64), (12, 18, 30))
        fd = ImageDraw.Draw(f)
        x = 6 + i * 8
        fd.rectangle([x, 22, x + 20, 42], fill=(255, 80 + i * 25, 40))
        fd.rectangle([0, 0, 63, 3], fill=(240, 248, 255))
        frames.append(f)
    gif = tmp / "sample-anim.gif"
    frames[0].save(gif, save_all=True, append_images=frames[1:], duration=120, loop=0)
    adb("shell", "mkdir", "-p", "/sdcard/Pictures", "/sdcard/Download")
    adb("push", str(photo), "/sdcard/Pictures/sample-photo.png")
    adb("push", str(gif), "/sdcard/Pictures/sample-anim.gif")
    adb("push", str(photo), "/sdcard/Download/sample-photo.png")
    adb("push", str(gif), "/sdcard/Download/sample-anim.gif")
    for path in (
        "/sdcard/Pictures/sample-photo.png",
        "/sdcard/Pictures/sample-anim.gif",
        "/sdcard/Download/sample-photo.png",
        "/sdcard/Download/sample-anim.gif",
    ):
        adb("shell", "am", "broadcast", "-a", "android.intent.action.MEDIA_SCANNER_SCAN_FILE", "-d", f"file://{path}", check=False)
    print("Pushed sample-photo.png and sample-anim.gif to /sdcard/Pictures and /sdcard/Download")
    print("On device paths: /sdcard/Pictures/sample-photo.png, /sdcard/Pictures/sample-anim.gif")


def cmd_logcat(args: argparse.Namespace) -> None:
    require_device()
    out = adb("logcat", "-d", "-t", str(args.lines), check=False, timeout=30).stdout
    # Show crash/error lines plus anything from the app; keep it readable.
    lines = out.splitlines()
    keep = [
        l for l in lines
        if "AndroidRuntime" in l or "FATAL EXCEPTION" in l or PKG in l or "ActivityTaskManager" in l or "E/" in l
    ]
    print("\n".join(keep[-args.lines :] if keep else lines))


# --------------------------------------------------------------------------- CLI


def main() -> None:
    parser = argparse.ArgumentParser(description="Live-test helper for iDotMatrix Studio (headless emulator + adb)")
    sub = parser.add_subparsers(dest="cmd", required=True)

    sub.add_parser("setup", help="install emulator/system image and create the AVD").set_defaults(fn=cmd_setup)
    sub.add_parser("start", help="boot the headless emulator").set_defaults(fn=cmd_start)
    sub.add_parser("stop", help="stop the emulator").set_defaults(fn=cmd_stop)

    p = sub.add_parser("build", help="run gradle assembleDebug")
    p.add_argument("--daemon", action="store_true", help="keep the Gradle daemon (faster rebuilds, more RAM)")
    p.set_defaults(fn=cmd_build)

    sub.add_parser("install", help="install the debug APK").set_defaults(fn=cmd_install)

    p = sub.add_parser("launch", help="launch the app (demo display by default)")
    p.add_argument("--fresh", action="store_true", help="clear app data first")
    p.add_argument("--real", action="store_true", help="start in real BLE mode instead of demo mode")
    p.set_defaults(fn=cmd_launch)

    sub.add_parser("ui", help="dump the visible UI hierarchy").set_defaults(fn=cmd_ui)

    p = sub.add_parser("tap", help="tap the first UI node matching text or content-desc")
    p.add_argument("query")
    p.add_argument("--index", type=int, default=0, help="which match to tap when several match")
    p.add_argument("--exact", action="store_true", help="only exact matches")
    p.add_argument("--verbose", action="store_true", help="list matches when several are found")
    p.set_defaults(fn=cmd_tap)

    p = sub.add_parser("tap-xy", help="tap screen coordinates")
    p.add_argument("x", type=int)
    p.add_argument("y", type=int)
    p.set_defaults(fn=cmd_tap_xy)

    p = sub.add_parser("type", help="type text into the focused field")
    p.add_argument("text")
    p.set_defaults(fn=cmd_type)

    p = sub.add_parser("key", help="press a key (back, home, enter, tab, delete, menu, escape)")
    p.add_argument("key")
    p.set_defaults(fn=cmd_key)

    p = sub.add_parser("swipe", help="swipe between two points")
    p.add_argument("x1", type=int)
    p.add_argument("y1", type=int)
    p.add_argument("x2", type=int)
    p.add_argument("y2", type=int)
    p.add_argument("duration_ms", type=int, nargs="?", default=300)
    p.set_defaults(fn=cmd_swipe)

    p = sub.add_parser("wait-text", help="wait until text/content-desc appears")
    p.add_argument("query")
    p.add_argument("--timeout", type=float, default=15.0)
    p.set_defaults(fn=cmd_wait_text)

    p = sub.add_parser("screenshot", help="save a screenshot and print its path")
    p.add_argument("name", nargs="?", default="shot")
    p.set_defaults(fn=cmd_screenshot)

    sub.add_parser("media", help="generate and push sample picture/GIF to the emulator").set_defaults(fn=cmd_media)

    p = sub.add_parser("logcat", help="show recent crash/app log lines")
    p.add_argument("lines", type=int, nargs="?", default=120)
    p.set_defaults(fn=cmd_logcat)

    args = parser.parse_args()
    args.fn(args)


if __name__ == "__main__":
    main()
