#!/usr/bin/env python3
"""Synthesize the wake-word test set with macOS `say` (16 kHz mono int16)."""
import os, subprocess, json, random
from concurrent.futures import ThreadPoolExecutor

ROOT = os.environ.get("WAKE_WORK", "/tmp/prism-wake-word")
OUT = f"{ROOT}/audio"
os.makedirs(OUT, exist_ok=True)

EN = ["Daniel", "Karen", "Moira", "Samantha", "Tessa", "Rishi", "Aman", "Tara", "Kathy", "Fred", "Ralph",
      "Eddy (English (US))", "Flo (English (UK))", "Grandma (English (US))", "Grandpa (English (UK))",
      "Reed (English (US))", "Rocko (English (UK))", "Sandy (English (US))", "Shelley (English (UK))"]
DE = ["Anna (German (Germany))", "Eddy (German (Germany))", "Flo (German (Germany))", "Grandma (German (Germany))",
      "Grandpa (German (Germany))", "Reed (German (Germany))", "Rocko (German (Germany))", "Sandy (German (Germany))",
      "Shelley (German (Germany))"]

POS_EN = ["Sarah, what's the weather tomorrow?", "Sarah, set a timer for ten minutes.", "Hey Sarah, turn on the lights.",
          "Sarah, read my new messages.", "Okay so, Sarah, remind me to call mom.", "Sarah.", "Sarah, what's on today?",
          "Sarah, play some music."]
POS_DE = ["Sarah, wie wird das Wetter morgen?", "Sarah, stell einen Timer auf zehn Minuten.", "Sarah, mach das Licht an.",
          "Sarah, lies meine Nachrichten vor.", "Also, Sarah, erinnere mich an den Termin.", "Sarah.",
          "Sarah, was steht heute an?", "Sarah, spiel Musik."]

NEG_EN = [
    "Sorry, I didn't catch that, could you say it again?", "We drove across the Sahara for three days.",
    "Sierra Nevada is beautiful in the spring.", "I bought this jacket at Zara last week.", "She is a very serious person.",
    "The service at the restaurant was terrible.", "Let's meet on Saturday at the station.", "Are you sure about that?",
    "Sir, your table is ready.", "The prism split the light into a rainbow.", "There's a sale at the shop around the corner.",
    "I'm so sorry for being late again.", "Can you pass me the salad, please?", "The sailor said the sea was rough.",
    "Paris is lovely in the autumn, isn't it?", "Laura and Clara went to the theater.", "I saw her at the cinema yesterday.",
    "So, what are we doing tonight?", "The weather has been strange this year.", "He works as a software engineer in Vienna.",
    "Did you finish the report for the meeting?", "My sister lives in Seattle now.", "That's a really good idea, actually.",
    "Let me check my calendar and get back to you.", "The train is delayed by twenty minutes.", "Sara Lee makes cakes.",
    "Sarajevo is the capital of Bosnia.", "Tiara, Mara and Farrah were there.", "Serotonin affects your mood.",
    "Hurrah, we won the game!", "The scarab beetle was sacred in Egypt.", "Say hello to your parents for me.",
]
NEG_DE = [
    "Das ist sehr gut, danke schön.", "Wir fahren am Samstag nach Salzburg.", "Entschuldigung, wo ist der Bahnhof?",
    "Die Sahara ist die größte Wüste der Welt.", "Ich habe das bei Zara gekauft.", "Sag mal, hast du heute Zeit?",
    "Das war ja sehr lustig gestern Abend.", "Der Salat ist leider schon aus.", "Kannst du mir das Salz geben?",
    "Wir sind gerade im Zug nach Wien.", "Morgen regnet es wahrscheinlich den ganzen Tag.", "Die Kinder spielen draußen im Garten.",
    "Ich muss noch einkaufen gehen, kommst du mit?", "Hast du die Nachrichten heute gesehen?", "Lara und Klara sind auch da.",
    "Das Prisma bricht das Licht.", "Sehr geehrte Damen und Herren.", "Sarajevo liegt in Bosnien.",
    "Das Seminar fängt um neun Uhr an.", "Sahne oder Zucker in den Kaffee?", "Zahlen bitte!", "Na sowas, das ist ja Wahnsinn.",
]

jobs = []
for v in EN:
    for i, t in enumerate(POS_EN): jobs.append((v, t, f"pos_en_{i}"))
    for i, t in enumerate(NEG_EN): jobs.append((v, t, f"neg_en_{i}"))
for v in DE:
    for i, t in enumerate(POS_DE): jobs.append((v, t, f"pos_de_{i}"))
    for i, t in enumerate(NEG_DE): jobs.append((v, t, f"neg_de_{i}"))
for v in EN:
    for i, t in enumerate(POS_EN): jobs.append((v, t.replace("Sarah", "Prism"), f"prism_en_{i}"))
for v in DE:
    for i, t in enumerate(POS_DE): jobs.append((v, t.replace("Sarah", "Prism"), f"prism_de_{i}"))
# Enrollment and owner's own phrases: "Sarah" alone, said a few ways.
ENROLL = ["Sarah.", "Sarah!", "Sarah?", "Sarah,", "Sarah..."]
for v in EN + DE:
    for i, t in enumerate(ENROLL): jobs.append((v, t, f"enroll_{i}"))

def safe(v): return v.split(" (")[0] + ("_" + v.split("(")[1][:2] if "(" in v else "")

def run(job):
    v, t, name = job
    path = f"{OUT}/{safe(v)}__{name}.wav"
    if not os.path.exists(path):
        subprocess.run(["say", "-v", v, "-o", path, "--data-format=LEI16@16000", t], check=True)
    return {"voice": safe(v), "text": t, "kind": name.split("_")[0], "lang": "de" if v in DE else "en", "path": path}

with ThreadPoolExecutor(8) as ex:
    meta = list(ex.map(run, jobs))
json.dump(meta, open(ROOT + "/meta.json", "w"), indent=0)
print(len(meta))
