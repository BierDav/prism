#!/usr/bin/env python3
"""Builds Prism for Android's release APK (unsigned) with Gradle.
The enrollment and publishing tools also call build() when they get no APK.

  python3 -I android/build.py [--version-code N] [--version-name NAME] [--variants DIR] [--overdub]

prints the APK's path, its version code and its version name, one per line.
With --variants it also cuts the phone's, the TV's, the watch's and the
universal APK from it into DIR (variants.py), by CI's file names.

The version code must grow with every build the phone installs: by default
it is the commit's time (seconds, fits Android's int until 2038), the name
1.0-<short commit>, with -dirty for uncommitted changes. CI passes the time of the
nightly build and keeps the Overdub manifest for that version.
"""

import argparse
import glob
import os
import re
import subprocess
import sys

ANDROID = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(ANDROID)
MAPS_FILE = os.path.join(ANDROID, "res", "values", "maps.xml")


def log(*args):
    print("android-build:", *args, file=sys.stderr, flush=True)


def git(*args):
    return subprocess.run(["git", "-C", ROOT, *args], check=True, capture_output=True, text=True).stdout.strip()


def default_version():
    code = int(git("log", "-1", "--format=%ct"))
    name = "1.0-" + git("rev-parse", "--short=7", "HEAD")
    if git("status", "--porcelain", "--untracked-files=no"):
        name += "-dirty"
    return code, name


def build(version_code=None, version_name=None, *, overdub=False):
    """Builds the release APK; returns (path, version code, version name)."""
    if version_code is None or version_name is None:
        code, name = default_version()
        version_code = code if version_code is None else version_code
        version_name = name if version_name is None else version_name
    maps_key = os.environ.get("PRISM_MAPS_API_KEY", "").strip()
    if maps_key and not re.fullmatch(r"[A-Za-z0-9_-]+", maps_key):
        sys.exit("android-build: PRISM_MAPS_API_KEY is not an API key")
    command = [
        os.path.join(ROOT, "gradlew"), ":apk:assembleRelease",
        f"-Pprism.versionCode={version_code}", f"-Pprism.versionName={version_name}",
    ]
    if overdub:
        command.append(":android:overdubRelease")
    log("building", version_name, "(%d)" % version_code)
    with open(MAPS_FILE) as f:
        original_maps = f.read()
    try:
        if maps_key:
            with open(MAPS_FILE, "w") as f:
                f.write(original_maps.replace("></string>", ">%s</string>" % maps_key))
        subprocess.run(command, cwd=ROOT, stdout=sys.stderr, check=True)
    finally:
        if maps_key:
            with open(MAPS_FILE, "w") as f:
                f.write(original_maps)
    apks = glob.glob(os.path.join(ANDROID, "apk", "build", "outputs", "apk", "release", "*.apk"))
    if len(apks) != 1:
        sys.exit("android-build: expected one release APK, found %s" % (apks or "none"))
    return apks[0], version_code, version_name


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--version-code", type=int)
    p.add_argument("--version-name")
    p.add_argument("--variants", metavar="DIR", help="also write every variant's unsigned APK into DIR")
    p.add_argument("--overdub", action="store_true", help="keep the manifest for OTA updates")
    args = p.parse_args()
    out = build(args.version_code, args.version_name, overdub=args.overdub)
    if args.variants:
        sys.path.insert(0, ANDROID)
        import variants
        variants.cut_all(out[0], args.variants)
    for line in out:
        print(line)


if __name__ == "__main__":
    main()
