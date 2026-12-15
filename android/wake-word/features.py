#!/usr/bin/env python3
"""Augmented 2 s clips -> openWakeWord embeddings (N, 16, 96), for training the "Sarah" classifier.

Positives: "Sarah" ending 0..240 ms before the window's end, often with speech before it and a
command right after it, in a room (RIR) and in noise: crowd babble (Piper sentences), DEMAND's
recordings (cafeteria, restaurant, station, street, bus, ...), or both, at -3..20 dB, at any level.
Negatives: near-miss words placed like the word, sentences, noise alone, a cut-off "Sarah",
and "Sarah" that ended more than 0.6 s before the window's end (so it fires once, right after the word).

usage: features.py <split> <kind> <count> <seed>
"""
import glob, os, random, sys
import numpy as np, soundfile as sf
from scipy.signal import fftconvolve

ROOT = os.environ.get("WAKE_WORK", "/tmp/prism-wake-word")
SR, N = 16000, 32000


def clips(split, kind):
    fs = sorted(glob.glob(f"{ROOT}/train/{split}/{kind}/*.npy"))
    if kind == "pos":
        # Piper's MLS voice goes on babbling after the word; anything as long is no "Sarah".
        fs = [f for f in fs if "mls-medium" not in f and len(np.load(f, mmap_mode="r")) <= 1.3 * SR]
    return fs


class Pool:
    def __init__(self, split, seed):
        self.rng = random.Random(seed)
        self.npr = np.random.default_rng(seed)
        self.pos, self.adv = clips(split, "pos"), clips(split, "adv")
        self.sent, self.cmd = clips(split, "sent"), clips(split, "cmd")
        self.noise = [sf.read(f, dtype="float32")[0] for f in sorted(glob.glob(f"{ROOT}/noise/demand/*/*.wav"))]
        # DEMAND: the first 80 % of each recording for training, the rest held out.
        cut = lambda a: a[: int(len(a) * 0.8)] if split == "train" else a[int(len(a) * 0.8):]
        self.noise = [cut(a) for a in self.noise]
        rirs = sorted(glob.glob(f"{ROOT}/noise/rir/*.wav"))
        self.rirs = [sf.read(f, dtype="float32")[0] for f in rirs]
        self.rirs = [r if r.ndim == 1 else r[:, 0] for r in self.rirs]

    def load(self, path):
        return np.load(path).astype(np.float32) / 32768

    def perturbed(self, a):
        """Speed and pitch together, +-8 %: more voices than the TTS has."""
        f = self.rng.uniform(0.92, 1.08)
        if abs(f - 1) < 0.01:
            return a
        n = int(len(a) / f)
        return np.interp(np.arange(n) * f, np.arange(len(a)), a).astype(np.float32)

    def babble(self, n):
        out = np.zeros(n, np.float32)
        for _ in range(self.rng.randint(3, 8)):
            pos = self.rng.randint(-SR, SR // 2)
            while pos < n:
                a = self.load(self.rng.choice(self.sent)) * self.rng.uniform(0.3, 1.0)
                s, e = max(pos, 0), min(pos + len(a), n)
                if e > s:
                    out[s:e] += a[s - pos:e - pos]
                pos += len(a) + self.rng.randint(0, SR // 4)
        return out

    def background(self, n):
        k = self.rng.random()
        if k < 0.4:
            b = self.babble(n)
        else:
            a = self.rng.choice(self.noise)
            s = self.rng.randint(0, len(a) - n - 1)
            b = a[s:s + n].copy()
            if k > 0.75:  # both: a crowd somewhere noisy
                bb = self.babble(n)
                b = b / (rms(b) + 1e-9) + bb / (rms(bb) + 1e-9) * self.rng.uniform(0.3, 1.5)
        return b

    def room(self, a):
        if self.rng.random() < 0.5 or not self.rirs:
            return a
        r = self.rng.choice(self.rirs)
        r = r[np.argmax(np.abs(r)):][: SR]
        y = fftconvolve(a, r)[: len(a)]
        return y / (np.max(np.abs(y)) + 1e-9) * np.max(np.abs(a))

    def finish(self, speech, noisy=True):
        """speech: N samples (may be all zeros); in a room, in noise, at a random level -> int16."""
        speech = self.room(speech)
        if noisy and self.rng.random() < 0.9:
            b = self.background(N)
            if rms(speech) > 1e-4:
                snr = self.rng.uniform(-3, 20)
                b = b * rms(speech) / (rms(b) + 1e-9) / 10 ** (snr / 20)
                x = speech + b
            else:
                x = b
        else:
            x = speech + self.npr.normal(0, 1e-4, N).astype(np.float32)
        peak = np.max(np.abs(x)) + 1e-9
        x = x / peak * 10 ** (self.rng.uniform(-35, -1) / 20)
        return (np.clip(x, -1, 1) * 32767).astype(np.int16)

    def lead(self, n):
        """What comes before the word: silence or the end of some speech."""
        out = np.zeros(n, np.float32)
        if self.rng.random() < 0.5:
            a = self.load(self.rng.choice(self.sent))
            gap = self.rng.randint(0, SR // 3)
            a = a[-(n - gap):] if n - gap > 0 else a[:0]
            out[n - gap - len(a): n - gap] = a
        return out

    def placed(self, word, end_at, after=True):
        """word ending at sample end_at, speech before it, maybe a command after it."""
        x = np.zeros(N, np.float32)
        start = end_at - len(word)
        if start < 0:
            word, start = word[-end_at:], 0
        x[:start] = self.lead(start)
        x[start:end_at] = word * self.rng.uniform(0.6, 1.0) / (np.max(np.abs(word)) + 1e-9)
        if after and end_at < N and self.rng.random() < 0.6:
            c = self.load(self.rng.choice(self.cmd))
            gap = self.rng.randint(0, SR // 6)
            c = c[: max(0, N - end_at - gap)]
            if len(c) == 0:
                return x
            x[end_at + gap: end_at + gap + len(c)] = c / (np.max(np.abs(c)) + 1e-9) * self.rng.uniform(0.6, 1.0)
        return x

    def example(self, kind):
        r = self.rng
        if kind == "pos":
            return self.finish(self.placed(self.perturbed(self.load(r.choice(self.pos))), N - r.randint(0, int(0.24 * SR))))
        if kind == "adv":
            return self.finish(self.placed(self.perturbed(self.load(r.choice(self.adv))), N - r.randint(0, int(0.4 * SR))))
        if kind == "late":  # "Sarah" long over: the window has moved on
            return self.finish(self.placed(self.load(r.choice(self.pos)), N - r.randint(int(0.6 * SR), int(1.4 * SR))))
        if kind == "cut":  # the word's beginning only ("Sa-")
            w = self.load(r.choice(self.pos))
            return self.finish(self.placed(w[: int(len(w) * r.uniform(0.3, 0.6))], N - r.randint(0, int(0.3 * SR)), after=False))
        if kind == "sent":
            a = np.concatenate([self.load(r.choice(self.sent)) for _ in range(3)])
            s = r.randint(0, max(0, len(a) - N))
            x = np.zeros(N, np.float32)
            seg = a[s:s + N]
            x[:len(seg)] = seg
            return self.finish(x)
        if kind == "noise":
            return self.finish(np.zeros(N, np.float32))
        raise ValueError(kind)


def rms(a):
    return float(np.sqrt(np.mean(a.astype(np.float64) ** 2)))


def main(split, kind, count, seed):
    from torchfeat import Feats
    out = f"{ROOT}/feats/{split}_{kind}_{seed}.npy"
    if os.path.exists(out):
        return
    pool = Pool(split, seed)
    F = Feats()
    feats = []
    for i in range(0, count, 256):
        x = np.stack([pool.example(kind) for _ in range(min(256, count - i))])
        e = F(x)
        feats.append(e.astype(np.float16))
    np.save(out, np.concatenate(feats))


if __name__ == "__main__":
    os.makedirs(f"{ROOT}/feats", exist_ok=True)
    main(sys.argv[1], sys.argv[2], int(sys.argv[3]), int(sys.argv[4]))
