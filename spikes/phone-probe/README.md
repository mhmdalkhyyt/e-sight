# E-sight phone probe (spikes S1 and S2)

A throw-away Android test app for the Samsung S23+. It answers two questions before the phone-detects / Pi-lights architecture (OpenSpec change `split-phone-detector-pi-led`) is built:

- **S1:** can the phone run person detection for an hour in the car, with Android Auto on and the screen off, without stopping or overheating?
- **S2:** is Bluetooth LE from the phone to the Pi 3B+ fast and reliable enough?

It is not the product. It will be replaced by the real phone app (task group 6).

## What it does

- Runs YOLO11n (640 or 320 px) on the **NPU** (Qualcomm QNN), the **GPU** or the **CPU**. If the NPU fails to load it falls back to GPU, then CPU, and says so.
- Input from the **back camera** or **video files** on the phone (Settings > Source): pick several files or a whole folder; they play in order and loop, with previous/next buttons on the main screen. Each clip start is logged (`CLIP 3/12 name`) and the CSV has a `clip` column. Video plays in real time like a camera; *max speed* processes every frame as fast as possible to heat the phone up.
- Two main screens (Settings > Main screen), in a gluestack-style dark look ([design options](https://claude.ai/artifact/HpGEP28hS144Jezr3uYJt5)):
  - **Drive** (default): calm, for the car. The picture is dimmed (*Show picture* brings it back); one big line says where the nearest person is ("Person on the right", distance, how many more) from the calm LED rules, and a large copy of the 60-LED strip shows what the dashboard should show (amber = bright, faint = dim, white ring = lit on the Pi).
  - **Monitor**: for testing. The full picture with amber person boxes, and live tiles for FPS, model time, phone temperature, Pi link, lost messages and LEDs lit, each with a small trend line. A tile with a problem gets an amber border.
  The chosen screen is written with the settings in the trace `run` line (`view`) and in each report.
- Also shows time per stage, delay, phone heat status, battery temperature, screen and Android Auto state in Settings > Live details and on the debug screen.
- Keeps running in a foreground service when the screen is off or Android Auto is in front (notification with a *Stop* button).
- Optional **Bluetooth link test**: sends detection-link v1 messages (dummy 8 targets, or the real detections) 30 times a second to the Pi; the Pi echoes each header back and the app measures round trip, lost messages and disconnects. Wire format and UUIDs: `docs/detection-link.md` (PR #13).
- Running logs stay private to the app (`Android/data/se.esight.probe/files/logs/`, capped at 50 MB, oldest deleted first): a CSV row every 10 s and an events file. Times are UTC (`2026-12-31T21:58:03.412Z`), like the Pi's logs; BLE lines carry `link seq=` so both logs can be matched even if the Pi's clock is wrong.
- **Debug screen** (button on the main screen): the whole system on one page, each line marked OK / WARN / BAD. PHONE: detection FPS, ms per stage, delay, stalls, heat, battery, screen and Android Auto. LINK: Bluetooth state, send rate, lost messages, round trip, disconnects. PI: what the Pi reports once a second on the status characteristic `6e5e0003` (link seen, receive rate, lost/invalid counts, CPU temperature, undervoltage and throttling, LED strip error, which LEDs are lit). It makes sense with no Pi too: those sections just say "off" or "not connected".
- **Per-frame trace** (`trace_*.jsonl`, format in [TRACE.md](TRACE.md)): every frame with its clip, frame number and video position, every candidate box down to 10 % with its score (so you can see why someone was not shown), the LED estimate, timings, and once a second speed, heat, Wi-Fi/Bluetooth/Android Auto state and link numbers. Written off the detection thread.
- **"Something's wrong here"** (flag button next to start/stop while running): saves one report zip to `Download/E-sight/reports/` with the exact frame the model got, a screenshot of the app, `report.json` (what was detected and why, settings, version, speed, heat, link) and the 3 seconds before. `phone-sync.cmd` copies the zips to the PC and unpacks each into `reports\<date>_<time>_<clip>\`.
- **Crash-safe:** a Kotlin crash is written to `crash_*.txt` before the app dies; on the next start Android's record of why the app ended (native crash in the model runtime, ANR, killed for memory or battery) goes to `exit_reasons.txt`, with the native tombstone when Android keeps one. **Save log dump** zips everything (plus the app's logcat) as `esight-logs-phone-<UTC>.zip` into the shared **Download/E-sight/** folder (My Files, or over USB on a PC); **Share log dump** does the same and opens the share sheet. After a crash or a kill by the system, a dump is saved there automatically on the next start.

## Install

1. On the phone, download `esight-probe.apk` (from the thread, or the `phone-probe-latest` pre-release on GitHub).
2. Open it. Android asks to allow installs from that app (Chrome / My Files): allow, then *Install*. If Play Protect warns about an unknown app, choose *Install anyway*; it is signed with a throw-away test key.
3. Open **E-sight probe**. On *START* allow Camera and Notifications (and Nearby devices for Bluetooth).

Newer builds install over the old one (same test key), keeping settings and logs.

**Easiest on Windows:** put the APK in a folder together with `tools/phone-sync.cmd`, `tools/phone-sync.ps1` and (optional) Android `platform-tools` (`adb.exe` + its two DLLs), plug in the phone and double-click `phone-sync.cmd`. With USB debugging on it installs the newest `esight-probe*.apk` directly (adb); otherwise it copies it to the phone's Download folder over MTP. Either way it copies new log dumps from the phone's Download/E-sight to `logs\` next to the script. Before that it downloads the newest CI build from the `phone-probe-latest` pre-release (as `esight-probe-gh-<build time>.apk`) using the PC's existing GitHub sign-in (`gh` or Git's credential manager); no token is stored.

## Test 1: at home with a video file (no car needed)

1. Put `video_0001.mp4` (a JAAD clip) on the phone, for example download it from the thread into *Downloads*.
2. Tap *Source* until it says VIDEO FILE and choose the clip. Model 640, runs on NPU. *START*.
3. Watch for 1 minute: boxes on the pedestrians, FPS, model ms.
4. Tap *Runs on* to try GPU and CPU; tap *Model* for 320. Each change restarts detection in a second or two.
5. Heat test: tick *max speed*, plug in the charger, leave it 20 minutes with the screen off.
6. *Save log dump*: the zip is in Download/E-sight on the phone. Send it over (Quick Share or USB).

**Pass:** pedestrian boxed in video_0001 with 640; NPU or GPU at 640 gives at least 15 FPS; 20 minutes of max speed without a crash, with heat status staying at 2 (moderate) or lower.

## Test 2: in the car (S1)

Start everything **while parked**. Do not look at or touch the app while driving.

1. Phone in its mount, back camera seeing the road, charger in. *Source*: CAMERA, 640, NPU. *START*. Check boxes appear on people or a hand in front of the lens.
2. Start **wireless** Android Auto through the CarTablet as usual (this is how MK drives, so test it that way: Wi-Fi is busy with the projection, Bluetooth is shared with the car audio, and the phone runs warmer). Check the events file later shows a `Radios:` line with `car_mode=true` and a Wi-Fi network without internet. Let the screen turn off or show Android Auto. Charge by USB; the port is free.
3. Drive about an hour. Afterwards, parked, open the app: the panel shows *stalls* and the uptime. *Save log dump*. If something looked wrong before the drive, press the flag while parked; never during the drive.

**Pass:** 0 stalls (no `STALL` lines in the events file), FPS in the CSV never below 10, heat status never 3 (severe) or higher, no entry in `exit_reasons.txt` for the drive, and `car_mode` true in the CSV (proves Android Auto was on).

## Test 3: Bluetooth to the Pi (S2)

On the Pi 3B+ (Raspberry Pi OS, Bluetooth on):

```bash
cd ~/e-sight/spikes/pi-ble-echo
python3 -m venv venv && . venv/bin/activate && pip install bless
python3 ble_echo.py            # leave running; Ctrl+C to stop
python3 ble_echo.py dump       # afterwards: esight-logs-<host>-<UTC>.tar.gz
```

On the phone open Settings → *Pi link* and choose **Bluetooth** (or **Auto** to fail over automatically to a USB cable if Bluetooth drops or slows down), leave *Send real detections* off for the timing test, and tap *START*. The panel shows `connected`, round trip and lost counts; the debug screen also shows the Pi's CPU temperature and undervoltage. Run 30 minutes, ideally in the car with wireless Android Auto on (it shares the phone's Bluetooth and Wi-Fi radio, which is the case that matters); then do the log dumps on both sides.

**USB cable backup (`USB` or `Auto`):** Plug a plain USB-A to USB-C cable from the Pi 3B+ into the phone, enable **USB tethering** on Android (can be set once under Developer Options → *Default USB configuration → USB tethering*), and run the Pi LED node with `--transport usb` or `--transport auto` (e.g. `sudo python3 led_node.py --transport auto`). The phone discovers the Pi's IP automatically over UDP port 5005 (zero manual IP entry). In **Auto** mode, if Bluetooth disconnects for 2 s, or RTT p95 exceeds 80 ms or packet loss reaches 5% for two consecutive 1 s windows, the phone fails over to USB automatically and logs the trigger reason and `link seq=`.

**Pass:** round trip p95 at most 60 ms (one way about half), lost under 1 %, no disconnects, or each reconnect within 3 s (or clean automatic failover to USB).

## What was not verified

Built and signed (here and in CI), unit tests pass (`./gradlew testReleaseUnitTest`: wire format against the Pi thread's vectors, trace number/string format, Paparazzi screenshots). MK confirmed on 2026-12-31 that the app installs, runs and detects on the S23+ with a video file. Still unverified: FPS/NPU/heat numbers (no log dump received yet), whether the NPU delegate is actually used or it fell back, the camera-to-result delay (camera timestamp clock is guessed), the hour-long drive with wireless Android Auto (Test 2), the Bluetooth path end to end with the Pi (Test 3; the Pi script was only tested for its message logic), and everything new in v0.7 (trace file, "Something's wrong here" reports via MediaStore and PixelCopy, radio state, phone-sync copying report folders) has not run on the phone.

## Build

CI (`.github/workflows/phone-probe.yml`, on every push touching `spikes/phone-probe/**`) exports the models with `tools/export_models.py`, builds `assembleRelease` and replaces the private pre-release `phone-probe-latest` with `esight-probe.apk`. `phone-sync.cmd` on the PC downloads that release with the PC's GitHub sign-in, installs it by adb (USB debugging) or copies it to the phone's Download folder, and copies log dumps and report folders back.

Locally: Android SDK 35 (build-tools 34), JDK 17.
1. Models (not committed): `python3 -m venv v && . v/bin/activate && pip install torch --index-url https://download.pytorch.org/whl/cpu && pip install -r tools/requirements-export.txt && python tools/export_models.py`. It exports YOLO11n at 640 and 320 with ultralytics `format=litert` into `app/src/main/assets/` (input NCHW [1,3,S,S] float, output [1,84,N], boxes 0..1).
2. `./gradlew testReleaseUnitTest assembleRelease` -> `app/build/outputs/apk/release/app-release.apk`, signed with the committed throw-away key `app/spike-test.keystore` so every build installs over the previous one. Bump `versionCode` in `app/build.gradle.kts` for each release.
3. `./gradlew recordPaparazziRelease` renders the screens to `app/src/test/snapshots/` (not committed).

If `repo.maven.apache.org` answers 429, a Gradle init script that maps it to `repo1.maven.org` helps. The shared Kotlin decision module (thread "Build the shared PC and phone loop", branch `claude/project-thread-m9vq21`) is planned to replace the detection post-processing and LED estimate; it will be merged into this app with versionCode 8.
