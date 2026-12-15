#!/bin/sh
# Downloads what the pipeline (README.md) reads into $WAKE_WORK (default /tmp/prism-wake-word):
# Piper's voices, DEMAND's noise, MIT's room impulse responses, openWakeWord's negative
# features (17 GB) and validation set, public-domain books, and sherpa-onnx's keyword models
# (only for the comparison, kws_eval.py). About 20 GB.
set -eu
W=${WAKE_WORK:-/tmp/prism-wake-word}
mkdir -p "$W/piper" "$W/noise/demand" "$W/noise/rir" "$W/data" "$W/text"
cd "$W"

H=https://huggingface.co/rhasspy/piper-voices/resolve/main
for v in de/de_DE/mls/medium/de_DE-mls-medium de/de_DE/thorsten_emotional/medium/de_DE-thorsten_emotional-medium \
    de/de_DE/thorsten/medium/de_DE-thorsten-medium de/de_DE/eva_k/x_low/de_DE-eva_k-x_low \
    de/de_DE/karlsson/low/de_DE-karlsson-low de/de_DE/kerstin/low/de_DE-kerstin-low \
    de/de_DE/pavoque/low/de_DE-pavoque-low de/de_DE/ramona/low/de_DE-ramona-low \
    en/en_US/libritts_r/medium/en_US-libritts_r-medium en/en_US/l2arctic/medium/en_US-l2arctic-medium \
    en/en_US/arctic/medium/en_US-arctic-medium en/en_GB/vctk/medium/en_GB-vctk-medium \
    en/en_GB/semaine/medium/en_GB-semaine-medium en/en_GB/alba/medium/en_GB-alba-medium \
    en/en_US/ryan/high/en_US-ryan-high en/en_US/amy/medium/en_US-amy-medium; do
  n=$(basename $v)
  [ -f piper/$n.onnx ] || { curl -sfL -o piper/$n.onnx $H/$v.onnx && curl -sfL -o piper/$n.onnx.json $H/$v.onnx.json; }
done

for e in PRESTO PCAFETER PSTATION SPSQUARE TMETRO TBUS STRAFFIC OMEETING DKITCHEN DLIVING OOFFICE NPARK OHALLWAY DWASHING TCAR NRIVER; do
  [ -d noise/demand/$e ] || { curl -sfL -o noise/$e.zip "https://zenodo.org/records/1227121/files/${e}_16k.zip?download=1" \
    && unzip -qo noise/$e.zip "*/ch01.wav" "*/ch09.wav" -d noise/demand && rm noise/$e.zip; }
done

python3 - <<'EOF'
import os, subprocess, urllib.parse
from huggingface_hub import list_repo_files
repo = "davidscripka/MIT_environmental_impulse_responses"
for f in list_repo_files(repo, repo_type="dataset"):
    out = "noise/rir/" + os.path.basename(f)
    if f.startswith("16khz/") and not os.path.exists(out):
        subprocess.run(["curl", "-sfL", "-o", out, f"https://huggingface.co/datasets/{repo}/resolve/main/" + urllib.parse.quote(f)], check=True)
EOF

F=https://huggingface.co/datasets/davidscripka/openwakeword_features/resolve/main
[ -f data/validation_set_features.npy ] || curl -sfL -o data/validation_set_features.npy $F/validation_set_features.npy
curl -sfL -C - -o data/acav.npy $F/openwakeword_features_ACAV100M_2000_hrs_16bit.npy

for id in 1342 84 1661 98 2701 11; do [ -f text/en_$id.txt ] || curl -sfL -o text/en_$id.txt https://www.gutenberg.org/cache/epub/$id/pg$id.txt; done
for id in 5323 22367 2229 6498 7205; do [ -f text/de_$id.txt ] || curl -sfL -o text/de_$id.txt https://www.gutenberg.org/cache/epub/$id/pg$id.txt; done

K=https://github.com/k2-fsa/sherpa-onnx/releases/download/kws-models
for m in sherpa-onnx-kws-zipformer-gigaspeech-3.3M-2024-01-01 sherpa-onnx-kws-zipformer-zh-en-3M-2025-12-20; do
  [ -d $m ] || curl -sfL $K/$m.tar.bz2 | tar xj
done
python3 -c "import openwakeword.utils as u; u.download_models(model_names=['none'])" || true
