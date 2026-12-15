#!/usr/bin/env python3
"""German-style "Sarah" (/ˈzaːra/) from the English multi-speaker voices: their 1 000 speakers
say it as accented speakers do ("Sahra", "Zahra", "Saara"). Same split by speaker as synth_train."""
import os, random, sys
import numpy as np
from concurrent.futures import ProcessPoolExecutor
from scipy.signal import resample_poly
import synth_train as G

TEXTS = ["Sahra", "Zahra", "Saara", "Zahra!", "Sahra?", "Hey Zahra", "Hallo Sahra", "Zahra,", "Okay Sahra"]
PER = {"en_US-libritts_r-medium": 6, "en_GB-vctk-medium": 20, "en_US-l2arctic-medium": 40, "en_US-arctic-medium": 30}


def work(args):
    name, speakers = args
    import onnxruntime
    _O = onnxruntime.SessionOptions
    def one():
        o = _O(); o.intra_op_num_threads = 1; o.inter_op_num_threads = 1; return o
    onnxruntime.SessionOptions = one
    from piper_tts import PiperVoice, SynthesisConfig
    v = PiperVoice.load(f"{G.ROOT}/piper/{name}.onnx")
    n = 0
    for spk in speakers:
        rng = random.Random(hash((name, spk)) & 0xffffffff)
        split = "val" if rng.random() < 0.1 else "train"  # the same draw as synth_train: the same split
        r2 = random.Random(hash(("de-style", name, spk)) & 0xffffffff)
        for i in range(PER[name]):
            path = f"{G.OUT}/{split}/pos/destyle-{name}_{spk}_{i}.npy"
            if os.path.exists(path):
                continue
            cfg = SynthesisConfig(speaker_id=spk, length_scale=r2.uniform(0.75, 1.35), noise_scale=r2.uniform(0.4, 1.0), noise_w_scale=r2.uniform(0.5, 1.1))
            a = np.concatenate([c.audio_float_array for c in v.synthesize(r2.choice(TEXTS), syn_config=cfg)])
            a = G.trim(resample_poly(a, 16000, v.config.sample_rate))
            np.save(path, (np.clip(a, -1, 1) * 32767).astype(np.int16))
            n += 1
    return name, n


if __name__ == "__main__":
    import json
    jobs = []
    for name in PER:
        k = json.load(open(f"{G.ROOT}/piper/{name}.onnx.json"))["num_speakers"]
        spk = list(range(k)); step = max(1, len(spk) // 14)
        jobs += [(name, spk[i:i + step]) for i in range(0, len(spk), step)]
    with ProcessPoolExecutor(16) as ex:
        for r in ex.map(work, jobs):
            print(*r, flush=True)
