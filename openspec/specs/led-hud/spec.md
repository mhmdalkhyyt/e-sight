# led-hud Specification

## Purpose
Show where a detected person is by lighting one LED on a 60-LED WS281x strip used as a dashboard heads-up display, either on real hardware or in a terminal simulator. Describes `code/detection.py` (LED worker), `code/led_simulator.py` and `code/interface.py` on master (gen2).

## Requirements

### Requirement: Hardware strip output
Outside test mode the system SHALL drive the strip in-process through `rpi_ws281x` using the `led` settings (count, GPIO pin, frequency, DMA channel, invert, brightness, channel).

#### Scenario: LED library missing
- **WHEN** not in test mode and `rpi_ws281x` cannot be imported
- **THEN** the program prints an error that suggests `--test` and exits with a non-zero status

#### Scenario: Strip cannot be initialised
- **WHEN** the strip fails to start, for example without root access to GPIO
- **THEN** the program prints an error that suggests sudo and exits with a non-zero status

### Requirement: Simulated strip output
In test mode the system SHALL use `LEDSimulator`, which accepts the same calls as the hardware strip (`begin`, `numPixels`, `setPixelColor`, `show`) and prints the lit LEDs as a one-line text bar in the terminal.

#### Scenario: Running on a PC
- **WHEN** the program starts with `--test`
- **THEN** no GPIO access is attempted and lit LEDs appear in the terminal

### Requirement: Target and neighbour pattern
For each queued index the system SHALL light the target LED in `colors.target` and its immediate neighbours (when inside the strip) in `colors.neighbor` scaled by `colors.neighbor_dimming`, keep them lit for `led.duration` seconds, then turn those LEDs off.

#### Scenario: Person at the strip's left end
- **WHEN** index 0 is queued
- **THEN** LED 0 lights in the target colour, LED 1 lights in the dimmed neighbour colour, and no LED left of 0 is addressed

### Requirement: Non-blocking LED updates
LED updates SHALL run on a background worker thread fed by a queue so the detection loop never waits for the LED on-time. Indices outside `0..led.count-1` SHALL be ignored.

#### Scenario: Several people in one frame
- **WHEN** two detections queue indices 10 and 40 in the same frame
- **THEN** the worker shows them one after the other, each for `led.duration`, while detection continues

### Requirement: Strip cleared on exit
On shutdown, including Ctrl+C, the system SHALL stop the LED worker and turn every LED off.

#### Scenario: User stops the program
- **WHEN** the user presses Ctrl+C
- **THEN** all LEDs are off when the program exits

### Requirement: Manual strip test
`interface.py <index> [seconds]` SHALL light one LED with its neighbours on real hardware using built-in defaults (60 LEDs, GPIO 18, brightness 5), so the wiring can be checked without the detector.

#### Scenario: Invalid index
- **WHEN** the index is outside 0..59
- **THEN** the script prints an error and exits with a non-zero status
