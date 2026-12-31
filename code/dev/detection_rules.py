#!/usr/bin/env python3
"""
Safety filters and box-to-LED mapping for the Python dev simulator.

These were the decision rules of the old all-on-Pi program (detection.py,
removed when the Pi became an LED node only; see docs/HISTORY.md). The Python
simulator still uses them. They go away when the shared Kotlin simulator
replaces it.
"""


def rejection_reason(x1: float, y1: float, x2: float, y2: float, conf: float,
                     frame_width: int, frame_height: int, config: dict):
    """
    Check a detection against the safety criteria
    
    Args:
        x1, y1, x2, y2: Bounding box corners in frame pixels
        conf: Detection confidence
        frame_width: Frame width
        frame_height: Frame height
        config: Configuration dict
    
    Returns:
        None if the detection is valid, otherwise why it was rejected
        ("area", "edge" or "confidence")
    """
    # Check minimum area
    area = (x2 - x1) * (y2 - y1)
    if area < config['safety']['min_detection_area']:
        return "area"
    
    # Check edge margin
    margin = config['safety']['edge_margin']
    margin_x = frame_width * margin
    margin_y = frame_height * margin
    
    if (x1 < margin_x or x2 > frame_width - margin_x or
        y1 < margin_y or y2 > frame_height - margin_y):
        return "edge"
    
    # Check confidence
    if conf < config['detection']['confidence_threshold']:
        return "confidence"
    
    return None


def is_valid_detection(x1: float, y1: float, x2: float, y2: float, conf: float,
                       frame_width: int, frame_height: int, config: dict) -> bool:
    """True if the detection meets the safety criteria (see rejection_reason)"""
    return rejection_reason(x1, y1, x2, y2, conf, frame_width, frame_height, config) is None


def led_index_for(center_x: float, frame_width: int, config: dict) -> int:
    """Map a horizontal position in the frame to an LED index on the strip"""
    return int(center_x / frame_width * (config['led']['count'] - 1))


def map_detections_to_leds(detections, frame_width: int, frame_height: int, config: dict):
    """
    Apply the safety filters and map each detection to an LED.

    This is the whole detection-to-LED decision of the old all-on-Pi program,
    kept for the Python dev simulator (dev/simulate.py).

    Returns:
        List of (x1, y1, x2, y2, conf, led_idx); led_idx is None for
        detections the safety filters rejected.
    """
    mapped = []
    for x1, y1, x2, y2, conf in detections:
        led_idx = None
        if is_valid_detection(x1, y1, x2, y2, conf, frame_width, frame_height, config):
            led_idx = led_index_for((x1 + x2) / 2, frame_width, config)
        mapped.append((x1, y1, x2, y2, conf, led_idx))
    return mapped
