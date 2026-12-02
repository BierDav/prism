"""Fetches an unsigned release APK that CI built (.github/workflows/android.yaml)
from a GitHub release, for publish.py and enroll.py's --release:

  version(base) -> version.json: the version and, per variant, its SHA-256
  variants(base or version.json) -> the variants the release has (variants.py)
  fetch(base, directory, variant="universal", v=None) -> (apk path, version code, version name)
  local_version(directory), local(directory, variant, v): the same for a
    directory in the release's layout (publish.py's --dist, CI)

`base` is the release's download URL
(https://github.com/BierDav/prism/releases/download/android-latest). The APK
must match its SHA-256 in version.json, which also gives the version and
commit; fetch several variants against one version.json (v) and they are
all of that version, even while CI replaces the release. A release from
before the variants has the universal APK alone, and its SHA-256 next to
it.
"""

import hashlib
import json
import os
import re
import sys
import urllib.request

import variants as _variants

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


def checked(v, where):
    code, name = v.get("versionCode"), v.get("versionName")
    if not isinstance(code, int) or code <= 0 or not isinstance(name, str) or not name:
        raise SystemExit("android-release: %s/version.json has no version: %r" % (where, v))
    return v


def version(base):
    return checked(json.loads(get(base.rstrip("/") + "/version.json")), base)


def local_version(directory):
    with open(os.path.join(directory, "version.json")) as f:
        return checked(json.load(f), directory)


def variants(release):
    v = version(release) if isinstance(release, str) else release
    return [x for x in v.get("variants", ["universal"]) if x in _variants.VARIANTS]


def fetch(base, directory, variant="universal", v=None):
    base = base.rstrip("/")
    v = v or version(base)
    code, name, commit = v["versionCode"], v["versionName"], v.get("commit", "")
    if variant not in v.get("variants", ["universal"]):
        raise SystemExit("android-release: %s has no %s APK" % (base, variant))
    apk = _variants.file_name(variant)
    if "variants" in v:
        expected = (v.get("sha256") or {}).get(variant)
        if not isinstance(expected, str):
            raise SystemExit("android-release: %s/version.json has no SHA-256 for %s" % (base, variant))
    else:
        expected = get(base + "/" + apk + ".sha256").decode().split()[0]
    expected = expected.lower()
    if not re.fullmatch(r"[0-9a-f]{64}", expected):
        raise SystemExit("android-release: %s/%s.sha256 is not a SHA-256" % (base, apk))
    data = get(base + "/" + apk)
    actual = hashlib.sha256(data).hexdigest()
    if actual != expected:
        raise SystemExit("android-release: %s has SHA-256 %s, not the published %s" % (apk, actual, expected))
    path = os.path.join(directory, apk)
    with open(path, "wb") as f:
        f.write(data)
    log("fetched %s %s (%d), commit %s" % (variant, name, code, commit[:12] or "?"))
    return path, code, name


def local(directory, variant, v):
    """[variant]'s APK in [directory] (the release's layout), checked against its SHA-256 in version.json [v]."""
    code, name, commit = v["versionCode"], v["versionName"], v.get("commit", "")
    expected = (v.get("sha256") or {}).get(variant)
    if variant not in v.get("variants", []) or not isinstance(expected, str):
        raise SystemExit("android-release: %s/version.json has no %s APK" % (directory, variant))
    path = os.path.join(directory, _variants.file_name(variant))
    digest = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            digest.update(chunk)
    if digest.hexdigest() != expected.lower():
        raise SystemExit("android-release: %s has SHA-256 %s, not %s's %s" % (path, digest.hexdigest(), "version.json", expected))
    log("%s %s (%d), commit %s, from %s" % (variant, name, code, commit[:12] or "?", directory))
    return path, code, name
