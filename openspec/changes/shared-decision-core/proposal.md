# Proposal: one shared decision core for the phone app and the PC

## Why

The phone app (Kotlin) and the PC simulator (Python) each had their own copy of the decision logic, and they drifted: on 2026-12-31 the PC still ran the Pi's 320 px model with conf 0.5 and the edge filter while the phone ran 640 px, conf 0.30 and no filters, so the PC missed the woman in JAAD video_0001 that the phone finds. The calm LED rules (tracking, distance, urgency) are about to be written; writing them twice would make this worse.

MK decided (2026-12-31): the **phone app is the visual simulator** (it plays clips and playlists, shows the target LEDs and logs), the PC gets a **windowless runner** that puts many clips through the same code and gives numbers, and **logging is designed into every feature** so every decision can be explained afterwards.

## What Changes

- New `kotlin/` Gradle build (plain JVM, no Android SDK): `core` holds every decision (YOLO output decode, NMS, thresholds, near misses, bearings, LED estimate, the policy hook for the calm rules, the detection-link encoder, the trace writer) and the one shared settings file `esight.properties`. The phone app pulls `core` in with `includeBuild`; nothing decision-related stays in the app.
- `sim`: a windowless PC runner. Input: one video, several, or folders (e.g. the 346 JAAD clips). Runs the same YOLO11n weights as the phone (ONNX copy exported in the same CI step as the phone's LiteRT file) through `core`, prints per-clip and total numbers, writes a CSV and a trace, and can send to the Pi's `led_node.py` over UDP. It also **replays phone traces** through `core` with changed settings.
- Trace ("esight-trace v1", JSON lines, agreed with the phone app thread): per frame every box after NMS down to `log.floor` with its fate (`shown`, `low`, `max_det`, `policy:<reason>`), the shown targets with bearing and LED estimate, and the run's app version, model and settings.
- Windows launcher `code\dev\clips.cmd`: gets Java and the models if missing, builds and runs. No Android Studio needed.
- CI: tests `core`, builds the runner, exports ONNX next to LiteRT and attaches both to the `phone-probe-latest` release.
- The Python simulator (`code/dev/dev.cmd`) stays until the runner is confirmed on MK's PC, as the way to compare with the old Pi 320 setup; then it goes.

## Capabilities

### New Capabilities
- `decision-core`: the shared decision code and settings, used unchanged by the phone app and the PC runner.
- `decision-trace`: the per-frame log that explains each decision, written by both and replayable.
- `clip-runner`: the windowless PC runner.

### Modified Capabilities
- None yet. `dev-simulator` (Python) is retired once the runner is confirmed; that removal will update its spec.

## Impact

- New code: `kotlin/` (core, sim, Gradle wrapper), `code/dev/clips.*`, `kotlin/tools/export_onnx.py`.
- Phone app (`spikes/phone-probe`): YoloDetector, ProbeService, MainUi and Protocol use `core`; ProtocolTest moves to `core` and reads `code/link/vectors.json` directly.
- PC needs Java 17+ (the launcher downloads one if missing). Runner dependencies: ONNX Runtime (CPU) and JavaCV/FFmpeg, about 180 MB on first build.
- Model scores differ slightly between LiteRT on the phone's NPU (FP16) and ONNX on a PC CPU (FP32); measured on video_0001, see tasks.md.
