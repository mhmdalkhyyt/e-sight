# Spec Delta

## ADDED Requirements

### Requirement: LED node entry point
`esight.py` SHALL start the LED node (`led_node.py`), passing every argument on, and SHALL NOT import OpenCV, numpy or a model runtime. A `config.yaml` that still has the old `mode.role` key, or the old camera, detection, performance or safety sections, SHALL still load; those keys are ignored.

#### Scenario: Service starts on the Pi
- **WHEN** the service starts `esight.py`
- **THEN** the LED node runs and no camera or model is opened

#### Scenario: Old config file
- **WHEN** `config.yaml` was written for the all-on-Pi version and has `mode.role: standalone` but no `link` or `calibration` keys
- **THEN** the LED node starts with the default `link` and `calibration` settings

### Requirement: Crash-safe log
The LED node SHALL copy its console output into a rotating log file in `log.dir` whose total size stays within `(1 + log.backups) x log.max_mb`, SHALL write it to storage at least once per second and at once for errors, SHALL record Python exceptions with their traceback and native crashes with all thread stacks, SHALL start each line with UTC time in milliseconds and seconds since boot, and SHALL add a health line every `log.health_interval` seconds.

#### Scenario: Program crashes in the car
- **WHEN** the LED node dies from an unhandled exception
- **THEN** the log ends with the traceback and the last health line before it

#### Scenario: Long drive
- **WHEN** the system runs for days with logging on
- **THEN** the log folder never grows beyond the configured size

### Requirement: Log dump
`logdump.py` SHALL write one `.tar.gz` named with the host name and UTC time that holds the log folder, `config.yaml`, the e-sight service journal for this and the previous boot, the kernel log, throttling and temperature readings, and versions, and SHALL work when the program is not running.

#### Scenario: Sharing a crash
- **WHEN** MK runs `sudo python3 logdump.py` on the Pi after a crash
- **THEN** one file is written that holds the crash's log lines and the journal of the boot it happened in

## MODIFIED Requirements

### Requirement: YAML configuration
The system SHALL load settings from `config.yaml` in the working directory, or from the file given with `--config`, and SHALL fill any key the file lacks from the built-in defaults. If the file does not exist it SHALL fall back to built-in defaults that match the shipped `config.yaml`; if the file cannot be parsed it SHALL exit with a non-zero status.

#### Scenario: Missing config file
- **WHEN** `--config other.yaml` names a file that does not exist
- **THEN** the program prints a notice and runs with the default settings

#### Scenario: Missing keys
- **WHEN** the config file has no `link` section
- **THEN** the program runs with the default `link` settings

### Requirement: Launch scripts
`run.sh` SHALL refuse to start unless run as root and then run `esight.py` with hardware, activating `venv/` in the `code` folder when it exists. There is no `test.sh`: `python3 led_node.py --test` runs the LED node with a simulated strip.

#### Scenario: run.sh without sudo
- **WHEN** a non-root user runs `./run.sh`
- **THEN** it prints that sudo is required and exits with status 1

### Requirement: Start on boot
The repository SHALL ship a systemd unit that runs `esight.py` as root from `/home/pi/e-sight/code` with the virtual environment's Python, after the network and Bluetooth are up, and restarts it 10 seconds after a failure.

#### Scenario: Detector crashes
- **WHEN** the service process exits with an error
- **THEN** systemd starts it again after 10 seconds

### Requirement: Command-line overrides
The LED node's flags `--test`, `--debug`, `--transport` and `--port` SHALL override `mode.test`, `mode.debug`, `link.transport` and `link.udp_port` respectively.

#### Scenario: Debug output
- **WHEN** the LED node starts with `--debug`
- **THEN** each received scene and the LEDs it lights are printed

### Requirement: Lightweight Pi dependencies
The Pi install SHALL need only PyYAML from `requirements.txt`, plus `rpi-ws281x` for the strip and optionally `bless` with BlueZ for the Bluetooth link. OpenCV, numpy, ncnn, PyTorch and Ultralytics SHALL NOT be installed on the Pi; they live only in `requirements-dev.txt` for the PC simulator.

#### Scenario: Fresh Pi install
- **WHEN** `install.sh` runs on a Pi
- **THEN** it installs `requirements.txt` and no OpenCV, model runtime or PyTorch package

## REMOVED Requirements

### Requirement: Role selection
**Reason**: The all-on-Pi `standalone` mode was removed (step 6, started early on 2026-12-31); the Pi only runs the LED node.
**Migration**: Remove `mode.role` from `config.yaml` (it is ignored if left). The old program is at commit `23a919c`.
