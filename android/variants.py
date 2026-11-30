"""The APKs Prism ships, each cut from the one release APK the Kotlin
Toolchain builds (build.py), each with its own update channel on the Prism
server (GET /v1/android/release?package=<channel>):

- phone: arm64-v8a only. The only one with Rocky's library
  (librocky_prism_ffi, the replica), which is built for arm64 alone
  (module.yaml, android-natives' rustAbis).
- tv: armeabi-v7a, for 32-bit TVs (a 64-bit SoC with a 32-bit userspace).
  NetBird, no replica.
- watch: armeabi-v7a (the Pixel Watch's userspace is 32-bit), without
  NetBird's library either: the phone is the watch's hub (watch/Watch.kt).
- universal: all of it. Only for devices whose Prism predates the channels:
  they ask for at.quickme.prism and get this, and from then on their own
  channel (Updater.channel). It can go once none is left.

Each one stores its code (classes*.dex) deflated: a quarter of the bytes
to download and to keep, at the price of ART extracting it once at install.
Native libraries stay stored and 16 KB aligned (the app doesn't extract
them, AndroidManifest.xml), resources.arsc stored and 4-byte aligned, as
Android requires. zipalign does the aligning.

An entry that didn't change between two versions has the same bytes in
both, so a device downloads only what changed (Updater's delta download).
"""

import glob
import os
import shutil
import subprocess
import sys
import tempfile
import zipfile

PACKAGE = "at.quickme.prism"

# name: (channel, ABIs, libraries left out)
VARIANTS = {
    "phone": (PACKAGE + ".phone", ["arm64-v8a"], []),
    "tv": (PACKAGE + ".tv", ["armeabi-v7a"], []),
    "watch": (PACKAGE + ".watch", ["armeabi-v7a"], ["libgojni.so", "librocky_prism_ffi.so"]),
    "universal": (PACKAGE, ["arm64-v8a", "armeabi-v7a"], []),
}


def log(*args):
    print("android-variants:", *args, file=sys.stderr, flush=True)


def file_name(variant):
    """The unsigned APK's name in CI's release (the universal one keeps its old name for older publishers)."""
    return "prism-release-unsigned.apk" if variant == "universal" else "prism-%s-release-unsigned.apk" % variant


def zipalign():
    found = shutil.which("zipalign")
    if found:
        return found
    sdks = [os.environ.get("ANDROID_HOME"), os.environ.get("ANDROID_SDK_ROOT"),
            os.path.expanduser("~/Library/Android/sdk"), os.path.expanduser("~/Android/Sdk")]
    for sdk in filter(None, sdks):
        tools = sorted(glob.glob(os.path.join(sdk, "build-tools", "*", "zipalign")),
                       key=lambda p: [int(x) if x.isdigit() else 0 for x in p.split(os.sep)[-2].split(".")])
        if tools:
            return tools[-1]
    raise SystemExit("android-variants: no zipalign on PATH or in the Android SDK (ANDROID_HOME)")


def wanted(name, abis, left_out):
    parts = name.split("/")
    if parts[0] == "lib" and len(parts) == 3:
        return parts[1] in abis and parts[2] not in left_out
    return True


def cut(source, variant, out):
    """Writes [variant] of the unsigned APK [source] to [out]."""
    _, abis, left_out = VARIANTS[variant]
    with tempfile.TemporaryDirectory() as tmp:
        unaligned = os.path.join(tmp, "unaligned.apk")
        with zipfile.ZipFile(source) as src, zipfile.ZipFile(unaligned, "w") as dst:
            for info in src.infolist():
                if not wanted(info.filename, abis, left_out):
                    continue
                entry = zipfile.ZipInfo(info.filename, date_time=info.date_time)
                entry.external_attr = info.external_attr
                entry.create_system = info.create_system
                dex = info.filename.startswith("classes") and info.filename.endswith(".dex")
                entry.compress_type = zipfile.ZIP_DEFLATED if dex else info.compress_type
                level = 9 if entry.compress_type == zipfile.ZIP_DEFLATED else None
                dst.writestr(entry, src.read(info.filename), compresslevel=level)
        # -P 16: native libraries on 16 KB pages; 4: everything else stored.
        subprocess.run([zipalign(), "-f", "-P", "16", "4", unaligned, out], check=True)
    log("%s: %d bytes" % (variant, os.path.getsize(out)))
    return out


def cut_all(source, directory):
    """Every variant of [source] into [directory], by CI's file names; returns {variant: path}."""
    os.makedirs(directory, exist_ok=True)
    return {v: cut(source, v, os.path.join(directory, file_name(v))) for v in VARIANTS}
