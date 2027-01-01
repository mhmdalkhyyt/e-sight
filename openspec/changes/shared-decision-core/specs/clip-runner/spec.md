# Spec Delta

## ADDED Requirements

### Requirement: Many clips, numbers out
The PC runner SHALL take one or more video files and folders (all videos in a folder, in natural name order), run each frame through the same model weights as the phone app and the core, and print per clip and in total: frames, share of frames with someone shown, share with only near misses, LED changes (count and per minute) and inference time. It SHALL write the same numbers as CSV and a trace.

#### Scenario: The JAAD folder
- **WHEN** MK runs `.\dev\clips.cmd dev\videos\JAAD_clips`
- **THEN** every clip gets a result line and a total line is printed at the end

### Requirement: Says which setup runs
At start the runner SHALL print the setup (model size, thresholds, filters, field of view, LED count) and every setting.

#### Scenario: Start-up
- **WHEN** the runner starts
- **THEN** the first lines say it runs the phone setup with the model size and thresholds in use

### Requirement: One command on Windows
On Windows the runner SHALL start with one command from `code\` without Android Studio; the launcher SHALL fetch Java and the models when missing and build incrementally.

#### Scenario: Fresh PC
- **WHEN** MK runs the launcher on a PC without Java
- **THEN** it downloads a Java runtime and the models, builds, and runs the clips

### Requirement: Optional LED node
With `--send host[:port]` the runner SHALL send each frame's shown people as detection-link messages over UDP, so the Pi's `led_node.py` (real or with a simulated strip) can be tested with clips.

#### Scenario: Desk test
- **WHEN** MK runs the launcher with `--with-pi`
- **THEN** `led_node.py --test` starts in its own window and lights its simulated strip for the people in the clip
