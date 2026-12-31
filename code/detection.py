#!/usr/bin/env python3
"""
E-sight Human Detection System
Detects humans using YOLO and displays their position on LED strip
"""

import os
import sys
import cv2
import time
import argparse
from pathlib import Path

from camera import LatestFrameCamera
from detector import create_detector, draw_detections
from esight_config import load_config, create_default_config  # noqa: F401 (re-exported)
from esight_log import add_health, setup_logging
from led_display import LEDDisplay, LEDError, create_strip


class FPSCounter:
    """Calculate and display FPS"""
    def __init__(self):
        self.frame_count = 0
        self.start_time = time.time()
        self.fps = 0.0
    
    def update(self):
        """Update frame count and calculate FPS"""
        self.frame_count += 1
        elapsed = time.time() - self.start_time
        if elapsed > 1.0:  # Update every second
            self.fps = self.frame_count / elapsed
            self.frame_count = 0
            self.start_time = time.time()
        return self.fps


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

    This is the whole detection-to-LED decision, shared by the Pi loop and
    the dev simulator (dev/simulate.py).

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


def main():
    """Main detection loop"""
    parser = argparse.ArgumentParser(description='E-sight Human Detection System')
    parser.add_argument('--test', action='store_true', help='Run in test mode (no hardware required)')
    parser.add_argument('--config', type=str, default='config.yaml', help='Path to config file')
    parser.add_argument('--video', type=str, help='Path to video file for testing')
    parser.add_argument('--debug', action='store_true', help='Enable debug output')
    args = parser.parse_args()
    
    # Load configuration
    config = load_config(args.config)
    
    # Override config with command line args
    if args.test:
        config['mode']['test'] = True
    if args.debug:
        config['mode']['debug'] = True
    if args.video:
        config['camera']['source'] = args.video
    
    test_mode = config['mode']['test']
    debug_mode = config['mode']['debug']
    log_folder = setup_logging(config, 'detection')
    
    print("=" * 80)
    print("🚗 E-sight Human Detection System")
    print("=" * 80)
    print(f"Mode: {'TEST (Simulation)' if test_mode else 'PRODUCTION (Hardware)'}")
    print(f"Debug: {'ON' if debug_mode else 'OFF'}")
    print(f"Camera source: {config['camera']['source']}")
    print(f"Model: {config['detection']['model_path']}")
    if log_folder:
        print(f"Log: {log_folder} (collect with: python3 logdump.py)")
    print("=" * 80)
    
    # Initialize LED controller
    led_display = LEDDisplay(create_strip(config, test_mode), config)
    led_display.start()
    
    # Load YOLO model
    print("\n📦 Loading YOLO model...")
    try:
        detector = create_detector(config)
        print("✅ Model loaded successfully")
    except Exception as e:
        print(f"❌ Failed to load model: {e}")
        sys.exit(1)
    
    # Open camera
    print("\n📹 Initializing camera...")
    cap = LatestFrameCamera(
        config['camera']['source'],
        config['camera']['width'],
        config['camera']['height'],
        config['camera']['fps']
    )
    
    if not cap.isOpened():
        print(f"❌ Failed to open camera: {config['camera']['source']}")
        sys.exit(1)
    
    frame_width = int(cap.get(cv2.CAP_PROP_FRAME_WIDTH))
    frame_height = int(cap.get(cv2.CAP_PROP_FRAME_HEIGHT))
    print(f"✅ Camera ready: {frame_width}x{frame_height}")
    cap.start()
    
    # Setup output directory if needed
    if config['performance']['save_frames']:
        output_dir = config['performance']['output_dir']
        os.makedirs(output_dir, exist_ok=True)
        print(f"📁 Saving frames to: {output_dir}")
    
    # FPS counter
    fps_counter = FPSCounter()
    add_health(lambda: f"fps={fps_counter.fps:.1f} frames={frame_count}")
    frame_count = 0
    frame_skip = config['performance']['frame_skip']
    exit_code = 0
    
    print("\n🎯 Starting detection... (Press Ctrl+C to stop)")
    print("-" * 80)
    
    try:
        while cap.isOpened():
            success, frame = cap.read()
            if not success:
                if debug_mode:
                    print("\n⚠️  Failed to read frame")
                break
            
            # Frame skipping for performance
            if frame_skip > 0 and frame_count % (frame_skip + 1) != 0:
                frame_count += 1
                continue
            
            # Run YOLO inference (class and confidence filtering happen inside NMS)
            detections = detector.detect(frame)
            
            # Process detections
            led_indices = []
            for x1, y1, x2, y2, conf, led_idx in map_detections_to_leds(
                    detections, frame_width, frame_height, config):
                if led_idx is None:
                    continue
                if debug_mode:
                    center_x = (x1 + x2) / 2
                    print(f"\n👤 Person detected at x={center_x:.1f} (conf={conf:.2f}) → LED {led_idx}")
                led_indices.append(led_idx)
            detections_found = len(led_indices)
            
            # Show this frame's detections on the LED strip
            led_display.update(led_indices)
            
            # Update FPS
            fps = fps_counter.update()
            if config['performance']['show_fps'] and fps > 0:
                status = f"FPS: {fps:.1f} | Detections: {detections_found}"
                if not debug_mode:
                    print(f"\r{status}", end='', flush=True)
            
            # Save frame if enabled
            if config['performance']['save_frames']:
                annotated_frame = draw_detections(frame, detections)
                frame_filename = os.path.join(
                    config['performance']['output_dir'],
                    f"frame_{frame_count:04d}.jpg"
                )
                cv2.imwrite(frame_filename, annotated_frame)
            
            frame_count += 1
    
    except KeyboardInterrupt:
        print("\n\n🛑 Stopping detection...")
    
    except LEDError as e:
        print(f"\n\n❌ {e}")
        exit_code = 1
    
    finally:
        # Cleanup
        print("\n🧹 Cleaning up...")
        cap.release()
        led_display.stop()
        
        print("✅ Shutdown complete")
        print(f"📊 Total frames processed: {frame_count}")
    
    sys.exit(exit_code)


if __name__ == "__main__":
    main()
