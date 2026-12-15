"""Recall at matched false detections an hour (openWakeWord's 11 h validation set), per checkpoint.

usage: curve.py <name>:<width>:<blocks>... (run in $WAKE_WORK)
"""
import os
ROOT = os.environ.get("WAKE_WORK", "/tmp/prism-wake-word")
os.chdir(ROOT)
import numpy as np, torch, sys, json
from train import Net, load, windows, scores, fp_per_hour
val=np.load('data/validation_set_features.npy'); vw=windows(val); hours=len(val)*0.08/3600
vp=load('val','pos')
for spec in sys.argv[1:]:
    name, width, blocks = spec.split(':')
    m=Net(int(width), int(blocks)).to('mps').eval(); m.load_state_dict(torch.load(f'models/{name}.pt'))
    sv=scores(m, vw); sp=scores(m, vp)
    out=[]
    for target in [0.25, 0.5, 1.0, 2.0]:
        # the lowest threshold whose FP/h is at most the target
        thr=next((t for t in np.concatenate([np.arange(0.5,0.99,0.01), np.arange(0.99,0.99999,0.0005)]) if fp_per_hour(sv,t,hours)<=target), None)
        out.append(f"FP<={target}/h: thr {thr:.4f} rec {(sp>=thr).mean():.3f}" if thr else f"FP<={target}: none")
    print(name, ' | '.join(out), flush=True)
