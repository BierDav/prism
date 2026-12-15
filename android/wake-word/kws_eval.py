#!/usr/bin/env python3
"""Run keyword-spotter configs over the synthesized set, clean and in crowd babble.

Writes detections (clip id, time) per config x condition to results/<name>.json.
"""
import json, os, sys, random
import numpy as np, soundfile as sf
import sherpa_onnx
from concurrent.futures import ProcessPoolExecutor

ROOT = os.environ.get("WAKE_WORK", "/tmp/prism-wake-word")
SR = 16000
META = json.load(open(ROOT + "/meta.json"))
G = ROOT + "/sherpa-onnx-kws-zipformer-gigaspeech-3.3M-2024-01-01"
P = ROOT + "/sherpa-onnx-kws-zipformer-zh-en-3M-2025-12-20"
MODELS = {
    "giga": dict(tokens=f"{G}/tokens.txt", encoder=f"{G}/encoder-epoch-12-avg-2-chunk-16-left-64.int8.onnx",
                 decoder=f"{G}/decoder-epoch-12-avg-2-chunk-16-left-64.onnx", joiner=f"{G}/joiner-epoch-12-avg-2-chunk-16-left-64.int8.onnx"),
    "phone": dict(tokens=f"{P}/tokens.txt", encoder=f"{P}/encoder-epoch-13-avg-2-chunk-16-left-64.int8.onnx",
                  decoder=f"{P}/decoder-epoch-13-avg-2-chunk-16-left-64.onnx", joiner=f"{P}/joiner-epoch-13-avg-2-chunk-16-left-64.int8.onnx"),
}


def load(p):
    a, sr = sf.read(p, dtype="float32")
    assert sr == SR
    return a


def babble_track(n, seed, talkers=6):
    """A crowd: `talkers` random negative sentences at a time, from other voices, looped."""
    rng = random.Random(seed)
    negs = [m["path"] for m in META if m["kind"] == "neg"]
    out = np.zeros(n, np.float32)
    for _ in range(talkers):
        pos = rng.randint(-SR, 0)
        while pos < n:
            a = load(rng.choice(negs)) * rng.uniform(0.5, 1.0)
            s, e = max(pos, 0), min(pos + len(a), n)
            if e > s:
                out[s:e] += a[s - pos:e - pos]
            pos += len(a) + rng.randint(0, SR // 3)
    return out


def rms(a):
    act = a[np.abs(a) > 0.01]
    return float(np.sqrt(np.mean(act ** 2))) if len(act) else 1e-6


def mixed(path, snr, seed, pad=1.0):
    a = load(path)
    a = np.concatenate([np.zeros(int(pad * SR), np.float32), a, np.zeros(int(pad * SR), np.float32)])
    # A phone's microphone is never digital silence: its noise floor, about -70 dBFS.
    a = a + np.random.default_rng(seed).normal(0, 3e-4, len(a)).astype(np.float32)
    if snr is None:
        return a
    b = babble_track(len(a), seed)
    b *= rms(a) / rms(b) / (10 ** (snr / 20))
    m = a + b
    peak = np.max(np.abs(m))
    return m / peak * 0.9 if peak > 0.99 else m


def spot(cfg, audio):
    """Detections (seconds) with a fresh stream; reset after each, 2 s cooldown like the app."""
    kws = SPOTTERS[cfg["model"]]
    st = kws.create_stream(cfg["keywords"])
    hits, fed, last = [], 0, -9.0
    for i in range(0, len(audio), 1600):
        ch = audio[i:i + 1600]
        st.accept_waveform(SR, ch)
        fed += len(ch)
        while kws.is_ready(st):
            kws.decode_stream(st)
            r = kws.get_result(st)
            if r:
                t = fed / SR
                kws.reset_stream(st)
                if t - last >= 2.0:
                    hits.append(t)
                    last = t
    return hits


SPOTTERS = {}


def init():
    for k, m in MODELS.items():
        SPOTTERS[k] = sherpa_onnx.KeywordSpotter(keywords_file=f"{ROOT}/empty_kw.txt", num_threads=1,
                                                 max_active_paths=4, num_trailing_blanks=2, **m)


def job(args):
    cfg, items = args
    out = []
    for m, snr, seed in items:
        a = mixed(m["path"], snr, seed)
        out.append({"path": m["path"], "snr": snr, "hits": spot(cfg, a), "dur": len(a) / SR})
    return out


def run(cfg, kinds, snrs, workers=10):
    items = [(m, snr, hash((m["path"], snr)) & 0xffff) for m in META if m["kind"] in kinds for snr in snrs]
    chunks = [items[i::workers] for i in range(workers)]
    with ProcessPoolExecutor(workers, initializer=init) as ex:
        res = [r for part in ex.map(job, [(cfg, c) for c in chunks]) for r in part]
    return res


if __name__ == "__main__":
    open(ROOT + "/empty_kw.txt", "w").write("")
