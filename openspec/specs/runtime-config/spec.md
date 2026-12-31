# runtime-config Specification

## Purpose
How the detector is configured, started and run on the Raspberry Pi and on a development PC. Describes `code/config.yaml`, the argument handling in `code/detection.py`, and the scripts `install.sh`, `test.sh`, `run.sh` and `e-sight.service` on master. **Being replaced:** the open change `split-phone-detector-pi-led` removes the all-on-Pi parts of this spec (step 6 code removal done 2026-12-31); read its delta spec for the current behaviour until the change is archived.

## Requirements

### Requirement: YAML configuration
The system SHALL load settings from `config.yaml` in the working directory, or from the file given with `--config`. If the file does not exist it SHALL fall back to built-in defaults that match the shipped `config.yaml`; if the file cannot be parsed it SHALL exit with a non-zero status.

#### Scenario: Missing config file
- **WHEN** `--config other.yaml` names a file that does not exist
- **THEN** the program prints a notice and runs with the default settings

### Requirement: Command-line overrides
The flags `--test`, `--debug` and `--video <path>` SHALL override `mode.test`, `mode.debug` and `camera.source` respectively.

#### Scenario: Debug output
- **WHEN** the program starts with `--debug`
- **THEN** each accepted detection and each queued LED index is printed

### Requirement: Launch scripts
`test.sh [video]` SHALL run the detector in test and debug mode, using the given video file or the default camera. `run.sh` SHALL refuse to start unless run as root and then run the detector with hardware. Both SHALL activate `venv/` in the `code` folder when it exists.

#### Scenario: run.sh without sudo
- **WHEN** a non-root user runs `./run.sh`
- **THEN** it prints that sudo is required and exits with status 1

### Requirement: Start on boot
The repository SHALL ship a systemd unit that runs `detection.py` as root from `/home/pi/e-sight/code` with the virtual environment's Python and restarts it 10 seconds after a failure.

#### Scenario: Detector crashes
- **WHEN** the service process exits with an error
- **THEN** systemd starts it again after 10 seconds

### Requirement: Lightweight Pi dependencies
The Pi install SHALL NOT need PyTorch: `requirements.txt` lists only numpy, `opencv-python-headless` and PyYAML, the ncnn runtime is installed with `pip install --no-deps` so it does not pull in GUI OpenCV, and the default model `yolo11n_320_ncnn_model` ships in the repository. PyTorch and Ultralytics SHALL live only in `requirements-ultralytics.txt` and `requirements-dev.txt`.

#### Scenario: Fresh Pi install
- **WHEN** `install.sh` runs on a Pi
- **THEN** it installs `requirements.txt` and ncnn without dependencies, and no PyTorch package is installed
