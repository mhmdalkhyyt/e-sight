# Spec Delta

## ADDED Requirements

### Requirement: Trace format
The phone app and the PC runner SHALL write "esight-trace v1": JSON lines with a `run` line (source, app version, model, backend, every setting), a `clip` line per clip, and an `f` line per processed frame holding the frame index, presentation time, inference time, the core's decision fields (`det` with fates, `led`, `tg`) and the last link sequence number. Box coordinates SHALL be 0..1 of the picture. New fields SHALL be additive so older readers keep working.

#### Scenario: Phone log dump
- **WHEN** MK shares a log dump after a drive or a clip session
- **THEN** it contains the trace, and each processed frame can be explained from it

### Requirement: Replay
The PC runner SHALL replay a trace through the core with the current settings and report, per clip, how many frames' shown people change. Any `detect.conf` at or above the trace's `log.floor` SHALL replay exactly.

#### Scenario: Trying a stricter threshold on a phone session
- **WHEN** MK replays a phone trace with `--set detect.conf=0.4`
- **THEN** the runner reports per clip how many frames show different people and writes a new trace
