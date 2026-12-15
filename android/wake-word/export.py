#!/usr/bin/env python3
"""A trained classifier (models/<name>.pt) -> the app's sarah.bin (WakeModel.kt's WordClassifier
format), and a fixture of windows with PyTorch's scores for android/test/WakeModelTest.kt.

usage: export.py <name> <out.bin> <fixture.bin>
"""
import os, struct, sys
import numpy as np, torch
ROOT = os.environ.get("WAKE_WORK", "/tmp/prism-wake-word")

from train import Net, load


def main(name, out, fixture):
    sd = torch.load(f"{ROOT}/models/{name}.pt", map_location="cpu")
    width = sd["net.2.weight"].shape[0]
    model = Net(width).eval()
    model.load_state_dict(sd)
    layers = []
    for m in model.net:
        if isinstance(m, torch.nn.Linear):
            layers.append((0, m.in_features, m.out_features, [m.weight.detach().numpy(), m.bias.detach().numpy()]))
        elif isinstance(m, torch.nn.LayerNorm):
            assert m.eps == 1e-5
            n = m.normalized_shape[0]
            layers.append((1, n, n, [m.weight.detach().numpy(), m.bias.detach().numpy()]))
    b = bytearray(b"PWW1") + struct.pack("<i", len(layers))
    for kind, i, o, arrays in layers:
        b += struct.pack("<iii", kind, i, o)
        for a in arrays:
            b += np.ascontiguousarray(a, "<f4").tobytes()
    open(out, "wb").write(b)
    # Fixture: "PWWF", count, then per window 1536 floats and PyTorch's score.
    rng = np.random.default_rng(0)
    pos, neg = load("val", "pos"), load("val", "sent")
    x = np.concatenate([pos[rng.integers(0, len(pos), 4)], neg[rng.integers(0, len(neg), 4)]]).astype(np.float32)
    with torch.no_grad():
        s = torch.sigmoid(model(torch.from_numpy(x))).numpy()
    f = bytearray(b"PWWF") + struct.pack("<i", len(x))
    for xi, si in zip(x, s):
        f += np.ascontiguousarray(xi.reshape(-1), "<f4").tobytes() + struct.pack("<f", si)
    open(fixture, "wb").write(f)
    print(f"{out}: {len(b)} bytes, layers {[(k, i, o) for k, i, o, _ in layers]}; scores {np.round(s, 4).tolist()}")


if __name__ == "__main__":
    main(*sys.argv[1:4])
