#!/usr/bin/env python3
"""
E-sight dev simulator

Plays a real video through the same detection-to-LED logic the Pi runs and
draws the LED strip as a HUD over the video. Runs on a PC; nothing here is
needed on the Pi.

    python dev/simulate.py path/to/drive.mp4
    python dev/simulate.py --model yolo11n.pt --device 0 drive.mp4
    python dev/simulate.py --detect-fps 4 drive.mp4        # feel the Pi's frame rate
    python dev/simulate.py --headless --output out.mp4 drive.mp4

Settings come from launch arguments, ESIGHT_* environment variables,
dev/.env and config.yaml, in that order. See dev/README.md.
"""

import sys
import time
from collections import deque
from pathlib import Path

# The Pi modules (LED display, link) live one folder up, in code/
sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

import cv2  # noqa: E402

from detection_rules import map_detections_to_leds, rejection_reason  # noqa: E402
from detector import create_detector  # noqa: E402
from led_display import LEDDisplay  # noqa: E402
from link.protocol import (ST_IDLE, ST_LED_ERROR, ST_LINK_UP, ST_SIMULATED, ST_THROTTLED,  # noqa: E402
                           ST_UNDERVOLT, Scene, Target, encode)
from link.udp import UdpSender  # noqa: E402

from settings import DEV_DIR, load_settings  # noqa: E402
from hud import VirtualStrip, draw_hud  # noqa: E402

WINDOW = "E-sight simulator"
KEYS = "space pause | n step | b boxes | s screenshot | q quit"


class VideoClock:
    """Video time in seconds; LEDDisplay reads it instead of the wall clock"""

    def __init__(self):
        self.t = 0.0

    def __call__(self) -> float:
        return self.t


def open_video(source, start: float):
    cap = cv2.VideoCapture(source)
    if not cap.isOpened():
        raise SystemExit(f"Could not open video: {source}")
    if start > 0 and not isinstance(source, int):
        cap.set(cv2.CAP_PROP_POS_MSEC, start * 1000)
    return cap


def scene_for(mapped, det_w: int, seq: int, config: dict) -> Scene:
    """
    Turn this frame's accepted detections into a detection-link scene.

    The bearing assumes the video camera covers calibration.fov_degrees, so
    an uncalibrated LED node lights the same LED as the local HUD.
    """
    fov = config['calibration']['fov_degrees']
    targets = [Target(track_id=i, bearing=((x1 + x2) / 2 / det_w - 0.5) * fov,
                      width=(x2 - x1) / det_w * fov, confidence=conf)
               for i, (x1, y1, x2, y2, conf, led_idx, *_) in enumerate(mapped) if led_idx is not None]
    return Scene(seq=seq & 0xFFFF, ttl_ms=config['link']['ttl_ms'], targets=targets)


def pi_status_line(sender: UdpSender) -> str:
    """One HUD line with the LED node's latest status report"""
    st = sender.poll_status()
    if st is None or time.monotonic() - sender.status_time > 3:
        return f"LED node {sender.addr[0]}: no status (not running, or firewall)"
    flags = [name for bit, name in ((ST_LINK_UP, 'link up'), (ST_IDLE, 'idle'), (ST_LED_ERROR, 'LED ERROR'),
                                    (ST_SIMULATED, 'simulated'), (ST_UNDERVOLT, 'UNDERVOLTAGE'),
                                    (ST_THROTTLED, 'throttled')) if st.flags & bit]
    temp = f"{st.cpu_temp:.0f}C" if st.cpu_temp is not None else "-"
    return (f"LED node: {', '.join(flags) or 'link down'}  {st.rx_rate:.1f} msg/s  lost {st.lost}"
            f"  LEDs {st.lit or '-'}  {temp}")


def main(argv=None):
    # Windows consoles may not be UTF-8; don't crash on the emoji in log lines
    for stream in (sys.stdout, sys.stderr):
        if hasattr(stream, 'reconfigure'):
            stream.reconfigure(errors='replace')
    s, config = load_settings(argv)
    det_cfg = config['detection']
    live = isinstance(s['video'], int)

    print("=" * 80)
    print("🧪 E-sight dev simulator")
    print("=" * 80)
    print(f"Video:   {s['video']}")
    print(f"Config:  {s['config']}" + (f"  (+ {s['env_file']})" if s['env_file'] else ""))
    print(f"Model:   {det_cfg['model_path']}  backend={det_cfg.get('backend', 'ncnn')}"
          f"  imgsz={det_cfg.get('imgsz', 320)}  device={det_cfg.get('device') or 'auto'}")
    print(f"Detect:  {'every frame' if not s['detect_fps'] else str(s['detect_fps']) + ' per second'}"
          f", {'at camera resolution' if s['pi_res'] else 'at video resolution'}")
    print("=" * 80)

    print("📦 Loading model...")
    detector = create_detector(config)

    cap = open_video(s['video'], s['start'])
    fps = cap.get(cv2.CAP_PROP_FPS) or 30.0
    if fps <= 0 or fps > 240:
        fps = 30.0

    clock = VideoClock()
    strip = VirtualStrip(config['led']['count'])
    leds = LEDDisplay(strip, config, clock=clock)  # driven by refresh(), not its thread

    sender = UdpSender(s['send'], config['link']['udp_port']) if s['send'] else None
    seq = 0

    writer = None
    if not s['headless']:
        try:
            cv2.namedWindow(WINDOW, cv2.WINDOW_NORMAL)
        except cv2.error:
            raise SystemExit("This OpenCV build has no window support. Install the dev "
                             "requirements (pip install -r requirements-dev.txt) or run with "
                             "--headless --output out.mp4")

    out_dir = DEV_DIR / 'out'
    pending = deque()  # (video time the result is ready, mapped detections)
    mapped = []
    next_detect = None
    infer_ms = 0.0
    infer_total, infer_count = 0.0, 0
    frames, lit_frames = 0, 0
    loop_offset = 0.0
    t_first = None
    wall_start = time.perf_counter()
    paused, step, show_boxes = False, False, s['boxes']
    play_fps, play_t, play_n = 0.0, time.perf_counter(), 0
    frame = hud = None
    t = 0.0
    wall_t0 = time.monotonic()

    print("▶️  Playing. " + ("Writing " + s['output'] if s['headless'] else KEYS))
    try:
        while True:
            if not paused or step or frame is None:
                step = False
                ok, frame_new = cap.read()
                if not ok:
                    if s['loop'] and not live:
                        loop_offset = t + 1.0 / fps
                        cap.release()
                        cap = open_video(s['video'], s['start'])
                        continue
                    break
                frame = frame_new
                frames += 1

                if live:
                    t = time.monotonic() - wall_t0
                else:
                    idx = cap.get(cv2.CAP_PROP_POS_FRAMES) - 1
                    t = loop_offset + idx / fps
                clock.t = t
                if t_first is None:
                    t_first = t

                h, w = frame.shape[:2]
                if s['pi_res']:
                    det_w, det_h = config['camera']['width'], config['camera']['height']
                    det_frame = cv2.resize(frame, (det_w, det_h), interpolation=cv2.INTER_AREA)
                else:
                    det_w, det_h, det_frame = w, h, frame

                # Detection, at the emulated rate if --detect-fps is set
                if not s['detect_fps'] or next_detect is None or t >= next_detect:
                    t0 = time.perf_counter()
                    detections = detector.detect(det_frame)
                    infer_ms = (time.perf_counter() - t0) * 1000
                    infer_total += infer_ms
                    infer_count += 1
                    result = [m + (None if m[5] is not None else
                                   rejection_reason(*m[:5], det_w, det_h, config),)
                              for m in map_detections_to_leds(detections, det_w, det_h, config)]
                    if s['detect_fps']:
                        # The slow device only has the result once inference finishes
                        next_detect = t + 1.0 / s['detect_fps']
                        pending.append((next_detect, result))
                    else:
                        pending.append((t, result))

                while pending and pending[0][0] <= t + 1e-6:
                    _, mapped = pending.popleft()
                    leds.update([m[5] for m in mapped if m[5] is not None])
                    if s['debug']:
                        for x1, y1, x2, y2, conf, led_idx, reason in mapped:
                            state = f"LED {led_idx}" if led_idx is not None else f"filtered ({reason})"
                            print(f"t={t:7.2f}s  person x={(x1 + x2) / 2:6.1f} conf={conf:.2f} → {state}")

                # One message per video frame, like the phone; nothing while paused
                if sender:
                    sender.send(encode(scene_for(mapped, det_w, seq, config)))
                    seq += 1

                # Same render path as the Pi, into the virtual strip
                leds.refresh()
                if strip.lit():
                    lit_frames += 1

                play_n += 1
                now = time.perf_counter()
                if now - play_t >= 1.0:
                    play_fps = play_n / (now - play_t)
                    play_t, play_n = now, 0

            name = Path(det_cfg['model_path']).name
            valid = sum(1 for m in mapped if m[5] is not None)
            status = [
                f"{'webcam ' + str(s['video']) if live else Path(s['video']).name}"
                f"  t={t:6.2f}s  {'PAUSED' if paused else f'{play_fps:4.1f} fps'}",
                f"{name} ({det_cfg.get('backend', 'ncnn')}, {det_cfg.get('imgsz', 320)})"
                f"  on {det_w}x{det_h}  {infer_ms:5.1f} ms"
                + (f"  emulating {s['detect_fps']:g} det/s" if s['detect_fps'] else ""),
                f"persons {valid}/{len(mapped)}  LEDs lit {strip.lit() or '-'}",
            ]
            if sender:
                status.append(pi_status_line(sender))
            hud = draw_hud(frame.copy(), strip, mapped, (w / det_w, h / det_h), config,
                           status, s['hud'], show_boxes)

            if s['output']:
                if writer is None:
                    Path(s['output']).parent.mkdir(parents=True, exist_ok=True)
                    writer = cv2.VideoWriter(s['output'], cv2.VideoWriter_fourcc(*'mp4v'),
                                             fps, (w, h))
                if not paused:
                    writer.write(hud)

            if s['headless']:
                if frames % int(fps * 5 or 1) == 0:
                    print(f"\r⏱  {t:7.1f}s processed", end='', flush=True)
                continue

            cv2.imshow(WINDOW, hud)

            # Keep playback in step with the video clock
            delay = 1
            if s['speed'] > 0 and not paused and not live:
                target = wall_start + (t - t_first) / s['speed']
                delay = max(1, int((target - time.perf_counter()) * 1000))
            elif paused:
                delay = 30
            key = cv2.waitKey(delay) & 0xFF

            if key in (ord('q'), 27):
                break
            if cv2.getWindowProperty(WINDOW, cv2.WND_PROP_VISIBLE) < 1:
                break
            if key == ord(' '):
                paused = not paused
                if not paused:  # restart pacing from here
                    wall_start = time.perf_counter()
                    t_first = t
            elif key == ord('n'):
                paused, step = True, True
            elif key == ord('b'):
                show_boxes = not show_boxes
            elif key == ord('s'):
                out_dir.mkdir(exist_ok=True)
                shot = out_dir / f"screenshot_{t:08.2f}s.png"
                cv2.imwrite(str(shot), hud)
                print(f"\n📸 {shot}")

    except KeyboardInterrupt:
        pass
    finally:
        cap.release()
        if sender:
            sender.close()
        if writer is not None:
            writer.release()
        if not s['headless']:
            cv2.destroyAllWindows()

    print()
    print("-" * 80)
    print(f"📊 {frames} frames, {t - (t_first or 0):.1f}s of video")
    if infer_count:
        print(f"   inference: {infer_count} runs, {infer_total / infer_count:.1f} ms average")
    print(f"   LEDs lit on {lit_frames} frames ({100 * lit_frames / max(frames, 1):.0f}%)")
    if s['output']:
        print(f"   wrote {s['output']}")
    if sender:
        print(f"   sent {seq} detection-link messages to {s['send']}")


if __name__ == "__main__":
    main()
