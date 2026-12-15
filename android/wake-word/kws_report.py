#!/usr/bin/env python3
import json, glob, os, collections
ROOT = os.environ.get("WAKE_WORK", "/tmp/prism-wake-word")

for f in sorted(glob.glob(ROOT + "/results/*.json")):
    res = json.load(open(f))
    by = collections.defaultdict(lambda: [0, 0, 0.0, 0])  # pos hits, pos n, neg seconds, neg hits
    for r in res:
        b = by[r["snr"]]
        name = os.path.basename(r["path"])
        if "__neg_" in name:
            b[2] += r["dur"]; b[3] += len(r["hits"])
        else:
            b[1] += 1; b[0] += bool(r["hits"])
    row = []
    for snr in [None, 10, 5, 0]:
        p, n, s, h = by[snr]
        row.append(f"{'clean' if snr is None else str(snr)+'dB'}: rec {p/n*100:3.0f}% FP/h {h/s*3600:5.1f}")
    print(f"{os.path.basename(f)[:-5]:28s} " + " | ".join(row))
