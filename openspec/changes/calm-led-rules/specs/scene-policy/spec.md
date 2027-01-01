# Spec Delta

## Purpose

Decides which tracked people the LED strip shows and how strongly, so the strip warns early about people who may get in the car's way without lighting up for everyone in view, and explains every decision in the logs.

## ADDED Requirements

### Requirement: Stable track ids
The detector SHALL give each person a track id that stays the same while the person is tracked, across frames and across short detection gaps of up to `track.coast_ms` (default 500 ms).

#### Scenario: Detector misses one frame
- **WHEN** a confirmed person is detected in frames 1 to 10 except frame 6
- **THEN** the person has the same track id in frames 1 to 10 and is shown in frame 6 as well

#### Scenario: Person gone for good
- **WHEN** a tracked person is not detected for longer than `track.coast_ms`
- **THEN** the track ends and the person is no longer shown

### Requirement: Distance estimate
For each tracked person the detector SHALL estimate a distance in metres from the box height (assuming `distance.person_height_m`, default 1.7) and, when the feet are visible, from where the box bottom meets the road (using `camera.height_m`, `camera.pitch_deg` and the field of view), and SHALL use the nearer of the two.

#### Scenario: Child with visible feet
- **WHEN** a 1.1 m tall child stands 15 m ahead with feet visible and camera settings correct
- **THEN** the distance used is within 25% of 15 m, not the about 23 m the height cue alone gives

#### Scenario: Feet not visible
- **WHEN** the box bottom touches the bottom edge of the picture
- **THEN** the person is treated as nearer than `urgency.near_m` (default 8 m)

#### Scenario: Feet above the horizon
- **WHEN** the box bottom is at or above the horizon implied by the camera pitch
- **THEN** the feet cue is not used and only the height cue counts

### Requirement: Driving corridor
The detector SHALL estimate each person's sideways offset in metres from the bearing and distance, and SHALL treat the person as in the corridor when the offset is within `corridor.half_width_m` (default 2.0) now or is predicted to be within it inside `urgency.horizon_s` (default 3 s) from the person's sideways motion.

#### Scenario: Walking toward the road
- **WHEN** a person 3.5 m to the side walks toward the car's path at 1.5 m/s
- **THEN** the person is in the corridor before they reach it

#### Scenario: Walking along the pavement
- **WHEN** a person 4 m to the side walks parallel to the road
- **THEN** the person is not in the corridor

### Requirement: Warning distance from speed
The detector SHALL compute a warning distance from the car's speed as speed times `urgency.reaction_s` (default 1.0 s) plus speed squared over twice `urgency.decel_mps2` (default 6) plus `urgency.margin_m` (default 5 m), using `speed.default_kmh` (default 50) when no speed is known.

#### Scenario: City speed
- **WHEN** the car drives at 50 km/h
- **THEN** the warning distance is about 35 m

#### Scenario: No GPS
- **WHEN** no speed is available, as in the PC runner
- **THEN** the warning distance for 50 km/h is used and the trace records that the speed was assumed

### Requirement: Urgency levels
Each confirmed person SHALL get one of three levels: warn (bright) when in the corridor and either nearer than the warning distance or with a time to contact below `urgency.ttc_s` (default 3 s), or nearer than `urgency.near_m` in the corridor; seen (dim) when within `seen.factor` (default 2) times the warning distance or approaching the corridor; hidden otherwise.

#### Scenario: Person stepping out ahead
- **WHEN** a person is 25 m ahead in the corridor and the car drives at 50 km/h
- **THEN** the person is shown at warn level

#### Scenario: Far bystander
- **WHEN** a person stands 90 m ahead on the pavement, not moving toward the road
- **THEN** the person is hidden with reason `far`

### Requirement: Level hysteresis
A person's level SHALL rise as soon as the rules call for it and SHALL fall only after the rules have called for the lower level continuously for `level.down_ms` (default 700 ms); a warn level SHALL be kept at least `level.warn_hold_ms` (default 1000 ms).

#### Scenario: Estimate wobbles around the threshold
- **WHEN** a person's distance alternates frame by frame between 34 m and 36 m at a warning distance of 35 m
- **THEN** the person stays at warn level and the LED does not change

### Requirement: At most three shown
The detector SHALL show at most `show.max_targets` (default 3) targets, ranked by level, then time to contact, then distance; people whose bearings are within `show.merge_deg` (default 4 degrees) SHALL be merged into one target spanning them with the highest level among them. A warn target SHALL NOT be dropped while a seen target is shown.

#### Scenario: Crowd at a crossing
- **WHEN** eight people stand close together at a crossing ahead
- **THEN** the strip shows one wide mark for the group, not eight marks

#### Scenario: Too many relevant people
- **WHEN** five separate people qualify for display, one of them at warn level
- **THEN** three targets are shown, the warn person among them, and the other two are logged with reason `rank`

### Requirement: Fail toward warning
When an estimate cannot be made (unknown distance, track too young for a speed, settings missing), the detector SHALL choose the higher level, never hide the person for that reason, and SHALL log which estimate was missing.

#### Scenario: New track
- **WHEN** a person has just been confirmed and no time to contact is known yet
- **THEN** the level is decided from distance and corridor alone, and a person near and in the corridor is shown at warn level

### Requirement: Every decision logged
For every processed frame the detector SHALL write, for each track, its id, state, both distance cues, the distance used, time to contact, sideways offset, corridor, level and the reason it was shown, dimmed or hidden; SHALL write an event line whenever a track's level or shown state changes; and SHALL write a per-clip summary of LED switches per minute, lit targets, and hidden-with-reason counts.

#### Scenario: Why was nobody shown?
- **WHEN** a person was detected but not shown in a frame
- **THEN** the trace line for that frame names the person's track and a hide reason such as `far`, `leaving`, `tentative`, `rank` or `merged`

#### Scenario: Same decisions on the PC
- **WHEN** a phone trace is replayed in the PC runner with the same settings
- **THEN** the PC runner produces the same levels and reasons for every frame
