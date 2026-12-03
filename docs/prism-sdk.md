# Prism SDK (`@prism/sdk`)

The scripting-first surface of the agent platform
(docs/proposals/agent-platform.md, "Platform primitives", items 1, 2, 7 and 9).
Agents write normal TypeScript and run it with Bun. They don't load a large
MCP tool catalog. The code is in `sdk/`.

```ts
import { prism } from "@prism/sdk";

const hits = await prism.docs.search("credential proxy"); // compact hits
const doc = await prism.docs.get(hits[0].topic);           // one full topic
const res = await prism.fetch("issues", "https://git.example.com/api/v1/repos/me/app/issues");
```

This document is the HTTP contract between the SDK and the Prism host. The
SDK side is implemented and tested. **The host routes below are not served
yet.** Until `prism host` serves them, every call except the SDK's own docs
(`prism.docs.*` on SDK topics) fails with `not_found` or `network`.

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
| `tools.search(q, {limit})` | `GET /v1/tools?q=&limit=` | | `{"tools": ToolSummary[]}` |
| `tools.info(name)` | `GET /v1/tools/{name}` | | `ToolInfo` |
| `tools.save(input)` | `PUT /v1/tools/{name}` | `{name, description, source, scopes, tags}` | `{name, version}` |
| `tools.run(name, args)` | `POST /v1/tools/{name}/run` | `{args}` | `{runId, result}` |
| `fetch(integration, url, init)` | `POST /v1/proxy/fetch` | see below | see below |
| `docs.search(q)` | `GET /v1/docs?q=&limit=` | | `{"hits": DocHit[]}` |
| `docs.get(topic)` | `GET /v1/docs/{topic}` | | `DocEntry` |
| `memory.search(q?, {limit})` | `GET /v1/memories[?q=]` | | `{"memories": MemoryEntry[]}` |
| `memory.get(key)` | `GET /v1/memories/{key}` | | `{"memory": MemoryEntry}` |
| `memory.save(input)` | `PUT /v1/memories/{key}` | `{content, tags?, expectedVersion?, sourceAgent?}` | `{"memory": MemoryEntry}` |
| `memory.delete(key, {expectedVersion})` | `DELETE /v1/memories/{key}[?expectedVersion=N]` | | `204 No Content` |

The SDK's own docs topics (`prism.docs.get("types.ToolInfo")`) define the
shapes, generated from `sdk/src/types.ts`.

### Saved tools

`tools.save` checks the input on the client before it sends anything. `name`
must be a JavaScript identifier, because it becomes
`import { name } from '@prism/tools'`. `description` and `source` must not be
empty. `scopes` and `tags` must be lists of non-empty strings. The host stores
the tool in Rocky's `saved_tools` table, bumps its `version` and publishes it
at once. `tools.run` is the single execution, authorization and audit
boundary. A run without the scopes the tool declares answers `403 forbidden`.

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
  method (`fetch`, `tools.run`, …) and one for each wire type
  (`types.ToolInfo`, …). `sdk/scripts/gen-docs.ts` generates method and type
  entries from the JSDoc and TypeScript signatures in `sdk/src/client.ts` and
  `sdk/src/types.ts`. A test fails when the generated file is stale, and
  another fails when a public method has no topic.
- **Host topics** come from `GET /v1/docs`, for example integrations or saved
  tools. `docs.search` merges them after the SDK hits by default. Pass
  `{ scope: "sdk" }` to stay offline. `docs.get` asks the host only for topics
  the SDK does not have.

### Memory

Memory is shared across agents and does not belong to any thread or harness
session (platform primitive 9). Entries are keyed by `key` and carry `version`
and `verifiedAt`. Writes are verify-first: omit `expectedVersion` when creating
a new memory, or pass the `version` you read and verified when updating or
deleting (`409 conflict` on mismatch).

## Development

```sh
cd sdk
bun install
bun run check      # generated docs current, tsc, bun test
bun run gen:docs   # after changing src/client.ts or src/types.ts
```

CI runs `bun run check` (`.github/workflows/sdk.yaml`).
