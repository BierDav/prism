#!/usr/bin/env python3
"""Fetches what Prism Wake needs and git does not keep (both gitignored):

- jniLibs/arm64-v8a/: sherpa-onnx's JNI library and ONNX Runtime, from
  sherpa-onnx's Android release (v2.0.3);
- assets/kws/: the English keyword-spotting model (zipformer, GigaSpeech,
  3.3M parameters; int8 encoder and joiner).

Both are pinned by SHA-256. Idempotent: a file already in place is kept
(--force fetches again).

  python3 -I prototypes/wakeword/fetch.py
"""

import hashlib
import os
import shutil
import tarfile
import tempfile
import urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
RELEASES = "https://github.com/k2-fsa/sherpa-onnx/releases/download/"

LIBS = (
    RELEASES + "v2.0.3/sherpa-onnx-v2.0.3-android.tar.bz2",
    "2a30b222abae6d5cf544df4a1c27944279449c25dbb9c755097189cb45db1df0",
    {
        "jniLibs/arm64-v8a/libsherpa-onnx-jni.so": "jniLibs/arm64-v8a/libsherpa-onnx-jni.so",
        "jniLibs/arm64-v8a/libonnxruntime.so": "jniLibs/arm64-v8a/libonnxruntime.so",
    },
)

# Not the "-mobile" build of the same model: its fixed shapes no longer fit
# sherpa-onnx (an ONNX Runtime Reshape error in the encoder that aborts the
# process at the first decode).
MODEL_DIR = "sherpa-onnx-kws-zipformer-gigaspeech-3.3M-2024-01-01/"
MODEL = (
    RELEASES + "kws-models/sherpa-onnx-kws-zipformer-gigaspeech-3.3M-2024-01-01.tar.bz2",
    "f170013b4716e41b62b9bfd809687c207cef798ef9bc6534d524e17af9b6561a",
    {
        MODEL_DIR + "encoder-epoch-12-avg-2-chunk-16-left-64.int8.onnx": "assets/kws/encoder.int8.onnx",
        MODEL_DIR + "decoder-epoch-12-avg-2-chunk-16-left-64.onnx": "assets/kws/decoder.onnx",
        MODEL_DIR + "joiner-epoch-12-avg-2-chunk-16-left-64.int8.onnx": "assets/kws/joiner.int8.onnx",
        MODEL_DIR + "tokens.txt": "assets/kws/tokens.txt",
    },
)


def fetch(url, sha256, members, force=False):
    if not force and all(os.path.exists(os.path.join(HERE, dest)) for dest in members.values()):
        print("present:", url.rsplit("/", 1)[1])
        return
    with tempfile.TemporaryDirectory() as tmp:
        archive = os.path.join(tmp, "archive.tar.bz2")
        print("fetching", url)
        with urllib.request.urlopen(url) as response, open(archive, "wb") as out:
            shutil.copyfileobj(response, out)
        digest = hashlib.sha256()
        with open(archive, "rb") as f:
            for chunk in iter(lambda: f.read(1 << 20), b""):
                digest.update(chunk)
        if digest.hexdigest() != sha256:
            raise SystemExit("fetch: %s has SHA-256 %s, expected %s" % (url, digest.hexdigest(), sha256))
        with tarfile.open(archive, "r:bz2") as tar:
            names = {m.name.removeprefix("./"): m for m in tar.getmembers()}
            for member, dest in members.items():
                source = tar.extractfile(names[member])
                path = os.path.join(HERE, dest)
                os.makedirs(os.path.dirname(path), exist_ok=True)
                with open(path + ".part", "wb") as out:
                    shutil.copyfileobj(source, out)
                os.replace(path + ".part", path)
                print("  ->", dest)


if __name__ == "__main__":
    import sys

    force = "--force" in sys.argv[1:]
    fetch(*LIBS, force=force)
    fetch(*MODEL, force=force)
