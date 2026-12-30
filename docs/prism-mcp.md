# Prism MCP Server (`/mcp`)

Every dev host serves `/mcp` on loopback and NetBird port 7412. Agents use
`http://127.0.0.1:7413/mcp`, which prefers the local host and falls back
to peers on connection failure. The phone uses private HTTPS on port 7414.

Implementation: [`worker/src/mcp.rs`](../worker/src/mcp.rs) (Live's `report`:
[`worker/src/live_watch.rs`](../worker/src/live_watch.rs)), wired in
[`worker/src/http.rs`](../worker/src/http.rs) with `SurfacePermission::Mcp`
([`worker/src/authorize.rs`](../worker/src/authorize.rs)). See also
[ADR 0005](decisions/0005-prism-mcp-replaces-sdk.md).

## Transport & protocol

- **`POST /mcp`**: JSON-RPC 2.0 request/notification endpoint (max body 256 KiB).
  - Supports **MCP Streamable HTTP** (`2024-11-05`, `2025-03-26`, `2025-06-18`,
    `2025-11-25`): `initialize`, `notifications/initialized` (`202 Accepted`),
    `ping`, `tools/list`, `tools/call`.
  - Supports **stateless MCP `2026-07-28`**: clients such as the Android phone
    assistant (`McpGateway.kt`) may call `tools/list` and `tools/call` directly
    without an `initialize` handshake.
  - Validates `MCP-Protocol-Version`, `Mcp-Method`, and `Mcp-Name` headers (when
    sent) against supported versions and the JSON-RPC body, and requires string
    or integer JSON-RPC `id`s on requests (notifications omit `id` and return
    empty `202 Accepted`).
- **`GET /mcp`**: returns `405 Method Not Allowed` with `Allow: POST, DELETE`
  (no server-initiated SSE stream).
- **`DELETE /mcp`**: returns `204 No Content` (stateless session teardown).

## Authentication & scoping

`SurfacePermission::Mcp` accepts two caller classes via `Authorization: Bearer <token>`:

1. **Dev host (`Grant::Machine`)** — a host's machine token (in `cfg.dev_hosts`,
   from `/etc/prism/client.json`'s `token_file`). Receives all **13 tools**.
2. **Configured device (`Grant::Device`)** — a per-device bearer token
   (`device:<name>.<sig>`, minted with `prism token --device <name>` and
   configured in `cfg.devices`, delivered to the phone as `upload_token`).
   Receives **10 tools**: `status_set`, `status_clear` and `report` are
   omitted from `tools/list` and refused if called, because T3 thread
   ownership belongs to dev hosts.

Non-dev-host machine tokens, unknown devices, telemetry basic auth, and
unauthenticated requests are rejected with `401` / `403`.

## Tools

### Subscriptions ("notify me when")

Scheduled QuickJS watchers run on the leading worker (`worker/src/subscriptions/`).
Scripts are synchronous ES2023 JavaScript (no `await`, promises, timers, or
modules) with globals `state` (persistent JSON object ≤ 64 KiB, starts `{}`),
`fetch(url, {method, headers, body})` (public http/https only, max 20/run),
`notify({title, body, url, urgency, key})` (max 5/run), `log(...)`/`console.log(...)`,
`now` (unix seconds), and `first` (`true` on first run). For automations they
also have `config`, `tools.read`, `write`, `propose`, `action`, `time`
and `fresh`
([automations.md](automations.md)). No tool approves what a script proposes or
allows its access: only the owner does, on their phone.

| Tool | Scope | Purpose |
| --- | --- | --- |
| `subscriptions_list` | DevHost, Device | List all active subscriptions with status, schedule, last log/error, config and access, and the actions they proposed. |
| `subscriptions_test` | DevHost, Device | Dry-run a script in the sandbox (`{script, state?, config?, timezone?, now?, fixtures?}`), or a saved subscription (`{id}`), without saving, sending or doing anything. Returns `{ok, notifications, actions, withdrawn, state, logs, error, durationMs}`. |
| `subscriptions_save` | DevHost, Device | Create or update (when `id` is provided) a subscription (`title`, `description?`, `script`, `schedule` 5-field cron, `timezone?` default `PRISM_TIMEZONE` or `UTC`, `urgency?`, `enabled?`, `config?`, `access?`: what it asks to do without the owner's tap, never what is allowed). |
| `subscriptions_delete` | DevHost, Device | Delete a subscription by `id`. |

### Notifications

| Tool | Scope | Purpose |
| --- | --- | --- |
| `notify` | DevHost, Device | Send a notification to the owner's phone and Macs (`title?`, `body?`, `url?`, `urgency?` in `silent \| normal \| urgent \| ring`, `id?` idempotency key). `ring` rings the phone like an alarm through Do Not Disturb. Rate-limited to 30/hour per source. |

### Thread status (A2UI)

A running T3 thread on a dev host can publish a display-only A2UI v1.0 status
card rendered in the phone's assistant overlay while the owner follows the
thread (`GET /v1/agents/{id}/activity`'s `statusSurface`).

| Tool | Scope | Purpose |
| --- | --- | --- |
| `status_set` | DevHost only | Publish or update a thread's status card for `threadId` owned by this dev host. Accepts either a full A2UI `surface` (`{surfaceId, catalogId, components, dataModel}`) or structured shorthand fields (`title`, `detail?`, `progress?` 0..1, `progressLabel?`, `metrics?`, `steps?`, `surfaceId?`). Components are validated against Prism's display-only catalog (`Text`, `Icon`, `Row`, `Column`, `List`, `Card`, `Divider`, `Progress`, `Metric`, `Checklist`). Rate-limited to one update every 2 s per thread. |
| `status_get` | DevHost, Device | Read a thread's current published status by `threadId` (returns `{status: null}` when none is set). |
| `status_clear` | DevHost only | Clear a thread's published status card by `threadId` (owned by this dev host). |

### Live reports

A thread that a Prism message asked to report on a Live watch answers with
`report` ([docs/live-watches.md](live-watches.md)). It is distinct from
`status_set`: a report is a typed, durable message to the owner's Live inbox
about one watch, and the phone alone decides whether it is ever spoken.

| Tool | Scope | Purpose |
| --- | --- | --- |
| `report` | DevHost only | Report on watch `watchId` of `threadId` (owned by this dev host, open, not expired): `kind` `progress` \| `blocked` \| `done` \| `failed`, a plain `summary` (at most 600 characters) and an `idempotencyKey` (the same key again is the same report). Progress and blocked coalesce, at most one every 20 s per kind; done and failed end the watch. Any other argument (`announce`, `priority`, …) is refused: the owner's watch decides attention. `POST /v1/threads/{id}/reports` is its REST form. |

### Health data

Only for the devices and dev hosts that `health_data.query_devices` and
`query_hosts` name, none by default; anyone else neither sees nor runs them.
See [docs/health-data.md](health-data.md).

| Tool | Scope | Purpose |
| --- | --- | --- |
| `health_overview` | Named callers | What health data there is: metrics, units, gaps, sources, the views' columns, example questions with SQL, and what can't be answered. |
| `health_query` | Named callers | Run one read-only SELECT (`sql`) over the aggregate views, as ClickHouse's `health_reader`. At most 400 rows. |

### Shared memory (verify-first)

Cross-machine personal memory decoupled from any single chat thread or harness
session (`worker/src/memories.rs`, `rocky-prism/src/memories.rs`).

| Tool | Scope | Purpose |
| --- | --- | --- |
| `memory_search` | DevHost, Device | Search memories whose key, content, or tags contain all words in `query` (or list all memories when omitted). |
| `memory_get` | DevHost, Device | Read a single memory by exact `key` (`{memory: null}` if absent). |
| `memory_save` | DevHost, Device | Create (`expectedVersion` omitted or `0`) or update (`expectedVersion` = version previously read and verified) a memory (`key`, `content`, `tags?`, `expectedVersion?`, `sourceAgent?`). On version conflict, returns `isError: true` with `current` so the caller can inspect and verify before retrying. |
| `memory_delete` | DevHost, Device | Delete a memory by `key` with optional `expectedVersion` and `sourceAgent`. |

## Client configuration

- **Dev hosts (T3 Code / Claude / Codex / Antigravity):** configured by fleet
  (`agents/profiles/full.nix`) as `mcpServers.prism` pointing to
  `http://127.0.0.1:7412/mcp` with the host's machine bearer token from
  `/etc/prism/client.json`.
- **Android phone assistant:** `GatewayTools.kt` queries `prism_url/mcp` with
  `upload_token` alongside CLIProxy (`assistant_url/mcp`), exposing Prism's
  tools under `prism__<tool>` through `integration_tools` and
  `integration_call`.

## Matrix attachments

For a local file, run `prism matrix-send-file '<room-id>' '<path>'` on the
machine that has the file. Set `CLIPROXY_MCP_URL` to your full gateway URL
including `/mcp`. The command uses the host's `CLIPROXY_CLIENT_KEY`
(or `CLIPROXY_CLIENT_KEY_FILE`) to call `matrix__send_file_bytes` through the
gateway and prints the Matrix event ID. The gateway's 4 MiB request limit
leaves room for just under 3 MiB of file data after base64 and JSON encoding.

To share a contact, look it up and pass the name, phone numbers and emails
to `matrix__send_contact`. It sends an importable `.vcf` attachment. Use the
local-file command when you already have a vCard export.
