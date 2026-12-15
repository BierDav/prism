#!/usr/bin/env python3
"""The trained "Sarah" model over the macOS `say` test set as the phone runs it: openWakeWord's
streaming features (80 ms steps), the classifier on the last 16 embeddings, a detection when the
score reaches the threshold, then 2 s of nothing. Same clips, crowd and SNRs as eval.py.

usage: stream_eval.py <model-name> [thresholds...]
"""
import json, os, sys
import numpy as np
from concurrent.futures import ProcessPoolExecutor

import kws_eval as E

ROOT = os.environ.get("WAKE_WORK", "/tmp/prism-wake-word")
W = None
F = None


def init(name):
    global W, F
    from openwakeword.utils import AudioFeatures
    import torch
    sd = torch.load(f"{ROOT}/models/{name}.pt", map_location="cpu")
    W = [(k, v.numpy()) for k, v in sd.items()]
    F = AudioFeatures(inference_framework="onnx", ncpu=1)


def classify(x):  # (16, 96) -> P
    h = x.reshape(-1).astype(np.float32)
    params = dict(W)
    idx = sorted({int(k.split(".")[1]) for k in params})
    for i in idx:
        w, b = params[f"net.{i}.weight"], params[f"net.{i}.bias"]
        if w.ndim == 2:
            h = w @ h + b
        else:  # LayerNorm
            h = (h - h.mean()) / np.sqrt(h.var() + 1e-5) * w + b
            h = np.maximum(h, 0)
    return 1 / (1 + np.exp(-h[0]))


def run_clip(audio):
    """Scores per 80 ms step, the time (s) at the step's end."""
    F.reset()
    x = (np.clip(audio, -1, 1) * 32767).astype(np.int16)
    out = []
    for i in range(0, len(x) - 1279, 1280):
        F(x[i:i + 1280])
        feats = F.get_features(16)[0]
        out.append(((i + 1280) / 16000, classify(feats)))
    return out


def job(items):
    res = []
    for m, snr, seed in items:
        a = E.mixed(m["path"], snr, seed)
        res.append({"path": m["path"], "snr": snr, "dur": len(a) / 16000, "scores": [round(float(s), 4) for _, s in run_clip(a)]})
    return res


def main():
    name = sys.argv[1]
    out = f"{ROOT}/results_ww/{name}.json"
    os.makedirs(f"{ROOT}/results_ww", exist_ok=True)
    if not os.path.exists(out):
        items = [(m, snr, hash((m["path"], snr)) & 0xffff) for m in E.META if m["kind"] in ("pos", "neg") for snr in [None, 10, 5, 0]]
        chunks = [items[i::16] for i in range(16)]
        with ProcessPoolExecutor(16, initializer=init, initargs=(name,)) as ex:
            res = [r for part in ex.map(job, chunks) for r in part]
        json.dump(res, open(out, "w"))
    res = json.load(open(out))
    thrs = [float(t) for t in sys.argv[2:]] or [0.5, 0.7, 0.9, 0.95]
    for thr in thrs:
        row = []
        for snr in [None, 10, 5, 0]:
            p = n = 0
            secs = hits = 0.0
            for r in res:
                if r["snr"] != snr:
                    continue
                s = np.array(r["scores"])
                det, last = 0, -99
                for i in np.flatnonzero(s >= thr):
                    if i - last > 25:
                        det += 1
                        last = i
                if "__neg_" in r["path"]:
                    # "Zara" said as German "Sarah" is: the same word, not counted.
                    if "neg_en_3" in r["path"] or "neg_de_4" in r["path"]:
                        continue
                    secs += r["dur"]; hits += det
                else:
                    n += 1; p += det > 0
            row.append(f"{'clean' if snr is None else str(snr) + 'dB'}: rec {p / n * 100:3.0f}% FP/h {hits / secs * 3600:5.1f}")
        print(f"{name} @{thr:<5}", " | ".join(row))


if __name__ == "__main__":
    main()
