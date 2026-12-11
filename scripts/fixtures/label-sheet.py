#!/usr/bin/env python3
"""Crop frames with a 20 px grid (labelled every 100 px, source pixels) to read box coordinates, and draw boxes back
onto them to check a spec. Needs Pillow.

Usage: label-sheet.py FRAMES_DIR OUT.png X0 Y0 X1 Y1 SCALE FRAME [FRAME ...] [--spec SPEC.json]
  --spec SPEC.json   draw the spec's flagBoxes ([frame, x, y, w, h]) in red on their frames
  BOXES='f:x,y,w,h;...'  (env) draws trial boxes the same way, before the spec exists
Pick the crop around the officials and SCALE 1.4 to 3. Labelling is done by reading the grid, so check every
keyframe by drawing it back, and expect a second pass: boxes are good to about +-5 px.
"""
import json
import os
import sys

from PIL import Image, ImageDraw

args = sys.argv[1:]
spec = None
if "--spec" in args:
    i = args.index("--spec")
    spec = args[i + 1]
    del args[i:i + 2]
if len(args) < 8:
    sys.exit(__doc__)
d, out = args[0], args[1]
x0, y0, x1, y1 = (int(v) for v in args[2:6])
sc = float(args[6])
frames = [int(f) for f in args[7:]]
boxes = {}
if spec:
    for f, x, y, w, h in json.load(open(spec)).get("flagBoxes", []):
        boxes[f] = [x, y, w, h]
for b in filter(None, os.environ.get("BOXES", "").split(";")):
    f, r = b.split(":")
    boxes[int(f)] = [int(v) for v in r.split(",")]
W, H = int((x1 - x0) * sc), int((y1 - y0) * sc)
cols = max(1, 1600 // W)
rows = (len(frames) + cols - 1) // cols
sheet = Image.new("RGB", (cols * W, rows * H), "black")
for k, f in enumerate(frames):
    im = Image.open(os.path.join(d, "frame_%05d.png" % f)).convert("RGB").crop((x0, y0, x1, y1)).resize((W, H), Image.NEAREST)
    dr = ImageDraw.Draw(im)
    for gx in range((x0 // 20 + 1) * 20, x1, 20):
        dr.line([((gx - x0) * sc, 0), ((gx - x0) * sc, H)], fill=(0, 255, 255) if gx % 100 == 0 else (90, 90, 90))
        if gx % 100 == 0:
            dr.text(((gx - x0) * sc + 2, H - 12), str(gx), fill=(0, 255, 255))
    for gy in range((y0 // 20 + 1) * 20, y1, 20):
        dr.line([(0, (gy - y0) * sc), (W, (gy - y0) * sc)], fill=(0, 255, 255) if gy % 100 == 0 else (90, 90, 90))
        if gy % 100 == 0:
            dr.text((2, (gy - y0) * sc + 2), str(gy), fill=(0, 255, 255))
    if f in boxes:
        bx, by, bw, bh = boxes[f]
        dr.rectangle([(bx - x0) * sc, (by - y0) * sc, (bx + bw - x0) * sc, (by + bh - y0) * sc], outline=(255, 0, 0), width=2)
    dr.text((4, 4), str(f), fill=(255, 255, 0))
    sheet.paste(im, ((k % cols) * W, (k // cols) * H))
sheet.save(out)
