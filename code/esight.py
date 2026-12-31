#!/usr/bin/env python3
"""
E-sight entry point: starts the program that mode.role in config.yaml asks for.

    standalone  camera + detection on the Pi (detection.py), the default
    led_node    the phone or PC detects; the Pi only lights the LEDs (led_node.py)

Every other argument is passed on, so `sudo python3 esight.py --debug` works
for both. `--role` overrides the config for one run. Only the chosen
program's modules are imported, so the LED node never loads OpenCV.
"""

import argparse
import sys

from esight_config import load_config


def main():
    parser = argparse.ArgumentParser(add_help=False)
    parser.add_argument('--config', default='config.yaml')
    parser.add_argument('--role', choices=['standalone', 'led_node'])
    args, rest = parser.parse_known_args()

    role = args.role or load_config(args.config)['mode'].get('role', 'standalone')
    sys.argv = [sys.argv[0], '--config', args.config] + rest
    if role == 'led_node':
        import led_node
        led_node.main()
    elif role == 'standalone':
        import detection
        detection.main()
    else:
        raise SystemExit(f"Unknown mode.role {role!r} (use 'standalone' or 'led_node')")


if __name__ == "__main__":
    main()
