"""Signs Prism's Tizen package, installs it on the TV over sdb and, the
first time, hands the app its peer name and a one-off NetBird setup key
(docs/tizen-tv.md, "Install").

usage: python3 -I tizen/enroll.py --tpk result/Prism.tpk --profile PROFILE
           --target IP:26101 [--tizen PATH] [--sdb PATH]
           [--hostname NAME [--setup-key-file FILE]]

--profile is the Tizen CLI's security profile with the owner's Samsung
author and Partner distributor certificates (the distributor is bound to the
TV's DUID); keep the same author certificate for every build, or the TV
refuses the update. --target is the sdb serial: the TV's LAN address while
its Developer Mode host is this machine, else its NetBird address
(sdb takes an IPv4 address, not a name).

With --hostname and --setup-key-file the setup key goes to the TV through
`sdb push` into the one directory sdb may write
(/home/owner/share/tmp/sdk_tools/prism-tv.json); the app reads it within
30 s, joins and deletes it. The key is never on a command line here.
--hostname alone renames the peer in the app's config; rename it in NetBird
as well (dashboard or API), where the name is kept.
"""

import argparse
import json
import os
import shutil
import subprocess
import sys
import tempfile

PACKAGE = "at.quickme.prism"
ENROLLMENT = "/home/owner/share/tmp/sdk_tools/prism-tv.json"


def run(*argv):
    print("+", " ".join(argv), file=sys.stderr, flush=True)
    result = subprocess.run(argv, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
    sys.stderr.write(result.stdout)
    # The Tizen CLI and sdb exit 0 on some failures; their last line says.
    lines = [line for line in result.stdout.splitlines() if line.strip()]
    if result.returncode != 0 or (lines and "fail" in lines[-1].lower()):
        sys.exit(f"enroll: {argv[0]} {argv[1]} failed")
    return result.stdout


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--tpk", required=True, help="the unsigned package (nix build .#prism-tizen: result/Prism.tpk)")
    parser.add_argument("--profile", required=True, help="the Tizen CLI's security profile")
    parser.add_argument("--target", required=True, help="the TV's sdb serial, IP:26101")
    parser.add_argument("--tizen", default="tizen", help="the Tizen CLI")
    parser.add_argument("--sdb", default="sdb", help="sdb")
    parser.add_argument("--hostname", help="the TV's NetBird peer name (first install, or a rename)")
    parser.add_argument("--setup-key-file", help="a file holding a one-off NetBird setup key (first install)")
    args = parser.parse_args()
    if args.setup_key_file and not args.hostname:
        parser.error("--setup-key-file needs --hostname")

    run(args.sdb, "connect", args.target)
    with tempfile.TemporaryDirectory() as tmp:
        tpk = os.path.join(tmp, "Prism.tpk")
        shutil.copyfile(args.tpk, tpk)
        os.chmod(tpk, 0o644)
        run(args.tizen, "package", "-t", "tpk", "-s", args.profile, "--", tpk)
        run(args.tizen, "install", "-n", "Prism.tpk", "-s", args.target, "--", tmp)

        if args.hostname:
            fields = {"hostname": args.hostname}
            if args.setup_key_file:
                with open(args.setup_key_file) as f:
                    fields["setupKey"] = f.read().strip()
                if not fields["setupKey"]:
                    sys.exit("enroll: the setup key file is empty")
            enrollment = os.path.join(tmp, "prism-tv.json")
            fd = os.open(enrollment, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
            with os.fdopen(fd, "w") as f:
                json.dump(fields, f)
            del fields
            run(args.sdb, "-s", args.target, "push", enrollment, ENROLLMENT)
            os.remove(enrollment)

    # The service starts at install; the UI app ticks at once as well.
    run(args.tizen, "run", "-p", PACKAGE, "-s", args.target)
    print("enroll: installed. Status, once the TV is on NetBird: nc <its NetBird IP> 7415", file=sys.stderr)


if __name__ == "__main__":
    main()
