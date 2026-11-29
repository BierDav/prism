"""Fetches the unsigned release APK that CI built (.github/workflows/android.yaml)
from a GitHub release, for publish.py and enroll.py's --release:

  fetch(base, directory) -> (apk path, version code, version name)

`base` is the release's download URL
(https://github.com/BierDav/prism/releases/download/android-latest). The APK
must match the SHA-256 published next to it, and version.json gives its
version and commit.
"""

import hashlib
import json
import os
import re
import sys
import urllib.request

APK = "prism-release-unsigned.apk"
ATTEMPTS = 3


def log(*args):
    print("android-release:", *args, file=sys.stderr, flush=True)


def get(url, timeout=300):
    last = None
    for _ in range(ATTEMPTS):
        try:
            with urllib.request.urlopen(urllib.request.Request(url, headers={"User-Agent": "prism-android"}),
                                        timeout=timeout) as r:
                return r.read()
        except OSError as e:
            last = e
    raise SystemExit("android-release: GET %s: %s" % (url, last))


def fetch(base, directory):
    base = base.rstrip("/")
    version = json.loads(get(base + "/version.json"))
    code, name, commit = version.get("versionCode"), version.get("versionName"), version.get("commit", "")
    if not isinstance(code, int) or code <= 0 or not isinstance(name, str) or not name:
        raise SystemExit("android-release: %s/version.json has no version: %r" % (base, version))
    expected = get(base + "/" + APK + ".sha256").decode().split()[0].lower()
    if not re.fullmatch(r"[0-9a-f]{64}", expected):
        raise SystemExit("android-release: %s/%s.sha256 is not a SHA-256" % (base, APK))
    data = get(base + "/" + APK)
    actual = hashlib.sha256(data).hexdigest()
    if actual != expected:
        raise SystemExit("android-release: %s has SHA-256 %s, not the published %s" % (APK, actual, expected))
    path = os.path.join(directory, APK)
    with open(path, "wb") as f:
        f.write(data)
    log("fetched %s (%d), commit %s" % (name, code, commit[:12] or "?"))
    return path, code, name
