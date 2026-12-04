"""Print the constants the Kotlin flag-model parity tests hold, from detect.py's own preprocessing and inference.

Usage: parity.py MODEL.tflite

Builds the two frames of testing/fixtures FlagModelFrames.kt (integer formulas, duplicated here on purpose: the
Kotlin tests fail if the two drift), then prints for each: the SHA-256 of detect.py's prepared input tensor, a few
sample bytes, and the detections (score >= 0.05) the model gives on it. FlagModelTensorsTest (JVM) holds the hash and
samples; LiteRtFlagModelOnDeviceTest (emulator) holds the hash and detections.
"""

import argparse
import hashlib
import json
import os
import sys

import numpy as np

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import detect  # noqa: E402

# (row, column, channel) of the prepared 384x640x3 input.
SAMPLES = [(0, 0, 0), (0, 1, 2), (200, 303, 1), (383, 547, 0), (383, 548, 0)]


def pattern():
    y, x = np.mgrid[0:700, 0:1000].astype(np.int64)
    return ((((x * 37) ^ (y * 91)) + ((x * y) >> 5)) & 0xFF).astype(np.uint8)


def flag(cell=20, cols=9, rows=6, ox=696, oy=190, period=104, amp=12):
    y, x = np.mgrid[0:720, 0:1280].astype(np.int64)
    img = np.where(y < 400, 170 + y // 20 + (x // 40) % 5, 95 + ((x + 2 * y) // 7) % 9)
    img = np.where((x >= ox - 6) & (x < ox) & (y >= oy - 10) & (y < oy + 430), 40, img)
    t = x - ox
    off = (np.abs(t % period - period // 2) * amp) // (period // 2) - amp // 2
    v = y - oy - off
    inside = (t >= 0) & (t < cols * cell) & (v >= 0) & (v < rows * cell)
    img = np.where(inside, np.where((t // cell + v // cell) % 2 == 0, 30, 225 - np.abs(off) * 3), img)
    return img.astype(np.uint8)


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("model")
    a = ap.parse_args()
    det = detect.Detector(a.model, 1)
    print("input %dx%d scale %r zero point %d; outputs %s" % (det.in_w, det.in_h, det.q_scale, det.q_zero,
                                                              det.output_names))
    for name, luma in (("pattern", pattern()), ("flag", flag())):
        tensor, s = det.prepare(luma)
        dets, _ = det.run(luma, 0.05)
        samples = [[r, c, ch, int(tensor[0, r, c, ch])] for r, c, ch in SAMPLES]
        print(json.dumps({"frame": name, "scale": s, "sha256": hashlib.sha256(tensor.tobytes()).hexdigest(),
                          "samples": samples, "detections": dets}))


if __name__ == "__main__":
    main()
