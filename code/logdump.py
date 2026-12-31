#!/usr/bin/env python3
"""
Bundle everything needed to debug a crash into one file to share.

    python3 logdump.py               # writes esight-logs-<host>-<UTC time>.tar.gz in code/
    python3 logdump.py --out /boot   # somewhere else (the boot partition is readable on a PC)

Collects the e-sight log folder (esight.log + rotated files + crash.log),
config.yaml, the systemd journal of the e-sight service for this and the
previous boot (when journald keeps them), the kernel log, undervoltage and
temperature readings, and versions. Run it with sudo on the Pi to get the
journal and kernel log. Works without the program running, and on a PC.
"""

import argparse
import io
import platform
import socket
import subprocess
import sys
import tarfile
import time
from datetime import datetime, timezone
from pathlib import Path

from esight_config import load_config
from esight_log import CODE_DIR, health_line, log_dir

COMMANDS = {
    'journal-this-boot.txt': ['journalctl', '-u', 'e-sight', '-b', '0', '--no-pager', '-o', 'short-iso-precise'],
    'journal-previous-boot.txt': ['journalctl', '-u', 'e-sight', '-b', '-1', '--no-pager', '-o', 'short-iso-precise'],
    'boots.txt': ['journalctl', '--list-boots', '--no-pager'],
    'kernel.txt': ['dmesg', '-T'],
    'service-status.txt': ['systemctl', 'status', 'e-sight', '--no-pager'],
    'throttled.txt': ['vcgencmd', 'get_throttled'],
    'temp.txt': ['vcgencmd', 'measure_temp'],
    'git.txt': ['git', '-C', str(CODE_DIR), 'log', '-3', '--oneline', '--decorate'],
    'pip-freeze.txt': [sys.executable, '-m', 'pip', 'freeze'],
    'bluetooth.txt': ['hciconfig', '-a'],
    'network.txt': ['ip', '-brief', 'addr'],
    'disk.txt': ['df', '-h'],
}


def run(cmd, timeout=15.0) -> str:
    try:
        r = subprocess.run(cmd, capture_output=True, text=True, timeout=timeout)
        return r.stdout + (f"\n[stderr]\n{r.stderr}" if r.stderr.strip() else "")
    except FileNotFoundError:
        return f"(not available: {cmd[0]})\n"
    except (OSError, subprocess.SubprocessError) as e:
        return f"(failed: {e})\n"


def add_text(tar: tarfile.TarFile, name: str, text: str):
    data = text.encode('utf-8', errors='replace')
    info = tarfile.TarInfo(name)
    info.size = len(data)
    info.mtime = int(time.time())
    tar.addfile(info, io.BytesIO(data))


def main(argv=None):
    parser = argparse.ArgumentParser(description="Collect e-sight logs and system info into one .tar.gz")
    parser.add_argument('--config', default=str(CODE_DIR / 'config.yaml'))
    parser.add_argument('--out', default=str(CODE_DIR), help="Folder to write the dump to")
    args = parser.parse_args(argv)

    config = load_config(args.config)
    folder = log_dir(config)
    now = datetime.now(timezone.utc)
    name = f"esight-logs-{socket.gethostname()}-{now.strftime('%Y%m%dT%H%M%SZ')}"
    out = Path(args.out) / f"{name}.tar.gz"
    out.parent.mkdir(parents=True, exist_ok=True)

    with tarfile.open(out, 'w:gz') as tar:
        files = sorted(folder.glob('*.log*')) if folder.is_dir() else []
        for f in files:
            tar.add(str(f), arcname=f"{name}/logs/{f.name}")
        cfg = Path(args.config)
        if cfg.is_file():
            tar.add(str(cfg), arcname=f"{name}/config.yaml")
        summary = [
            f"dump time (UTC): {now.isoformat()}",
            f"host: {socket.gethostname()}  python: {platform.python_version()}  {platform.platform()}",
            f"model: {(Path('/proc/device-tree/model').read_text(errors='replace').strip(chr(0)) if Path('/proc/device-tree/model').exists() else '-')}",
            f"uptime: {Path('/proc/uptime').read_text().split()[0] + ' s' if Path('/proc/uptime').exists() else '-'}",
            f"log folder: {folder} ({len(files)} files)",
            health_line(),
            "throttled bits: 0x1 undervoltage now, 0x2 freq capped, 0x4 throttled, 0x8 temp limit; "
            "0x10000.. the same since boot",
        ]
        add_text(tar, f"{name}/summary.txt", "\n".join(summary) + "\n")
        for fname, cmd in COMMANDS.items():
            add_text(tar, f"{name}/{fname}", f"$ {' '.join(cmd)}\n" + run(cmd))

    size = out.stat().st_size
    print(f"✅ Wrote {out} ({size / 1024:.0f} KB, {len(files)} log files)")
    if not folder.is_dir() or not files:
        print(f"⚠️  No log files found in {folder}")
    print("Copy it off the Pi with, from your PC:")
    print(f"   scp pi@{socket.gethostname()}.local:{out} .")


if __name__ == '__main__':
    main()
