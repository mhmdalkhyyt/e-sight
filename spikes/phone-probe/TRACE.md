# Phone probe logs: trace and reports

The phone app is the simulator, so its logs are the main way problems get debugged. Two things are written for that, on top of the CSV and the events file described in README.md.

## 1. Per-frame trace: `esight-trace v1`

File: `logs/trace_<stamp>.jsonl` in the app's private folder (parts `trace_<stamp>_1.jsonl`, ... after 8 MB each; the 50 MB log cap applies). It is in every log dump. JSON Lines: one object per line, `"t"` is the type. `"ms"` is milliseconds since the trace started (monotonic). Lines are queued and written by a background thread and flushed at least once a second; if the queue ever overflows a `drop` line says how many lines were lost.

Coordinates: `[x1, y1, x2, y2]` as 0..1 of the picture **without** the letterbox bars, 3 decimals.

| t | When | Fields |
|---|------|--------|
| `run` | each (re)start of the pipeline, and at the top of each rotated part | `v`, `src` ("phone"; the PC runner writes "pc"), `utc`, `app`, `vc`, `device`, `android`, `model`, `model_file`, `imgsz`, `backend` (used), `backend_wanted`, `conf` (shown threshold), `iou`, `floor`, `source` (camera/video), `videos`, `max_speed`, `ble`, `link_mode` (`off`/`ble`/`usb`/`auto`), `ble_real`, `hfov`, `leds`, `show_leds`, `view` (main screen: `drive`/`monitor`, UI only) |
| `clip` | a video clip starts | `clip` (0-based index), `of`, `name`, `w`, `h` |
| `f` | every processed frame | `clip` (-1 = camera), `fi` (frame number in the clip, counting skipped frames; camera: since start), `pts` (video position in ms; camera: sensor time in ms), `lag` (capture or decode to result, ms), `pre`, `inf`, `post` (ms per stage), `det` (every candidate after NMS down to `floor`, best first: `[x1,y1,x2,y2,conf,"fate"]`, where `fate` is `"shown"`, `"low"`, `"max_det"` or `"policy:<reason>"`), `led` (uncalibrated LED estimate `int(cx*(leds-1))` of each shown target, in target order), `tg` (shown targets, nearest to straight ahead first: `[det_index, track_id, bearing_deg, width_deg, led_est, level]`; det_index -1 = track coasting without a box, level 0 dim / 1 bright), `trk` (versionCode 11+, every track: `[id, det_index, state, d_height_m, d_feet_m, d_used_m, ttc_s, lateral_m, in_corridor, level, reason]`, state `tent`/`conf`/`coast`, numbers `null` when unknown, level -1 hidden / 0 dim / 1 bright, reason like `warn:dist`, `seen:near`, `hold:warn(far)`, `far`, `leaving`, `tentative`, `rank`, `merged:<id>`), `spd` (`[speed_m_s, assumed, warn_distance_m]`, assumed 1 = no GPS, speed.default_kmh used), `seq` (last Bluetooth message number sent, -1 if off) |
| `s` | once a second | `fps`, `pre`, `inf`, `post`, `lag`, `frames`, `stalls`, `stalled`, `thermal` (0..6), `headroom`, `batt_c`, `batt`, `chg`, `screen`, `car`, `ble`, `ble_sent`, `ble_lost`, `link_tx` (`off`/`ble`/`usb`), `link_fb` (Auto fallback count), `rtt95`, `pi_age`, `pi_lit`, `radios` (Wi-Fi, Bluetooth audio, USB tethering, car mode), `drops` |
| `mark` | "Something's wrong here" was pressed | `clip`, `fi`, `pts`, `live` (false = no new frame came, the last one was used), `utc_ms`, `report` (folder name) |
| `drop` | lines were lost | `n`, `total` |
| `stop` | detection stopped | `utc` |

Both the phone app (versionCode 9+) and the PC runner write `det`, `led`, and `tg` (and from versionCode 11 `trk` and `spd`) through the shared core (`Trace.decisionFields`). Readers should ignore fields they don't know.

Calm LED rules (versionCode 11+, OpenSpec change `calm-led-rules`): an `ev` line follows a frame line whenever a track's level or shown state changes: `{"t":"ev","ms":..,"clip":..,"fi":..,"pts":..,"id":7,"what":"level","from":0,"to":1,"why":"warn:dist","d":24.3,"ttc":2.1,"x":-0.8}` or `"what":"shown"`/`"unshown"` with `"why"`. The `s` line gains `gps` (GPS speed state). To answer "why was this person not shown / shown late?": find the box in `det` (its fate), its track in `trk` (distances, corridor, reason), and the `ev` lines for that id.

`fi`/`clip`/`pts` identify a frame in a clip exactly, so the PC runner can replay a trace through the same code with other settings (any `conf` above `floor` replays exactly). The Bluetooth `seq` matches `link seq=` in the phone and Pi logs.

## 2. "Something's wrong here" reports

The flag button (above start/stop, only while running) saves one zip per press, `Download/E-sight/reports/report_<date>_<time>_<clip>.zip` (since v0.15; v0.7-v0.14 wrote the same files loose, which filled the phone's Downloads view with pictures). Inside is one folder:

```
2027-01-01_00-27-35_video_0003/
  frame.png     the exact picture the model got for the next frame after the press
                (model input size, letterbox bars cut off, lossless)
  screen.jpg    the app's own screen at the press, with boxes and LEDs (PixelCopy, no permission)
  report.json   time, frame ids, every detection with why it was or wasn't shown, LED estimates,
                settings, app version, speed, heat, Bluetooth and Pi state, the frame's trace line
  events.txt    the last 60 lines of the event log
  before/       about 3 s before the press: f_c<clip>_<fi>.jpg (320 px wide, ~5 per second)
                and before.jsonl with the trace line of each
```

The folder name is local time plus the clip name (or `camera`). `report.json` has `time.local` (with UTC offset), `time.utc`, `time.utc_ms`, `time.trace_ms` (the trace's `ms`), and `frame.fi`, `frame.clip`, `frame.clip_name`, `frame.clip_pos` (`mm:ss.s`) and `frame.pts_ms`, so the same frame can be found in the trace and in the video. Only the newest 30 report zips are kept. *Remove old loose report pictures* in the settings sheet deletes the old-style folders after asking. Pictures can show people and number plates: they stay in the phone's Download folder (and the PC after `phone-sync.cmd`, which copies the zips to `reports\zips\` and unpacks each to `reports\<date>_<time>_<clip>\`) until MK shares one.
