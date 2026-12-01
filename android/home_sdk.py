#!/usr/bin/env python3
"""Puts Google's Home APIs SDK for Android into the local Maven repository
(~/.m2/repository), where the app's build takes it from (module.yaml's
`mavenLocal`): the assistant's Google Home tools (assistant/GoogleHome.kt).

  python3 -I android/home_sdk.py

Google publishes the SDK only as a zip of a Maven repository, not on a Maven
server: play-services-home and play-services-home-types, with javadoc. This
fetches the zip from Google's bucket, checks its SHA-256 and unpacks the two
libraries (their AARs, POMs and metadata, not the javadoc). Nothing happens
when they are already there. build.py runs it before every build; run it once
yourself before `./kotlin build` or `./kotlin test`.

Google moves a superseded zip into deprecated/, so both places are tried.
"""

import hashlib
import os
import sys
import tempfile
import urllib.request
import zipfile

VERSION = "17.12.0"
ZIP = "home.android.sdk_1_12_0.zip"
SHA256 = "dcd09dfe71b726a1caddf0a5c72785c0dabb324d5d77a71090173da91c3aabc6"
BUCKET = "https://storage.googleapis.com/home_sdk_android/"
ARTIFACTS = ("play-services-home", "play-services-home-types")
GROUP = "com/google/android/gms"


def log(*args):
    print("home-sdk:", *args, file=sys.stderr, flush=True)


def repository():
    return os.path.join(os.path.expanduser("~"), ".m2", "repository")


def installed(repo):
    return all(
        os.path.isfile(os.path.join(repo, GROUP, a, VERSION, "%s-%s.%s" % (a, VERSION, ext)))
        for a in ARTIFACTS
        for ext in ("aar", "pom")
    )


def fetch(into):
    for url in (BUCKET + ZIP, BUCKET + "deprecated/" + ZIP):
        log("fetching", url)
        digest = hashlib.sha256()
        try:
            with urllib.request.urlopen(url, timeout=60) as r, open(into, "wb") as f:
                while True:
                    chunk = r.read(1 << 20)
                    if not chunk:
                        break
                    digest.update(chunk)
                    f.write(chunk)
        except OSError as e:
            log("not there:", e)
            continue
        if digest.hexdigest() != SHA256:
            sys.exit("home-sdk: %s has SHA-256 %s, not %s" % (url, digest.hexdigest(), SHA256))
        return
    sys.exit("home-sdk: %s is in neither place in Google's bucket" % ZIP)


def unpack(archive, repo):
    with zipfile.ZipFile(archive) as z:
        for name in z.namelist():
            parts = name.split("/")
            if name.endswith("/") or "-javadoc." in name or ".." in parts:
                continue
            if not any(name.startswith("%s/%s/" % (GROUP, a)) for a in ARTIFACTS):
                continue
            target = os.path.join(repo, *parts)
            os.makedirs(os.path.dirname(target), exist_ok=True)
            with z.open(name) as src, open(target + ".part", "wb") as dst:
                dst.write(src.read())
            os.replace(target + ".part", target)


def main():
    repo = repository()
    if installed(repo):
        return
    with tempfile.TemporaryDirectory() as tmp:
        archive = os.path.join(tmp, ZIP)
        fetch(archive)
        unpack(archive, repo)
    if not installed(repo):
        sys.exit("home-sdk: %s doesn't hold the %s libraries" % (ZIP, VERSION))
    log("installed", VERSION, "into", repo)


if __name__ == "__main__":
    main()
