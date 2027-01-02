#!/usr/bin/env python3
"""Start Overdub for this checkout and register its public key with the installed Prism app."""

import argparse
import hashlib
import os
from pathlib import Path
import re
import subprocess
import sys
import tarfile
import tempfile
import urllib.error
import urllib.request

ROOT = Path(__file__).resolve().parents[1]
NAME = re.compile(r"[A-Za-z0-9][A-Za-z0-9._/-]{0,62}")
LINK = re.compile(r"overdub://dev/([0-9a-f]{64})")
UPDATES = "https://github.com/BierDav/prism/releases/download/android-updates"


def register_android(key, name):
    result = subprocess.run(
        ["adb", "shell", "content", "call", "--uri", "content://at.quickme.prism.provision",
         "--method", "registerOverdub", "--arg", key, "--extra", "name:s:" + name],
        text=True, stdout=subprocess.PIPE, timeout=20, check=True,
    )
    if "registered=true" not in result.stdout:
        raise RuntimeError("Prism declined registration. Check adb access and update Prism to a version with Dev servers.")


def installed_release():
    """The release of the installed app if CI kept it, so nothing has to be built to compare with."""
    package = subprocess.run(
        ["adb", "shell", "dumpsys", "package", "at.quickme.prism"],
        text=True, stdout=subprocess.PIPE, timeout=20, check=True,
    ).stdout
    version = re.search(r"versionCode=(\d+)", package)
    if not version:
        raise RuntimeError("Prism is not installed on this device.")
    release = version.group(1)
    kept = ROOT / "android/overdub" / release
    if (kept / "android.manifest").is_file():
        return release
    try:
        with urllib.request.urlopen(f"{UPDATES}/overdub-{release}.tar.gz", timeout=60) as archive:
            kept.parent.mkdir(exist_ok=True)
            with tempfile.TemporaryDirectory(dir=kept.parent) as staging:
                with tarfile.open(fileobj=archive, mode="r|gz") as files:
                    files.extractall(Path(staging) / release, filter="data")
                os.rename(Path(staging) / release, kept)
    except urllib.error.HTTPError as error:
        if error.code != 404:
            raise
        return None  # a local build, or CI has deleted it
    return release


def register_mac(key, name):
    inbox = Path.home() / "Library/Application Support/Prism/dev-servers"
    inbox.mkdir(mode=0o700, parents=True, exist_ok=True)
    with tempfile.NamedTemporaryFile(dir=inbox, mode="w", delete=False) as pending:
        pending.write(name)
    os.replace(pending.name, inbox / (key + ".key"))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--mac", action="store_true", help="register with the local Mac app")
    parser.add_argument("--name", help="checkout label on the device (defaults to the git branch)")
    parser.add_argument("--serial", help="Android device, defaults to ANDROID_SERIAL or the only device")
    args = parser.parse_args()
    os.chdir(ROOT)
    name = args.name
    if not name:
        branch = subprocess.check_output(["git", "branch", "--show-current"], text=True).strip() or ROOT.name
        name = re.sub(r"[^A-Za-z0-9._/-]+", "-", branch).lstrip("._/-")[:63] or "prism"
    if not NAME.fullmatch(name):
        parser.error("Choose --name with 1 to 63 letters, digits, dots, underscores, slashes or hyphens, starting with a letter or digit")
    if args.serial:
        if args.mac:
            parser.error("--serial is only for Android")
        os.environ["ANDROID_SERIAL"] = args.serial
    target = "macosArm64" if args.mac else "android"
    os.environ["ORG_GRADLE_PROJECT_prism.target"] = target
    tools = ROOT / "build" / "prism-dev"
    if not args.mac:
        # An update has only Kotlin. Gradle takes this empty library instead of building prism-client for Android.
        natives = tools / "natives"
        (natives / "arm64-v8a").mkdir(parents=True, exist_ok=True)
        (natives / "arm64-v8a/libprism_client.so").touch()
        os.environ["PRISM_ANDROID_NATIVES_CACHE"] = str(natives)
    release = None if args.mac else installed_release()
    if release:
        print(f"The device runs {release}. Changes are compared with it.", flush=True)
        bindings = ROOT / "android/overdub" / release / "bindings"
        if bindings.is_dir():  # Without them, Gradle builds prism-client for this computer.
            os.environ["PRISM_UNIFFI_BINDINGS"] = str(bindings)
    else:
        # Overdub needs a local reference build and a key per checkout, even when
        # the app on the device came from CI. Never install over that app.
        module = "macos" if args.mac else "android"
        installed = ROOT / module / "build/overdub/installed"
        if not (ROOT / ".gradle/overdub/dev.key").is_file() or not all(
            (installed / f"{target}.{suffix}").is_file() for suffix in ("manifest", "libraries")
        ):
            task = ":macos:compileKotlinMacosArm64" if args.mac else ":android:compileAndroidMain"
            subprocess.run([ROOT / "gradlew", task], check=True)
    fetch = ROOT / ".github/overdub-cli.sh"
    pinned = tools / hashlib.sha256(fetch.read_bytes()).hexdigest()[:12]
    cli = pinned / "overdub-cli/bin/overdub"
    if not cli.exists():
        pinned.mkdir(parents=True, exist_ok=True)
        subprocess.run([fetch], cwd=pinned, check=True)
    command = [cli, "dev", "--target", target] + (["--release", release] if release else [])
    with subprocess.Popen(command, stdout=subprocess.PIPE, text=True) as server:
        try:
            registered = False
            for line in server.stdout:
                print(line, end="", flush=True)
                match = LINK.fullmatch(line.strip())
                if match and not registered:
                    key = match.group(1)
                    if args.mac:
                        register_mac(key, name)
                    else:
                        register_android(key, name)
                    registered = True
                    print(f"{name} is available under Overdub → Dev servers.", flush=True)
            return server.wait()
        finally:
            if server.poll() is None:
                server.terminate()


if __name__ == "__main__":
    try:
        sys.exit(main())
    except KeyboardInterrupt:
        sys.exit(130)
    except (OSError, RuntimeError, subprocess.SubprocessError) as error:
        sys.exit(str(error))
