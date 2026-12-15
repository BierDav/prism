#!/usr/bin/env python3
"""Synthesize training clips with Piper: "Sarah" (positives), confusable words and
ordinary sentences (negatives), and short commands said right after the word.

Out: train/<kind>/<voice>_<speaker>_<n>.npy (int16, 16 kHz, silence trimmed),
speakers split into train and held-out (val) by speaker id.
"""
import glob, json, os, random, re, sys
import numpy as np
from concurrent.futures import ProcessPoolExecutor
from scipy.signal import resample_poly

ROOT = os.environ.get("WAKE_WORK", "/tmp/prism-wake-word")
OUT = f"{ROOT}/train"

POS = {
    "en": ["Sarah", "Sarah.", "Sarah!", "Sarah?", "Sarah,", "Hey Sarah", "Hey, Sarah.", "Okay Sarah", "Sarah...", "Oh, Sarah"],
    "de": ["Sarah", "Sarah.", "Sarah!", "Sarah?", "Sarah,", "Hey Sarah", "Hallo Sarah", "Okay Sarah", "Sarah...", "Du, Sarah"],
}
# Near misses. Not "Zara", "Serra", "Sahra" or anything starting with "Sara": said as
# German "Sarah" is, they are the word.
ADV = {
    "en": ["sorry", "so sorry", "Sahara", "Sierra", "Lara", "Clara", "Tara", "Farah", "Mara", "Kara", "Cara", "Laura",
           "Nora", "Dora", "sarong", "sorrow", "Saturday", "sari", "safari", "salami", "Samara", "Sabrina", "Sandra",
           "Sasha", "Sally", "Sam", "say", "zero", "Ferrari", "camera", "era", "aura", "area", "hurrah", "Barbara",
           "Theresa", "Clarissa", "sir", "sure", "Surrey", "Siri", "Alexa", "Hey Siri", "Hey Google", "OK Google",
           "Sarge", "Serena", "Sonia", "Sophia", "Susan", "Hannah", "Anna", "Maria", "Rosa", "Sergio", "Sahib",
           "Sarnia", "terror", "error", "mirror", "Hey Laura", "Hey Clara", "Hey Siri", "Hey there", "Hey, sorry",
           "Prism", "prison", "Prisma", "salad", "salary", "sorority", "Sahel", "Starbucks",
           "star", "stairs", "scarab", "scary", "Mary", "Harry", "Larry", "Gary", "Sorry, what?", "Seriously?"],
    "de": ["sorry", "Sahara", "Lara", "Klara", "Tara", "Mara", "Laura", "Nora", "Dora", "Samstag", "Salami", "Safari",
           "Sandra", "Sabrina", "Sascha", "Saal", "Sarg", "Sahne", "Salz", "Satz", "sehr", "sehr gut", "sehr schön",
           "Hurra", "Barbara", "Theresa", "Siri", "Hey Siri", "Hey Google", "Okay Google", "Alexa", "Hallo Lara",
           "Hallo Klara", "Haare", "Ware", "Jahre", "Paare", "zwar", "Sauna", "Sarajevo", "Sachen", "sagen",
           "Hallo", "Schere", "Schar", "Star", "Starnberg", "Samara", "Zahl", "Zahlen", "Säure",
           "Sorge", "sowas", "Sonja", "Susanne", "Hanna", "Anna", "Maria", "Rosa", "Kamera", "Ära", "Aura",
           "Prisma", "Gefahr", "klar", "sogar", "Sahara-Wüste", "Kassa", "Kasse", "Masse", "Tasse", "Fahrrad"],
}
CMD = {
    "en": ["what's the weather tomorrow", "set a timer", "turn on the lights", "read my messages", "call mom",
           "what time is it", "play some music", "remind me later", "how far is it", "open the door", "stop",
           "what's on today", "send a message to Anna", "take a note", "next song"],
    "de": ["wie wird das Wetter", "stell einen Timer", "mach das Licht an", "lies meine Nachrichten", "ruf Mama an",
           "wie spät ist es", "spiel Musik", "erinnere mich später", "wie weit ist es", "was steht heute an",
           "schreib Anna", "nächstes Lied", "mach eine Notiz", "stopp", "wann fährt der Zug"],
}


def sentences(lang, n, seed):
    text = ""
    for f in sorted(glob.glob(f"{ROOT}/text/{lang}_*.txt")):
        t = open(f, encoding="utf-8", errors="ignore").read()
        a, b = t.find("*** START"), t.find("*** END")
        text += t[t.find("\n", a) if a >= 0 else 0: b if b > 0 else None]
    out = []
    for s in re.split(r"(?<=[.!?])\s+", re.sub(r"\s+", " ", text)):
        s = s.strip(" _\"'“”‘’»«")
        if 3 <= len(s.split()) <= 14 and not re.search(r"sar|zar|sahr|[0-9\[\]]", s, re.I):
            out.append(s)
    random.Random(seed).shuffle(out)
    return out[:n]


# voice file: (lang, speakers to use or None for all, positives/speaker, adversarial/speaker, sentences/speaker, commands/speaker)
VOICES = {
    "en_US-libritts_r-medium": ("en", 12, 10, 6, 3),
    "en_GB-vctk-medium": ("en", 40, 30, 15, 10),
    "en_US-l2arctic-medium": ("en", 80, 60, 30, 20),
    "en_US-arctic-medium": ("en", 60, 50, 25, 15),
    "en_GB-semaine-medium": ("en", 120, 100, 50, 30),
    "en_US-ryan-high": ("en", 200, 150, 80, 50),
    "en_US-amy-medium": ("en", 200, 150, 80, 50),
    "en_GB-alba-medium": ("en", 200, 150, 80, 50),
    "de_DE-mls-medium": ("de", 45, 35, 20, 10),
    "de_DE-thorsten_emotional-medium": ("de", 150, 120, 60, 40),
    "de_DE-thorsten-medium": ("de", 250, 200, 100, 60),
    "de_DE-eva_k-x_low": ("de", 250, 200, 100, 60),
    "de_DE-karlsson-low": ("de", 250, 200, 100, 60),
    "de_DE-kerstin-low": ("de", 250, 200, 100, 60),
    "de_DE-pavoque-low": ("de", 250, 200, 100, 60),
    "de_DE-ramona-low": ("de", 250, 200, 100, 60),
}


def trim(a, thr=0.02):
    idx = np.flatnonzero(np.abs(a) > thr * np.max(np.abs(a)))
    if len(idx) == 0:
        return a
    return a[max(0, idx[0] - 800): idx[-1] + 800]


def work(args):
    name, speakers = args
    import onnxruntime
    _Options = onnxruntime.SessionOptions

    def one_thread():
        o = _Options()
        o.intra_op_num_threads = 1
        o.inter_op_num_threads = 1
        return o
    onnxruntime.SessionOptions = one_thread  # Piper's sessions: one thread each, the workers are the parallelism
    from piper_tts import PiperVoice, SynthesisConfig
    lang, n_pos, n_adv, n_sent, n_cmd = VOICES[name]
    v = PiperVoice.load(f"{ROOT}/piper/{name}.onnx")
    sr = v.config.sample_rate
    sents = sentences(lang, 4000, hash(name) & 0xffff)
    count = 0
    for spk in speakers:
        rng = random.Random(hash((name, spk)) & 0xffffffff)
        split = "val" if rng.random() < 0.1 else "train"
        jobs = ([("pos", rng.choice(POS[lang])) for _ in range(n_pos)] + [("adv", rng.choice(ADV[lang])) for _ in range(n_adv)]
                + [("sent", rng.choice(sents)) for _ in range(n_sent)] + [("cmd", rng.choice(CMD[lang])) for _ in range(n_cmd)])
        for i, (kind, text) in enumerate(jobs):
            path = f"{OUT}/{split}/{kind}/{name}_{spk}_{i}.npy"
            if os.path.exists(path):
                continue
            cfg = SynthesisConfig(speaker_id=spk, length_scale=rng.uniform(0.75, 1.35) if kind != "sent" else rng.uniform(0.85, 1.15),
                                  noise_scale=rng.uniform(0.4, 1.0), noise_w_scale=rng.uniform(0.5, 1.1))
            a = np.concatenate([c.audio_float_array for c in v.synthesize(text, syn_config=cfg)])
            if sr != 16000:
                a = resample_poly(a, 16000, sr)
            a = trim(a)
            np.save(path, (np.clip(a, -1, 1) * 32767).astype(np.int16))
            count += 1
    return name, count


if __name__ == "__main__":
    for split in ["train", "val"]:
        for k in ["pos", "adv", "sent", "cmd"]:
            os.makedirs(f"{OUT}/{split}/{k}", exist_ok=True)
    jobs = []
    for name in VOICES:
        n = json.load(open(f"{ROOT}/piper/{name}.onnx.json")).get("num_speakers", 1)
        spk = list(range(n)) if n > 1 else [None]
        step = max(1, len(spk) // 14)
        jobs += [(name, spk[i:i + step]) for i in range(0, len(spk), step)]
    jobs.sort(key=lambda j: -len(j[1]) * VOICES[j[0]][1])
    with ProcessPoolExecutor(int(sys.argv[1]) if len(sys.argv) > 1 else 14) as ex:
        for name, c in ex.map(work, jobs):
            print(name, c, flush=True)
