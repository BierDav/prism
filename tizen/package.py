"""Lays out Prism's Tizen package (docs/tizen-tv.md) as an unsigned .tpk.

usage: python3 -I tizen/package.py BUILD NETBIRD ICON LIBRARY OUT.tpk [MANIFEST]

BUILD is the app's `dotnet build` output (PrismTv.dll and its .json files),
NETBIRD NetBird's static 32-bit ARM client, ICON a PNG, LIBRARY the Kotlin shared library, MANIFEST the
tizen-manifest.xml (default: the one beside this script). The TV signs nothing
itself: the owner's Samsung certificates sign the result (`tizen package -t
tpk -s <profile> -- OUT.tpk`, docs/tizen-tv.md), which adds
author-signature.xml and signature1.xml.

Entries get fixed times and modes, so the same inputs give the same bytes.
"""

import os
import sys
import zipfile

HERE = os.path.dirname(os.path.abspath(__file__))
APP_FILES = ["PrismTv.dll", "PrismTv.runtimeconfig.json", "PrismTv.deps.json"]
EPOCH = (2020, 1, 1, 0, 0, 0)


def add(z, name, data, mode=0o644):
    info = zipfile.ZipInfo(name, EPOCH)
    info.external_attr = (0o100000 | mode) << 16
    info.compress_type = zipfile.ZIP_DEFLATED
    z.writestr(info, data)


def read(path):
    with open(path, "rb") as f:
        return f.read()


def main():
    if len(sys.argv) not in (6, 7):
        sys.exit(__doc__)
    build, netbird, icon, library, out = sys.argv[1:6]
    manifest = sys.argv[6] if len(sys.argv) == 7 else os.path.join(HERE, "tizen-manifest.xml")
    tmp = out + ".tmp"
    with zipfile.ZipFile(tmp, "w") as z:
        add(z, "tizen-manifest.xml", read(manifest))
        for name in APP_FILES:
            add(z, "bin/" + name, read(os.path.join(build, name)))
        # The installer drops the mode; the app copies it to its data
        # directory and makes it executable there (src/Netbird.cs).
        add(z, "lib/libprismdevice.so", read(library), 0o755)
        add(z, "lib/netbird", read(netbird), 0o755)
        add(z, "shared/res/prism.png", read(icon))
    os.replace(tmp, out)


if __name__ == "__main__":
    main()
