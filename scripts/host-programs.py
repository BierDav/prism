#!/usr/bin/env python3
"""Publishes what CI built for the hosts (flake.nix, `hostPrograms`).

Usage: host-programs.py SYSTEM:WHAT:FILE...

Uploads each FILE (a .tar.gz), built from the commit checked out here, to the
GitHub release `host-programs` and names it, with its hash and the sources it
was built from, in host-programs.json on main. The JSON follows the uploads,
so it never names a file that isn't there. Run by
.github/workflows/worker.yaml and mac-programs.yaml, with GH_TOKEN and
GITHUB_REPOSITORY.
"""

import base64
import hashlib
import json
import os
import shutil
import subprocess
import sys
import time
from pathlib import Path

RELEASE = "host-programs"
INDEX = Path("host-programs.json")
# Files kept besides those main names. A release holds at most 1000.
KEEP = 100


def run(*cmd, **kwargs):
    return subprocess.run(cmd, check=True, text=True, **kwargs)


def sources():
    return json.loads(run("nix", "eval", "--json", ".#lib.hostSources", capture_output=True).stdout)


def upload(repo, builds):
    """The index entries of `builds`, once their files are in the release."""
    if subprocess.run(["gh", "release", "view", RELEASE, "-R", repo], check=False, capture_output=True).returncode:
        run("gh", "release", "create", RELEASE, "-R", repo, "--prerelease", "--latest=false",
            "--title", "Host programs", "--notes",
            "What the dev hosts and cluster nodes install (host-programs.json).")  # fmt: skip
    built = sources()
    entries = []
    for system, what, file in builds:
        digest = hashlib.sha256(Path(file).read_bytes()).digest()
        name = f"{what}-{system}-{digest.hex()[:16]}.tar.gz"
        shutil.copyfile(file, name)
        run("gh", "release", "upload", RELEASE, "-R", repo, "--clobber", name)
        os.remove(name)
        entries.append((system, what, {
            "source": built[what],
            "url": f"https://github.com/{repo}/releases/download/{RELEASE}/{name}",
            "hash": "sha256-" + base64.b64encode(digest).decode(),
        }))  # fmt: skip
    return entries


def pin(entries):
    """Writes `entries` to the index on main; others push to it meanwhile."""
    for attempt in range(6):
        run("git", "fetch", "-q", "origin", "main")
        run("git", "reset", "-q", "--hard", "origin/main")
        current = sources()
        if any(entry["source"] != current[what] for _, what, entry in entries):
            print("main has newer sources, whose own run publishes them")
            return json.loads(INDEX.read_text())
        index = json.loads(INDEX.read_text())
        for system, what, entry in entries:
            if what == "embedded":
                # Never discard a sideloaded device's manifest on a push retry.
                previous = index.get(system, {}).get(what, {}).get("hash", "none")
                if previous not in (os.environ["EMBEDDED_BASELINE"], entry["hash"]):
                    sys.exit("The ARM baseline changed during this build. Rerun to include its manifests.")
            index.setdefault(system, {})[what] = entry
        INDEX.write_text(json.dumps(index, indent=2, sort_keys=True) + "\n")
        run("git", "add", str(INDEX))
        if subprocess.run(["git", "diff", "--cached", "--quiet"], check=False).returncode == 0:
            return index
        names = ", ".join(f"{what} for {system}" for system, what, _ in entries)
        run("git", "commit", "-q", "-m", f"Pin host programs: {names} [skip ci]")
        if subprocess.run(["git", "push", "-q", "origin", "HEAD:main"], check=False).returncode == 0:
            return index
        time.sleep(3 + 2 * attempt)
    sys.exit("main moved during every push")


def prune(repo, index):
    pinned = {entry["url"] for system in index.values() for entry in system.values()}
    listed = run("gh", "api", f"repos/{repo}/releases/tags/{RELEASE}",
                 "--jq", ".assets | sort_by(.updated_at) | reverse | .[] | [.name, .browser_download_url] | @tsv",
                 capture_output=True).stdout  # fmt: skip
    for line in listed.splitlines()[KEEP:]:
        name, url = line.split("\t")
        if url not in pinned:
            run("gh", "release", "delete-asset", RELEASE, name, "-R", repo, "--yes")


def main():
    builds = [arg.split(":", 2) for arg in sys.argv[1:]]
    if not builds or any(len(build) != 3 or not all(build) for build in builds):
        sys.exit(__doc__)
    repo = os.environ["GITHUB_REPOSITORY"]
    prune(repo, pin(upload(repo, builds)))


if __name__ == "__main__":
    main()
