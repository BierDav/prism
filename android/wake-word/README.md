# The wake word's classifier

How `android/assets/wake/sarah.bin` is made and tested (`docs/wake-word.md`
says how the app uses it). openWakeWord's recipe: a small classifier over
Google's speech embeddings, trained on synthesized voices saying "Sarah" in
rooms and in noise, against everything else. On a Mac with Apple silicon
(PyTorch on MPS), about two hours, most of it the speech synthesis.

```sh
export WAKE_WORK=/tmp/prism-wake-word          # 25 GB
python3 -m venv $WAKE_WORK/.venv && . $WAKE_WORK/.venv/bin/activate
pip install sherpa-onnx openwakeword onnxruntime piper-tts torch scipy soundfile onnx huggingface_hub
sh fetch.sh                                    # voices, noise, rooms, negatives
PYTHONHASHSEED=0 python3 synth_train.py 14     # ~81 000 clips from 1 300 Piper voices
PYTHONHASHSEED=0 python3 synth_destyle.py      # German-sounding "Sahra", "Zahra" from the English voices
python3 synth_test.py                          # the test set: macOS `say` (on a Mac)
sh make_features.sh 300 1                      # augmented clips -> embeddings
NW=10 ACAV=1 python3 train.py sarah 128 10000 0.5
cp $WAKE_WORK/models/sarah_s10000.pt $WAKE_WORK/models/sarahf.pt
python3 stream_eval.py sarahf 0.95 0.96 0.97   # the test set, streamed as on the phone
python3 lag.py sarahf 0.96                     # when a detection comes after the word
python3 export.py sarahf ../assets/wake/sarah.bin ../test/wake-fixture.bin
```

| Step | What |
|---|---|
| `synth_train.py`, `synth_destyle.py` | Piper (English: LibriTTS-R's 904 voices, VCTK's 109, L2-ARCTIC, ARCTIC, …; German: Thorsten, Eva, Kerstin, …) says "Sarah" (with "hey", "hallo", …), the English voices also "Sahra" and "Zahra" (German "Sarah"); near misses ("sorry", "Sahara", "Lara", "Siri", "sehr gut", …), sentences from Project Gutenberg books, and short commands. A tenth of the speakers is held out. MLS's German voices only say the negatives: after "Sarah" they go on babbling (`features.py` leaves them, and any "Sarah" over 1.3 s, out). |
| `features.py`, `torchfeat.py` | 2 s clips: the word ending 0–240 ms before the end, often with speech before and a command right after; ±8 % speed; a room (MIT's impulse responses) half the time; noise nine times in ten: a crowd of 3–8 voices, DEMAND's recordings (cafeteria, restaurant, station, street, bus, …) or both, at −3 to 20 dB; at −35 to −1 dBFS. Negatives the same with near misses, sentences, noise alone, a cut-off "Sa-", and "Sarah" that ended 0.6–1.4 s earlier (so it fires once, right after the word). The embeddings are exactly the phone's (`WakeModel.kt`'s 80 ms steps, to 1e-4). |
| `train.py` | Two dense layers with layer norms and dropout over the 16 × 96 embeddings. The loss is the positives' mean plus the negatives' mean, which weighs up to `NW` (10) times as training goes on; every 1 000 steps the negatives it scores highest are mined and trained on again. A checkpoint every 1 000 steps. With `ACAV=1`, 2 048 windows of openWakeWord's 2 000 h of ACAV100M (all kinds of audio) per step too. Logs held-out recall and false detections an hour on openWakeWord's 11 h validation set (dinner parties, conversations, music), by threshold. |
| `export.py` | The weights in `WordClassifier`'s format, and a fixture of windows and PyTorch's scores for `android/test/WakeModelTest.kt`. |
| `kws_eval.py`, `kws_sweep.py`, `kws_report.py` | The keyword spotter "Prism" had (sherpa-onnx), on the same test, for comparison. |

Licences of what goes in: openWakeWord's code and its two feature models,
and Google's speech embedding: Apache 2.0. ACAV100M's features (`ACAV=1`)
are CC BY-NC-SA 4.0; some Piper voices are trained on non-commercial
corpora (L2-ARCTIC, SEMAINE, Pavoque). DEMAND: CC BY-SA 3.0. The clips are
synthesized and thrown away; the classifier is weights learned from them.
