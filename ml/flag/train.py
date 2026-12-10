"""Train the single-class EfficientDet-Lite0 flag detector with TFLite Model Maker and export it as int8 LiteRT.

tfhub.dev is not reachable from the build machine, so the model is not Model Maker's hub-based Lite0. It is the same
architecture built from the AutoML source (`train_lib.EfficientDetNetTrain`) and initialised from COCO weights: the
checkpoint transplant.py writes from MediaPipe's float32 Lite0 (Google no longer serves the AutoML
efficientdet-lite0.tgz). The class head is re-initialised for one class; every other variable must load from the
checkpoint, and `restore.json` records how many did. That checkpoint has batch norm folded (moving mean 0, variance
1 - eps), so every batch norm runs in inference mode while training: a fixed per-channel affine whose gamma and beta
still train where not frozen.

Usage: train.py DATA_DIR CKPT OUT_DIR [--holdout CLIP[,CLIP...]] [--epochs N] ...
  DATA_DIR  output of dataset.py
  CKPT      checkpoint prefix, e.g. build/transplant/model
  OUT_DIR   gets flag_lite0_int8.tflite, restore.json, train.json and the Model Maker cache
"""

import argparse
import collections
import json
import os
import random
import time

import numpy as np
import tensorflow as tf
from tflite_model_maker import object_detector
from tflite_model_maker.config import ExportFormat, QuantizationConfig
from tensorflow_examples.lite.model_maker.core.task.model_spec import object_detector_spec
from tensorflow_examples.lite.model_maker.third_party.efficientdet import utils as det_utils
from tensorflow_examples.lite.model_maker.third_party.efficientdet.keras import train_lib, util_keras

TFLITE_NAME = "flag_lite0_int8.tflite"


def _bn_call(self, inputs, mask=None, training=None):
    # The AutoML layers pass `mask` to BatchNormalization.call, which Keras 2.8 does not accept. Only the hub path is
    # exercised by Model Maker 0.4.3 on TF 2.8, so the non-hub path needs this. Inference mode always: the folded
    # checkpoint's moving statistics are not real ones, and batch statistics would discard the folded scale.
    return tf.keras.layers.BatchNormalization.call(self, inputs, training=False)


for _bn in (det_utils.BatchNormalization, det_utils.TpuBatchNormalization, det_utils.SyncBatchNormalization):
    _bn.call = _bn_call


def restore_report(model, ckpt):
    """Restore `ckpt` into `model`, then count, per top-level scope, the variables now equal to a checkpoint tensor."""
    before = {v.name: v.numpy().copy() for v in model.weights}
    util_keras.restore_ckpt(model, ckpt, ema_decay=0.9998, skip_mismatch=True)
    reader = tf.train.load_checkpoint(ckpt)
    shapes = reader.get_variable_to_shape_map()
    total, restored, changed = collections.Counter(), collections.Counter(), collections.Counter()
    for v in model.weights:
        scope = v.name.split("/")[0]
        total[scope] += 1
        changed[scope] += int(not np.array_equal(before[v.name], v.numpy()))
        key = v.name.split(":")[0]
        for k in (key + "/ExponentialMovingAverage", key):
            if k in shapes and tuple(shapes[k]) == tuple(v.shape):
                restored[scope] += int(np.array_equal(reader.get_tensor(k), v.numpy()))
                break
    return {"checkpoint": ckpt, "total": dict(total), "restored": dict(restored), "changed": dict(changed)}


class Lite0FromCheckpoint(object_detector_spec.EfficientDetModelSpec):
    """Model Maker's Lite0 spec, building the model from source and restoring the AutoML COCO checkpoint."""

    def __init__(self, ckpt, report_path, **kwargs):
        super().__init__(model_name="efficientdet-lite0", uri="", **kwargs)
        self.ckpt = ckpt
        self.report_path = report_path

    def create_model(self):
        model = train_lib.EfficientDetNetTrain(config=self.config)
        model.build((None, *self.config.image_size, 3))
        report = restore_report(model, self.ckpt)
        if report["restored"].get("efficientnet-lite0", 0) != report["total"]["efficientnet-lite0"]:
            raise RuntimeError("backbone did not restore: %s" % report)
        # The new one-class head starts at the focal-loss prior on every anchor instead of at random logits.
        for v in model.weights:
            if v.name.startswith("class_net/class-predict/pointwise_kernel"):
                v.assign(tf.zeros_like(v))
        with open(self.report_path, "w") as f:
            json.dump(report, f, indent=1)
        print("restore:", report)
        return model


def select(manifest, holdout):
    return [s["id"] for s in manifest["samples"] if s["clip"] not in holdout]


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("data")
    ap.add_argument("ckpt")
    ap.add_argument("out")
    ap.add_argument("--holdout", default="", help="comma-separated clips left out of training (and calibration)")
    ap.add_argument("--image-size", default="640x384", help="model input, WxH or one int for a square")
    ap.add_argument("--epochs", type=int, default=3)
    ap.add_argument("--batch", type=int, default=16)
    ap.add_argument("--freeze", default="efficientnet", help="regex of variables kept frozen ('' trains all)")
    ap.add_argument("--jitter", default="0.5,1.5", help="random scale range of the input pipeline")
    ap.add_argument("--calibration", type=int, default=300, help="images for int8 calibration")
    ap.add_argument("--seed", type=int, default=35)
    ap.add_argument("--mean-rgb", type=float, default=127.0, help="input normalisation mean (experiment: 127.5)")
    ap.add_argument("--stddev-rgb", type=float, default=128.0, help="input normalisation std (experiment: 127.5)")
    a = ap.parse_args()

    random.seed(a.seed)
    np.random.seed(a.seed)
    tf.random.set_seed(a.seed)
    os.makedirs(a.out, exist_ok=True)
    manifest = json.load(open(os.path.join(a.data, "manifest.json")))
    holdout = set(filter(None, a.holdout.split(",")))
    ids = select(manifest, holdout)
    rng = random.Random(a.seed)
    calib = rng.sample(sorted(set(i.rsplit("_r", 1)[0] if i.startswith("real_") else i for i in ids)), a.calibration)
    calib = [c + "_r0" if c.startswith("real_") else c for c in calib]
    images, annotations = os.path.join(a.data, "images"), os.path.join(a.data, "Annotations")
    cache = os.path.join(a.out, "cache")
    train_data = object_detector.DataLoader.from_pascal_voc(images, annotations, {1: "flag"}, annotation_filenames=ids,
                                                            cache_dir=cache)
    calib_data = object_detector.DataLoader.from_pascal_voc(images, annotations, {1: "flag"},
                                                            annotation_filenames=calib, cache_dir=cache)
    jmin, jmax = (float(x) for x in a.jitter.split(","))
    size = int(a.image_size) if a.image_size.isdigit() else a.image_size
    spec = Lite0FromCheckpoint(
        ckpt=a.ckpt, report_path=os.path.join(a.out, "restore.json"),
        hparams={"image_size": size, "jitter_min": jmin, "jitter_max": jmax, "lr_warmup_epoch": 0.25,
                 "mean_rgb": a.mean_rgb, "stddev_rgb": a.stddev_rgb},
        model_dir=os.path.join(a.out, "model_dir"), epochs=a.epochs, batch_size=a.batch,
        var_freeze_expr=a.freeze or None, tf_random_seed=a.seed)
    chosen = set(ids)
    t0 = time.time()
    model = object_detector.create(train_data, model_spec=spec, epochs=a.epochs, batch_size=a.batch,
                                   train_whole_model=not a.freeze)
    train_s = time.time() - t0
    t1 = time.time()
    quant = QuantizationConfig.for_int8(calib_data, quantization_steps=len(calib), inference_input_type=tf.uint8,
                                        inference_output_type=None,
                                        supported_ops=[tf.lite.OpsSet.TFLITE_BUILTINS_INT8,
                                                       tf.lite.OpsSet.TFLITE_BUILTINS])
    quant.experimental_new_quantizer = True
    model.export(export_dir=a.out, tflite_filename=TFLITE_NAME, quantization_config=quant,
                 export_format=[ExportFormat.TFLITE])
    report = {
        "holdout": sorted(holdout), "image_size": a.image_size, "epochs": a.epochs, "batch": a.batch, "freeze": a.freeze,
        "jitter": [jmin, jmax], "seed": a.seed, "mean_rgb": a.mean_rgb, "stddev_rgb": a.stddev_rgb, "train_images": len(ids), "calibration_images": len(calib),
        "kinds": collections.Counter(s["kind"] for s in manifest["samples"] if s["id"] in chosen),
        "train_seconds": round(train_s, 1), "export_seconds": round(time.time() - t1, 1),
    }
    with open(os.path.join(a.out, "train.json"), "w") as f:
        json.dump(report, f, indent=1)
    print("train:", report)


if __name__ == "__main__":
    main()
