#!/usr/bin/env python3
"""Export YOLO11n to LiteRT (.tflite) at 640 and 320 px into app/src/main/assets/, and the
same weights to ONNX for the PC runner (kotlin/sim) into build/onnx/.

The models are not committed (large binaries); CI runs this before building the APK and
attaches all four files to the phone-probe-latest release, where the PC launcher fetches them.
Locally: python -m venv .venv-export && .venv-export/bin/pip install -r tools/requirements-export.txt
         .venv-export/bin/python tools/export_models.py
"""
import os
import shutil
import sys

from ultralytics import YOLO

HERE = os.path.dirname(os.path.abspath(__file__))
ASSETS = os.path.join(HERE, "..", "app", "src", "main", "assets")
ONNX = os.path.join(HERE, "..", "build", "onnx")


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
    # Same yolo11n.pt and Ultralytics version as the phone's models: only the file format differs.
    os.makedirs(ONNX, exist_ok=True)
    for size in (640, 320):
        out = YOLO("yolo11n.pt").export(format="onnx", imgsz=size, opset=17, simplify=False, dynamic=False)
        dst = os.path.join(ONNX, f"yolo11n_{size}.onnx")
        shutil.copy(out, dst)
        print(f"wrote {dst} ({os.path.getsize(dst)} bytes)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
