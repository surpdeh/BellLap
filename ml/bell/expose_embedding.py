#!/usr/bin/env python3
"""Adds YAMNet's 1024-wide embedding as a second output of yamnet.tflite (F50a).

The shipped model computes the embedding (tensor `tower0/network/layer28/reduce_mean`) and then applies the
classifier. Appending that tensor to the subgraph outputs makes LiteRT return it next to the 521 scores, with no
TensorFlow. The schema comes from the `ai-edge-litert` wheel. Output 0 is untouched, so scores stay bit-identical.
The label zip appended to the flatbuffer is rebuilt with fixed timestamps, so the output sha is deterministic.

Usage: expose_embedding.py IN.tflite OUT.tflite     (prints the sha256 of OUT)
       expose_embedding.py --check IN.tflite OUT.tflite   (also asserts bit-identity on 32 seeded windows)
"""
import hashlib
import io
import pathlib
import sys
import zipfile

import numpy as np
from ai_edge_litert import schema_py_generated as schema
from ai_edge_litert.interpreter import Interpreter

import flatbuffers

EMBEDDING_TENSOR = b"tower0/network/layer28/reduce_mean"
EMBEDDING_DIM = 1024
WINDOW = 15600
CHECK_WINDOWS = 32
FIXED_DATE = (1980, 1, 1, 0, 0, 0)


def expose(src: bytes) -> bytes:
    model = schema.ModelT.InitFromObj(schema.Model.GetRootAsModel(bytearray(src), 0))
    graph = model.subgraphs[0]
    matches = [i for i, t in enumerate(graph.tensors) if t.name == EMBEDDING_TENSOR]
    if len(matches) != 1:
        raise SystemExit(f"expected one tensor named {EMBEDDING_TENSOR!r}, found {len(matches)}")
    graph.outputs = np.append(graph.outputs, np.int32(matches[0])).astype(np.int32)
    builder = flatbuffers.Builder(len(src))
    builder.Finish(model.Pack(builder), file_identifier=b"TFL3")
    flat = bytes(builder.Output())
    out = io.BytesIO()
    out.write(flat)
    with zipfile.ZipFile(io.BytesIO(src)) as old, zipfile.ZipFile(out, "a") as new:
        for info in sorted(old.infolist(), key=lambda i: i.filename):
            entry = zipfile.ZipInfo(info.filename, FIXED_DATE)
            entry.compress_type = info.compress_type
            entry.external_attr = info.external_attr
            new.writestr(entry, old.read(info))
    return out.getvalue()


def interpreter(path: str) -> Interpreter:
    it = Interpreter(model_path=path)
    it.allocate_tensors()
    return it


def run(it: Interpreter, x: np.ndarray):
    it.set_tensor(it.get_input_details()[0]["index"], x)
    it.invoke()
    return [it.get_tensor(d["index"]).copy().reshape(-1) for d in it.get_output_details()]


def check(base: str, new: str) -> None:
    a, b = interpreter(base), interpreter(new)
    rng = np.random.default_rng(50)
    for n in range(CHECK_WINDOWS):
        x = np.clip(rng.normal(0, 0.1 * (1 + n % 4), WINDOW), -1, 1).astype("<f4")
        scores = run(a, x)[0]
        out = run(b, x)
        if not np.array_equal(scores, out[0]):
            raise SystemExit(f"window {n}: output 0 differs from base YAMNet")
        if out[1].size != EMBEDDING_DIM:
            raise SystemExit(f"window {n}: embedding has {out[1].size} values, expected {EMBEDDING_DIM}")
    print(f"check ok: output 0 bit-identical and output 1 has {EMBEDDING_DIM} values on {CHECK_WINDOWS} windows")


def main(argv) -> None:
    do_check = argv[:1] == ["--check"]
    args = argv[1:] if do_check else argv
    if len(args) != 2:
        raise SystemExit(__doc__)
    src, dst = args
    data = expose(pathlib.Path(src).read_bytes())
    pathlib.Path(dst).write_bytes(data)
    if do_check:
        check(src, dst)
    print(hashlib.sha256(data).hexdigest())


if __name__ == "__main__":
    main(sys.argv[1:])
