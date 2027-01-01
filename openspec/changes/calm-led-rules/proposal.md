# Proposal

## Why

Today every detected person lights an LED, at full colour, for as long as the detector sees them. On a busy street that turns the dashboard strip into "a disco" (MK, 2026-12-31): LEDs flicker as boxes come and go, a crowd on the pavement lights half the strip, and the one person who is about to step in front of the car looks the same as ten people walking away. A driver aid that shows everything trains the driver to ignore it. MK approved calm LED rules on 2026-12-31 instead of a monocular depth network; the phone app is the simulator, so every rule must explain itself in the logs.

## What Changes

- **Tracking with stable ids** in the shared Kotlin decision module: a person keeps the same id from frame to frame, needs 2 of 3 frames to be shown (as the phone-detector spec already says), and is held for a short time when the detector misses them for a frame or two, so LEDs don't blink.
- **Rough distance per person** from two cues the boxes already give: where the feet meet the road (needs camera height, pitch and field of view, all settings with S23+ defaults) and how tall the box is. The nearer of the two wins, so a child (small box, feet low in the picture) is not taken for a far adult.
- **Urgency per person**: time to contact from how fast the box grows, the person's sideways position and motion relative to a driving corridor ahead of the car, and a warning distance that grows with the car's speed (phone GPS; a cautious default when unknown).
- **Two LED levels**: dim = "seen, relevant", bright = "watch out". Going up is immediate; going down waits. A person who is far away, outside the corridor and not approaching, or moving away is not shown, always with a logged reason.
- **Calm limits**: at most 3 people shown (people close together merge into one wider mark), and a bright warning is never dropped to make room for a dim one.
- **Detection link v2**: each target carries its level (one more byte). The Pi accepts v1 and v2; v1 targets show as bright, as today. **BREAKING** only for an old Pi receiving v2, which the existing versioning rule already handles (ignored and logged), so the Pi is updated first.
- **Pi renders levels**: dim and bright colours from `config.yaml`, neighbours only for bright, and a short fade-out instead of a hard switch-off, still within the link time-to-live.
- **Decision logging** (standing rule): every frame's tracks with both distance estimates, time to contact, sideways position, corridor, level and the reason it was shown, dimmed or hidden go into the existing trace; level changes are separate event lines; a per-clip summary counts LED switches and lit targets.
- **Before/after measurement** on MK's JAAD clips with the windowless PC runner, using JAAD's crossing annotations to check that people who cross in front are not warned later than today.

Not in this change: a depth network (only if measurements show the need), night-specific rules, automatic camera pitch/horizon estimation, a light sensor.

## Capabilities

### New Capabilities
- `scene-policy`: which tracked people the LED strip shows and how strongly: tracking, distance and urgency estimates, levels, limits, and the logging that explains each decision. Runs in the shared decision module (phone app and PC runner).

### Modified Capabilities
- `led-hud`: the target and neighbour pattern changes to two brightness levels with a short fade-out.
- `detection-link`: scene targets gain an urgency level (version 2). This capability is introduced by the unarchived change `split-phone-detector-pi-led`; archive that change first.

## Impact

- `kotlin/core` (shared module, from branch `claude/project-thread-m9vq21`): new tracker and policy, `ScenePolicy` reshaped to take a context and return levels, groups and diagnostics (agreed with the thread that owns the module), new keys in `esight.properties`, trace gains additive `trk` and `ev` fields, `Protocol.kt` gains v2.
- Phone app (`spikes/phone-probe`): passes GPS speed, draws levels in "Show LED targets", sends v2 once the Pi supports it.
- Pi (`code/link/protocol.py`, `code/led_node.py`, `code/led_display.py`, `config.yaml`, `esight_config.py`, `vectors.json`, `docs/detection-link.md`): decode v2, levels, fade.
- No new dependencies. Phone CPU cost well under 1 ms per frame; Pi cost negligible (see design).
