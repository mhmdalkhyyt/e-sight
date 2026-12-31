# person-detection Specification

## Purpose
Find pedestrians in each camera frame and turn every accepted detection into a horizontal position for the LED HUD. Describes the behavior of `code/detection.py` on master (gen2).

## Requirements

### Requirement: Frame source
The system SHALL read frames with OpenCV from the source in `camera.source`, which is a camera index or a video file path, and SHALL request the configured width, height and fps from that source.

#### Scenario: Video file given on the command line
- **WHEN** the program starts with `--video <path>`
- **THEN** frames are read from that file instead of the configured camera

#### Scenario: Source cannot be opened
- **WHEN** the configured source fails to open
- **THEN** the program prints an error and exits with a non-zero status

#### Scenario: Source runs out of frames
- **WHEN** a frame read fails
- **THEN** the detection loop ends and the program runs its shutdown steps

### Requirement: Person detection model
The system SHALL run the YOLO model at `detection.model_path` through Ultralytics on every processed frame and SHALL keep only boxes whose class id is listed in `detection.target_classes` (COCO class 0, person, by default).

#### Scenario: Model fails to load
- **WHEN** the model file is missing or invalid
- **THEN** the program prints an error and exits with a non-zero status

### Requirement: Detection filtering
The system SHALL drop a detection when its box area is below `safety.min_detection_area`, when any edge of the box lies within `safety.edge_margin` (a fraction of frame width or height) of the frame border, or when its confidence is below `detection.confidence_threshold`.

#### Scenario: Low-confidence person
- **WHEN** a person box has confidence 0.4 and the threshold is 0.5
- **THEN** no LED is queued for it

#### Scenario: Person touching the frame edge
- **WHEN** a person box starts within 10% of the left edge and `edge_margin` is 0.1
- **THEN** no LED is queued for it

### Requirement: Position mapping
For each accepted detection the system SHALL compute the LED index as `int(center_x / frame_width * (led.count - 1))`, where `center_x` is the horizontal centre of the box, and SHALL queue that index for the LED HUD.

#### Scenario: Person in the middle of the frame
- **WHEN** a person box is centred at x=320 in a 640 px wide frame with 60 LEDs
- **THEN** LED index 29 is queued

### Requirement: Frame skipping
When `performance.frame_skip` is N greater than 0, the system SHALL run detection on one frame and skip the next N frames.

#### Scenario: Skip one frame
- **WHEN** `frame_skip` is 1
- **THEN** detection runs on every second frame

### Requirement: Performance and debug output
The system SHALL print a frames-per-second and detection count status line when `performance.show_fps` is true, and SHALL save an annotated JPEG per processed frame into `performance.output_dir` only when `performance.save_frames` is true.

#### Scenario: Frame saving off by default
- **WHEN** the default config is used
- **THEN** no frames are written to disk
