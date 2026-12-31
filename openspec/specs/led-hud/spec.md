# led-hud Specification

## Purpose
Show where a detected person is by lighting one LED on a 60-LED WS281x strip used as a dashboard heads-up display, either on real hardware or in a terminal simulator. Describes `code/led_display.py`, the LED setup in `code/detection.py`, `code/led_simulator.py` and `code/interface.py` on master.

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
The system SHALL light every target LED currently shown in `colors.target` and the immediate neighbours of each (when inside the strip and not themselves targets) in `colors.neighbor` scaled by `colors.neighbor_dimming`. All other LEDs SHALL be off.

#### Scenario: Person at the strip's left end
- **WHEN** index 0 is shown
- **THEN** LED 0 lights in the target colour, LED 1 lights in the dimmed neighbour colour, and no LED left of 0 is addressed

### Requirement: Latest detections, non-blocking
Each frame the detection loop SHALL hand the display the LED indices of that frame without waiting for the strip. An index SHALL stay lit until `led.duration` seconds after the last frame that contained it, and several indices SHALL be lit at the same time. A background render thread SHALL write the strip only when the set of lit LEDs changes. Indices outside `0..led.count-1` SHALL be ignored.

#### Scenario: Several people in one frame
- **WHEN** one frame contains detections at indices 10 and 40
- **THEN** both LEDs (with their neighbours) are lit at the same time while detection continues

#### Scenario: Person leaves the scene
- **WHEN** index 10 was last seen more than `led.duration` seconds ago
- **THEN** LED 10 and its neighbours are off, so the HUD never shows a stale pedestrian

### Requirement: LED failure stops the program
If writing to the strip fails 3 times in a row, the system SHALL report the error, stop detection, turn off the strip as far as possible and exit with a non-zero status, so a dead HUD is never mistaken for an empty road.

#### Scenario: Strip disconnected while running
- **WHEN** three consecutive strip writes raise an error
- **THEN** the program prints the LED error and exits with status 1

### Requirement: Strip cleared on exit
On shutdown, including Ctrl+C, the system SHALL stop the render thread and turn every LED off.

#### Scenario: User stops the program
- **WHEN** the user presses Ctrl+C
- **THEN** all LEDs are off when the program exits

### Requirement: Manual strip test
`interface.py <index> [seconds]` SHALL light one LED with its neighbours on real hardware using built-in defaults (60 LEDs, GPIO 18, brightness 5), so the wiring can be checked without the detector.

#### Scenario: Invalid index
- **WHEN** the index is outside 0..59
- **THEN** the script prints an error and exits with a non-zero status
