"""Reads the phone assistant's conversations out of an old Prism replica.

Usage: python3 -I scripts/export-conversations.py <rocky.sqlite>... > conversations.json

For `prism-worker host import-conversations` (docs/rocky-v78-migration.md).
It opens each file read-only. Of several replicas it takes, per conversation,
the one with the highest revision. A conversation deleted on any of them is
left out. Which rows count is rocky-prism/src/assistant.rs, "Revisions".
"""

import json
import sqlite3
import sys


def visible(rows, start, end, committed):
    """Per position the first row with the highest committed revision."""
    out = {}
    for row in rows:
        order, revision = row[0], row[1]
        if start <= order < end and revision <= committed:
            if order not in out or out[order][1] < revision:
                out[order] = row
    if len(out) != end - start:
        raise ValueError(f"{end - start - len(out)} rows are missing")
    return [out[order] for order in sorted(out)]


def main():
    best, deleted = {}, set()
    for path in sys.argv[1:]:
        db = sqlite3.connect(f"file:{path}?mode=ro", uri=True, timeout=10)
        db.execute("BEGIN")
        heads = db.execute(
            "SELECT conversation_id, device, title, created_at, updated_at, revision,"
            " entry_count, history_from, history_to, deleted FROM assistant_conversations ORDER BY id"
        ).fetchall()
        for cid, device, title, created, updated, revision, count, first, last, gone in heads:
            if gone:
                deleted.add(cid)
                continue
            if cid in best and best[cid]["conversation"]["revision"] >= revision:
                continue
            entries = db.execute(
                "SELECT position, revision, entry_id, body FROM assistant_entries"
                " WHERE conversation_id = ? ORDER BY id", (cid,)
            ).fetchall()
            history = db.execute(
                "SELECT seq, revision, body FROM assistant_history"
                " WHERE conversation_id = ? ORDER BY id", (cid,)
            ).fetchall()
            try:
                entries = visible(entries, 0, count, revision)
                history = visible(history, first, last, revision)
            except ValueError as err:
                print(f"{path}: conversation {cid}: {err}, left out here", file=sys.stderr)
                continue
            best[cid] = {
                "conversation": {
                    "conversation_id": cid,
                    "device": device,
                    "title": title,
                    "created_at": created,
                    "updated_at": updated,
                    "revision": revision,
                },
                "entries": [{"entry_id": e[2], "body": e[3]} for e in entries],
                "history": [h[2] for h in history],
            }
        db.close()
    found = [c for cid, c in best.items() if cid not in deleted]
    json.dump(found, sys.stdout)
    print(
        f"{len(found)} conversations, {sum(len(c['entries']) for c in found)} entries,"
        f" {sum(len(c['history']) for c in found)} messages; {len(deleted)} deleted",
        file=sys.stderr,
    )


main()
