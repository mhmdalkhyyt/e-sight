# Spec Delta

## ADDED Requirements

### Requirement: Remote input mode
When configured as an LED node, the system SHALL take targets from detection-link messages instead of a local camera, and each message SHALL replace the set of shown targets.

#### Scenario: New scene arrives
- **WHEN** the shown targets are at LEDs 10 and 40 and a message arrives with one target that maps to LED 25
- **THEN** only LED 25 and its neighbours are lit after that message is rendered

### Requirement: Bearing to LED calibration
The LED node SHALL map a bearing to an LED index by linear interpolation over calibration points from `calibration.points`, defaulting to a straight line across `calibration.fov_degrees` centred on the strip, and SHALL ignore bearings outside the calibrated range.

#### Scenario: Uncalibrated default
- **WHEN** no calibration points are set, the FOV is 60 degrees and the strip has 60 LEDs
- **THEN** a bearing of 0 lights LED 29 or 30 and a bearing of -30 lights LED 0

### Requirement: Target expiry
The LED node SHALL turn off a target no later than the message's time-to-live after the message that last contained it was received.

#### Scenario: Messages stop mid-scene
- **WHEN** the last message showed a target with a 300 ms time-to-live and no further message arrives
- **THEN** the target's LEDs are off within 300 ms of that message

### Requirement: Link-loss fail-safe
If no valid message arrives for `link.timeout`, the LED node SHALL turn every target LED off, and after `link.idle_after` SHALL show a single dim idle marker so the driver can tell the system is not detecting.

#### Scenario: Phone app is closed
- **WHEN** messages stop for 2 seconds
- **THEN** no target LED is lit and only the idle marker shows

#### Scenario: Link comes back
- **WHEN** valid messages resume after an outage
- **THEN** the idle marker turns off and targets are shown from the newest message
