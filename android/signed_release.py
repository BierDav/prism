#!/usr/bin/env python3
"""Sign the CI variants and write the GitHub updater's index."""

import argparse
import hashlib
import json
from pathlib import Path
import sys

sys.path.insert(0, str(Path(__file__).resolve().parent))
import publish
import release
import variants


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("dist", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--keystore", required=True)
    parser.add_argument("--keystore-password-file", required=True)
    args = parser.parse_args()

    index = release.local_version(args.dist)
    args.output.mkdir()
    channels = {}
    for variant, (package, *_rest) in variants.VARIANTS.items():
        apk, code, name = release.local(args.dist, variant, index)
        signed = args.output / f"{package}-{code}.apk"
        publish.sign(apk, args.keystore, args.keystore_password_file, signed)
        with signed.open("rb") as asset:
            digest = hashlib.file_digest(asset, "sha256").hexdigest()
        channels[package] = {
            "versionCode": code,
            "versionName": name,
            "size": signed.stat().st_size,
            "sha256": digest,
        }

    (args.output / "updates.json").write_text(json.dumps({
        "versionCode": index["versionCode"],
        "overdub": True,
        "channels": channels,
    }) + "\n")


if __name__ == "__main__":
    main()
