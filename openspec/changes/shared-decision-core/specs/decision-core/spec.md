# Spec Delta

## ADDED Requirements

### Requirement: One decision code for phone and PC
Every decision between the model output and what is sent to the LED node (decoding, NMS, thresholds, which people to show, bearings, the LED estimate, the wire encoding) SHALL be implemented once, in `kotlin/core`, and used unchanged by the phone app and the PC runner.

#### Scenario: Same boxes, same decisions
- **WHEN** the phone app and the PC runner get the same model output for a frame
- **THEN** they produce the same shown people, bearings, LED estimates and detection-link bytes

### Requirement: One settings file
Defaults for model size, thresholds, camera field of view, LED count, time-to-live and logging SHALL come from one file packaged with the core (`esight.properties`). The PC runner SHALL allow overriding single keys for a run and SHALL refuse unknown keys.

#### Scenario: Changing a threshold
- **WHEN** `detect.conf` is changed in `esight.properties`
- **THEN** the next phone build and the next PC run both use the new value

### Requirement: Decisions are explainable
For each frame the core SHALL keep every person box that survives NMS down to `log.floor` with its fate: `shown`, `low` (below `detect.conf`), `max_det`, or `policy:<reason>` when the scene policy hides it.

#### Scenario: A missed pedestrian
- **WHEN** a person is visible but no LED lights
- **THEN** the trace shows whether the model scored them below `log.floor`, below `detect.conf`, or a policy hid them and why

### Requirement: Policy hook for LED rules
Rules that decide which detected people the LEDs show (tracking, distance, urgency, limits) SHALL be implemented as the core's scene policy, so they run on the phone and the PC alike. The default policy shows every detected person.

#### Scenario: Default behaviour
- **WHEN** no other policy is configured
- **THEN** every person scoring at least `detect.conf` (up to `detect.max_det`) is shown
