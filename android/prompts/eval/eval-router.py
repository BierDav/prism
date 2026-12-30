#!/usr/bin/env python3
"""Asks System One (the decision proxy) the Level 1 router question for every
labelled case and reports how many it routes as labelled.

It sends exactly what the phone sends: the router request in
../level1/router.json, with each case's state built as JevProtocol.state
builds it (checked against the examples in ../level1/state.json first).
The proxy admits only the owner's NetBird devices.

    python3 android/prompts/eval/eval-router.py            # every case
    python3 android/prompts/eval/eval-router.py --misses    # list the misses only
    python3 android/prompts/eval/eval-router.py --request other.json  # another router request

A case is {"text", "want": [route, ...], "earlier"?, "attachments"?}; any
route in `want` counts as right. Level 1 sends a message naming T3 to a
thread without asking the router (ExplicitThread), so those cases measure
the prompt alone.
"""

import argparse
import concurrent.futures
import json
import os
import pathlib
import sys
import urllib.request

HERE = pathlib.Path(__file__).resolve().parent
URL = os.environ.get("DECISION_URL", "").rstrip("/") + "/v1/systemone"


def state(utterance: str, earlier: str = "", attachments: int = 0) -> str:
    """JevProtocol.state, in Python."""
    said = utterance if not earlier.strip() else (
        f"Earlier in this conversation:\n{earlier.strip()}\n\nThe owner now says: {utterance}"
    )
    if attachments <= 0:
        return said
    what = "a photo or file" if attachments == 1 else f"{attachments} photos or files"
    return f"{said}\n\n(The owner sent {what} with this message.)"


def ask(template: dict, case: dict) -> tuple[str, float]:
    body = dict(template)
    body["state"] = state(case["text"], case.get("earlier", ""), case.get("attachments", 0))
    if URL.startswith("/"):
        raise SystemExit("Set DECISION_URL to your decision proxy origin")
    req = urllib.request.Request(
        URL,
        data=json.dumps(body).encode(),
        headers={"Content-Type": "application/json", "Accept": "application/json", "User-Agent": "Prism-Router-Eval"},
    )
    with urllib.request.urlopen(req, timeout=30) as r:
        answer = json.load(r)["answers"]["route"]
    choice = answer["choice"]
    return choice, (answer.get("probabilities") or {}).get(choice, answer.get("confidence", 0.0))


def main() -> int:
    p = argparse.ArgumentParser()
    p.add_argument("--request", type=pathlib.Path, default=HERE.parent / "level1" / "router.json")
    p.add_argument("--cases", type=pathlib.Path, default=HERE / "router-cases.jsonl")
    p.add_argument("--misses", action="store_true", help="print only the cases routed wrong")
    p.add_argument("--jobs", type=int, default=8)
    a = p.parse_args()

    for ex in json.loads((HERE.parent / "level1" / "state.json").read_text()):
        got = state(ex["utterance"], ex.get("earlier", ""), ex.get("attachments", 0))
        if got != ex["state"]:
            print(f"state() differs from JevProtocol.state for {ex}:\n{got!r}", file=sys.stderr)
            return 2

    template = json.loads(a.request.read_text())
    template = template.get("request", template)
    template.pop("state", None)
    cases = [json.loads(line) for line in a.cases.read_text().splitlines() if line.strip()]

    with concurrent.futures.ThreadPoolExecutor(a.jobs) as pool:
        results = list(pool.map(lambda c: ask(template, c), cases))

    right = 0
    by_want: dict[str, list[int]] = {}
    for case, (choice, prob) in zip(cases, results):
        ok = choice in case["want"]
        right += ok
        tally = by_want.setdefault("/".join(case["want"]), [0, 0])
        tally[0] += ok
        tally[1] += 1
        if not ok or not a.misses:
            mark = "ok  " if ok else "MISS"
            extra = f" [+{case['attachments']} att]" if case.get("attachments") else ""
            extra += " [follow-up]" if case.get("earlier") else ""
            print(f"{mark} {choice:>14} {prob:.2f}  want {'/'.join(case['want']):<14} {case['text'][:70]}{extra}")
    print()
    for want, (ok, n) in sorted(by_want.items()):
        print(f"  {want:<22} {ok}/{n}")
    print(f"\n{right}/{len(cases)} routed as labelled ({100 * right / len(cases):.1f}%)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
