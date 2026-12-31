#!/usr/bin/env python3
"""
Crash-safe logging for the Pi.

setup_logging() copies everything the program prints into a size-capped,
rotating log file, and makes sure a crash leaves a trace:

- Python exceptions (main thread and other threads) are written with their
  traceback before the program exits.
- Native crashes (segfaults in ncnn, rpi_ws281x, BlueZ bindings) are dumped
  by faulthandler into crash.log in the same folder.
- Lines are flushed at once and fsync'ed at least every second, and at once
  for warnings and errors, so a power cut in the car loses at most about a
  second of log.
- A health line every log.health_interval seconds records CPU temperature,
  throttling/undervoltage flags, load, memory and whatever the running
  program adds (the LED node adds its link counters).

Each line starts with UTC time to the millisecond and the seconds since
boot: the Pi 3B+ has no real-time clock, so in the car its wall clock may be
wrong, while seconds since boot are always consistent within a boot.

Collect everything with `python3 logdump.py`.
"""

import faulthandler
import os
import platform
import signal
import socket
import subprocess
import sys
import threading
import time
import traceback
from datetime import datetime, timezone
from pathlib import Path
from typing import Callable, Dict, List, Optional

CODE_DIR = Path(__file__).resolve().parent

_log = None  # the active LogFile
_health_sources: List[Callable[[], str]] = []


def log_dir(config: dict) -> Path:
    """The log folder from log.dir (relative paths are from code/)"""
    p = Path(config.get('log', {}).get('dir', 'logs')).expanduser()
    return p if p.is_absolute() else CODE_DIR / p


def stamp() -> str:
    """'2026-12-31T21:58:03.412Z mono=1234.567'"""
    now = datetime.now(timezone.utc)
    return f"{now.strftime('%Y-%m-%dT%H:%M:%S')}.{now.microsecond // 1000:03d}Z mono={time.monotonic():.3f}"


class LogFile:
    """A size-capped log: esight.log, rotated to esight.log.1 .. .N"""

    def __init__(self, path: Path, max_bytes: int, backups: int, sync_interval: float = 1.0):
        self.path = path
        self.max_bytes = max_bytes
        self.backups = backups
        self.sync_interval = sync_interval
        self.lock = threading.Lock()
        self._last_sync = 0.0
        self._f = open(path, 'a', encoding='utf-8', errors='replace')

    def write(self, line: str, urgent: bool = False):
        with self.lock:
            try:
                self._f.write(f"{stamp()} {line}\n")
                self._f.flush()
                now = time.monotonic()
                if urgent or now - self._last_sync >= self.sync_interval:
                    os.fsync(self._f.fileno())
                    self._last_sync = now
                if self._f.tell() > self.max_bytes:
                    self._rotate()
            except (OSError, ValueError):
                pass  # a full or read-only SD card must not stop the LEDs

    def _rotate(self):
        self._f.close()
        for i in range(self.backups - 1, 0, -1):
            src = self.path.with_name(f"{self.path.name}.{i}")
            if src.exists():
                os.replace(src, self.path.with_name(f"{self.path.name}.{i + 1}"))
        if self.backups > 0:
            os.replace(self.path, self.path.with_name(f"{self.path.name}.1"))
        else:
            self.path.unlink()
        self._f = open(self.path, 'a', encoding='utf-8', errors='replace')

    def sync(self):
        with self.lock:
            try:
                self._f.flush()
                os.fsync(self._f.fileno())
            except (OSError, ValueError):
                pass


class _Tee:
    """
    Passes writes to the console and copies whole lines to the log.

    Lines that redraw themselves with a carriage return (the FPS counter, the
    simulated LED bar) are left out of the file; they would fill it in minutes.
    """

    URGENT = ('❌', '⚠', 'Traceback', 'Error', 'error')

    def __init__(self, stream, log: LogFile, prefix: str = ''):
        self.stream = stream
        self.log = log
        self.prefix = prefix
        self._buf = ''

    def write(self, text: str):
        try:
            n = self.stream.write(text)
        except Exception:
            n = len(text)
        self._buf += text
        while '\n' in self._buf:
            line, self._buf = self._buf.split('\n', 1)
            if '\r' in line:
                line = line.rsplit('\r', 1)[1]  # keep only what follows the last redraw
                if line.startswith('[LED]') or line.startswith('FPS:'):
                    continue
            if line.strip():
                self.log.write(self.prefix + line, urgent=any(u in line for u in self.URGENT))
        if len(self._buf) > 4096:  # endless \r redraws without a newline
            self._buf = self._buf.rsplit('\r', 1)[-1][-512:]
        return n

    def flush(self):
        try:
            self.stream.flush()
        except Exception:
            pass

    def __getattr__(self, name):
        return getattr(self.stream, name)


def add_health(source: Callable[[], str]):
    """Register a function whose text is added to every health line"""
    _health_sources.append(source)


def log_event(text: str, urgent: bool = False):
    """Write a line to the log file only (not the console)"""
    if _log:
        _log.write(text, urgent)


def _read(path: str) -> Optional[str]:
    try:
        with open(path) as f:
            return f.read().strip()
    except OSError:
        return None


def _run(cmd: List[str], timeout: float = 2.0) -> Optional[str]:
    try:
        return subprocess.run(cmd, capture_output=True, text=True, timeout=timeout).stdout.strip()
    except (OSError, subprocess.SubprocessError):
        return None


_THROTTLED_SYSFS = '/sys/devices/platform/soc/soc:firmware/get_throttled'
_throttled_cache = (0.0, None)


def read_throttled(max_age: float = 10.0) -> Optional[int]:
    """
    The Pi firmware's throttle bits (0x1 undervoltage now, 0x2 frequency
    capped, 0x4 throttled, 0x8 soft temperature limit; 0x10000 and up: the
    same since boot), or None off a Pi. Reads sysfs when the kernel has it,
    otherwise runs vcgencmd at most every max_age seconds.
    """
    global _throttled_cache
    raw = _read(_THROTTLED_SYSFS)
    if raw:
        try:
            return int(raw, 16)
        except ValueError:
            pass
    t, value = _throttled_cache
    if time.monotonic() - t >= max_age:
        out = _run(['vcgencmd', 'get_throttled'])
        try:
            value = int(out.split('=')[1], 16) if out and '=' in out else None
        except ValueError:
            value = None
        _throttled_cache = (time.monotonic(), value)
    return value


def read_cpu_temp() -> Optional[float]:
    """CPU temperature in degrees C, or None"""
    raw = _read('/sys/class/thermal/thermal_zone0/temp')
    return int(raw) / 1000 if raw and raw.lstrip('-').isdigit() else None


def health_line() -> str:
    """CPU temperature, throttle flags, load, memory and registered sources"""
    parts = []
    temp = read_cpu_temp()
    if temp is not None:
        parts.append(f"temp={temp:.1f}C")
    throttled = read_throttled(max_age=0)  # 0x50005 = undervoltage now and since boot
    if throttled is not None:
        parts.append(f"throttled={throttled:#x}")
    if hasattr(os, 'getloadavg'):
        parts.append("load={:.2f}/{:.2f}/{:.2f}".format(*os.getloadavg()))
    status = _read('/proc/self/status')
    if status:
        for line in status.splitlines():
            if line.startswith('VmRSS:'):
                parts.append(f"rss={int(line.split()[1]) // 1024}MB")
    mem = _read('/proc/meminfo')
    if mem:
        for line in mem.splitlines():
            if line.startswith('MemAvailable:'):
                parts.append(f"mem_avail={int(line.split()[1]) // 1024}MB")
    for source in _health_sources:
        try:
            parts.append(source())
        except Exception as e:
            parts.append(f"health source failed: {e}")
    return "health " + " ".join(parts)


def _health_loop(interval: float):
    while True:
        time.sleep(interval)
        log_event(health_line())


def _git_version() -> str:
    return _run(['git', '-C', str(CODE_DIR), 'describe', '--always', '--dirty', '--tags']) or 'unknown'


def setup_logging(config: dict, program: str) -> Optional[Path]:
    """
    Start logging for this process. Safe to call once; returns the log folder,
    or None when log.enabled is false or the folder can't be written.
    """
    global _log
    cfg = config.get('log', {})
    if _log or not cfg.get('enabled', True):
        return None
    folder = log_dir(config)
    try:
        folder.mkdir(parents=True, exist_ok=True)
        _log = LogFile(folder / 'esight.log', int(float(cfg.get('max_mb', 2)) * 1024 * 1024),
                       int(cfg.get('backups', 4)))
    except OSError as e:
        print(f"⚠️  Logging to {folder} is off: {e}", file=sys.stderr)
        return None

    # Native crashes: faulthandler writes all thread stacks here
    try:
        crash_path = folder / 'crash.log'
        if crash_path.exists() and crash_path.stat().st_size > 512 * 1024:
            os.replace(crash_path, folder / 'crash.log.1')  # keep it bounded too
        crash = open(crash_path, 'a', encoding='utf-8')
        crash.write(f"\n=== {stamp()} {program} pid {os.getpid()} started\n")
        crash.flush()
        faulthandler.enable(file=crash, all_threads=True)
    except OSError:
        pass

    boot_id = _read('/proc/sys/kernel/random/boot_id') or '-'
    uptime = (_read('/proc/uptime') or '0').split()[0]
    _log.write(f"===== start {program} pid={os.getpid()} version={_git_version()} "
               f"host={socket.gethostname()} boot={boot_id[:8]} uptime={uptime}s "
               f"python={platform.python_version()} role={config.get('mode', {}).get('role')} "
               f"test={config.get('mode', {}).get('test')} argv={' '.join(sys.argv[1:])}", urgent=True)
    if not Path('/sys/class/rtc/rtc0').exists():
        _log.write("note: no real-time clock; wall time may be wrong until NTP syncs, "
                   "use mono= and link seq to line up logs")

    sys.stdout = _Tee(sys.stdout, _log)
    sys.stderr = _Tee(sys.stderr, _log, prefix='[stderr] ')

    def excepthook(exc_type, exc, tb):
        if not issubclass(exc_type, KeyboardInterrupt):
            _log.write("CRASH " + ''.join(traceback.format_exception(exc_type, exc, tb)).rstrip()
                       .replace('\n', '\n    '), urgent=True)
        traceback.print_exception(exc_type, exc, tb, file=sys.__stderr__)

    def thread_excepthook(args):
        _log.write(f"CRASH in thread {args.thread.name if args.thread else '?'}: " +
                   ''.join(traceback.format_exception(args.exc_type, args.exc_value, args.exc_traceback))
                   .rstrip().replace('\n', '\n    '), urgent=True)

    sys.excepthook = excepthook
    threading.excepthook = thread_excepthook

    # systemctl stop / shutdown sends SIGTERM: exit through the normal cleanup
    # (LEDs off, exit line in the log) instead of dying on the spot
    def on_sigterm(signum, frame):
        _log.write("SIGTERM received, stopping", urgent=True)
        raise SystemExit(143)

    try:
        signal.signal(signal.SIGTERM, on_sigterm)
    except (ValueError, OSError):  # not the main thread, or not supported
        pass

    import atexit

    def at_exit():
        _log.write(f"===== exit {program} pid={os.getpid()} " + health_line(), urgent=True)

    atexit.register(at_exit)

    interval = float(cfg.get('health_interval', 30))
    if interval > 0:
        _log.write(health_line())
        threading.Thread(target=_health_loop, args=(interval,), daemon=True, name='health').start()
    return folder


def health_text(values: Dict[str, object]) -> str:
    """'a=1 b=2' from a dict, for add_health sources"""
    return " ".join(f"{k}={v}" for k, v in values.items())
