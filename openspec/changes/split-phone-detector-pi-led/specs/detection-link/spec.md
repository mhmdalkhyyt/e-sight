# Spec Delta

## Purpose

Defines the message a detector node (the phone app or the PC simulator) sends to an LED node (the Pi), how often it is sent, how long its content is valid, and which transports carry it.

## ADDED Requirements

### Requirement: Scene message content
Each message SHALL carry a protocol version, a sequence number, a time-to-live in milliseconds, status flags, and the complete list of currently tracked people, up to 8, each with a track id, a bearing in tenths of a degree relative to straight ahead (negative is left), an angular width, and a confidence.

#### Scenario: Two people in view
- **WHEN** the detector tracks two confirmed people at -12.5 and +3.0 degrees
- **THEN** the message lists exactly those two targets with bearings -125 and 30

#### Scenario: More than 8 people
- **WHEN** 11 people are tracked
- **THEN** the message carries the 8 with the highest priority (nearest to straight ahead first) and sets an overflow flag

### Requirement: Whole-scene semantics
Each message SHALL describe the whole current scene: a target absent from the newest message is no longer present.

#### Scenario: Person leaves the view
- **WHEN** a message lists track 4 and the next message does not
- **THEN** a receiver treats track 4 as gone as soon as the next message arrives

### Requirement: Send rate and heartbeat
The detector SHALL send one message per processed frame and SHALL send an empty message at least every 200 ms when it has nothing to report and is healthy.

#### Scenario: Empty road
- **WHEN** no person is detected for 5 seconds while the detector is healthy
- **THEN** at least 25 empty messages are sent in that time

### Requirement: Silence when unhealthy
The detector SHALL stop sending, rather than repeat old data, when the camera has delivered no new frame for longer than the time-to-live or the model fails.

#### Scenario: Camera stalls
- **WHEN** the camera delivers no frame for 1 second
- **THEN** no message is sent until frames resume

### Requirement: Versioning
A receiver SHALL ignore messages whose major protocol version it does not support and SHALL report the mismatch once in its log.

#### Scenario: Newer phone app
- **WHEN** the LED node supporting version 1 receives a version 2 message
- **THEN** it does not light any LED from it and logs one version-mismatch line

### Requirement: Transports
The same message bytes SHALL be carried over Bluetooth Low Energy (a GATT characteristic written without response) in the car and over UDP for development, with a maximum encoded size that fits one BLE packet at the negotiated MTU.

#### Scenario: Development at the desk
- **WHEN** the PC simulator sends to the Pi's IP over UDP
- **THEN** the Pi's LED node shows the same LEDs it would for the same message over BLE

#### Scenario: Message size
- **WHEN** a message holds 8 targets
- **THEN** its encoded size is at most 64 bytes

### Requirement: LED node status report
The LED node SHALL send a status message to the detector once a second, over the same transport, holding whether the link is up, the idle marker, LED strip errors, simulated strip, undervoltage and throttling, the last sequence number shown, the received rate, counts of lost, out-of-order and invalid messages, CPU temperature, seconds since boot and which target LEDs are lit.

#### Scenario: Debug screen on the phone
- **WHEN** the phone is connected and sending at 30 messages per second
- **THEN** within 2 seconds it receives a status showing link up and a rate close to 30

#### Scenario: Pi power supply too weak
- **WHEN** the Pi firmware reports undervoltage
- **THEN** the next status message has the undervoltage flag set
