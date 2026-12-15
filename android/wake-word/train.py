#!/usr/bin/env python3
"""Train the "Sarah" classifier over openWakeWord embeddings (16 x 96 -> P(word)).

Positives: augmented Piper "Sarah". Negatives: our augmented near-misses, sentences, noise,
cut-off and long-over "Sarah"; and ACAV100M (2000 h of everything, openWakeWord's features).
Picks the step with the best held-out recall whose false accepts on openWakeWord's 11 h
validation set stay under the target.

usage: train.py <out-name> [width] [steps] [target_fp_per_hour]
"""
import glob, json, os, sys, time
import numpy as np, torch
import torch.nn as nn

ROOT = os.environ.get("WAKE_WORK", "/tmp/prism-wake-word")
DEV = "mps"
torch.manual_seed(0)
rng = np.random.default_rng(0)


class Net(nn.Module):
    def __init__(self, width=128, blocks=1, dropout=0.0):
        super().__init__()
        layers = [nn.Flatten(), nn.Dropout(dropout / 2), nn.Linear(16 * 96, width), nn.LayerNorm(width), nn.ReLU()]
        for _ in range(blocks):
            layers += [nn.Dropout(dropout), nn.Linear(width, width), nn.LayerNorm(width), nn.ReLU()]
        layers += [nn.Dropout(dropout)]
        layers += [nn.Linear(width, 1)]
        self.net = nn.Sequential(*layers)

    def forward(self, x):
        return self.net(x).squeeze(-1)  # logits


def load(split, kind):
    fs = sorted(glob.glob(f"{ROOT}/feats/{split}_{kind}_*.npy"))
    return np.concatenate([np.load(f) for f in fs]) if fs else np.zeros((0, 16, 96), np.float16)


def acav(rows_in_ram=2_000_000, block=100_000):
    """ACAV100M's windows: random contiguous blocks, read into memory once."""
    size = os.path.getsize(f"{ROOT}/data/acav.npy") - 128
    rows = min(5625000, size // (16 * 96 * 2))
    m = np.memmap(f"{ROOT}/data/acav.npy", np.float16, "r", 128, (rows, 16, 96))
    starts = np.sort(np.random.default_rng(1).choice(rows // block, rows_in_ram // block, replace=False)) * block
    return np.concatenate([np.asarray(m[s:s + block]) for s in starts])


def windows(frames):
    """openWakeWord's validation set: contiguous 80 ms frames -> every 16-frame window."""
    idx = np.arange(16)[None, :] + np.arange(len(frames) - 15)[:, None]
    return frames[idx]


@torch.no_grad()
def scores(model, x, bs=8192):
    out = []
    for i in range(0, len(x), bs):
        out.append(torch.sigmoid(model(torch.from_numpy(np.asarray(x[i:i + bs], np.float32)).to(DEV))).cpu().numpy())
    return np.concatenate(out) if out else np.zeros(0)


def fp_per_hour(s, thr, hours, refractory=25):
    """Detections in a stream of window scores: crossings, then 2 s (25 frames) of nothing."""
    n, last = 0, -10 ** 9
    for i in np.flatnonzero(s >= thr):
        if i - last > refractory:
            n += 1
            last = i
    return n / hours


def main():
    name = sys.argv[1]
    width = int(sys.argv[2]) if len(sys.argv) > 2 else 128
    steps = int(sys.argv[3]) if len(sys.argv) > 3 else 20000
    target = float(sys.argv[4]) if len(sys.argv) > 4 else 0.3
    use_acav = os.environ.get("ACAV", "1") == "1"
    max_nw = float(os.environ.get("NW", "10"))
    dropout = float(os.environ.get("DROPOUT", "0.3"))
    n_acav = int(os.environ.get("NACAV", "2048"))

    kinds = ["adv", "late", "cut", "sent", "noise"]
    pos = load("train", "pos")
    neg = {k: load("train", k) for k in kinds}
    vpos = load("val", "pos")
    vneg = {k: load("val", k) for k in kinds}
    A = acav() if use_acav else np.zeros((0, 16, 96), np.float16)
    val = np.load(f"{ROOT}/data/validation_set_features.npy")
    vwin = windows(val)
    vhours = len(val) * 0.08 / 3600
    print("pos", len(pos), {k: len(v) for k, v in neg.items()}, "acav", len(A), "val pos", len(vpos), f"val {vhours:.1f} h", flush=True)

    blocks = int(os.environ.get("BLOCKS", "1"))
    model = Net(width, blocks, dropout=dropout).to(DEV)
    hard = np.zeros((0, 16, 96), np.float16)
    mine_from = A if use_acav else np.concatenate([neg[k] for k in kinds])
    opt = torch.optim.AdamW(model.parameters(), lr=1e-3, weight_decay=1e-2)
    sched = torch.optim.lr_scheduler.OneCycleLR(opt, max_lr=1e-3, total_steps=steps, pct_start=0.1)
    bce = nn.BCEWithLogitsLoss(reduction="none")
    best, log = None, []
    t0 = time.time()
    for step in range(steps):
        # Negatives weigh more as training goes on: first learn the word, then to keep quiet.
        nw = 1 + (max_nw - 1) * min(1.0, step / (0.6 * steps))
        # Hard negatives: what of the negatives scores highest now, mined again every 1000 steps.
        if step >= 1000 and step % 1000 == 0:
            model.eval()
            ix = np.sort(rng.choice(len(mine_from), min(len(mine_from), 1_000_000), replace=False))
            cand = mine_from[ix]
            sc = scores(model, cand)
            top = np.argsort(-sc)[:20000]
            top = top[sc[top] > 0.05]
            hard = np.concatenate([hard, cand[top]])[-100_000:]
            print("mined", len(top), "hard", len(hard), flush=True)
        P = pos[rng.integers(0, len(pos), 256)]
        Ns = [neg[k][rng.integers(0, len(neg[k]), 128)] for k in kinds if len(neg[k])]
        if use_acav:
            Ns.append(A[np.sort(rng.choice(len(A), n_acav, replace=False))])
        if len(hard):
            Ns.append(hard[rng.integers(0, len(hard), 256)])
        x = torch.from_numpy(np.concatenate([P] + Ns).astype(np.float32)).to(DEV)
        y = torch.cat([torch.ones(len(P)), torch.zeros(len(x) - len(P))]).to(DEV)
        # A little noise on the features, against overfitting to the synthetic voices.
        x = x + 0.05 * torch.randn_like(x) * x.std()
        model.train()
        # Each class's mean, the negatives' weighed nw: so many more negatives don't drown the word.
        per = bce(model(x), y)
        loss = per[:len(P)].mean() + nw * per[len(P):].mean()
        opt.zero_grad()
        loss.backward()
        opt.step()
        sched.step()
        if (step + 1) % 1000 == 0 or step + 1 == steps:
            model.eval()
            sv = scores(model, vwin)
            sp = scores(model, vpos)
            row = {"step": step + 1, "loss": float(loss.detach())}
            for thr in [0.5, 0.7, 0.9]:
                row[f"rec@{thr}"] = float((sp >= thr).mean())
                row[f"fph@{thr}"] = fp_per_hour(sv, thr, vhours)
            for k in kinds:
                row[f"{k}@0.5"] = float((scores(model, vneg[k]) >= 0.5).mean())
            log.append(row)
            print(json.dumps({k: round(v, 4) if isinstance(v, float) else v for k, v in row.items()}), f"{time.time() - t0:.0f}s", flush=True)
            torch.save(model.state_dict(), f"{ROOT}/models/{name}_s{step + 1}.pt")
            if step + 1 >= steps * 0.5:
                ok = [thr for thr in [0.5, 0.7, 0.9] if row[f"fph@{thr}"] <= target]
                if ok:
                    rec = row[f"rec@{ok[0]}"]
                    if best is None or rec > best[0]:
                        best = (rec, ok[0], step + 1)
                        torch.save(model.state_dict(), f"{ROOT}/models/{name}.pt")
    json.dump({"best": best, "log": log, "width": width, "dropout": dropout, "acav": use_acav, "nw": max_nw, "blocks": blocks}, open(f"{ROOT}/models/{name}.json", "w"), indent=1)
    print("best", best)


if __name__ == "__main__":
    os.makedirs(f"{ROOT}/models", exist_ok=True)
    main()
