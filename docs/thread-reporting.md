# T3 thread reporting and steer answers

A T3 thread running on a dev host can show its progress on the apps'
Assistant page (Android `AssistantTab.kt`, macOS `AssistantView.swift`) and
send its answer to a steer back to Prism. Each thread card on that page shows
the thread's widgets, which are a task checklist, metric pills, screenshot
thumbnails and a status line, along with its latest steer answer.

Both calls are HTTP on the worker's machine API. They are served by every
worker (`https://prism-events.quickme.at`) and by the host's own `prism host`
on loopback (`http://127.0.0.1:7412`), which is the address a thread should
use. MCP tools that wrap them call the same routes.

## Who may call

- `Authorization: Bearer <machine token>`, the dev host's token: the
  `token_file` named in `/etc/prism/client.json`, as the `prism` CLI and
  `@prism/sdk` use (docs/prism-sdk.md, "Configuration"). The CLI and SDK
  also read `PRISM_URL` and `PRISM_TOKEN`/`PRISM_TOKEN_FILE`.
- Only dev hosts (`publish.machines`) may call these routes. Another
  machine's token gets `403`.
- A host may update only its own threads. When Prism already knows the
  thread from a running-thread scan, a Prism agent row or a finished-thread
  row, and it runs on another host, the call gets `403`.

The thread's ID is the T3 thread ID, which T3 puts in the thread's
environment as `T3CODE_THREAD_ID`. It is the `id` that `GET /v1/threads`
lists. Percent-encode it in the path (`:` becomes `%3A`, `/` becomes `%2F`).

## Report progress: `POST /v1/threads/{id}/report`

The body is a patch. Each widget it names replaces that widget, and every
widget it leaves out keeps its last value. An empty list or `""` clears a
widget. A body that names no widget gets `400`. The answer is `204`.

```json
{
  "task_list": [
    {"label": "Reproduce the failure", "status": "done"},
    {"label": "Fix the parser", "status": "in_progress"},
    {"label": "Run the suite", "status": "pending"}
  ],
  "metrics": [
    {"name": "P95", "value": 12.5, "unit": "ms", "delta": -3.1},
    {"name": "Tests passed", "value": 412}
  ],
  "screenshots": [
    {"url_or_data": "https://assets.example/preview.png", "caption": "New layout"}
  ],
  "status": "Running the full suite"
}
```

| Widget | Shape | Limits |
| --- | --- | --- |
| `task_list` | `[{label, status}]`, where `status` is `pending`, `in_progress`, `done` or `failed` | Up to 30 tasks, each label 1–180 bytes |
| `metrics` (alias `benchmark_scores`) | `[{name, value, unit?, delta?}]`, numbers for `value` and `delta` | Up to 20 metrics, each name 1–80 bytes and unit up to 24 bytes |
| `screenshots` | `[{url_or_data, caption?}]` | Up to 4. Each is an `https://` URL without credentials (at most 2 KiB) or a `data:image/png\|jpeg\|webp;base64,…` URI (at most 24 KiB). Captions are up to 240 bytes |
| `status` (alias `note`) | A short live progress line | Up to 800 bytes |

A body over 128 KiB, an unknown field or a value outside these limits gets
`400` (`invalid`). Keep data URIs small, because every device replicates
them. For a large picture, give a URL instead.

A report can arrive before the first scan lists the thread. It shows once a
scan lists the thread, and only while the thread is running: the page drops
a thread's report once the scans stop listing it. Report rows are kept for
7 days.

## Answer a steer: `POST /v1/threads/{id}/answer`

When the owner steers a thread from Prism and the thread has an answer for
them, it sends that answer here:

```json
{"answer_text": "All 412 tests pass; P95 is down to 12.5 ms."}
```

`answer_text` is 1–10,000 bytes after trimming whitespace. The answer is
`200` with the stored record:

```json
{"answer_text": "All 412 tests pass; P95 is down to 12.5 ms.", "answered_at_ms": 1764500000123}
```

The thread must already be known to Prism, through a running-thread scan,
a Prism agent row or a finished-thread row. Otherwise the call gets `404`.
A newer answer replaces the previous one.

When the answer is saved, it appears in three places:

- `GET /v1/threads` gives the thread's `lastAnswer`. The thread stays in the
  list for 24 hours after its last answer, even when it has stopped, with
  `active: false` and `status: "answered"`. The apps list such threads under
  "Recent steer answers".
- For a Prism agent, `GET /v1/agents/{id}/activity` appends the answer as an
  `assistant_message` titled "Steer answer", unless the latest turn already
  contains the same text.
- The thread's card on the Assistant page shows the answer.

## Errors

These routes use the API's usual error body (docs/prism-api.md,
"Conventions"): `400 invalid`, `401` (missing or bad token), `403 forbidden`
(not a dev host, or another host's thread), `404 not_found` (an answer for
a thread Prism has not seen) and `503 unavailable` (the replica could not
store the update; send it again).

## Example

```sh
token=$(cat "$(jq -r .token_file /etc/prism/client.json)")
id=$(jq -rn --arg id "$T3CODE_THREAD_ID" '$id|@uri')
curl -sf -X POST "http://127.0.0.1:7412/v1/threads/$id/report" \
  -H "Authorization: Bearer $token" -H 'Content-Type: application/json' \
  -d '{"task_list":[{"label":"Run tests","status":"in_progress"}],"status":"Testing"}'
```

## Storage

Rocky schema version 15 adds `thread_reports(thread_id, host, widget,
payload_json, updated_at_ms)`, with one row per widget, and
`thread_answers(thread_id, host, thread_json, answer_text, answered_at_ms)`,
which also keeps a copy of the thread's metadata so that a thread that
stopped can still be shown and opened. Both live apart from
`running_threads`, so a scan that rewrites a thread's row keeps its widgets
and answer. Code is in `rocky-prism/src/thread_reporting.rs` and
`worker/src/thread_reporting.rs`. The leader prunes rows older than 7 days
together with the running-thread rows. Both tables are additive (docs/worker.md,
"Schema changes").
