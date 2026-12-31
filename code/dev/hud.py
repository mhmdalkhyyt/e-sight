#!/usr/bin/env python3
"""
HUD overlay for the E-sight simulator.

VirtualStrip stands in for the rpi_ws281x strip, so the real LEDDisplay
writes to it exactly as it writes to the hardware. draw_hud() then paints
that strip, the detections and some status text over a video frame.
"""

import cv2
import numpy as np


class VirtualStrip:
    """In-memory LED strip with the rpi_ws281x methods LEDDisplay uses"""

    def __init__(self, led_count: int):
        self.pixels = [0] * led_count  # packed 0xRRGGBB, as written by the driver
        self.shown = list(self.pixels)  # what the strip shows after the last show()
        self.show_count = 0

    def begin(self):
        pass

    def numPixels(self) -> int:
        return len(self.pixels)

    def setPixelColor(self, index: int, color: int):
        if 0 <= index < len(self.pixels):
            self.pixels[index] = color

    def show(self):
        self.shown = list(self.pixels)
        self.show_count += 1

    def lit(self):
        return [i for i, c in enumerate(self.shown) if c]


def _bgr(packed: int):
    return (packed & 0xFF, (packed >> 8) & 0xFF, (packed >> 16) & 0xFF)


def draw_strip(frame, strip: VirtualStrip, position: str = 'bottom'):
    """Draw the LED strip as a row of glowing dots across the frame"""
    h, w = frame.shape[:2]
    n = strip.numPixels()
    margin = max(8, w // 60)
    pitch = (w - 2 * margin) / n
    radius = max(2, int(pitch * 0.35))
    bar_h = max(4 * radius, 24)
    y0 = h - bar_h - margin if position == 'bottom' else margin
    cy = y0 + bar_h // 2

    # Dark band behind the strip so it reads on any video
    band = frame[y0:y0 + bar_h, margin // 2:w - margin // 2]
    band[:] = (band * 0.35).astype(frame.dtype)

    glow = np.zeros_like(frame)
    for i, color in enumerate(strip.shown):
        cx = int(margin + pitch * (i + 0.5))
        if color:
            bgr = _bgr(color)
            cv2.circle(glow, (cx, cy), radius * 3, bgr, -1, cv2.LINE_AA)
            cv2.circle(frame, (cx, cy), radius, bgr, -1, cv2.LINE_AA)
            cv2.circle(frame, (cx, cy), max(1, radius // 3), (255, 255, 255), -1, cv2.LINE_AA)
        else:
            cv2.circle(frame, (cx, cy), radius, (60, 60, 60), 1, cv2.LINE_AA)
    k = (radius * 4) | 1
    glow = cv2.GaussianBlur(glow, (k, k), 0)
    cv2.add(frame, glow, dst=frame)

    # Tick every 10 LEDs to read positions off the strip
    for i in range(0, n + 1, 10):
        x = int(margin + pitch * i)
        cv2.line(frame, (x, y0 + 2), (x, y0 + 6), (150, 150, 150), 1)
        if i < n:
            cv2.putText(frame, str(i), (x + 2, y0 + bar_h - 3), cv2.FONT_HERSHEY_SIMPLEX,
                        0.3, (150, 150, 150), 1, cv2.LINE_AA)
    return margin, pitch, cy


def draw_detections(frame, mapped, scale_x: float, scale_y: float, edge_margin: float,
                    strip_geom):
    """
    Draw boxes and the LED each one maps to.

    mapped: (x1, y1, x2, y2, conf, led_idx, reason) in detection-frame pixels;
            led_idx None means the safety filters rejected it, for reason.
    """
    h, w = frame.shape[:2]
    mx, my = int(w * edge_margin), int(h * edge_margin)
    cv2.rectangle(frame, (mx, my), (w - mx, h - my), (90, 90, 90), 1, cv2.LINE_AA)

    margin, pitch, strip_y = strip_geom
    for x1, y1, x2, y2, conf, led_idx, reason in mapped:
        p1 = (int(x1 * scale_x), int(y1 * scale_y))
        p2 = (int(x2 * scale_x), int(y2 * scale_y))
        if led_idx is None:
            cv2.rectangle(frame, p1, p2, (128, 128, 128), 1, cv2.LINE_AA)
            cv2.putText(frame, f"filtered: {reason} ({conf:.2f})", (p1[0], max(p1[1] - 5, 12)),
                        cv2.FONT_HERSHEY_SIMPLEX, 0.45, (160, 160, 160), 1, cv2.LINE_AA)
            continue
        cv2.rectangle(frame, p1, p2, (0, 220, 0), 2, cv2.LINE_AA)
        cv2.putText(frame, f"person {conf:.2f} -> LED {led_idx}", (p1[0], max(p1[1] - 6, 14)),
                    cv2.FONT_HERSHEY_SIMPLEX, 0.5, (0, 220, 0), 1, cv2.LINE_AA)
        # Line from the box centre to its LED
        cx = (p1[0] + p2[0]) // 2
        led_x = int(margin + pitch * (led_idx + 0.5))
        box_y = p2[1] if strip_y > p2[1] else p1[1]
        cv2.line(frame, (cx, box_y), (led_x, strip_y), (0, 220, 0), 1, cv2.LINE_AA)


def draw_status(frame, lines, y=8):
    """Status text on a dark panel in the top-left corner, starting at height y"""
    font, scale = cv2.FONT_HERSHEY_SIMPLEX, 0.5
    sizes = [cv2.getTextSize(line, font, scale, 1)[0] for line in lines]
    line_h = max(sz[1] for sz in sizes) + 8
    panel_w = max(sz[0] for sz in sizes) + 16
    panel = frame[y:y + line_h * len(lines) + 8, 4:4 + panel_w]
    panel[:] = (panel * 0.4).astype(frame.dtype)
    for i, line in enumerate(lines):
        cv2.putText(frame, line, (12, y + 4 + line_h * (i + 1) - 4), font, scale,
                    (255, 255, 255), 1, cv2.LINE_AA)


def draw_hud(frame, strip, mapped, scale, config, status_lines, position='bottom', boxes=True):
    """Paint the full HUD over frame (in place) and return it"""
    strip_geom = draw_strip(frame, strip, position)
    if boxes:
        draw_detections(frame, mapped, scale[0], scale[1], config['safety']['edge_margin'],
                        strip_geom)
    # Keep the status text clear of a strip drawn at the top
    draw_status(frame, status_lines, y=strip_geom[2] + 30 if position == 'top' else 8)
    return frame
