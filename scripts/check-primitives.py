#!/usr/bin/env python3
"""Validate docs/architecture/primitives.yaml against the repository tree.

Zero external dependencies (uses only Python stdlib). Checks:
- Every primitive has id, group (defined in groups), name, summary, code, docs, adrs.
- Every path in code, docs, and adrs exists in the repo.
- No duplicate primitive or group ids.
"""

from __future__ import annotations

import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
PRIMITIVES_FILE = ROOT / "docs" / "architecture" / "primitives.yaml"


def parse_primitives_yaml(text: str) -> tuple[set[str], list[dict]]:
    groups: set[str] = set()
    primitives: list[dict] = []
    section: str | None = None
    current: dict | None = None
    current_list_key: str | None = None

    for lineno, raw in enumerate(text.splitlines(), 1):
        line = raw.split("#", 1)[0].rstrip()
        if not line.strip():
            continue

        if line == "groups:":
            section = "groups"
            current = None
            current_list_key = None
            continue
        if line == "primitives:":
            section = "primitives"
            current = None
            current_list_key = None
            continue

        if section == "groups":
            m = re.match(r"^\s+-\s+id:\s+(\S+)\s*$", line)
            if m:
                gid = m.group(1)
                if gid in groups:
                    raise ValueError(f"Line {lineno}: duplicate group id '{gid}'")
                groups.add(gid)
            continue

        if section == "primitives":
            m = re.match(r"^\s+-\s+id:\s+(\S+)\s*$", line)
            if m:
                current = {"id": m.group(1), "code": [], "docs": [], "adrs": [], "_line": lineno}
                primitives.append(current)
                current_list_key = None
                continue
            if current is None:
                continue

            m_list = re.match(r"^\s+(code|docs|adrs):\s*(\[\])?\s*$", line)
            if m_list:
                key = m_list.group(1)
                current_list_key = None if m_list.group(2) else key
                continue

            m_kv = re.match(r"^\s+(group|name|summary):\s*(.+?)\s*$", line)
            if m_kv:
                current[m_kv.group(1)] = m_kv.group(2)
                current_list_key = None
                continue

            m_item = re.match(r"^\s+-\s+(.+?)\s*$", line)
            if m_item and current_list_key:
                current[current_list_key].append(m_item.group(1).strip())
                continue

    return groups, primitives


def main() -> int:
    if not PRIMITIVES_FILE.exists():
        print(f"ERROR: {PRIMITIVES_FILE} not found", file=sys.stderr)
        return 1

    errors: list[str] = []
    try:
        groups, primitives = parse_primitives_yaml(PRIMITIVES_FILE.read_text(encoding="utf-8"))
    except ValueError as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        return 1

    seen_ids: set[str] = set()
    for p in primitives:
        pid = p["id"]
        if pid in seen_ids:
            errors.append(f"Duplicate primitive id: '{pid}'")
        seen_ids.add(pid)

        for req in ("group", "name", "summary"):
            if not p.get(req):
                errors.append(f"Primitive '{pid}' missing required field '{req}'")

        if p.get("group") and p["group"] not in groups:
            errors.append(f"Primitive '{pid}' references unknown group '{p['group']}'")

        if not p["code"]:
            errors.append(f"Primitive '{pid}' must declare at least one code root")

        for field in ("code", "docs", "adrs"):
            for rel in p[field]:
                target = ROOT / rel
                if not target.exists():
                    errors.append(f"Primitive '{pid}' {field} path does not exist: {rel}")

    if errors:
        print("primitives.yaml validation failed:", file=sys.stderr)
        for err in errors:
            print(f"  - {err}", file=sys.stderr)
        return 1

    print(f"OK: {len(primitives)} primitives across {len(groups)} groups validated.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
