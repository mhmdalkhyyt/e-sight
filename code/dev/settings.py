#!/usr/bin/env python3
"""
Dev-mode settings for the E-sight simulator.

Every setting can come from four places. The first one that sets it wins:

  1. Launch arguments      python dev/simulate.py --model yolo11n.pt
  2. Environment variables ESIGHT_MODEL=yolo11n.pt
  3. A .env file           dev/.env (or --env-file / ESIGHT_ENV_FILE)
  4. config.yaml           the same file the Pi uses (LED, colours, link,
                           calibration), plus SIM_DEFAULTS below for the
                           camera, detection and safety settings that the
                           Pi no longer has

Relative paths are resolved against the code/ folder, so the simulator
works from any working directory.
"""

import argparse
import copy
import os
from pathlib import Path

import yaml

from esight_config import create_default_config, fill_defaults

CODE_DIR = Path(__file__).resolve().parent.parent
DEV_DIR = Path(__file__).resolve().parent

# Settings of the old all-on-Pi detector. They left config.yaml when the Pi
# became an LED node; the Python simulator still needs them. A config.yaml
# that still has these sections overrides them.
SIM_DEFAULTS = {
    'camera': {'width': 320, 'height': 240},  # --pi-res shrinks frames to this, like the old Pi camera
    'detection': {
        'backend': 'ncnn',
        'model_path': 'dev/yolo11n_320_ncnn_model',  # relative to code/
        'imgsz': 320,
        'threads': 3,
        'confidence_threshold': 0.5,
        'target_classes': [0],  # 0 = person in COCO
    },
    'safety': {
        'min_detection_area': 250,  # pixels² at camera.width x camera.height
        'edge_margin': 0.1,  # ignore boxes within 10% of the frame edges
    },
}

TRUE = {'1', 'true', 'yes', 'on'}
FALSE = {'0', 'false', 'no', 'off'}


def _bool(value) -> bool:
    if isinstance(value, bool):
        return value
    v = str(value).strip().lower()
    if v in TRUE:
        return True
    if v in FALSE:
        return False
    raise argparse.ArgumentTypeError(f"expected true/false, got {value!r}")


# name -> (env var, type, default, help). The CLI flag is --name with _ -> -.
# Defaults of None mean "use config.yaml / SIM_DEFAULTS".
SETTINGS = {
    'video':       ('ESIGHT_VIDEO', str, None, "Video file to play, or a webcam index such as 0"),
    'config':      ('ESIGHT_CONFIG', str, 'config.yaml', "config.yaml to start from"),
    'model':       ('ESIGHT_MODEL', str, None, "Model path: NCNN folder, .param, .pt, .onnx, .torchscript ..."),
    'backend':     ('ESIGHT_BACKEND', str, None, "ncnn or ultralytics (guessed from --model when unset)"),
    'device':      ('ESIGHT_DEVICE', str, None, "Ultralytics device: cpu, 0, cuda:0, mps"),
    'imgsz':       ('ESIGHT_IMGSZ', int, None, "Model input size"),
    'conf':        ('ESIGHT_CONF', float, None, "Confidence threshold"),
    'threads':     ('ESIGHT_THREADS', int, None, "CPU threads for inference"),
    'detect_fps':  ('ESIGHT_DETECT_FPS', float, 0.0,
                    "Emulate a slow device: run detection this many times per video second, "
                    "with results arriving one detection later (0 = every frame, no delay)"),
    'pi_res':      ('ESIGHT_PI_RES', _bool, True,
                    "Shrink frames to camera.width x camera.height before detection, like the Pi"),
    'speed':       ('ESIGHT_SPEED', float, 1.0, "Playback speed (1 = real time, 0 = as fast as possible)"),
    'start':       ('ESIGHT_START', float, 0.0, "Start this many seconds into the video"),
    'loop':        ('ESIGHT_LOOP', _bool, False, "Restart the video when it ends"),
    'output':      ('ESIGHT_OUTPUT', str, None, "Also write the video with the HUD to this .mp4"),
    'headless':    ('ESIGHT_HEADLESS', _bool, False, "No window (use with --output)"),
    'hud':         ('ESIGHT_HUD', str, 'bottom', "Where to draw the LED strip: bottom or top"),
    'boxes':       ('ESIGHT_BOXES', _bool, True, "Draw detection boxes and edge margins"),
    'debug':       ('ESIGHT_DEBUG', _bool, False, "Print every detection"),
    'send':        ('ESIGHT_SEND', str, None,
                    "Also send each frame's detections as detection-link messages over UDP "
                    "to an LED node: host or host:port (e.g. 192.168.1.20, or 127.0.0.1 "
                    "for led_node.py on this PC)"),
}


def load_env_file(path: Path) -> dict:
    """Parse a simple KEY=VALUE .env file (# comments, optional quotes)"""
    values = {}
    if not path.is_file():
        return values
    for line in path.read_text(encoding='utf-8').splitlines():
        line = line.strip()
        if not line or line.startswith('#') or '=' not in line:
            continue
        if line.startswith('export '):
            line = line[len('export '):]
        key, value = line.split('=', 1)
        value = value.strip()
        if len(value) >= 2 and value[0] == value[-1] and value[0] in '"\'':
            value = value[1:-1]
        else:
            value = value.split(' #', 1)[0].strip()
        values[key.strip()] = value
    return values


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="E-sight dev simulator: play a video through the detection logic "
                    "and draw the LED strip over it.",
        epilog="Every option also reads ESIGHT_<NAME> from the environment or dev/.env. "
               "Keys in the window: space pause, n step, b boxes, s screenshot, q quit.")
    parser.add_argument('video_pos', nargs='?', metavar='VIDEO', help="Same as --video")
    parser.add_argument('--env-file', help="Read settings from this .env file (default dev/.env)")
    for name, (env, typ, default, help_text) in SETTINGS.items():
        flag = '--' + name.replace('_', '-')
        if typ is _bool:
            # --loop / --no-loop
            parser.add_argument(flag, dest=name, action=argparse.BooleanOptionalAction,
                                default=None, help=f"{help_text} [{env}]")
        else:
            parser.add_argument(flag, dest=name, type=typ, default=None,
                                help=f"{help_text} [{env}]")
    parser.add_argument('--set', action='append', default=[], metavar='KEY=VALUE',
                        help="Override any config.yaml value, e.g. --set led.duration=1.0 "
                             "(repeatable) [ESIGHT_SET, separated by ;]")
    return parser


def _resolve_path(value):
    """Resolve a relative path against code/ unless it exists from the working directory"""
    if value is None:
        return None
    p = Path(value).expanduser()
    if p.is_absolute() or p.exists():
        return str(p)
    return str(CODE_DIR / p)


def _apply_override(config: dict, item: str):
    if '=' not in item:
        raise SystemExit(f"--set needs KEY=VALUE, got {item!r}")
    key, raw = item.split('=', 1)
    node = config
    parts = key.strip().split('.')
    for part in parts[:-1]:
        node = node.setdefault(part, {})
    node[parts[-1]] = yaml.safe_load(raw)


def guess_backend(model_path: str) -> str:
    p = Path(model_path)
    if p.suffix == '.param' or p.is_dir() and any(p.glob('*.param')):
        return 'ncnn'
    if p.name.endswith('_ncnn_model'):
        return 'ncnn'
    return 'ultralytics'


def load_settings(argv=None):
    """
    Returns (settings, config): the simulator's own settings and the merged
    config dict that the Pi code (detector, LED mapping, LED display) uses.
    """
    args = build_parser().parse_args(argv)

    env_file = args.env_file or os.environ.get('ESIGHT_ENV_FILE') or str(DEV_DIR / '.env')
    file_env = load_env_file(Path(env_file))

    def from_env(env):
        return os.environ.get(env, file_env.get(env))

    s = {}
    for name, (env, typ, default, _) in SETTINGS.items():
        value = getattr(args, name)
        if value is None:
            raw = from_env(env)
            value = typ(raw) if raw not in (None, '') else default
        s[name] = value
    if args.video_pos and not args.video:
        s['video'] = args.video_pos
    s['env_file'] = env_file if file_env else None

    if s['video'] is None:
        raise SystemExit("No video given. Pass a path, set ESIGHT_VIDEO, or add it to dev/.env")
    if s['video'].isdigit():
        s['video'] = int(s['video'])
    else:
        s['video'] = _resolve_path(s['video'])
        if not Path(s['video']).is_file():
            raise SystemExit(f"Video not found: {s['video']}")
    if s['hud'] not in ('bottom', 'top'):
        raise SystemExit("--hud must be bottom or top")
    if s['headless'] and not s['output']:
        raise SystemExit("--headless needs --output, or nothing would be shown or saved")

    # Start from the same config.yaml the Pi uses, plus the detection settings it no longer has
    s['config'] = _resolve_path(s['config'])
    with open(s['config'], 'r', encoding='utf-8') as f:
        config = fill_defaults(copy.deepcopy(yaml.safe_load(f)) or {}, create_default_config())
    config = fill_defaults(config, copy.deepcopy(SIM_DEFAULTS))

    det = config['detection']
    if s['model']:
        det['model_path'] = s['model']
        if not s['backend']:
            s['backend'] = guess_backend(_resolve_path(s['model']))
    det['model_path'] = _resolve_path(det['model_path'])
    # Ultralytics downloads official weights such as yolo11n.pt by name
    if not Path(det['model_path']).exists() and s['model'] and not Path(s['model']).parent.name:
        det['model_path'] = s['model']
    for name, key in (('backend', 'backend'), ('device', 'device'), ('imgsz', 'imgsz'),
                      ('conf', 'confidence_threshold'), ('threads', 'threads')):
        if s[name] is not None:
            det[key] = s[name]

    overrides = [o for o in (from_env('ESIGHT_SET') or '').split(';') if o.strip()]
    for item in overrides + args.set:
        _apply_override(config, item)

    config['mode']['test'] = True
    config['mode']['debug'] = s['debug']
    return s, config
