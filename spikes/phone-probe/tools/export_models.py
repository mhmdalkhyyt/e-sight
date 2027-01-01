#!/usr/bin/env python3
"""Export YOLO11n to LiteRT (.tflite) at 640 and 320 px into app/src/main/assets/.

The models are not committed (large binaries); CI runs this before building the APK.
Locally: python -m venv .venv-export && .venv-export/bin/pip install -r tools/requirements-export.txt
         .venv-export/bin/python tools/export_models.py
"""
import os
import shutil
import sys

from ultralytics import YOLO

HERE = os.path.dirname(os.path.abspath(__file__))
ASSETS = os.path.join(HERE, "..", "app", "src", "main", "assets")


def main() -> int:
    os.makedirs(ASSETS, exist_ok=True)
    work = os.path.join(HERE, "..", "build", "export")
    os.makedirs(work, exist_ok=True)
    os.chdir(work)
    for size in (640, 320):
        out = YOLO("yolo11n.pt").export(format="litert", imgsz=size)
        dst = os.path.join(ASSETS, f"yolo11n_{size}_float32.tflite")
        shutil.copy(out, dst)
        print(f"wrote {dst} ({os.path.getsize(dst)} bytes)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
