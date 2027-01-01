#!/usr/bin/env python3
"""
E-sight configuration: loads config.yaml and holds the built-in defaults.

The Pi only runs the LED node, so this holds the LED, colour, link,
calibration and log settings. Every key in config.yaml must also be in
create_default_config(), and the other way round. The Python PC simulator
adds its own camera and detection defaults (dev/settings.py SIM_DEFAULTS).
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
        'mode': {'test': False, 'debug': False},
        'led': {
            'count': 60, 'pin': 18, 'brightness': 5,
            'frequency': 800000, 'dma': 10, 'invert': False,
            'channel': 0, 'duration': 0.5, 'fade_ms': 150
        },
        'colors': {
            'target': [12, 24, 244],
            'seen': [4, 8, 85],
            'neighbor': [0, 255, 0],
            'neighbor_dimming': 0.5,
            'idle': [40, 16, 0]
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


