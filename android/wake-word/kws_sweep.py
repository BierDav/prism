#!/usr/bin/env python3
import json, os, sys, time
from kws_eval import run
ROOT = os.environ.get("WAKE_WORK", "/tmp/prism-wake-word")

SNRS = [None, 10, 5, 0]


def kw(spellings, boost, thr, tag):
    return "/".join(f"{s} :{boost} #{thr} @{tag}" for s in spellings)


CONFIGS = {
    "prism_giga_default": dict(model="giga", keywords=kw(["▁P RI S M", "▁P RI Z M"], 1.5, 0.25, "PRISM"), pos="prism"),
}
for b, t in [(1.5, 0.25), (1.5, 0.15), (2.0, 0.10), (2.5, 0.08)]:
    CONFIGS[f"sarah_giga_b{b}_t{t}"] = dict(model="giga", keywords=kw(["▁SA RA H", "▁SA RA"], b, t, "SARAH"), pos="pos")
    CONFIGS[f"sarah_phone_b{b}_t{t}"] = dict(
        model="phone", keywords=kw(["S EH1 R AH0", "Z AA1 R AH0", "S AA1 R AH0"], b, t, "SARAH"), pos="pos")

if __name__ == "__main__":
    want = sys.argv[1:] or list(CONFIGS)
    for name in want:
        cfg = CONFIGS[name]
        t0 = time.time()
        res = run(cfg, {cfg["pos"], "neg"}, SNRS)
        json.dump(res, open(f"{ROOT}/results/{name}.json", "w"))
        print(name, f"{time.time() - t0:.0f}s", flush=True)
