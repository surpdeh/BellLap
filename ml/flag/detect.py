"""Run the int8 flag detector (LiteRT) on every frame of fixtures and dump the detections.

Usage: detect.py MODEL.tflite FIXTURES_DIR OUT_DIR CLIP [CLIP ...] [--threads 1] [--min-score 0.05]

Writes OUT_DIR/<clip>.json, the contract the Kotlin harness reads:
  {"model": "<run>/<file name>", "sha256": "<tflite sha256>",
   "frames": [[{"x": .., "y": .., "width": .., "height": .., "score": ..}, ...], ...]}
frames[i] holds frame i's flag detections with score >= min-score, best first; boxes are fractions of the frame,
(x, y) the top-left corner. Also writes OUT_DIR/latency-<clip>.json: invoke() time per frame on `--threads` threads.

Input, as in training (Model Maker's DetectionInputProcessor): the luma frame is replicated to 3 channels, scaled by
min(H/h, W/w) to int(h*s) x int(w*s) with half-pixel bilinear sampling (tf.image.resize, no antialias), placed
top-left, and the rest padded with the value that dequantises to 0 (pixel 127). Pixel p enters the network as
(p - 127) / 128, quantised with the input tensor's own scale and zero point.
"""

import argparse
import hashlib
import json
import os
import statistics
import time

import numpy as np
from ai_edge_litert.interpreter import Interpreter
from PIL import Image

MEAN, STD = (float(x) for x in os.environ.get("FLAG_NORM", "127,128").split(","))  # FLAG_NORM=127.5,127.5: experiment only
FLAG_CLASS = 0


def resize_bilinear(img, out_h, out_w):
    """tf.image.resize(method=BILINEAR, antialias=False) with half-pixel centres, for a 2D float array."""
    h, w = img.shape
    ys = np.clip((np.arange(out_h) + 0.5) * h / out_h - 0.5, 0, h - 1)
    xs = np.clip((np.arange(out_w) + 0.5) * w / out_w - 0.5, 0, w - 1)
    y0, x0 = np.floor(ys).astype(int), np.floor(xs).astype(int)
    y1, x1 = np.minimum(y0 + 1, h - 1), np.minimum(x0 + 1, w - 1)
    fy, fx = (ys - y0)[:, None], (xs - x0)[None, :]
    top = img[y0][:, x0] * (1 - fx) + img[y0][:, x1] * fx
    bottom = img[y1][:, x0] * (1 - fx) + img[y1][:, x1] * fx
    return top * (1 - fy) + bottom * fy


class Detector:
    def __init__(self, path, threads):
        self.interp = Interpreter(model_path=path, num_threads=threads)
        self.interp.allocate_tensors()
        inp = self.interp.get_input_details()[0]
        _, self.in_h, self.in_w, _ = inp["shape"]
        self.in_index, self.in_dtype = inp["index"], inp["dtype"]
        self.q_scale, self.q_zero = inp["quantization"]
        if self.in_dtype != np.uint8 or self.q_scale == 0:
            raise ValueError("expected a uint8 quantised input, got %s %s" % (self.in_dtype, inp["quantization"]))
        # The graph's output order is not the op's: take boxes, classes, scores, count from the NMS op itself.
        nms = [o for o in self.interp._get_ops_details() if o["op_name"] == "TFLite_Detection_PostProcess"]
        if len(nms) != 1:
            raise ValueError("expected one TFLite_Detection_PostProcess op, found %d" % len(nms))
        self.out = [int(i) for i in nms[0]["outputs"]]
        names = {d["index"]: d["name"] for d in self.interp.get_output_details()}
        self.output_names = [names[i] for i in self.out]

    def quantise(self, normalised):
        q = np.round(normalised / self.q_scale + self.q_zero)
        return np.clip(q, 0, 255).astype(np.uint8)

    def prepare(self, luma):
        h, w = luma.shape
        s = min(self.in_h / h, self.in_w / w)
        sh, sw = int(h * s), int(w * s)
        norm = (resize_bilinear(luma.astype(np.float32), sh, sw) - MEAN) / STD
        canvas = np.zeros((self.in_h, self.in_w), np.float32)
        canvas[:sh, :sw] = norm
        q = self.quantise(canvas)
        return np.repeat(q[None, :, :, None], 3, axis=3), s

    def run(self, luma, min_score):
        """Detections on one frame and the invoke() time in seconds."""
        tensor, s = self.prepare(luma)
        self.interp.set_tensor(self.in_index, tensor)
        t0 = time.perf_counter()
        self.interp.invoke()
        dt = time.perf_counter() - t0
        boxes, classes, scores, count = (self.interp.get_tensor(i) for i in self.out)
        h, w = luma.shape
        fx, fy = self.in_w / (s * w), self.in_h / (s * h)
        dets = []
        for i in range(int(count.reshape(-1)[0])):
            score = float(scores[0, i])
            if int(round(classes[0, i])) != FLAG_CLASS or score < min_score:
                continue
            y0, x0, y1, x1 = (float(v) for v in boxes[0, i])
            x0, x1 = np.clip([x0 * fx, x1 * fx], 0, 1)
            y0, y1 = np.clip([y0 * fy, y1 * fy], 0, 1)
            if x1 > x0 and y1 > y0:
                dets.append({"x": round(float(x0), 5), "y": round(float(y0), 5), "width": round(float(x1 - x0), 5),
                             "height": round(float(y1 - y0), 5), "score": round(score, 4)})
        dets.sort(key=lambda d: -d["score"])
        return dets, dt


def frames_of(fixtures, clip):
    labels = json.load(open(os.path.join(fixtures, clip, "labels.json")))
    d = os.path.join(fixtures, clip, labels.get("framesDir") or "frames")
    names = sorted(f for f in os.listdir(d) if f.startswith("frame_") and f.endswith(".png"))
    if [int(n[6:-4]) for n in names] != list(range(len(names))):
        raise ValueError("%s: frames are not numbered 0..n-1" % d)
    return [os.path.join(d, n) for n in names]


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("model")
    ap.add_argument("fixtures")
    ap.add_argument("out")
    ap.add_argument("clips", nargs="+")
    ap.add_argument("--threads", type=int, default=1)
    ap.add_argument("--min-score", type=float, default=0.05)
    a = ap.parse_args()
    sha = hashlib.sha256(open(a.model, "rb").read()).hexdigest()
    path = os.path.abspath(a.model)
    name = "%s/%s" % (os.path.basename(os.path.dirname(path)), os.path.basename(path))
    det = Detector(a.model, a.threads)
    print("input %dx%d uint8, scale %.7f zero point %d; outputs boxes, classes, scores, count = %s" % (
        det.in_w, det.in_h, det.q_scale, det.q_zero, det.output_names))
    os.makedirs(a.out, exist_ok=True)
    for clip in a.clips:
        frames, times = [], []
        for path in frames_of(a.fixtures, clip):
            luma = np.asarray(Image.open(path).convert("L"))
            dets, dt = det.run(luma, a.min_score)
            frames.append(dets)
            times.append(dt)
        with open(os.path.join(a.out, clip + ".json"), "w") as f:
            json.dump({"model": name, "sha256": sha, "frames": frames}, f, separators=(",", ":"))
        warm = sorted(times[3:] or times)
        lat = {"clip": clip, "threads": a.threads, "frames": len(times), "model_bytes": os.path.getsize(a.model),
               "median_ms": round(1000 * statistics.median(warm), 2), "mean_ms": round(1000 * statistics.mean(warm), 2),
               "p90_ms": round(1000 * warm[int(0.9 * (len(warm) - 1))], 2)}
        with open(os.path.join(a.out, "latency-%s.json" % clip), "w") as f:
            json.dump(lat, f)
        print("%-18s %4d frames, %5d detections >= %.2f, invoke median %.1f ms" % (
            clip, len(frames), sum(map(len, frames)), a.min_score, lat["median_ms"]))


if __name__ == "__main__":
    main()
