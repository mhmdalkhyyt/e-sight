# Design

## Context

See proposal.md for why. Current state this design builds on:

- **Shared decision module** `kotlin/core` (branch `claude/project-thread-m9vq21`, used by the phone app and the windowless PC runner `kotlin/sim`). `Brain.decide` turns model output into boxes with a fate (`shown`, `low`, `max_det`, `policy:<reason>`), then targets nearest to straight ahead first. `Target.trackId` is just the index in the frame. `ScenePolicy.hide(targets, frameTimeMs)` is a placeholder that hides nothing. The module owner agreed (2026-12-31) that this change owns the tracker and reshapes `ScenePolicy`. Settings live in `esight.properties`; `Settings.overriding` refuses unknown keys.
- **Trace** "esight-trace v1" (JSONL): per frame `det`, `led`, `tg`. Readers look fields up by key, so new fields are additive.
- **Detection link v1**: `6 + 5*N` bytes, target = id, bearing, width, confidence. Pi: `code/link/protocol.py`, vectors in `code/link/vectors.json`, shared with `Protocol.kt`.
- **Pi rendering**: `LEDDisplay.show_scene(leds, ttl)` lights targets in `colors.target` with dimmed neighbours; global `led.brightness` is 5/255.
- **Test material**: 346 JAAD clips on MK's PC (`code\dev\videos\JAAD_clips`). JAAD 2.0 annotations (github.com/ykotseruba/JAAD, XML) give per-pedestrian `crossing` (1 = crosses in front of the car), `crossing_point`/`decision_point` frames, per-frame boxes and ids, and per-frame vehicle actions (`stopped`, `moving_slow`, `moving_fast`, ...), but no metric distances or speeds.

## Goals / Non-Goals

**Goals:**
- Fewer LED changes and fewer lit LEDs on busy clips, without warning later for people who cross in front.
- One implementation in `kotlin/core`, the same results on phone and PC (replayable traces).
- Every hidden or dimmed person explainable from the trace alone.

**Non-Goals:**
- Accurate metres. Distances are rough and only need to rank people and pick a level.
- A depth network, lane detection, or ego-motion from the camera picture.
- Night tuning. Rules are tuned on JAAD, which is mostly daylight.

## Decisions

### 1. Pipeline order inside `Brain.decide`

`NMS + thresholds -> Tracker -> per-track Estimates -> Policy (levels, hysteresis, rank, merge) -> Decision`

The tracker also sees `low` boxes (score between `log.floor` and `detect.conf`): they can keep an existing track alive but never start one. This is the ByteTrack idea at a fraction of the cost, and it uses boxes the brain already keeps for logging. A box only shows as a person when its track is confirmed (2 of the last 3 frames, the existing phone-detector rule).

*Alternative:* tracking on the phone outside core. Rejected: MK wants the logic written once, and the PC runner must see the same tracks.

### 2. Tracker: greedy IoU with constant-velocity prediction

Each track keeps a box, a velocity (EMA of centre and size change per second) and the last 10 observations. Each frame: predict boxes to the frame time, match by IoU (>= `track.iou`, default 0.3), greedy by score, high-score boxes first, then `low` boxes against unmatched tracks. Unmatched high-score boxes start tentative tracks. Tracks unmatched for more than `track.coast_ms` (500) end. Ids are 1..255 and wrap, skipping ids in use (the wire has one byte).

*Alternatives:* SORT with a Kalman filter (more code and tuning for little gain at 15-30 fps), DeepSORT/appearance (needs another network).

### 3. Distance: nearer of two cues

Picture coordinates 0..1, `fx = 0.5 / tan(hfov/2)`, `fy = fx * w/h` (same pixel aspect; `vfov` follows from `hfov` and the picture aspect).

- **Height cue:** `d_h = person_height_m * fy / box_h`.
- **Feet cue:** angle below the optical axis of the box bottom `a = atan((y2 - 0.5) / fy)`; with camera pitch `p` (positive = tilted down), `d_f = camera.height_m / tan(a + p)` when `a + p > 1 degree`, else not used. Not used either when the box bottom is within `distance.edge` (0.02) of the picture bottom; then the person counts as nearer than `urgency.near_m`.
- **Used:** `min(d_h, d_f)`, or `d_h` alone when there are no visible feet. Both are logged.

Why the minimum: children (about 1.1-1.3 m) make the height cue read 30-55 % too far, but their feet cue is right. A person standing on a kerb or partly hidden by a parked car makes the feet cue read too far (the bottom is cut), but then the height cue is usually nearer. Errors lean toward "nearer", which is the safe direction.

Starting camera values for the S23+ on the dashboard: `camera.height_m = 1.2`, `camera.pitch_deg = 0`, `camera.hfov_deg = 70` (already in core). JAAD runs use `--set` values for its cameras (assumed 1.3 m, 0 degrees, hfov 60) and are only used to compare before and after, not to check metres.

### 4. Time to contact from box growth

`ttc = box_h / (d box_h / dt)`, from a least-squares slope over the last `ttc.window_ms` (500 ms) of observations, only when the track has at least 4 observations and the box grows. This needs no calibration: it is the time until the car reaches the person's depth if both keep their speeds, and includes the car's own motion. Shrinking or steady boxes give "no contact" (logged as `null`).

### 5. Corridor and sideways motion

Sideways offset `x = d * tan(bearing)`. Sideways speed from the slope of `x` over the same window. In the corridor when `|x| <= corridor.half_width_m` (2.0: half a lane of 3.5 m plus margin), or when `x` moving toward 0 reaches the corridor within `min(ttc, urgency.horizon_s)`. Moving away from the corridor and outside it: reason `leaving`.

The corridor is straight ahead; on curves it is wrong. Accepted for now (GPS heading rate could bend it later), and the error is bounded by the `seen` level, which does not need the corridor for near people.

### 6. Levels

| Level | Rule (any of) |
|---|---|
| warn | in corridor and `d <= warn_distance(speed)`; in corridor and `ttc <= urgency.ttc_s`; in corridor and `d <= urgency.near_m`; feet cut at the bottom edge and bearing within the corridor angle |
| seen | `d <= seen.factor * warn_distance`; or approaching the corridor; or `d <= urgency.near_m` anywhere (people right beside the car) |
| hidden | otherwise, reason `far`, `leaving`, or `tentative` (not yet confirmed) |

`warn_distance(v) = v * reaction_s + v^2 / (2 * decel_mps2) + margin_m`: 35 m at 50 km/h, 19 m at 30 km/h, 60 m at 80 km/h. At standstill (speed known and under 5 km/h) it is `margin_m`, so people in front of a stopped car still warn when near.

Hysteresis per track: up at once; down after `level.down_ms` (700) of continuous lower level; warn held at least `level.warn_hold_ms` (1000). A coasting track keeps its level.

### 7. Rank, merge, limit

Merge first: targets whose bearing spans overlap or lie within `show.merge_deg` (4) become one target spanning them, with the highest level and the lowest track id (stable while the group lasts). Members get fate `policy:merged:<id>`. Then rank (level, ttc, distance) and keep `show.max_targets` (3); others get `policy:rank`. If more than 3 are at warn level, the cut drops only warn targets (closest kept) and sets the overflow flag, so a dim target never displaces a warn one.

### 8. `ScenePolicy` interface

```kotlin
data class PolicyInput(val tracks: List<TrackView>, val frameTimeMs: Long, val aspect: Float, val speedMps: Float?)
data class PolicyOutput(val shown: List<ShownTarget>, val hidden: Map<Int, String>, val diag: List<TrackDiag>)
interface ScenePolicy { fun decide(input: PolicyInput): PolicyOutput }
```

`ShowAll` stays as the old behaviour (every confirmed track at warn), selectable with `policy.mode=all` for before/after runs. `Decision` gains `levels` and `diag`; fates keep the `policy:<reason>` form. Final names are settled while implementing, together with the module owner.

### 9. Wire v2

Same header with `version = 2`; per target 6 bytes: `track_id u8, bearing i16, width u8, confidence u8, level u8`. `6 + 6*N`, at most 54 bytes, fits the 64-byte limit and BLE MTU 247. The Pi decodes both versions; v1 targets get level 1. New vectors in `vectors.json` under `v2` for both `protocol.py` and `Protocol.kt` tests. `docs/detection-link.md` documents v2.

*Alternative:* encode the level in the confidence byte or a flag bit. Rejected: overloads a field the Pi logs, and the flag byte is per message, not per target.

### 10. Pi rendering

`show_scene(leds, ttl, levels)`. Bright: `colors.target` plus neighbours, as today. Dim: `colors.seen` (default `[0, 90, 0]`, about 35 % of target green), no neighbours. Fade: a target missing from a new scene ramps down linearly over `led.fade_ms` (150) at the render thread's 20 ms tick, ending before its TTL; link timeout and `clear()` switch off at once. With global `led.brightness` 5/255 a 35 % colour is only a few steps above off on a WS281x; dim levels may need `led.brightness` raised once the strip is in the car (open question).

### 11. Logging

Trace frame line, additive field:

`"trk":[[id,det,state,d_h,d_f,d,ttc,x_m,corr,level,reason],...]` with `state` in `tent|conf|coast`, `null` for unknown numbers, `level` 0/1/-1 (hidden), `reason` e.g. `warn:corridor+dist`, `seen:near`, `far`, `leaving`, `rank`, `merged:4`, `tentative`.

Event lines: `{"t":"ev","f":123,"id":7,"what":"level","from":0,"to":1,"why":"ttc 2.4s"}` for level or shown changes; `{"t":"ev","what":"speed","mps":13.9,"src":"gps|assumed"}` when speed source or value changes by more than 2 m/s.

Run line: all `policy.*`, `camera.*`, `urgency.*` settings (already covered by the full settings list). Clip summary (`{"t":"sum"}`): LED switches per minute, mean and max lit targets, frames with more than 3 lit, hidden counts per reason. The Pi log gets the level per target on its existing `link seq=` lines, so phone and Pi logs line up.

### 12. Measuring before and after

PC runner, same clips, same model, two runs: `policy.mode=all` (today) and `policy.mode=calm`. Metrics per clip and overall:

- **Calm:** LED switches per minute (on, off or level change of any LED); blinks (an LED off for under 300 ms between two on periods); mean and max lit targets; share of frames with more than 3 lit.
- **Safety, from JAAD annotations:** for each `crossing = 1` pedestrian matched to a track (IoU >= 0.5 with the annotated box), the first frame shown at warn level versus the first frame the `all` run showed them, relative to the annotated `crossing_point`. Report misses (never warned before `crossing_point`) and late warnings (later than `all` by more than 300 ms). Target: no misses that `all` didn't also have, median delay <= 100 ms. Every late or missed case is listed with its trace reasons for review.
- **Bystanders:** share of `crossing = -1` (never crossing) pedestrian-frames shown bright: should drop sharply.

Vehicle speed per frame comes from JAAD's action labels mapped to rough values (`stopped` 0, `moving_slow` 15 km/h, `moving_fast` 40 km/h, accelerating/decelerating 25 km/h), passed through the runner's speed input; this also exercises the speed path.

What clips cannot prove: real distances and the S23+ mount (JAAD cameras differ), night, rain and glare, children-heavy scenes (few in JAAD), curves, and how the LEDs feel to a driver. Those need the in-car step.

### Starting values (all in `esight.properties`)

```
policy.mode=calm            # calm | all
track.iou=0.3
track.coast_ms=500
track.confirm=2             # of the last 3 frames
camera.height_m=1.2
camera.pitch_deg=0
distance.person_height_m=1.7
distance.edge=0.02
corridor.half_width_m=2.0
urgency.reaction_s=1.0
urgency.decel_mps2=6
urgency.margin_m=5
urgency.ttc_s=3.0
urgency.horizon_s=3.0
urgency.near_m=8
speed.default_kmh=50
seen.factor=2.0
level.down_ms=700
level.warn_hold_ms=1000
ttc.window_ms=500
show.max_targets=3
show.merge_deg=4
link.version=2
```

Pi `config.yaml`: `colors.seen: [0, 90, 0]`, `led.fade_ms: 150`.

## Performance on Pi 3B+

- **Pi:** decoding one more byte per target and choosing a colour per LED is negligible. The fade adds redraws only while a fade runs: at most 8 writes (150 ms / 20 ms) per disappearing target, each a 60-LED write of about 1.8 ms of DMA, under 1 % of one core in a busy scene. No new memory beyond a few floats per LED. Estimated from the existing render loop (20 ms tick, redraw on change), not measured on a Pi; no Pi has run the LED node yet.
- **Phone:** tracker and policy are O(tracks x boxes) with at most about 50 boxes and 20 tracks: under 0.1 ms per frame on the S23+ (estimate; the PC runner will report timing per clip), against 30-60 ms per frame for detection. No allocations per frame beyond the decision lists the brain already makes.

## Risks / Trade-offs

- [Children read as far by the height cue] → minimum of two cues, bottom-edge rule, `seen` level for anything near, and the measurement lists every crossing child (`age = child` in JAAD) separately.
- [Wrong camera height or pitch on the real mount shifts every feet distance] → the height cue caps the error toward "near"; the in-car step calibrates pitch from a known distance; settings are visible in every trace.
- [Box growth is noisy for small, far boxes] → TTC only after 4 observations over 500 ms; far people are dim at most anyway.
- [Hiding a person who matters] → hiding needs a positive reason (far, leaving, rank, merged, tentative); unknowns raise the level; every hide is in the trace; the safety metric is checked against today's behaviour before the default changes.
- [Curves and hills break the straight corridor and flat road] → accepted for this change, logged as a known limit; GPS heading rate can bend the corridor later.
- [Dim level invisible at brightness 5/255] → tune in the car; `colors.seen` and `led.brightness` are config only.
- [Old Pi and new phone] → `link.version` setting, Pi update first; an old Pi ignores v2 and logs it, which the phone debug screen shows as no lit LEDs.

## Migration Plan

1. Pi: decode v2, levels, fade (accepts v1 too). Ship and update the Pi.
2. Core: tracker, estimates, policy with `policy.mode=all` default; trace fields. Verify `all` reproduces today's shown boxes on the clips.
3. Measure `all` vs `calm` on the JAAD clips; tune starting values; report.
4. Switch the default to `calm` and `link.version=2` once the safety metric passes; phone app build.
5. Rollback: `policy.mode=all` and/or `link.version=1` in settings, no code change.

## Open Questions

- Final `led.brightness` and dim colour: needs the real strip in the car (hardware integration is deferred by MK).
- Real camera height and pitch on MK's mount: measured in the in-car step; defaults are guesses.
