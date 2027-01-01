# Spec Delta

## Purpose

Defines the message a detector node (the phone app or the PC simulator) sends to an LED node (the Pi), how often it is sent, how long its content is valid, and which transports carry it.

## ADDED Requirements

### Requirement: Target urgency level
Version 2 scene messages SHALL carry, for each target, a level: 0 = seen (dim), 1 = warn (bright); other values are reserved and SHALL be shown as warn. An LED node SHALL accept versions 1 and 2, and SHALL show version 1 targets as warn.

#### Scenario: Mixed levels
- **WHEN** a version 2 message lists track 3 at level 0 and track 5 at level 1
- **THEN** the LED node shows track 3 dim and track 5 bright

#### Scenario: Older phone app
- **WHEN** the LED node receives a version 1 message
- **THEN** it shows every target bright, as before

#### Scenario: Message size with levels
- **WHEN** a version 2 message holds 8 targets
- **THEN** its encoded size is at most 64 bytes

### Requirement: Detector sends the version the node supports
The detector SHALL send version 2 only when `link.version` is 2 (default 2 once the LED node release that reads version 2 is out), and SHALL log the version it sends at start-up.

#### Scenario: Pi not yet updated
- **WHEN** MK sets `link.version` to 1 on the phone
- **THEN** the phone sends version 1 messages and the Pi lights every shown target bright
