"""Build the EfficientDet-Lite0 starting checkpoint for train.py from MediaPipe's float32 COCO EfficientDet-Lite0.

train.py starts from the AutoML COCO checkpoint (efficientdet-lite0.tgz), which Google no longer serves. MediaPipe's
public float32 COCO EfficientDet-Lite0 (Apache-2.0) is the same AutoML architecture exported to LiteRT, with each batch
norm folded into the conv before it. Its weights are a separate COCO training run, not the AutoML checkpoint's: the
backbone kernels correlate with the old model's only 0.03 to 0.97 per layer, falling with depth. This script puts those weights back into the AutoML Keras model
(`train_lib.EfficientDetNetTrain`, built as `train.Lite0FromCheckpoint.create_model` builds it) and writes a
name-based TF checkpoint that `util_keras.restore_ckpt` (and so train.py) loads in place of the AutoML prefix.

Source (fetch it yourself, this script downloads nothing; build/ckpt/ is gitignored):
  https://storage.googleapis.com/mediapipe-models/object_detector/efficientdet_lite0/float32/latest/efficientdet_lite0.tflite
  sha256 40338edf5ec70d43e318b0a716a84d4564cd1802759a7a07170c7e43796dbf58 (13836895 bytes, fetched 2026-12-10)

How each layer is filled:
- conv + BN (folded in the tflite): kernel = folded kernel, conv bias (if the Keras conv has one) = 0, BN gamma = 1,
  beta = folded bias, moving_mean = 0, moving_variance = 1 - epsilon. BN in inference mode is then identity + bias.
- box/class head repeats: one SeparableConv2D is shared by all levels but each level has its own BN, so the tflite has
  a different folded pointwise kernel per level. The shared kernel is level 3's; each level's BN gamma is that level's
  per-channel ratio to it (1 for level 3), checked to be exact.
- box-predict / class-predict carry a real bias: kernel and bias are taken directly.
- class-predict pointwise kernel and bias are COCO (90 classes) and are left out of the checkpoint: train.py builds a
  one-class head and zeroes its kernel. The class-predict depthwise kernel is class-agnostic and is kept, as the
  AutoML checkpoint restore kept it.
Backbone ops are mapped in graph order (stem, then per block expand / depthwise / project); FPN and head ops, which
the converter interleaves, by the AutoML op path their tflite tensor names carry. Every shape is checked and every
Keras variable must be filled exactly once.

Gate: on real frames at the tflite's input size and normalisation, the Keras model (training=False, COCO class head
transplanted into a 90-class build for this check only) must reproduce the tflite's raw box regression and pre-sigmoid
class logits to max abs error 1e-3.

Usage: transplant.py SOURCE.tflite OUT_DIR [--frames PNG ...] [--shipped flag_lite0_int8.tflite]
  writes OUT_DIR/model.{index,data-*} (pass OUT_DIR/model to train.py as CKPT) and OUT_DIR/transplant.json
Run with ml/flag/build/venv39/bin/python (TF 2.8.1).
"""

import argparse
import collections
import hashlib
import json
import os
import struct
import sys

import numpy as np
import tensorflow as tf
from PIL import Image

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import train  # noqa: E402  (also patches the AutoML BatchNormalization.call)
from tensorflow_examples.lite.model_maker.third_party.efficientdet.keras import anchors as det_anchors  # noqa: E402
from tensorflow_examples.lite.model_maker.third_party.efficientdet.keras import train_lib  # noqa: E402

REPO = os.path.abspath(os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", ".."))
FRAMES = [
    "testing/fixtures/real/staged_flag/frames/frame_00000.png",
    "testing/fixtures/real/ecc_agrade_finish_flag/frames/frame_00100.png",
    "testing/fixtures/real/nc_agrade_flag/frames/frame_00050.png",
]
TOL = 1e-3
BB = "efficientnet-lite0"


def interpreter(path):
    it = tf.lite.Interpreter(
        model_path=path, experimental_preserve_all_tensors=True,
        experimental_op_resolver_type=tf.lite.experimental.OpResolverType.BUILTIN_WITHOUT_DEFAULT_DELEGATES)
    it.allocate_tensors()
    return it


def conv_ops(it, dequantise=False):
    """The CONV_2D / DEPTHWISE_CONV_2D ops in execution order, weights in Keras layout."""
    td = {t["index"]: t for t in it.get_tensor_details()}
    out = []
    for op in it._get_ops_details():
        if op["op_name"] not in ("CONV_2D", "DEPTHWISE_CONV_2D"):
            continue
        wt = td[op["inputs"][1]]
        w = it.get_tensor(wt["index"])
        if dequantise:
            q = wt["quantization_parameters"]
            shape = [1] * w.ndim
            shape[q["quantized_dimension"]] = -1
            w = (w.astype(np.float64) - q["zero_points"].reshape(shape)) * q["scales"].reshape(shape)
        w = w.astype(np.float32)
        if op["op_name"] == "CONV_2D":  # (O, H, W, I) -> (H, W, I, O)
            k = w.transpose(1, 2, 3, 0)
        else:  # (1, H, W, C) -> (H, W, C, 1)
            k = w[0][..., None]
        b = None
        if len(op["inputs"]) > 2 and op["inputs"][2] >= 0 and not dequantise:
            b = it.get_tensor(op["inputs"][2]).astype(np.float32)
        out.append({"index": op["index"], "op": op["op_name"], "wname": wt["name"].split(";")[0], "w": w, "k": k,
                    "b": b, "out": td[op["outputs"][0]]["name"].split(";")[0],
                    "hw": tuple(td[op["outputs"][0]]["shape"][1:3])})
    return out


def read_anchors(path):
    """The fixed anchors (yc, xc, h, w normalised) in MediaPipe's DETECTOR_METADATA, by walking the flatbuffer."""
    from tflite_support import metadata as md
    meta = json.loads(md.MetadataDisplayer.with_model_file(path).get_metadata_json())
    blob = [c for c in meta["subgraph_metadata"][0].get("custom_metadata", []) if c["name"] == "DETECTOR_METADATA"]
    if not blob:
        return None, meta
    b = bytes(blob[0]["data"])
    # Find the anchor vector: a uint32 count followed by that many forward offsets to 4-float tables.
    for pos in range(0, len(b) - 8, 4):
        n = struct.unpack_from("<I", b, pos)[0]
        if n < 1000 or pos + 4 + 4 * n > len(b):
            continue
        rows = []
        try:
            for k in range(n):
                p = pos + 4 + 4 * k
                t = p + struct.unpack_from("<I", b, p)[0]
                vt = t - struct.unpack_from("<i", b, t)[0]
                vsz = struct.unpack_from("<H", b, vt)[0]
                offs = struct.unpack_from("<%dH" % ((vsz - 4) // 2), b, vt + 4)
                if len(offs) != 4:
                    raise ValueError
                rows.append([struct.unpack_from("<f", b, t + o)[0] for o in offs])
        except (struct.error, ValueError):
            continue
        r = np.array(rows, np.float64)  # FixedAnchor: x_center, y_center, width, height
        return np.stack([r[:, 1], r[:, 0], r[:, 3], r[:, 2]], 1), meta
    return None, meta


def build(config, num_classes, hw):
    # Fresh Keras name scope: a second build in one process would otherwise get uniquified names (stem_1/...).
    tf.keras.backend.clear_session()
    config.num_classes = num_classes
    config.image_size = hw
    model = train_lib.EfficientDetNetTrain(config=config)  # as Lite0FromCheckpoint.create_model
    model.build((None, *hw, 3))
    return model


class Filler:
    def __init__(self, model):
        self.vars = {v.name[:-2]: v for v in model.weights}
        self.values = {}
        self.eps = {}
        for layer in model._flatten_layers():
            if hasattr(layer, "moving_variance") and hasattr(layer, "epsilon"):  # keras v1/v2 BatchNormalization
                for w in layer.weights:
                    self.eps[w.name.rsplit("/", 1)[0]] = layer.epsilon
        self.notes = []

    def put(self, name, value):
        if name not in self.vars:
            raise KeyError("no Keras variable %s" % name)
        if name in self.values:
            raise KeyError("filled twice: %s" % name)
        shape = tuple(self.vars[name].shape)
        if tuple(value.shape) != shape:
            raise ValueError("%s: tflite %s vs Keras %s" % (name, value.shape, shape))
        self.values[name] = np.asarray(value, np.float32)

    def bn(self, prefix, beta, gamma=None):
        n = beta.shape[0]
        self.put(prefix + "/gamma", np.ones(n, np.float32) if gamma is None else gamma)
        self.put(prefix + "/beta", beta)
        self.put(prefix + "/moving_mean", np.zeros(n, np.float32))
        self.put(prefix + "/moving_variance", np.full(n, 1.0 - self.eps[prefix], np.float32))

    def folded(self, kernel_name, op, bn, conv_bias=None):
        self.put(kernel_name, op["k"])
        if conv_bias:
            self.put(conv_bias, np.zeros(op["b"].shape, np.float32))
        self.bn(bn, op["b"])


def zero_bias(op):
    if op["b"] is not None and np.abs(op["b"]).max() != 0:
        raise ValueError("depthwise half of a separable conv has a non-zero bias: op %d %s" % (op["index"], op["wname"]))


def transplant(ops, model, in_hw, with_class_predict):
    f = Filler(model)
    levels = {}
    for lvl in range(3, 8):
        h, w = in_hw
        for _ in range(lvl):
            h, w = -(-h // 2), -(-w // 2)
        levels[(h, w)] = lvl
    backbone = [o for o in ops if o["out"].startswith(BB + "/")]
    rest = [o for o in ops if not o["out"].startswith(BB + "/")]

    # Backbone, in graph order.
    blocks = sorted({n.split("/")[1] for n in f.vars if n.startswith(BB + "/blocks_")}, key=lambda s: int(s[7:]))
    units = [("conv", BB + "/stem/conv2d/kernel", BB + "/stem/tpu_batch_normalization", "stem/")]
    for blk in blocks:
        p = "%s/%s/" % (BB, blk)
        if p + "conv2d_1/kernel" in f.vars:
            units += [("conv", p + "conv2d/kernel", p + "tpu_batch_normalization", blk + "/"),
                      ("dw", p + "depthwise_conv2d/depthwise_kernel", p + "tpu_batch_normalization_1", blk + "/"),
                      ("conv", p + "conv2d_1/kernel", p + "tpu_batch_normalization_2", blk + "/")]
        else:
            units += [("dw", p + "depthwise_conv2d/depthwise_kernel", p + "tpu_batch_normalization", blk + "/"),
                      ("conv", p + "conv2d/kernel", p + "tpu_batch_normalization_1", blk + "/")]
    if len(units) != len(backbone):
        raise ValueError("backbone: %d Keras convs vs %d tflite convs" % (len(units), len(backbone)))
    for (kind, kname, bn, tag), op in zip(units, backbone):
        if (kind == "dw") != (op["op"] == "DEPTHWISE_CONV_2D") or tag not in op["wname"] + op["out"]:
            raise ValueError("backbone order: %s vs op %d %s" % (kname, op["index"], op["wname"]))
        f.folded(kname, op, bn)

    # FPN and heads, by op path.
    head = collections.defaultdict(dict)  # (net, layer, kind) -> level -> op
    for op in rest:
        n = op["wname"]
        if n.startswith(("box_net/", "class_net/")):
            net, layer = n.split("/")[:2]
            kind = "dw" if op["op"] == "DEPTHWISE_CONV_2D" else "pw"
            lvl = levels[op["hw"]]
            if lvl in head[(net, layer, kind)]:
                raise ValueError("two tflite ops for %s %s %s level %d" % (net, layer, kind, lvl))
            head[(net, layer, kind)][lvl] = op
        elif n.endswith("/conv2d/Conv2D"):
            p = n[: -len("/conv2d/Conv2D")]
            f.folded(p + "/conv2d/kernel", op, p + "/bn", conv_bias=p + "/conv2d/bias")
        elif n.endswith("/conv/separable_conv2d/depthwise"):
            zero_bias(op)
            f.put(n[: -len("/separable_conv2d/depthwise")] + "/depthwise_kernel", op["k"])
        elif n.endswith("/conv/separable_conv2d"):
            p = n[: -len("/conv/separable_conv2d")]
            f.put(p + "/conv/pointwise_kernel", op["k"])
            f.put(p + "/conv/bias", np.zeros(op["b"].shape, np.float32))
            f.bn(p + "/bn", op["b"])
        else:
            raise ValueError("unmapped tflite op %d %s" % (op["index"], n))

    for (net, layer, kind), per in sorted(head.items()):
        if sorted(per) != list(range(3, 8)):
            raise ValueError("%s/%s %s: levels %s" % (net, layer, kind, sorted(per)))
        prefix = "%s/%s" % (net, layer)
        if kind == "dw":
            for lvl in per:
                zero_bias(per[lvl])
                if not np.array_equal(per[lvl]["k"], per[3]["k"]):
                    raise ValueError("%s depthwise differs between levels" % prefix)
            f.put(prefix + "/depthwise_kernel", per[3]["k"])
            continue
        if layer.endswith("-predict"):
            for lvl in per:
                if not (np.array_equal(per[lvl]["k"], per[3]["k"]) and np.array_equal(per[lvl]["b"], per[3]["b"])):
                    raise ValueError("%s differs between levels" % prefix)
            if layer == "class-predict" and not with_class_predict:
                continue
            f.put(prefix + "/pointwise_kernel", per[3]["k"])
            f.put(prefix + "/bias", per[3]["b"])
            continue
        # Shared repeat conv, per-level BN: kernel_l = kernel_3 * gamma_l (per output channel).
        base = per[3]["k"]
        f.put(prefix + "/pointwise_kernel", base)
        f.put(prefix + "/bias", np.zeros(base.shape[-1], np.float32))
        for lvl, op in per.items():
            k = op["k"]
            gamma = (k * base).sum(axis=(0, 1, 2)) / (base * base).sum(axis=(0, 1, 2))
            err = np.abs(base * gamma - k).max() / np.abs(k).max()
            if err > 1e-5:
                raise ValueError("%s level %d kernel is not a per-channel scale of level 3's (rel err %g)"
                                 % (prefix, lvl, err))
            f.bn("%s/%s-bn-%d" % (net, layer, lvl), op["b"], gamma=gamma.astype(np.float32))
            f.notes.append({"bn": "%s/%s-bn-%d" % (net, layer, lvl), "gamma_min": float(gamma.min()),
                            "gamma_max": float(gamma.max()), "rel_err": float(err)})
    return f


def assign(model, f):
    for name, v in f.vars.items():
        if name in f.values:
            v.assign(f.values[name])


def per_scope(f):
    total, filled = collections.Counter(), collections.Counter()
    for name in f.vars:
        scope = name.split("/")[0]
        total[scope] += 1
        filled[scope] += int(name in f.values)
    missing = sorted(n for n in f.vars if n not in f.values)
    return {"total": dict(total), "filled": dict(filled), "not_filled": missing}


def load_frame(path, hw, mean, std):
    luma = Image.open(path).convert("L").resize((hw[1], hw[0]), Image.BILINEAR)
    rgb = np.repeat(np.asarray(luma, np.float32)[..., None], 3, axis=2)
    return ((rgb - mean) / std)[None]


def gate(src, it, model, frames, mean, std, hw):
    inp = it.get_input_details()[0]
    td = {t["index"]: t for t in it.get_tensor_details()}
    ops = it._get_ops_details()
    logistic = [o for o in ops if o["op_name"] == "LOGISTIC"]
    if len(logistic) != 1:
        raise ValueError("expected one LOGISTIC op, got %d" % len(logistic))
    logits_idx = logistic[0]["inputs"][0]
    box_idx = [o["index"] for o in it.get_output_details() if o["shape"][-1] == 4][0]
    rows = []
    for path in frames:
        x = load_frame(os.path.join(REPO, path), hw, mean, std)
        it.set_tensor(inp["index"], x)
        it.invoke()
        ref_logits, ref_box = it.get_tensor(logits_idx)[0], it.get_tensor(box_idx)[0]
        cls, box = model(tf.constant(x), training=False)[:2]
        nc = ref_logits.shape[-1]
        k_logits = np.concatenate([c.numpy().reshape(-1, nc) for c in cls])
        k_box = np.concatenate([b.numpy().reshape(-1, 4) for b in box])
        rows.append({"frame": path,
                     "box_max_abs": float(np.abs(k_box - ref_box).max()),
                     "logit_max_abs": float(np.abs(k_logits - ref_logits).max()),
                     "box_ref_absmax": float(np.abs(ref_box).max()),
                     "logit_ref_range": [float(ref_logits.min()), float(ref_logits.max())],
                     "logits_tensor": td[logits_idx]["name"].split(";")[0]})
        print("gate:", json.dumps(rows[-1]))
    worst = max(max(r["box_max_abs"], r["logit_max_abs"]) for r in rows)
    return {"frames": rows, "max_abs": worst, "tolerance": TOL, "pass": worst <= TOL}


def shipped_correlation(src_ops, shipped):
    sh = [o for o in conv_ops(interpreter(shipped), dequantise=True) if o["out"].startswith(BB + "/")]
    src = [o for o in src_ops if o["out"].startswith(BB + "/")]
    if len(sh) != len(src):
        raise ValueError("shipped backbone has %d convs, source %d" % (len(sh), len(src)))
    rows = []
    for a, b in zip(src, sh):
        if a["w"].shape != b["w"].shape or a["wname"] != b["wname"]:
            raise ValueError("shipped op order: %s %s vs %s %s" % (a["wname"], a["w"].shape, b["wname"], b["w"].shape))
        r = float(np.corrcoef(a["w"].ravel().astype(np.float64), b["w"].ravel())[0, 1])
        # Per output channel too: BN folding scales whole channels, which this is blind to.
        cols = a["k"].shape[-1] if a["op"] == "CONV_2D" else a["k"].shape[-2]
        ka, kb = a["k"].reshape(-1, cols), b["k"].reshape(-1, cols)
        ch = [np.corrcoef(ka[:, i], kb[:, i])[0, 1] for i in range(ka.shape[1]) if ka[:, i].std() > 0 < kb[:, i].std()]
        rows.append({"layer": a["wname"], "op": a["op"], "r": r, "channel_r_median": float(np.median(ch))})
    rs = np.array([x["r"] for x in rows])
    worst = rows[int(rs.argmin())]
    return {"model": shipped, "layers": len(rows), "median_r": float(np.median(rs)), "min_r": float(rs.min()),
            "min_layer": worst["layer"],
            "channel_r_median_range": [min(x["channel_r_median"] for x in rows),
                                       max(x["channel_r_median"] for x in rows)], "per_layer": rows}


def write_ckpt(values, prefix):
    names, tensors = [], []
    for name in sorted(values):
        for key in (name, name + "/ExponentialMovingAverage"):
            names.append(key)
            tensors.append(tf.constant(values[name]))
    tf.raw_ops.SaveV2(prefix=prefix, tensor_names=names, shape_and_slices=[""] * len(names), tensors=tensors)
    return len(names)


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("source", help="MediaPipe efficientdet_lite0 float32 .tflite")
    ap.add_argument("out", help="output directory; the checkpoint prefix is OUT/model")
    ap.add_argument("--frames", nargs="*", default=FRAMES, help="gate frames, relative to the repo root")
    ap.add_argument("--shipped", default=os.path.join(os.path.dirname(os.path.abspath(__file__)),
                                                      "build", "shipped", "flag_lite0_int8.tflite"))
    ap.add_argument("--image-size", default="640x384", help="image size of the train.py build used to test the restore")
    a = ap.parse_args()
    os.makedirs(a.out, exist_ok=True)
    report = {"source": os.path.abspath(a.source),
              "source_sha256": hashlib.sha256(open(a.source, "rb").read()).hexdigest()}

    it = interpreter(a.source)
    inp = it.get_input_details()[0]
    hw = tuple(int(x) for x in inp["shape"][1:3])
    anchors, meta = read_anchors(a.source)
    norm = meta["subgraph_metadata"][0]["input_tensor_metadata"][0]["process_units"][0]["options"]
    mean, std = float(norm["mean"][0]), float(norm["std"][0])
    ops = conv_ops(it)

    spec = train.Lite0FromCheckpoint(ckpt=None, report_path=None, hparams={"image_size": hw[0] if hw[0] == hw[1]
                                                                           else "%dx%d" % (hw[1], hw[0])})
    cfg = spec.config
    report["input"] = {"shape": [int(x) for x in inp["shape"]], "dtype": str(inp["dtype"].__name__),
                       "mean": mean, "std": std, "automl_lite_mean_std": [cfg.mean_rgb, cfg.stddev_rgb]}

    # Anchors: AutoML's for this config vs the tflite's fixed anchors, same order.
    ab = det_anchors.Anchors(cfg.min_level, cfg.max_level, cfg.num_scales, cfg.aspect_ratios, cfg.anchor_scale,
                             hw).boxes.numpy().astype(np.float64)
    automl = np.stack([(ab[:, 0] + ab[:, 2]) / 2 / hw[0], (ab[:, 1] + ab[:, 3]) / 2 / hw[1],
                       (ab[:, 2] - ab[:, 0]) / hw[0], (ab[:, 3] - ab[:, 1]) / hw[1]], 1)
    if anchors is None or anchors.shape != automl.shape:
        raise SystemExit("anchors differ: tflite %s vs AutoML %s" % (None if anchors is None else anchors.shape,
                                                                     automl.shape))
    report["anchors"] = {"count": int(anchors.shape[0]), "max_abs_vs_automl": float(np.abs(anchors - automl).max())}
    print("anchors:", report["anchors"])
    if report["anchors"]["max_abs_vs_automl"] > 1e-5:
        raise SystemExit("anchors differ from the AutoML build")

    # Gate: 90-class build at the tflite's input size, COCO class head included.
    coco = build(cfg, 90, hw)
    f = transplant(ops, coco, hw, with_class_predict=True)
    report["gate_fill"] = per_scope(f)
    if report["gate_fill"]["not_filled"]:
        raise SystemExit("not filled in the 90-class build: %s" % report["gate_fill"]["not_filled"])
    assign(coco, f)
    report["gate"] = gate(a.source, it, coco, a.frames, mean, std, hw)
    report["head_bn_gamma"] = f.notes

    # Checkpoint: everything but the COCO class-predict pointwise kernel and bias.
    keep = {k: v for k, v in f.values.items()
            if not k.startswith(("class_net/class-predict/pointwise_kernel", "class_net/class-predict/bias"))}
    prefix = os.path.join(os.path.abspath(a.out), "model")
    report["checkpoint"] = {"prefix": prefix, "tensors": write_ckpt(keep, prefix)}

    # Load it the way train.py does: train-size, num_classes = max(2, 1) as object_detector.create sets it.
    size = a.image_size.split("x")
    train_hw = (int(size[1]), int(size[0])) if len(size) == 2 else (int(size[0]),) * 2
    spec2 = train.Lite0FromCheckpoint(ckpt=None, report_path=None, hparams={"image_size": a.image_size})
    trn = build(spec2.config, 2, train_hw)
    restore = train.restore_report(trn, prefix)
    report["train_restore"] = restore
    report["filled_per_scope"] = {s: "%d/%d" % (restore["restored"].get(s, 0), n) for s, n in restore["total"].items()}
    print("restore:", report["filled_per_scope"])

    if a.shipped and os.path.exists(a.shipped):
        sc = shipped_correlation(ops, a.shipped)
        report["shipped_backbone_correlation"] = sc
        print("shipped backbone r: median %.4f min %.4f (%s); per-channel r medians %.3f..%.3f"
              % (sc["median_r"], sc["min_r"], sc["min_layer"], *sc["channel_r_median_range"]))

    with open(os.path.join(a.out, "transplant.json"), "w") as fh:
        json.dump(report, fh, indent=1)
    print("gate:", "PASS" if report["gate"]["pass"] else "FAIL", "max abs %.3g" % report["gate"]["max_abs"])
    if not report["gate"]["pass"]:
        sys.exit(1)


if __name__ == "__main__":
    main()
