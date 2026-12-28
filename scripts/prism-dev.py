#!/usr/bin/env python3
"""Start Overdub for this checkout and register its public key with the installed Prism app."""

import argparse
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile

ROOT = Path(__file__).resolve().parents[1]
NAME = re.compile(r"[A-Za-z0-9][A-Za-z0-9._/-]{0,62}")
LINK = re.compile(r"overdub://dev/([0-9a-f]{64})")


def register_android(key, name):
    result = subprocess.run(
        ["adb", "shell", "content", "call", "--uri", "content://at.quickme.prism.provision",
         "--method", "registerOverdub", "--arg", key, "--extra", "name:s:" + name],
        text=True, stdout=subprocess.PIPE, timeout=20, check=True,
    )
    if "registered=true" not in result.stdout:
        raise RuntimeError("Prism declined registration. Check adb access and update Prism to a version with Dev servers.")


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
    # Overdub needs a local reference build and a key per checkout, even when
    # the app on the device came from CI. Never install over that app.
    module = "macos" if args.mac else "android"
    installed = ROOT / module / "build/overdub/installed"
    if not (ROOT / ".gradle/overdub/dev.key").is_file() or not all(
        (installed / f"{target}.{suffix}").is_file() for suffix in ("manifest", "libraries")
    ):
        task = ":macos:compileKotlinMacosArm64" if args.mac else ":android:compileAndroidMain"
        subprocess.run([ROOT / "gradlew", task], check=True)

    tools = ROOT / "build" / "prism-dev"
    cli = tools / "overdub-cli/bin/overdub"
    if not cli.exists():
        tools.mkdir(parents=True, exist_ok=True)
        subprocess.run([ROOT / ".github/overdub-cli.sh"], cwd=tools, check=True)
    with subprocess.Popen([cli, "dev", "--target", target], stdout=subprocess.PIPE, text=True) as server:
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
