#!/usr/bin/env python3
"""LiteRT invoke time per window, base YAMNet against the two-output model (F50a). Fails above +5 %.

Usage: bench_invoke.py BASE.tflite TWO_OUTPUT.tflite [WINDOWS=200]
"""
import sys
import time

import numpy as np
from ai_edge_litert.interpreter import Interpreter

WINDOW = 15600
LIMIT = 1.05
ROUNDS = 5


def per_window_ms(path: str, windows: np.ndarray) -> float:
    it = Interpreter(model_path=path)
    it.allocate_tensors()
    inp = it.get_input_details()[0]["index"]
    for x in windows[:10]:  # warm up
        it.set_tensor(inp, x)
        it.invoke()
    best = float("inf")
    for _ in range(ROUNDS):
        start = time.perf_counter()
        for x in windows:
            it.set_tensor(inp, x)
            it.invoke()
        best = min(best, (time.perf_counter() - start) / len(windows) * 1000)
    return best


def main(base: str, new: str, count: int = 200) -> None:
    windows = np.random.default_rng(50).normal(0, 0.1, (count, WINDOW)).astype("<f4")
    a, b = per_window_ms(base, windows), per_window_ms(new, windows)
    print(f"base {a:.3f} ms/window, two-output {b:.3f} ms/window, ratio {b / a:.3f} over {count} windows")
    if b > a * LIMIT:
        raise SystemExit("FAIL: two-output model is more than 5 % slower")


if __name__ == "__main__":
    if not 3 <= len(sys.argv) <= 4:
        raise SystemExit(__doc__)
    main(sys.argv[1], sys.argv[2], *map(int, sys.argv[3:]))
