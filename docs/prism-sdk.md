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
script anywhere under the owner's home imports `@prism/sdk`. Scripts elsewhere
can import `/etc/prism/sdk/src/index.ts`. The token is the host's own
machine token, `token_file` in `/etc/prism/client.json`, which the owner's
agents can read; the URL is the loopback `prism host`. `prism host` gets
the same file as `PRISM_HOST_MACHINE_TOKEN_FILE` and accepts that one token
as itself without the cluster's event key (docs/worker.md, "prism host").

The `prism` export creates its client on first use. Importing the SDK never
throws. A missing configuration throws `PrismError` with code `config` on the
first call.

## Errors

Every failure is a `PrismError` with `status` (`0` when no answer arrived) and
`code`. Codes follow docs/prism-api.md, "Conventions": `invalid`,
`unauthorized`, `forbidden`, `not_found`, `conflict`, `rate_limited`,
`approval_required`, `approval_denied`, `approval_expired` (HTTP `410`),
`approval_replayed`, `payload_mismatch`, `approval_timeout`, and `unavailable`.
The SDK adds `network` and `config`. Host refusals use `{"error", "code"}`. The
SDK keeps the `error` text, which is safe to show the owner.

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
| `mail.search(query?)` | `GET /v1/mail/search` | `?from=&to=&subject=&text=&since=&unseen=&account=&limit=` | `{"messages": MailItem[]}` |
| `mail.get(id, {account})` | `GET /v1/mail/messages/{id}[?account=]` | | `{"message": MailMessage}` |
| `mail.send(input)`, `mail.reply(input)` | `POST /v1/mail/send` | `{to, cc?, bcc?, subject, text?, html?, account?, inReplyTo?, references?, attachments?, approvalId?}` | `202 {"approval": ...}` then `200 {"sent": SentMail}` after owner approval |
| *(internal)* | `GET /v1/mail/approvals/{id}` | | `{"approval": {approvalId, payloadHash, state, expiresAt, decidedBy?}}` |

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
layout and changes it whenever its task changes. A thread Prism starts on
a dev host (a machine in the worker's `publish.machines`) is told so in
its first message (`SDK_PROMPT_NOTE`, worker/src/agent_status.rs); threads
it starts elsewhere are not, since the SDK is installed only on dev hosts.
Fleet tells other T3 threads only in its `full` agent-instructions
profile.

The status is an A2UI v1.0 surface, `createSurface`'s shape (`Surface` in
android/…/assistant/core/A2ui.kt): `{surfaceId, catalogId, components,
dataModel}`, with Prism's catalog
(`https://prism.quickme.at/a2ui/catalog/v1`) and the component `root`
drawn. `status.set` also takes a `StatusSummary` (`title`, `detail`,
`progress`, `progressLabel`, `metrics`, `steps`) and builds the surface
(`statusSurface()` in sdk/src/client.ts).

The worker validates every surface (`validate_surface`) and refuses it with
`400 invalid`. Invalid surfaces include details in `problems`.

- At most 100 components and 16 KiB of JSON; unique component IDs, a
  `root`, references that resolve, no cycles.
- Only display components: `Text`, `Image`, `Icon`, `Row`, `Column`,
  `List`, `Card`, `Tabs`, `Divider`, and the status components below. No
  `Button`, inputs, `Modal`, the assistant's cards or `ToolResult`.
- Only each component's own properties. No `action`, `checks` or
  `sendDataModel`, and `@call` only for the catalog's computing functions
  (`formatString`, `formatNumber`, …; never `openUrl`). A status never
  makes the phone act.
- The worker checks the count, size and nesting depth (8) before walking
  the JSON, and cuts quoted values on character boundaries in its errors.

A status is untrusted text from an agent, so an app must draw it with an
inert renderer: no network fetch for `Image` or `Icon` (show a placeholder,
or only an image already on the device), no clickable links or Markdown
links, and no action on tap beyond expanding the thread.

The status components, which the apps draw (the JSON contract with the
Android and macOS renderers):

| Component | Properties |
| --- | --- |
| `Progress` | `value`: number from 0 to 1 or a binding, none while unknown; `label`: string. |
| `Metric` | `label`* and `value`* (string or number); `unit`, `caption`: strings; `tone`: `neutral`, `good`, `warning` or `bad`. Several in a `Row` make tiles. |
| `Checklist` | `items`*: `[{label, state}]` or a binding, `state` one of `pending`, `active`, `done`, `failed`, `skipped`; `title`: string. |

String properties take a literal or a binding (`{"@path": "/key"}`); all
components take `weight`. Only the dev host recorded for the thread may
publish or clear its status. Ownership is checked on every write and fails
closed: a thread no scan has recorded yet is `not_found`, so retry after
Prism's next scan of running T3 threads. Status updates are limited to one
every five seconds per thread (`429 rate_limited` with `retryAfter`, which
`status.set` waits out once); writing an unchanged status costs nothing.
Statuses expire after seven days without an update.

### Messages

`prism.messages.send({to, text})` asks to send a message as the owner over
Matrix. Prism uses the same signed approval flow as for T3 command approvals.

1. The host queues the message in `resolving` and wakes the owner's phone.
   The phone resolves `to` the same way as `matrix_send`, using a room ID,
   room name or a contact's chat. If recipient lookup fails (no match,
   ambiguous, or not joined), the message moves to `failed` and the SDK
   returns the reason in `error` when reading it; transient or setup errors
   are skipped so a later sweep or another phone can resolve it.
2. The phone opens an approval showing the resolved room ID, Matrix account,
   exact text, the recipient the agent asked for (`Asked for`) and asking
   thread. Next to the room ID the phone (and the watch, which shows the
   approval but can't approve a message) shows the phone's own name for
   that room, from its record of what it resolved or its Matrix room list,
   never the replica's. It warns when it has no record of resolving this
   message to that room, account and recipient: such an approval is never
   sent. **Send** uses the phone's device key to sign those details after
   biometric confirmation. The leader checks the signature and records the
   owner's decision. Requests expire after 24 hours.
3. Before claiming, the same phone checks the approved message's room ID,
   account and recipient (`to`) against its own record of what it resolved,
   then asks Matrix which account it is signed in as and which rooms it is
   in. A network or homeserver error leaves the message `approved` for the
   next sweep; a mismatch fails it. The phone then claims the message, which
   verifies the signature against its own key and answers with the signed
   room ID, account, recipient and text, and compares them with what it
   just checked, without further network calls. It writes a phone-local sent
   record, then sends to the signed room with the signed account's Matrix
   session. Unencrypted sends use the claim's `txnId`; encrypted sends go
   through the Matrix SDK, which picks its own transaction ID, so the local
   sent record is what keeps the phone from sending twice. The phone keeps
   the outcome locally and records `sent` with the room and event, or
   `failed` with the reason, replaying unconfirmed outcomes on later sweeps.
   Repeating the stored outcome is accepted; `409` means the message has
   left `sending`, and a write that lost a race answers `503` and is retried.

The asking host can follow a request with `messages.get(id)` or
`messages.wait(id)`. Each host can have up to five requests awaiting
resolution or approval and can submit up to 20 in an hour. Reuse an explicit
`requestId` when retrying the submission to get back the same message. If the
phone fails to confirm a send within 15 minutes, the SDK reports `failed`
with an uncertain delivery outcome. A late confirmation can still record
the actual outcome.

### Rollout

Schema 14 adds `agent_status` and `outbound_messages`
(rocky-prism/src/schema.rs). PR #140 keeps schema 14; PR #129 moves to
schema 15 (the pin bot pins every merge to `main`, so two PRs cannot share
a schema version).

Deploy in this order (docs/worker.md, "Schema changes"):

1. Hold the worker image pin and fleet's Prism bump.
2. Upgrade the verified issuer first.
3. Confirm the new tables have replicated to the workers' replicas
   (`prism host check` on a host shows the schema version). Then release
   the worker image, then fleet (the hosts and the SDK), then the apps.
   A phone on the old app never resolves or claims messages, so requests
   expire after 24 hours and nothing is sent.

### Mail

`prism.mail` gives agents read-only search (`mail.search`), read-only message
inspection (`mail.get`), and owner-approved sending/replying (`mail.send`,
`mail.reply`) across the owner's configured mail accounts (`mail.accounts`).

- **Authorization:** `MailRead` (`GET /v1/mail/search`, `GET /v1/mail/messages/{id}`)
  admits host/machine tokens and `automation:*` tokens. `MailWrite`
  (`POST /v1/mail/send`, `GET /v1/mail/approvals/{id}`) admits only host/machine
  tokens.
- **Approval model:** `POST /v1/mail/send` without `approvalId` opens a signed
  owner approval in Rocky (`mail:<id>`), pushes an `approval.pending`
  notification to the owner's phone, and returns `202 Accepted`. Approvals
  expire after **15 minutes** (`410 approval_expired`), are bound to the exact
  canonical payload SHA-256 (`409 payload_mismatch` if anything changes), and
  are **single-use** (`409 approval_replayed` on reuse). At most one open mail
  approval is allowed per host (`429 rate_limited`; retrying with the exact
  same payload returns the existing approval).
- **Rate limits & size limits:** reads and sends are rate-limited to 10/min per
  caller, and approval polls to 60/min (`429 rate_limited`). `POST /v1/mail/send`
  caps JSON bodies at 16 MiB, total decoded attachments at 10 MiB, and approval
  card body text/HTML at 8,192 characters (larger bodies are refused rather than
  silently truncated). `mail.get` caps IMAP fetches at 4 MiB and MIME nesting
  at 16 levels.
- **Bcc handling:** `bcc` recipients are shown on the owner's approval card
  (including an explicit `Delivers to` envelope list) and delivered via the
  SMTP/JMAP submission envelope, but are never written into MIME headers or
  stored JMAP Email objects.
- **Send outcome:** failed sends (including transient SMTP errors) transition
  the approval to `failed` and use up the approval; request a new approval to
  retry. A network timeout after SMTP `DATA` may still have delivered the mail;
  do not blindly re-send without checking the Sent folder or asking the owner.
- **Trust boundary:** `POST /v1/mail/send` with an `approvalId` is executed only
  by the cluster leader (non-leader pods return a retryable `503 not_leader`;
  `prism host` forwards to the cluster ingress), using the leader's own
  `cfg.devices` to verify the owner's SSH signature and atomically claim the
  single-use approval. Note that `mail.accounts` credentials still replicate to
  every Rocky replica today, so a compromised dev host with direct replica
  access can read those credentials; leader-only execution enforces the approval
  boundary for SDK callers on dev hosts until per-role credential isolation is
  added.

## Development

```sh
cd sdk
bun install
bun run check      # generated docs current, tsc, bun test
bun run gen:docs   # after changing src/client.ts or src/types.ts
```

CI runs `bun run check` (`.github/workflows/sdk.yaml`).
