# Tasks

Base the code work on branch `claude/project-thread-m9vq21` (shared Kotlin core). The module owner agreed on the interface on 2026-12-31: this change owns `Tracker.kt` and reshapes `ScenePolicy`.

## 1. Pi: detection link v2 and levels

- [x] 1.1 Add v2 encode/decode (6-byte targets with level) to `code/link/protocol.py` and `v2` vectors to `code/link/vectors.json`; verify `python3 -m link.protocol` and the unit tests pass
- [x] 1.2 `LEDNode`/`LEDDisplay.show_scene` take levels: dim = `colors.seen` without neighbours, bright = today's pattern; v1 targets bright; verify with new cases in `test_led_node.py`
- [x] 1.3 Fade-out over `led.fade_ms`, ended before TTL, skipped on link timeout and clear; verify with a fake-clock test
- [x] 1.4 Add `colors.seen`, `led.fade_ms` to `config.yaml` and `create_default_config()`; update `docs/detection-link.md`, README/SETUP config sections; log level per target on `link seq=` lines
- [ ] 1.5 Verify on a real Pi 3B+ with the strip (not possible yet: no Pi run so far; say so in the PR if still true)

## 2. Core: tracker and estimates

- [ ] 2.1 `Tracker.kt` (greedy IoU, constant-velocity prediction, low boxes keep tracks alive, confirm 2 of 3, coast 500 ms, ids 1..255); run it in `Brain.decide` before the policy; verify with unit tests for gaps, crossings and id reuse
- [ ] 2.2 Distance (height and feet cues, bottom-edge rule), TTC from box growth, sideways offset and speed, warn distance from speed; verify the spec scenarios (child at 15 m, 35 m at 50 km/h) as unit tests
- [ ] 2.3 Add all new keys with the starting values from design.md to `esight.properties` and `Settings` validation; verify `gradle :core:test`

## 3. Core: policy and logging

- [ ] 3.1 Reshape `ScenePolicy` (input with tracks, aspect, frame time, speed; output with levels, hide reasons, groups, diagnostics); `ShowAll` = `policy.mode=all`; verify `all` reproduces today's shown boxes on 5 clips
- [ ] 3.2 Calm policy: levels, hysteresis, merge, rank to 3, fail toward warning; verify the spec scenarios as unit tests
- [ ] 3.3 Trace: additive `trk` field, `ev` lines, `sum` per clip; replay gives identical decisions; document in `spikes/phone-probe/TRACE.md`
- [ ] 3.4 Wire v2 in `Protocol.kt` with `link.version`; verify against the shared vectors

## 4. Measure on JAAD clips

- [ ] 4.1 PC runner: speed input from JAAD vehicle actions; script matching tracks to JAAD annotations (github.com/ykotseruba/JAAD XML)
- [ ] 4.2 Run `all` vs `calm` on all 346 clips; report switches/min, blinks, lit targets, bystander-bright share, crossing misses and delays (children listed separately); tune values; write the report

## 5. Phone app

- [ ] 5.1 Pass GPS speed to the brain, draw levels in "Show LED targets", send v2; build and hand over through `phone-probe-latest`
- [ ] 5.2 Switch defaults to `calm` and `link.version=2` once 4.2 shows no new misses

## Workflow follow-up

- Archive after `split-phone-detector-pi-led` is archived (this change adds to its `detection-link` capability).
