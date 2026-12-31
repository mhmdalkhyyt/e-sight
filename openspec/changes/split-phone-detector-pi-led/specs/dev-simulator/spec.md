# Spec Delta

## ADDED Requirements

### Requirement: Send mode
With `--send host[:port]` (or `ESIGHT_SEND`) the simulator SHALL send, for every video frame it plays, one detection-link message over UDP holding that frame's accepted detections as bearings across `calibration.fov_degrees`, with `link.ttl_ms` as time-to-live, and SHALL send nothing while paused.

#### Scenario: Desk test with the real strip
- **WHEN** the simulator plays a clip with `--send` set to the Pi's address and the Pi runs the LED node
- **THEN** the strip lights the LEDs for the people in the clip, matching the HUD within one LED

#### Scenario: Simulator paused or closed
- **WHEN** playback pauses or the simulator exits
- **THEN** no more messages are sent and the LED node goes dark within `link.timeout`

## MODIFIED Requirements

### Requirement: Shared logic with the Pi
The simulator SHALL use the Pi's `config.yaml` (LED, colours, link, calibration) and `LEDDisplay`, plus its own detector, box-to-LED rules and old 320 px Pi model in `code/dev/` with camera, detection and safety defaults from `SIM_DEFAULTS` in `code/dev/settings.py`. Frames come from a video file or webcam and the strip is drawn on screen. LED timing SHALL follow video time.

#### Scenario: Default run
- **WHEN** the simulator starts with only a video path
- **THEN** it uses the 320 px NCNN model and filters of the old all-on-Pi program and the Pi's LED settings
