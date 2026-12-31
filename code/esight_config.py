#!/usr/bin/env python3
"""
E-sight configuration: loads config.yaml and holds the built-in defaults.

Kept apart from detection.py so the LED node can load its settings without
importing OpenCV or the detector. Every key in config.yaml must also be in
create_default_config(), and the other way round.
"""

import sys

import yaml


def load_config(config_path: str = "config.yaml") -> dict:
    """
    Load configuration from a YAML file.

    Keys missing from the file are filled in from create_default_config(),
    so a config.yaml written for an older version keeps working.
    """
    try:
        with open(config_path, 'r') as f:
            config = yaml.safe_load(f) or {}
    except FileNotFoundError:
        print(f"❌ Config file not found: {config_path}")
        print("Using default config...")
        return create_default_config()
    except Exception as e:
        print(f"❌ Error loading config: {e}")
        sys.exit(1)
    return fill_defaults(config, create_default_config())


def fill_defaults(config: dict, defaults: dict) -> dict:
    """Add every key of defaults that config lacks, one level of sections deep"""
    for section, values in defaults.items():
        if section not in config or config[section] is None:
            config[section] = values
        elif isinstance(values, dict) and isinstance(config[section], dict):
            for key, value in values.items():
                config[section].setdefault(key, value)
    return config


def create_default_config() -> dict:
    """Create default configuration"""
    return {
        'mode': {'test': False, 'debug': False, 'role': 'standalone'},
        'camera': {'source': 0, 'width': 320, 'height': 240, 'fps': 10},
        'detection': {
            'backend': 'ncnn',
            'model_path': 'yolo11n_320_ncnn_model',
            'imgsz': 320,
            'threads': 3,
            'confidence_threshold': 0.5,
            'target_classes': [0],  # person class
            'max_distance': 10.0
        },
        'led': {
            'count': 60, 'pin': 18, 'brightness': 5,
            'frequency': 800000, 'dma': 10, 'invert': False,
            'channel': 0, 'duration': 0.5
        },
        'colors': {
            'target': [12, 24, 244],
            'neighbor': [0, 255, 0],
            'neighbor_dimming': 0.5,
            'idle': [40, 16, 0]
        },
        'performance': {
            'frame_skip': 0, 'save_frames': False,
            'output_dir': 'results', 'show_fps': True
        },
        'safety': {
            'min_detection_area': 250,
            'edge_margin': 0.1
        },
        'link': {
            'transport': 'udp',
            'udp_host': '0.0.0.0',
            'udp_port': 5005,
            'ble_name': 'e-sight',
            'echo': True,
            'timeout': 0.5,
            'idle_after': 2.0,
            'idle_led': 0,
            'ttl_ms': 300
        },
        'calibration': {
            'fov_degrees': 60.0,
            'points': []
        },
        'log': {
            'enabled': True,
            'dir': 'logs',
            'max_mb': 2,
            'backups': 4,
            'health_interval': 30
        }
    }


