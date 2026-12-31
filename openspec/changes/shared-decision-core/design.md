# Design: shared decision core

## Decisions

1. **Kotlin/JVM library, not a second language.** The phone app is Kotlin, so the core is Kotlin with no dependencies; the PC runs it on a normal JVM. The Pi stays Python and only receives bearings (detection-link), so nothing decision-related has to exist in Python.
2. **Separate Gradle build (`kotlin/`), included by the phone build.** Keeping it out of the Android build means the PC runner builds without the Android SDK; the phone uses `includeBuild("../../kotlin")` and depends on `se.esight:core`.
3. **Same pixels in, same boxes out.** The letterbox geometry (nearest neighbour, grey 114 padding) lives in core; the phone fills it from YUV frames, the PC from decoded RGB. The decoder accepts both 0..1 (LiteRT) and pixel (ONNX) box coordinates. Remaining differences: video decoders' colour conversion and the NPU's FP16 maths.
4. **Same weights, two file formats.** No supported LiteRT runtime exists for desktop Java on Windows, so the PC runs an ONNX export made in the same CI step from the same `yolo11n.pt` and Ultralytics version.
5. **Explainable decisions.** Brain keeps every box after NMS down to `log.floor` (0.10) with a fate. NMS over all boxes and then thresholding gives the same shown boxes as thresholding first (a lower-score box never suppresses a higher one), so a trace replays exactly for any `detect.conf` at or above its floor.
6. **Policy hook.** `ScenePolicy` gets the targets and frame time and returns hide reasons per target; the calm-rules work (thread "Calm the LED strip") reshapes it, adds a tracker before it and additive trace fields.
7. **One settings file.** `esight.properties` is packaged in the core jar, so the phone and the runner start from the same values; the runner can override keys per run (`--set`, `--settings`), unknown keys are refused.

## Open points

- Pi calibration default is `calibration.fov_degrees: 60` while the phone assumes a 70 degree camera, so people in the outer edges of the picture get no LED on the Pi until the car calibration step (plan step 5).
