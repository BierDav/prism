#!/usr/bin/env python3
"""When a detection comes after "Sarah" ends: held-out Piper speakers, the word with a command
right after it (as said in one breath), at a phone's noise floor, streamed as the phone does.

usage: lag.py <model-name> <threshold> [count]
"""
import glob, os, random, sys
import numpy as np

import stream_eval as S
ROOT = os.environ.get("WAKE_WORK", "/tmp/prism-wake-word")


def main(name, thr, count=300):
    S.init(name)
    rng = random.Random(0)
    pos = sorted(glob.glob(ROOT + "/train/val/pos/*.npy"))
    cmd = sorted(glob.glob(ROOT + "/train/val/cmd/*.npy"))
    lags, missed = [], 0
    for _ in range(count):
        w = np.load(rng.choice(pos)).astype(np.float32) / 32768
        c = np.load(rng.choice(cmd)).astype(np.float32) / 32768
        lead = int(16000 * rng.uniform(2.0, 2.6))  # the model warms up, and the step grid falls anywhere
        gap = int(16000 * rng.uniform(0, 0.15))
        a = np.concatenate([np.zeros(lead, np.float32), w, np.zeros(gap, np.float32), c, np.zeros(16000, np.float32)])
        a = a * 0.5 / np.max(np.abs(a)) + np.random.default_rng(len(lags)).normal(0, 3e-4, len(a)).astype(np.float32)
        # The word's end: its last sample above 2 % of its peak (the clips keep 50 ms after it).
        idx = np.flatnonzero(np.abs(w) > 0.02 * np.max(np.abs(w)))
        end = (lead + idx[-1]) / 16000
        hit = next((t for t, s in S.run_clip(a) if s >= thr), None)
        if hit is None:
            missed += 1
        else:
            lags.append(hit - end)
    lags = np.array(lags)
    q = np.percentile(lags, [1, 5, 50, 95, 99])
    print(f"{name} @{thr}: heard {len(lags)}/{count}; lag after the word's end, s: "
          f"p1 {q[0]:.2f} p5 {q[1]:.2f} median {q[2]:.2f} p95 {q[3]:.2f} p99 {q[4]:.2f}, min {lags.min():.2f} max {lags.max():.2f}")


if __name__ == "__main__":
    main(sys.argv[1], float(sys.argv[2]), int(sys.argv[3]) if len(sys.argv) > 3 else 300)
