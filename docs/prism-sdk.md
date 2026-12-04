# Prism SDK (`@prism/sdk`)

The scripting-first surface of the agent platform
(docs/proposals/agent-platform.md, "Platform primitives", items 1, 2 and 9),
and the way a T3 thread reports to the owner's phone and messages as the
owner.
Agents write normal TypeScript and run it with Bun. They don't load a large
MCP tool catalog. The code is in `sdk/`.

```ts
import { prism } from "@prism/sdk";

const hits = await prism.docs.search("credential proxy"); // compact hits
const doc = await prism.docs.get(hits[0].topic);           // one full topic
const res = await prism.fetch("issues", "https://git.example.com/api/v1/repos/me/app/issues");
await prism.status.set({ title: "Triaging open issues", progress: 0.3 }); // on the owner's phone
await prism.messages.send({ to: "Anna", text: "Triage done." });          // after the owner approves
```

This document defines the HTTP contract between the SDK and the Prism host.
SDK documentation topics are available offline. Host documentation discovery
at `/v1/docs` is still pending.

## Configuration

The client uses the same sources as the `prism` CLI (`cli/src/client.rs`), in
this order:

1. `new PrismClient({ url, token })`.
2. `PRISM_URL` and `PRISM_TOKEN`, or `PRISM_TOKEN_FILE`.
3. The client settings file (`PRISM_CLIENT_CONFIG`, default
   `/etc/prism/client.json`): the loopback URL from its `urls` list and its
   `token_file`.

With no URL, the client calls the loopback `prism host` at
`http://127.0.0.1:7412`. A non-loopback URL requires a token. The client
sends the token as `Authorization: Bearer <token>`.

The calls about a thread (`status`, and `messages` for the thread it names)
use the calling T3 thread: `new PrismClient({ threadId })`, else
`PRISM_THREAD_ID`, else `T3CODE_THREAD_ID`, which T3 sets in the shells of
every agent it runs (Claude, Codex, ACP and Pi providers alike). A status
call without any of them throws `config`; a call can name another thread
with `{ threadId }`.

On the dev hosts fleet installs the SDK at `~/node_modules/@prism/sdk`, so a
script anywhere under the owner's home imports `@prism/sdk`; elsewhere,
import `$PRISM_SDK` (its absolute entry point). The token is the host's own
machine token, `token_file` in `/etc/prism/client.json`, which the owner's
agents can read; the URL is the loopback `prism host`.

The `prism` export creates its client on first use. Importing the SDK never
throws. A missing configuration throws `PrismError` with code `config` on the
first call.

## Errors

Every failure is a `PrismError` with `status` (`0` when no answer arrived) and
`code`. Codes follow docs/prism-api.md, "Conventions": `invalid`,
`unauthorized`, `forbidden`, `not_found`, `conflict` and `unavailable`. The SDK
adds `network` and `config`. Host refusals use `{"error", "code"}`. The SDK
keeps the `error` text, which is safe to show the owner.

## Routes

JSON in and out. Times are Unix seconds. Every route goes through the host's
single `authorize()` gate (platform primitive 3).

| SDK call | Route | Request | Answer |
| --- | --- | --- | --- |
| `fetch(integration, url, init)` | `POST /v1/proxy/fetch` | see below | see below |
| `docs.search(q)` | `GET /v1/docs?q=&limit=` | | `{"hits": DocHit[]}` |
| `docs.get(topic)` | `GET /v1/docs/{topic}` | | `DocEntry` |
| `memory.search(q?, {limit})` | `GET /v1/memories[?q=]` | | `{"memories": MemoryEntry[]}` |
| `memory.get(key)` | `GET /v1/memories/{key}` | | `{"memory": MemoryEntry}` |
| `memory.save(input)` | `PUT /v1/memories/{key}` | `{content, tags?, expectedVersion?, sourceAgent?}` | `{"memory": MemoryEntry}` |
| `memory.delete(key, {expectedVersion})` | `DELETE /v1/memories/{key}[?expectedVersion=N]` | | `204 No Content` |
| `status.set(surface \| summary, {threadId})` | `PUT /v1/threads/{thread}/status` | `{surface}` | `{"status": AgentStatus}` |
| `status.get({threadId})` | `GET /v1/threads/{thread}/status` | | `{"status": AgentStatus}` (`404` when none) |
| `status.clear({threadId})` | `DELETE /v1/threads/{thread}/status` | | `204 No Content` |
| `messages.send(input)` | `POST /v1/outbound-messages` | `{to, text, network?, threadId?, requestId?}` | `202 {"message": OutboundMessage}` |
| `messages.get(id)`, `messages.wait(id)` | `GET /v1/outbound-messages/{id}` | | `{"message": OutboundMessage}` |

The SDK's own docs topics (`prism.docs.get("types.MemoryEntry")`) define the
shapes, generated from `sdk/src/types.ts`.

### Credential proxy

`prism.fetch` turns its arguments into a standard `Request`, then sends the
request to the host:

```json
{
  "integration": "issues",
  "url": "https://git.example.com/api/v1/issues",
  "method": "POST",
  "body": "{\"title\":\"bug\"}",
  "accept": "application/json",
  "content_type": "application/json"
}
```

`body`, `accept`, and `content_type` are left out when not set on the request.
The host injects the integration's secret server-side and forwards the request
only when the host is on that integration's allowlist (platform primitive 2).
It answers with the 2xx upstream response in an envelope:

```json
{"status": 200, "body": "{\"ok\":true}"}
```

The SDK returns the 2xx upstream response as a normal `Response`. A refusal by
the proxy itself (such as an unknown integration `404 unknown_integration` or a
host not on the allowlist `403 host_denied`) or an upstream error/redirect
(`502 upstream_failed` / `502 redirect`) is a Prism error, and the SDK throws
it. Integrations are generic configuration, not provider-named code (ADR 0001).

### Docs discovery

Docs load progressively. `docs.search` returns compact hits: topic, title,
summary and signature, but no body or examples. `docs.get` loads one topic in
full, with `related` topics to load next. A method's related topics are the
types its signature uses.

- **SDK topics** answer offline from the registry in `sdk/src/docs/`. These
  are concept topics (`overview`, `config`, `errors`), one topic for each SDK
  method (`fetch`, `memory.get`, …) and one for each wire type
  (`types.MemoryEntry`, …). `sdk/scripts/gen-docs.ts` generates method and type
  entries from the JSDoc and TypeScript signatures in `sdk/src/client.ts` and
  `sdk/src/types.ts`. A test fails when the generated file is stale, and
  another fails when a public method has no topic.
- **Host topics**, such as integration documentation, come from `GET /v1/docs`.
  `docs.search` merges them after the SDK hits by default. Pass
  `{ scope: "sdk" }` to stay offline. `docs.get` asks the host only for topics
  the SDK does not have.

### Memory

Memory is shared across agents and does not belong to any thread or harness
session (platform primitive 9). Entries are keyed by `key` and carry `version`
and `verifiedAt`. Writes are verify-first: omit `expectedVersion` when creating
a new memory, or pass the `version` you read and verified when updating or
deleting (`409 conflict` on mismatch).

### Status

A T3 thread shows the owner what it is doing: `prism.status.set` publishes
its current status, which the phone draws with the thread's activity
(`GET /v1/agents/{id}/activity` answers it as `statusSurface`,
docs/prism-api.md). Each call replaces the status; the thread chooses the
layout and changes it whenever its task changes. Every thread Prism starts
is told so in its first message (`SDK_PROMPT_NOTE`,
worker/src/agent_status.rs), and fleet's shared agent instructions say it
for every other T3 thread.

The status is an A2UI v1.0 surface, `createSurface`'s shape (`Surface` in
android/…/assistant/core/A2ui.kt): `{surfaceId, catalogId, components,
dataModel}`, with Prism's catalog
(`https://prism.quickme.at/a2ui/catalog/v1`) and the component `root`
drawn. `status.set` also takes a `StatusSummary` (`title`, `detail`,
`progress`, `progressLabel`, `metrics`, `steps`) and builds the surface
(`statusSurface()` in sdk/src/client.ts).

The worker validates every surface (`validate_surface`) and refuses it with
`400 invalid`, every problem listed in `problems`:

- At most 100 components and 16 KiB of JSON; unique component IDs, a
  `root`, references that resolve, no cycles.
- Only display components: `Text`, `Image`, `Icon`, `Row`, `Column`,
  `List`, `Card`, `Tabs`, `Divider`, and the status components below. No
  `Button`, inputs, `Modal`, the assistant's cards or `ToolResult`.
- Only each component's own properties. No `action`, `checks` or
  `sendDataModel`, and `@call` only for the catalog's computing functions
  (`formatString`, `formatNumber`, …; never `openUrl`). A status never
  makes the phone act.

The status components, which the apps draw (the JSON contract with the
Android and macOS renderers):

| Component | Properties |
| --- | --- |
| `Progress` | `value`: number from 0 to 1 or a binding, none while unknown; `label`: string. |
| `Metric` | `label`* and `value`* (string or number); `unit`, `caption`: strings; `tone`: `neutral`, `good`, `warning` or `bad`. Several in a `Row` make tiles. |
| `Checklist` | `items`*: `[{label, state}]` or a binding, `state` one of `pending`, `active`, `done`, `failed`, `skipped`; `title`: string. |

String properties take a literal or a binding (`{"@path": "/key"}`); all
components take `weight`. Only the dev host that runs the thread may change
its status (as `running_threads` or the agent says; a thread Prism hasn't
seen yet may publish). Statuses nobody changed for 7 days are dropped.

### Messages

`prism.messages.send({to, text})` asks to send a message as the owner over
Matrix. Sending as the owner is an outward action, so it is gated the way
Prism gates T3's command approvals:

1. The host stores the message (`outbound_messages`, `awaiting_approval`)
   and opens an approval, `message:<id>`, that shows the recipient, the
   exact text and the asking thread, with **Send** and **Don't send**. Its
   push wakes the owner's phone.
2. The owner answers in Prism's approval screen. **Send** signs the
   approval with the phone's device key after a fingerprint; the leader
   checks the signature against the device's key in the worker config
   (`process_approval_answer`, worker/src/approvals.rs) and marks the message
   `approved`, or `declined`. Unanswered, it expires after 24 hours.
3. The phone holds the owner's Matrix session and its end-to-end keys
   (MatrixTools.kt, MatrixCrypto.kt), so it sends: it claims the message
   (`sending`, once), resolves `to` like the assistant's `matrix_send` (a
   room ID, a room's name, a contact's chat), sends and records `sent` with
   the room and event, or `failed` with why
   (android/…/assistant/OutboundMessages.kt).

The agent follows it with `messages.get(id)` or `messages.wait(id)`. Only
the dev host that asked may read it. A message cut short while sending (the
app died) stays `sending` and is never sent twice.

## Development

```sh
cd sdk
bun install
bun run check      # generated docs current, tsc, bun test
bun run gen:docs   # after changing src/client.ts or src/types.ts
```

CI runs `bun run check` (`.github/workflows/sdk.yaml`).
