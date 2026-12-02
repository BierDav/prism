#!/usr/bin/env python3
"""Publishes Prism for Android on the Prism server, where the phone updates
itself and its settings from (docs/prism-api.md, "The Android app").

  android-publish --url https://prism.quickme.at --token-file F
                  [--apk UNSIGNED.apk --version-code N --version-name NAME
                   | --release URL | --dist DIR]
                  --keystore KS.p12 --keystore-password-file F
                  [--device NAME [--setting KEY=VALUE]... [--setting-file KEY=FILE]...]
  android-publish --settings-only --url https://prism.quickme.at --token-file F
                  --device NAME [--setting KEY=VALUE]... [--setting-file KEY=FILE]...

The APKs come from --apk, from a GitHub release CI published them to
(--release, release.py), from a directory in that release's layout
(--dist: version.json and the variants' unsigned APKs, as CI writes them),
or, with none of these, from build.py, which builds the release APK first
(the Kotlin Toolchain; the version from the commit). CI
(.github/workflows/android.yaml) publishes every push to main with --dist.
Idempotent, so it can run any number of times:

 1. Asks the server for the published version (GET /v1/android/release) with
    this machine's event token; the machine must be in the server's
    android_publishers. If that version is this one or newer, it is done.
    Each variant (variants.py: the phone's, the TV's, the watch's and the
    universal APK) has its own channel there and goes through 1-3 on its
    own; with --apk, or a debug build's --package, it is that one APK.
 2. Signs the APK with the release key (apksigner, from PATH). The phone
    installs only APKs signed with the key it was installed with.
 3. Uploads it with its SHA-256 (PUT /v1/android/release). The server pushes
    app.release, and the phone fetches it.
 4. With --device, uploads that phone's settings (PUT /v1/android/settings),
    the keys of res/xml/app_restrictions.xml. The server pushes
    app.settings only when they changed. Rotating a secret in sops and
    deploying is all a rotation takes.

--settings-only does step 4 alone: no APK, no release key (a --release,
as the android-publish package passes, is ignored).

Secrets are read from files and never printed or put on a command line.
"""

import argparse
import hashlib
import json
import os
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.parse
import urllib.request

UPLOAD_ATTEMPTS = 3


def log(*args):
    print("android-publish:", *args, flush=True)


def read(path):
    with open(path) as f:
        return f.read().strip()


def call(url, token, method="GET", data=None, headers=None, timeout=60):
    req = urllib.request.Request(url, data=data, method=method,
                                 headers=dict(headers or {}, Authorization="Bearer " + token, Accept="application/json"))
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            return r.status, json.loads(r.read() or b"{}")
    except urllib.error.HTTPError as e:
        try:
            body = json.loads(e.read() or b"{}")
        except ValueError:
            body = {}
        return e.code, body


def sign(apk, keystore, password_file, out):
    with open(password_file, "rb") as pw:
        subprocess.run(["apksigner", "sign", "--ks", keystore, "--ks-type", "PKCS12", "--ks-pass", "stdin",
                        "--out", out, apk], stdin=pw, check=True)
    subprocess.run(["apksigner", "verify", out], check=True)


def built_apks(args):
    """[(channel, unsigned APK)]: --apk on --package; the variants CI built, from --release or --dist (with their
    version); or the ones cut from the release APK build.py builds now (with its version, unless given). A debug
    build's --package gets the universal APK alone."""
    if args.apk:
        return [(args.package, args.apk)]
    sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
    import variants
    one = args.package != variants.PACKAGE
    if args.dist:
        import release
        out = []
        v = release.local_version(args.dist)
        for variant in (["universal"] if one else release.variants(v)):
            apk, args.version_code, args.version_name = release.local(args.dist, variant, v)
            out.append((args.package if one else variants.VARIANTS[variant][0], apk))
        return out
    if args.release:
        import atexit
        import shutil
        import release
        directory = tempfile.mkdtemp(prefix="prism-apk-")
        atexit.register(shutil.rmtree, directory, True)
        out = []
        # One version.json for all of them: each APK must match its SHA-256 there.
        v = release.version(args.release)
        for variant in (["universal"] if one else release.variants(v)):
            apk, args.version_code, args.version_name = release.fetch(args.release, directory, variant, v)
            out.append((args.package if one else variants.VARIANTS[variant][0], apk))
        return out
    import build
    apk, args.version_code, args.version_name = build.build(args.version_code, args.version_name)
    if one:
        return [(args.package, apk)]
    directory = tempfile.mkdtemp(prefix="prism-apk-")
    import atexit
    import shutil
    atexit.register(shutil.rmtree, directory, True)
    return [(variants.VARIANTS[v][0], path) for v, path in variants.cut_all(apk, directory).items()]


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--url", required=True)
    p.add_argument("--token-file", required=True)
    p.add_argument("--apk", help="an unsigned APK; built with build.py when not given")
    p.add_argument("--release", metavar="URL", help="instead of --apk: the GitHub release CI publishes the APK to"
                   " (android/release.py)")
    p.add_argument("--dist", metavar="DIR", help="instead of --apk or --release: a directory in the release's"
                   " layout (version.json and the variants' unsigned APKs), as CI writes it")
    p.add_argument("--version-code", type=int)
    p.add_argument("--version-name")
    p.add_argument("--keystore")
    p.add_argument("--keystore-password-file")
    p.add_argument("--settings-only", action="store_true",
                   help="only upload --device's settings: no APK, no release key")
    p.add_argument("--package", default="at.quickme.prism", help="a debug build's own channel")
    p.add_argument("--device", help="the phone whose settings to publish")
    p.add_argument("--setting", action="append", default=[], metavar="KEY=VALUE")
    p.add_argument("--setting-file", action="append", default=[], metavar="KEY=FILE")
    args = p.parse_args()
    if (args.setting or args.setting_file) and not args.device:
        p.error("--setting needs --device")
    if args.settings_only:
        if not args.device:
            p.error("--settings-only needs --device")
        if args.apk or args.dist:
            p.error("--settings-only publishes no APK: no --apk or --dist")
        settings(args)
        return 0
    if not args.keystore or not args.keystore_password_file:
        p.error("publishing an APK needs --keystore and --keystore-password-file")
    # --apk and --dist win over --release, which the android-publish package always passes.
    if args.apk and args.dist:
        p.error("--apk or --dist, not both")
    if args.apk and (args.version_code is None or args.version_name is None):
        p.error("--apk needs --version-code and --version-name")
    status = 0
    for channel, apk in built_apks(args):
        status = release(args, channel, apk) or status
    if args.device:
        settings(args)
    return status


def settings(args):
    values = {}
    for item in args.setting:
        key, _, value = item.partition("=")
        values[key] = value
    for item in args.setting_file:
        key, _, path = item.partition("=")
        values[key] = read(path)
    base = args.url.rstrip("/")
    body = json.dumps({"device": args.device, "settings": values}).encode()
    status, answer = call(base + "/v1/android/settings", read(args.token_file), method="PUT", data=body,
                          headers={"Content-Type": "application/json"})
    if status != 200:
        raise SystemExit("android-publish: settings: HTTP %d %s" % (status, answer.get("error", "")))
    log("settings of", args.device, "(%s):" % ", ".join(sorted(values)), "changed" if answer.get("changed") else "unchanged")


def release(args, package, apk):
    """Publishes the unsigned [apk] on the channel [package], unless it has this version or a newer one."""
    base = args.url.rstrip("/")
    token = read(args.token_file)
    channel = "?" + urllib.parse.urlencode({"package": package})
    status, body = call(base + "/v1/android/release" + channel, token)
    if status == 200:
        published = body.get("versionCode", 0)
        if published >= args.version_code:
            log(package + ":", body.get("versionName"), "(%d) is published; this is %d" % (published, args.version_code))
            return 0
        log(package + ": published:", body.get("versionName"), "(%d)" % published)
    elif status == 404:
        log(package + ": nothing published yet")
    else:
        raise SystemExit("android-publish: GET /v1/android/release: HTTP %d %s" % (status, body.get("error", "")))

    with tempfile.TemporaryDirectory() as tmp:
        signed = os.path.join(tmp, "prism-%d.apk" % args.version_code)
        sign(apk, args.keystore, args.keystore_password_file, signed)
        digest = hashlib.sha256()
        with open(signed, "rb") as f:
            for chunk in iter(lambda: f.read(1 << 20), b""):
                digest.update(chunk)
        size = os.path.getsize(signed)
        query = urllib.parse.urlencode({"package": package, "versionCode": args.version_code,
                                        "versionName": args.version_name, "sha256": digest.hexdigest()})
        log(package + ": uploading", args.version_name, "(%d, %d bytes)" % (args.version_code, size))
        # A dropped connection (a broken pipe mid-upload) is tried again: the
        # job runs again only hours later, and until then no phone updates.
        for attempt in range(1, UPLOAD_ATTEMPTS + 1):
            try:
                with open(signed, "rb") as f:
                    # The socket timeout bounds each read and write, not the whole upload.
                    status, body = call(base + "/v1/android/release?" + query, token, method="PUT", data=f,
                                        headers={"Content-Type": "application/vnd.android.package-archive",
                                                 "Content-Length": str(size)}, timeout=300)
                break
            except OSError as e:  # URLError, BrokenPipeError, timeouts
                if attempt == UPLOAD_ATTEMPTS:
                    raise
                log("upload attempt %d failed (%s); trying again" % (attempt, e))
                time.sleep(30 * attempt)
    if status == 409:
        log(package + ": the server has a newer version:", body.get("error", ""))
        return 0
    if status != 201:
        # A proxy may lose the answer to a long upload that did arrive.
        again, now = call(base + "/v1/android/release" + channel, token)
        if again == 200 and now.get("versionCode") == args.version_code and now.get("sha256") == digest.hexdigest():
            log(package + ": published", now.get("versionName"), "(%d; the upload's answer was HTTP %d)" % (args.version_code, status))
            return 0
        raise SystemExit("android-publish: %s: upload: HTTP %d %s" % (package, status, body.get("error", "")))
    log(package + ": published", body.get("versionName"), "(%d)" % body.get("versionCode", 0))
    return 0


if __name__ == "__main__":
    sys.exit(main())
