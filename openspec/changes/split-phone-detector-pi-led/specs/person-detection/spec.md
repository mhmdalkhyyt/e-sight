# Spec Delta

## REMOVED Requirements

### Requirement: Frame source
**Reason**: The Pi no longer has a camera; the phone captures frames (see phone-detector). The Python dev simulator reads its own video file.
**Migration**: None on the Pi. The old camera reader (`camera.py`) is at commit `23a919c`.

### Requirement: Frame skipping
**Reason**: Only the removed all-on-Pi detection loop used `performance.frame_skip`.
**Migration**: The simulator's `--detect-fps` emulates a slow detector instead.

### Requirement: Performance and debug output
**Reason**: Only the removed all-on-Pi detection loop printed FPS and saved frames (`performance` section). The simulator prints its own summary and can write a video with `--output`.
**Migration**: Remove the `performance` section from `config.yaml` (it is ignored if left).

## MODIFIED Requirements

### Requirement: Person detection model
The Python dev simulator SHALL create its detector (`code/dev/detector.py`) from `detection.backend`, with defaults in `SIM_DEFAULTS` in `code/dev/settings.py`: `ncnn` (default) runs the NCNN model at `detection.model_path` (default `dev/yolo11n_320_ncnn_model`) without PyTorch, letterboxed to `detection.imgsz` using `detection.threads` CPU threads; `ultralytics` runs any model format Ultralytics can load. The Pi SHALL NOT run a detector.

#### Scenario: Model fails to load
- **WHEN** the model file is missing or invalid
- **THEN** the simulator prints an error and exits with a non-zero status

#### Scenario: Unknown backend
- **WHEN** `detection.backend` is neither `ncnn` nor `ultralytics`
- **THEN** the simulator prints an error and exits with a non-zero status

### Requirement: Detection filtering
The Python dev simulator (`code/dev/detection_rules.py`) SHALL drop a detection when its box area is below `safety.min_detection_area`, when any edge of the box lies within `safety.edge_margin` (a fraction of frame width or height) of the frame border, or when its confidence is below `detection.confidence_threshold`.

#### Scenario: Low-confidence person
- **WHEN** a person box has confidence 0.4 and the threshold is 0.5
- **THEN** no LED is lit for it

#### Scenario: Person touching the frame edge
- **WHEN** a person box starts within 10% of the left edge and `edge_margin` is 0.1
- **THEN** no LED is lit for it
