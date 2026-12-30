#!/usr/bin/env python3
"""Run the real Wear services and a Watch Face Format APK with the standalone plugin adapter.
After building ART and testapks/wearapp, run python3 scripts/art-renderer-check.py.
"""
import os
from pathlib import Path
import re
import socket
import subprocess
import sys
import tempfile
import time

from art_plugin_check import build_plugin
from png_pixels import read_png


def check(tmp, launcher=False):
    wear = Path("testapks/wearapp")
    face = (wear / "formatface/build/outputs/apk/debug/formatface-debug.apk").resolve()
    app = wear / "build/outputs/apk/debug/wearapp-debug.apk"
    assert app.exists() and face.exists(), "build :assembleDebug and :formatface:assembleDebug in testapks/wearapp"
    flags = ["--launcher"] if launcher else []
    for name in ("Renderers", "FormatRenderer"):
        jar = build_plugin(tmp, Path("scripts/renderer-plugin") / (name + ".java"), "check." + name)
        flags.extend(["--plugin", jar])
    log = tmp / "renderer.log"
    with log.open("wb") as output:
        proc = subprocess.Popen(["./apksim", "--no-defaults", "--engine", "art", "--headless", "--no-network",
                                 "--device", "watch", "--no-activity", "--permissions", "grant", "--control", "auto",
                                 "--timeout", "120", *flags, "--watchface-apk", face, app],
                                env=dict(os.environ, APKSIM_NO_PIN="1"), stdout=output, stderr=subprocess.STDOUT)
    port = None
    try:
        until = time.monotonic() + 60
        while time.monotonic() < until and proc.poll() is None:
            match = re.search(r"control port (\d+)", log.read_text())
            if match:
                port = int(match[1])
                break
            time.sleep(.1)
        assert port, log.read_text()[-1500:]
        with socket.create_connection(("127.0.0.1", port), timeout=45) as sock, sock.makefile("rb") as stream:
            def expect(command, expected="ok"):
                sock.sendall((command + "\n").encode())
                reply = stream.readline().decode().strip()
                assert expected in reply, (command, reply, log.read_text()[-1500:])
                print("PASS", command.split()[0], reply, flush=True)

            def picture():
                shot = tmp / "frame.png"
                expect("shot " + str(shot))
                return read_png(shot)[2]

            if launcher:
                expect("tile show ClockTile")
                expect("settle", "settled")
                expect("nodes", "Drawn by a plugin")
                expect("tile refresh")
                expect("tile", "container=-1 ear")
                expect("tile show CounterWidgetService small")
                expect("settle", "settled")
                expect("tile", "container=2 ea")
                expect("tile remove")
                expect("launcher", "face")
                return

            expect("tile list", "ClockTile")
            expect("tile show ClockTile")
            expect("settle", "settled")
            expect("tile", ".ClockTile shown id=1 container=-1 ea")
            expect("nodes", "Drawn by a plugin")
            pixel = picture()
            assert any(pixel(x, y)[:3] == (255, 255, 255) for x in range(80, 375) for y in range(200, 255))
            expect("tile refresh")
            expect("tile", "ear")
            expect("tile show ClockTile")
            expect("settle", "settled")
            expect("tile", "id=1 container=-1 eb")
            expect("tile remove")
            expect("tile", "no tile")
            expect("tile show CounterWidgetService small")
            expect("settle", "settled")
            expect("tile", ".CounterWidgetService shown id=2 container=2 ea")
            expect("tile refresh")
            expect("settle", "settled")
            expect("tile", "container=2 ear")
            until = time.monotonic() + 10
            while time.monotonic() < until and not re.search(r"container=2 ear(pu|up)", log.read_text()):
                time.sleep(.1)
            expect("tile remove")
            expect("tile show BrokenTile")
            expect("tile", "AssertionError: no such luck")
            expect("watchface show undeclared.apk", "error:")
            expect("watchface show " + str(face))
            expect("watchface status", "shown")
            expect("watchface", "shown")
            assert picture()(40, 40)[:3] == (0, 0, 64)
            expect("tap 40 40")
            assert picture()(40, 40)[:3] == (0, 128, 0)
            expect("ambient on")
            assert picture()(40, 40)[:3] == (0, 0, 0)
            expect("watchface hide")
    finally:
        if port and proc.poll() is None:
            subprocess.run([sys.executable, "scripts/drive.py", str(port), "quit"], check=True)
        proc.wait(timeout=125)
    text = log.read_text()
    assert "renderer: id=1 container=-1 earlc" in text and "renderer: id=1 container=-1 eblx" in text
    assert re.search(r"container=2 ear(pu|up)", text), text[-1500:]
    assert proc.returncode == 0
    print("PASS tile cleanup and widget update channels")


if __name__ == "__main__":
    with tempfile.TemporaryDirectory(dir="/tmp") as folder:
        check(Path(folder), launcher=True)
    with tempfile.TemporaryDirectory(dir="/tmp") as folder:
        check(Path(folder))
