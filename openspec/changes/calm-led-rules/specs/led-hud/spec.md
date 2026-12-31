# Spec Delta

## MODIFIED Requirements

### Requirement: Target and neighbour pattern
The system SHALL light every bright target LED currently shown in `colors.target` and its immediate neighbours (when inside the strip and not themselves targets) in `colors.neighbor` scaled by `colors.neighbor_dimming`. Every dim target LED SHALL light in `colors.seen`, without neighbours. All other LEDs SHALL be off.

#### Scenario: Person at the strip's left end
- **WHEN** index 0 is shown at bright level
- **THEN** LED 0 lights in the target colour, LED 1 lights in the dimmed neighbour colour, and no LED left of 0 is addressed

#### Scenario: Dim and bright together
- **WHEN** index 10 is shown dim and index 40 bright
- **THEN** LED 10 lights in the seen colour alone, and LEDs 39 to 41 light as the bright pattern

#### Scenario: Old detector without levels
- **WHEN** targets arrive without a level, as in detection link version 1
- **THEN** they are shown at bright level, as before this change

## ADDED Requirements

### Requirement: Fade-out
When a target leaves the scene, its LEDs SHALL fade to off over `led.fade_ms` (default 150 ms) instead of switching off at once; the fade SHALL end no later than the target's time-to-live and SHALL be skipped when the link times out or the strip is cleared.

#### Scenario: Person no longer reported
- **WHEN** a bright target is absent from the next scene
- **THEN** its LEDs dim over 150 ms and are off after it

#### Scenario: Link lost
- **WHEN** no valid message arrives for `link.timeout`
- **THEN** every target LED is off immediately, without a fade
