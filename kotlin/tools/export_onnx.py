#!/usr/bin/env python3
"""Export YOLO11n to ONNX at 640 and 320 px for the PC runner (kotlin/sim).

Fallback when the phone-probe-latest release can't be downloaded: CI exports the same files with
spikes/phone-probe/tools/export_models.py (same yolo11n.pt, Ultralytics 8.4). A different
Ultralytics version gives near-identical but not byte-identical models.

    python kotlin/tools/export_onnx.py [OUT_DIR]     (default: kotlin/models)
"""
import os
import shutil
import sys

from ultralytics import YOLO


def main() -> int:
    out_dir = os.path.abspath(sys.argv[1] if len(sys.argv) > 1 else os.path.join(os.path.dirname(__file__), "..", "models"))
    os.makedirs(out_dir, exist_ok=True)
    work = os.path.join(out_dir, "export-work")
    os.makedirs(work, exist_ok=True)
    os.chdir(work)
    for size in (640, 320):
        out = YOLO("yolo11n.pt").export(format="onnx", imgsz=size, opset=17, simplify=False, dynamic=False)
        dst = os.path.join(out_dir, f"yolo11n_{size}.onnx")
        shutil.copy(out, dst)
        print(f"wrote {dst} ({os.path.getsize(dst)} bytes)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
