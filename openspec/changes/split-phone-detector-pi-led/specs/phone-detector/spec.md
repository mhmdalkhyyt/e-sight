# Spec Delta

## Purpose

Describes the Android app that turns the phone's camera into the pedestrian detector for e-sight and sends tracked people to the LED node.

## ADDED Requirements

### Requirement: On-device detection
The app SHALL capture frames from the phone's rear camera and detect people on the device, without sending images off the phone.

#### Scenario: No network
- **WHEN** the phone has no mobile data or Wi-Fi internet
- **THEN** detection and sending to the LED node work as normal

### Requirement: Confirmed tracks only
The app SHALL track detections across frames and SHALL report a person only after the person has been seen in at least `confirm_frames` (default 2) of the last 3 processed frames.

#### Scenario: Single-frame false positive
- **WHEN** a person-like box appears in one frame only
- **THEN** no target is sent for it

### Requirement: Bearing output
The app SHALL convert each tracked person's box centre to a bearing in degrees using the camera's horizontal field of view and a stored yaw offset.

#### Scenario: Person straight ahead after calibration
- **WHEN** the yaw offset has been calibrated and a person is centred on the calibration point
- **THEN** the reported bearing is within 1 degree of 0

### Requirement: Runs beside Android Auto
Once started while visible, the app SHALL keep detecting and sending while another app such as Android Auto is in front or the phone screen is off, and SHALL show a persistent notification while it does.

#### Scenario: Driver switches to navigation
- **WHEN** detection is running and Android Auto takes over the phone
- **THEN** messages keep arriving at the LED node at the configured rate

### Requirement: Thermal protection
The app SHALL lower its frame rate, then switch to a lighter model, as the phone's thermal headroom drops, and SHALL set the degraded flag in its messages while doing so.

#### Scenario: Phone heats up
- **WHEN** the system reports moderate thermal status
- **THEN** the frame rate steps down and messages carry the degraded flag
