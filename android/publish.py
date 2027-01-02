#!/usr/bin/env python3
"""Publishes Prism for Android on the Prism server, where the phone updates
itself and its settings from (docs/prism-api.md, "The Android app").

  android-publish --url http://127.0.0.1:7412 --token-file F
                  [--apk UNSIGNED.apk --version-code N --version-name NAME
                   | --release URL | --dist DIR]
                  --keystore KS.p12 --keystore-password-file F
                  [--device NAME [--setting KEY=VALUE]... [--setting-file KEY=FILE]...]
  android-publish --settings-only --url http://127.0.0.1:7412 --token-file F
                  [--mirror URL]... --settings-state DIR
                  --settings-key-file FILE --settings-signing-key-file FILE
                  --device NAME [--setting KEY=VALUE]... [--setting-file KEY=FILE]...

The APKs come from --apk, from a GitHub release CI published them to
(--release, release.py), from a directory in that release's layout
(--dist: version.json and the variants' unsigned APKs, as CI writes them),
or, with none of these, from build.py, which builds the release APK first
(Gradle, with the version from the commit).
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
 4. With --device, encrypts and signs a versioned settings bundle, then
    sends it to every host (PUT /v1/android/settings). Reuses the same
    bundle on retries. Keep --settings-state across deployments.

--settings-only does step 4 alone: no APK, no release key (a --release,
as the android-publish package passes, is ignored).

Secrets are read from files and never printed or put on a command line.
"""

import argparse
import base64
import fcntl
import hashlib
import json
import os
from pathlib import Path
import re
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


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None  # never forward the publisher credential


def call(url, token, method="GET", data=None, headers=None, timeout=60):
    req = urllib.request.Request(url, data=data, method=method,
                                 headers=dict(headers or {}, Authorization="Bearer " + token, Accept="application/json"))
    try:
        with urllib.request.build_opener(NoRedirect).open(req, timeout=timeout) as r:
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
    p.add_argument("--mirror", action="append", default=[], help="another settings host URL")
    p.add_argument("--settings-state", help="private directory for the last signed bundle per device")
    p.add_argument("--settings-key-file", help="device AES-256 key, Base64")
    p.add_argument("--settings-signing-key-file", help="publisher P-256 private key, Base64 PKCS#8 DER")
    args = p.parse_args()
    if args.device and not (args.settings_state and args.settings_key_file and args.settings_signing_key_file):
        p.error("--device needs --settings-state, --settings-key-file and --settings-signing-key-file")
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


def bundle_for(device, values, state, key, signing_key):
    """Sign once per change, including the nonce and the recipient in the signature.

    The cache only contains ciphertext. Publish the exact same bytes to all
    hosts even after an interrupted run. One publisher owns this directory.
    """
    from cryptography.exceptions import InvalidSignature, InvalidTag
    from cryptography.hazmat.primitives import hashes, serialization
    from cryptography.hazmat.primitives.asymmetric import ec
    from cryptography.hazmat.primitives.ciphers.aead import AESGCM

    if not re.fullmatch(r"[a-z0-9][a-z0-9-]{0,62}", device):
        raise ValueError("invalid device name")
    if len(key) != 32:
        raise ValueError("expected an AES-256 device key")
    if not values or any(v is not None and len(v.encode()) > 4096 for v in values.values()):
        raise ValueError("empty settings or value larger than 4096 bytes")
    if values.keys() & {"settings_key", "settings_signer", "prism_url", "netbird_setup_key",
                        "netbird_management_url", "remote_buttons"}:
        raise ValueError("cannot publish enrollment-only settings")
    signer = serialization.load_der_private_key(signing_key, password=None)
    if not isinstance(signer, ec.EllipticCurvePrivateKey) or not isinstance(signer.curve, ec.SECP256R1):
        raise ValueError("expected a P-256 signing key")
    algorithm = ec.ECDSA(hashes.SHA256())
    cipher = AESGCM(key)
    plaintext = json.dumps(values, sort_keys=True, separators=(",", ":")).encode()

    def header(revision):
        return f"prism-settings-v1\n{device}\n{revision}\n".encode()

    state = Path(state)
    state.mkdir(mode=0o700, parents=True, exist_ok=True)
    path = state / (device + ".json")
    with (state / (device + ".lock")).open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        previous = 0
        if path.exists():
            old = json.loads(path.read_bytes())
            previous = old["revision"]
            sealed = base64.b64decode(old["bundle"], validate=True)
            try:
                signer.public_key().verify(base64.b64decode(old["signature"], validate=True),
                                           header(previous) + sealed, algorithm)
                if old["device"] == device and cipher.decrypt(sealed[:12], sealed[12:], header(previous)) == plaintext:
                    return old
            except (InvalidSignature, InvalidTag):
                pass  # key rotation

        revision = max(time.time_ns() // 1000, previous + 1)
        nonce = os.urandom(12)
        sealed = nonce + cipher.encrypt(nonce, plaintext, header(revision))
        signature = signer.sign(header(revision) + sealed, algorithm)
        bundle = {"device": device, "revision": revision, "bundle": base64.b64encode(sealed).decode(),
                  "signature": base64.b64encode(signature).decode()}
        data = json.dumps(bundle).encode()
        if len(data) > 65536:
            raise ValueError("settings bundle too large")
        with tempfile.NamedTemporaryFile(dir=state, delete=False) as out:
            out.write(data)
            out.flush()
            os.fsync(out.fileno())
        os.replace(out.name, path)
        return bundle


def settings(args):
    values = {}
    for item in args.setting:
        key, _, value = item.partition("=")
        values[key] = value
    for item in args.setting_file:
        key, _, path = item.partition("=")
        values[key] = read(path)
    envelope = bundle_for(args.device, values, args.settings_state,
                          base64.b64decode(read(args.settings_key_file), validate=True),
                          base64.b64decode(read(args.settings_signing_key_file), validate=True))
    body = json.dumps(envelope).encode()
    token = read(args.token_file)
    delivered = 0
    for url in dict.fromkeys([args.url] + args.mirror):
        try:
            status, answer = call(url.rstrip("/") + "/v1/android/settings", token, method="PUT",
                                  data=body, headers={"Content-Type": "application/json"}, timeout=10)
        except (OSError, ValueError):
            log("settings host unavailable", url)
            continue
        if status != 200 or answer.get("device") != args.device:
            log("settings refused", url, "HTTP", status)
            continue
        delivered += 1
        log("settings of", args.device, "on", url, "changed" if answer.get("changed") else "unchanged")
    if not delivered:
        raise SystemExit("android-publish: no host accepted the settings bundle")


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
