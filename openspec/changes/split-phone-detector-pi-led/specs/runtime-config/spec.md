# Spec Delta

## ADDED Requirements

### Requirement: Role selection
`esight.py` SHALL read `mode.role` from the config (or `--role` for one run) and start `detection.py` for `standalone` (the default) or `led_node.py` for `led_node`, passing every other argument on, and SHALL import only the chosen program's modules so the LED node does not load OpenCV or the detector.

#### Scenario: Pi switched to LED node
- **WHEN** `config.yaml` sets `mode.role: led_node` and the service starts
- **THEN** the LED node runs and no camera is opened

#### Scenario: Old config file
- **WHEN** `config.yaml` has no `mode.role`, `link` or `calibration` keys
- **THEN** the defaults are used and the standalone detector starts as before

### Requirement: Crash-safe log
Both programs SHALL copy their console output into a rotating log file in `log.dir` whose total size stays within `(1 + log.backups) x log.max_mb`, SHALL write it to storage at least once per second and at once for errors, SHALL record Python exceptions with their traceback and native crashes with all thread stacks, SHALL start each line with UTC time in milliseconds and seconds since boot, and SHALL add a health line every `log.health_interval` seconds.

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
`test.sh [video]` SHALL run the detector in test and debug mode, using the given video file or the default camera. `run.sh` SHALL refuse to start unless run as root and then run `esight.py` with hardware, which starts the program `mode.role` selects. Both SHALL activate `venv/` in the `code` folder when it exists.

#### Scenario: run.sh without sudo
- **WHEN** a non-root user runs `./run.sh`
- **THEN** it prints that sudo is required and exits with status 1

### Requirement: Start on boot
The repository SHALL ship a systemd unit that runs `esight.py` as root from `/home/pi/e-sight/code` with the virtual environment's Python, after the network and Bluetooth are up, and restarts it 10 seconds after a failure.

#### Scenario: Detector crashes
- **WHEN** the service process exits with an error
- **THEN** systemd starts it again after 10 seconds
