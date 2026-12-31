#!/usr/bin/env python3
"""
E-sight entry point on the Pi, used by run.sh and e-sight.service.

The phone (or the PC simulator) detects pedestrians and sends their
directions; the Pi only lights the LEDs, so this starts the LED node
(led_node.py). Every argument is passed on, so `sudo python3 esight.py --debug`
works.

The old all-on-Pi mode (camera + detection on the Pi, mode.role "standalone")
was removed; see docs/HISTORY.md. A config.yaml that still has mode.role is
accepted and the key is ignored.
"""

import led_node


def main():
    led_node.main()


if __name__ == "__main__":
    main()
