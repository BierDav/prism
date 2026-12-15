"""The test set's recall for its natural voices alone (not the old formant synthesizers), old and new.

usage: natural.py (run in $WAKE_WORK, after kws_sweep.py and stream_eval.py)
"""
import os
os.chdir(os.environ.get("WAKE_WORK", "/tmp/prism-wake-word"))
import json, sys, numpy as np, os
NAT = {"Aman", "Anna_Ge", "Daniel", "Karen", "Moira", "Rishi", "Samantha", "Tara", "Tessa"}
def voice(p): return os.path.basename(p).split("__")[0]
def summarize(res, det, label):
    row=[]
    for snr in [None,10,5,0]:
        p=n=0; secs=hits=0
        for r in res:
            if r['snr']!=snr: continue
            d=det(r)
            if "__neg_" in r['path']:
                if "neg_en_3" in r['path'] or "neg_de_4" in r['path']: continue
                secs+=r['dur']; hits+=d
            elif voice(r['path']) in NAT:
                n+=1; p+=d>0
        row.append(f"{'quiet' if snr is None else str(snr)+'dB'} {p/n*100:3.0f}%")
    print(f"{label:24s}", " | ".join(row), f"| false/h (all speech) {hits/secs*3600 if snr is None else 0:.1f}")
def ww(thr):
    def d(r):
        s=np.array(r['scores']); c=0; last=-99
        for i in np.flatnonzero(s>=thr):
            if i-last>25: c+=1; last=i
        return c
    return d
for name in ['prism_giga_default','sarah_giga_b1.5_t0.15','sarah_phone_b2.5_t0.08']:
    res=json.load(open(f'results/{name}.json')); summarize(res, lambda r: len(r['hits']), name)
for name,thrs in [('s2L10f',[0.95,0.96,0.97]),('s2L30f',[0.94,0.96])]:
    res=json.load(open(f'results_ww/{name}.json'))
    for t in thrs: summarize(res, ww(t), f"{name}@{t}")
