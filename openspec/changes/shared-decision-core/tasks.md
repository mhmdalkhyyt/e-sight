# Tasks

## 1. Core
- [x] 1.1 `kotlin/` build with `core` and `sim`, Gradle wrapper, Java 17 bytecode
- [x] 1.2 Settings file `esight.properties` with the phone v0.5 defaults (640, conf 0.30, iou 0.45, 50 people, 70 deg, 60 LEDs, ttl 300, log floor 0.10)
- [x] 1.3 Letterbox geometry, YOLO decode + NMS, Brain (fates, targets, LED estimate), ScenePolicy hook, Protocol, Trace
- [x] 1.4 Unit tests incl. the shared detection-link vectors

## 2. Phone app
- [x] 2.1 Use core for letterbox, decode, decisions, BLE targets, LED estimate, wire format, defaults
- [x] 2.2 Trace writer calls `Trace.decisionFields` (merge with the app's v0.7 trace), versionCode 9
- [x] 2.3 CI builds the APK with the included core

## 3. PC runner
- [x] 3.1 Files, several files or folders; per-clip and total numbers; CSV; trace; `--send` to led_node; `--replay` traces
- [x] 3.2 Windows launcher `code\dev\clips.cmd` (Java + models + build), Linux/macOS `clips.sh`
- [x] 3.3 CI exports ONNX and attaches it to `phone-probe-latest`
- [x] 3.4 video_0001: woman found before (Python sim, Pi 320: 0/301 in frames 75-375) and after (runner, 640: 288/301 = 95.7%, median conf 0.797); ONNX vs LiteRT outputs agree (17/17 sampled frames: max |dconf| 0.00000, min IoU 1.0000, 17/17 LEDs)
- [x] 3.5 MK runs it on the Windows PC

## 4. Afterwards
- [x] 4.1 Retire the Python simulator once 3.5 is confirmed
