#!/usr/bin/env python3
"""Writes the bytes the Python library sends, for ProtocolTest to compare the app with.

Run it from the repository root after a change to the protocol of the library:

    uv run --no-project --python 3.13 --with-editable . python android/tools/protocol_vectors.py
"""

import asyncio
import io
from datetime import datetime
from pathlib import Path
from unittest.mock import AsyncMock

from PIL import Image

from idotmatrix.modules.alarm import AlarmModule
from idotmatrix.modules.chronograph import ChronographModule
from idotmatrix.modules.clock import ClockModule
from idotmatrix.modules.common import CommonModule
from idotmatrix.modules.countdown import CountdownModule
from idotmatrix.modules.eco import EcoModule
from idotmatrix.modules.effect import EffectModule
from idotmatrix.modules.fullscreen_color import FullscreenColorModule
from idotmatrix.modules.gif import GifModule
from idotmatrix.modules.graffiti import GraffitiModule
from idotmatrix.modules.image import ImageModule
from idotmatrix.modules.materials import MaterialsModule
from idotmatrix.modules.music_sync import MusicSyncModule
from idotmatrix.modules.scoreboard import ScoreboardModule
from idotmatrix.modules.text import TextModule
from idotmatrix.screensize import ScreenSize

OUT = Path(__file__).resolve().parents[1] / "app/src/test/resources/protocol_vectors.txt"
SIZE = ScreenSize.SIZE_32x32


async def recorded(make, call) -> list[bytes]:
    """The commands or upload chunks sent by `call` on the module created by `make`."""
    connection = AsyncMock()
    await call(make(connection))
    sent = []
    for name, args, kwargs in connection.mock_calls:
        if name == "send_bytes":
            sent.append(bytes(kwargs.get("data", args[0] if args else b"")))
        elif name == "send_packets":
            packets = kwargs.get("packets", args[0] if args else [])
            sent.extend(b"".join(bytes(part) for part in packet) for packet in packets)
    return sent


def animation() -> bytes:
    """A 32x32 GIF of more than one chunk."""
    frames = [
        Image.effect_noise((32, 32), 90 + i).convert("RGB").quantize(256) for i in range(8)
    ]
    out = io.BytesIO()
    frames[0].save(out, "GIF", save_all=True, append_images=frames[1:], duration=100, loop=0)
    return out.getvalue()


async def main():
    gif = bytes((i * 7 + i // 256) % 256 for i in range(9000))  # content does not matter to the packets
    pixels = bytes((i * 13) % 256 for i in range(32 * 32 * 3))
    cases = {
        "brightness": (CommonModule, lambda m: m.set_brightness(55)),
        "screen_on": (CommonModule, lambda m: m.turn_on()),
        "screen_off": (CommonModule, lambda m: m.turn_off()),
        "flip": (CommonModule, lambda m: m.set_screen_flipped(True)),
        "freeze": (CommonModule, lambda m: m.freeze_screen()),
        "reset": (CommonModule, lambda m: m.reset()),
        "set_time": (CommonModule, lambda m: m.set_time(datetime(2026, 12, 27, 13, 14, 15))),
        "color": (FullscreenColorModule, lambda m: m.show_color((1, 2, 250))),
        "clock": (ClockModule, lambda m: m.show(3, True, False, (9, 8, 7))),
        "countdown": (CountdownModule, lambda m: m.start(5, 30)),
        "chronograph": (ChronographModule, lambda m: m.start_from_zero()),
        "scoreboard": (lambda c: ScoreboardModule(c, SIZE), lambda m: m.show(12, 999)),
        "eco_on": (EcoModule, lambda m: m.set_mode(True, 22, 5, 6, 10, 20)),
        "eco_off": (EcoModule, lambda m: m.set_mode(False, 22, 0, 6, 0, 10)),
        "effect": (EffectModule, lambda m: m.show(2, [(255, 0, 0), (0, 255, 0), (0, 0, 255)])),
        "microphone": (MusicSyncModule, lambda m: m.set_mic_type(2, 70)),
        "delete_slots": (lambda c: MaterialsModule(c, ImageModule(c, SIZE), GifModule(c, SIZE)), lambda m: m.clear([0, 5, 11])),
        "graffiti": (lambda c: GraffitiModule(c, SIZE), lambda m: m.set_pixels((4, 5, 6), [(0, 0), (31, 2)])),
        "image": (lambda c: ImageModule(c, SIZE), lambda m: m.show_image_data(pixels)),
        "image_slot": (lambda c: ImageModule(c, SIZE), lambda m: m.show_image_data(pixels, slot=4)),
        "alarm_off": (lambda c: AlarmModule(c, GifModule(c, SIZE), CommonModule(c)), lambda m: m.disable_alarm(1, 7, 30, [0, 6], 300)),
    }
    lines = ["# Written by android/tools/protocol_vectors.py: name, then one hex string for each command or chunk"]
    for name, (make, call) in cases.items():
        sent = await recorded(make, call)
        assert sent, f"{name} sent nothing"
        lines.append(" ".join([name, *(data.hex() for data in sent)]))

    def add(name, packets):
        lines.append(" ".join([name, *(b"".join(map(bytes, packet)).hex() for packet in packets)]))

    module = GifModule(AsyncMock(), SIZE)
    add("gif", module.create_gif_data_packets(gif_data=gif, gif_type=13, time_sign=0, display_time=None))
    add("gif_slot", module.create_gif_data_packets(gif_data=gif, gif_type=3, time_sign=0, display_time=5))
    add("alarm", AlarmModule._create_alarm_packets(gif, 2, AlarmModule._flags(True, [0, 4]), 7, 30, 300, True))
    text = TextModule(AsyncMock(), SIZE)._build_string_packet(
        bytearray(range(40)), 2, 1, 95, 1, (10, 20, 30), 0, (0, 0, 0))
    lines.append(f"text {bytes(text).hex()}")
    OUT.write_text("\n".join(lines) + "\n")
    (OUT.parent / "pillow.gif").write_bytes(animation())
    print(f"{len(lines) - 1} vectors written to {OUT}")


asyncio.run(main())
