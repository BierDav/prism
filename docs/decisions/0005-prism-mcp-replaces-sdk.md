# ADR 0005: Prism MCP replaces `@prism/sdk`

- **Status:** accepted
- **Date:** 2026-12-13

## Context

After [ADR 0004](0004-integrations-through-mcp-gateway.md) moved the owner's
accounts (Google Workspace, mail, Matrix, Moodle, Google Home) behind the
CLIProxy MCP gateway (`https://ai.example.org/mcp`), `@prism/sdk` (`sdk/`)
carried significant duplication and operational weight:

- A separate TypeScript/Bun package (`sdk/`) built by CI (`.github/workflows/sdk.yaml`) and deployed by fleet (`traits/prism-host/services/sdk.nix`), requiring Bun in `worker/Dockerfile`, `flake.nix`, and dev hosts.
- An outbound Matrix message approval flow (`prism.messages.send`, `/v1/outbound-messages/*`, `OutboundMessages.kt`) that duplicated CLIProxy's `matrix__*` MCP tools.
- A background Bun/TS automation layer (`worker/src/automations.rs`, `rocky-prism/src/automations.rs`, `docs/automations.md`) that had zero deployed automations in production.
- A custom `agent-status` / `memory` / `notify` / `subscriptions` scripting convention that every agent harness had to be taught via prompt prose instead of standard MCP tool discovery.

Meanwhile, every agent harness on dev hosts (T3 Code, Claude, Codex, Antigravity)
and the Android phone assistant (`McpGateway.kt`) already speak MCP natively.

## Decision

1. **Remove `@prism/sdk`, outbound message approval plumbing, and background Bun automations.**
   - Delete `sdk/`, `.github/workflows/sdk.yaml`, `docs/prism-sdk.md`, `docs/automations.md`, `worker/src/automations.rs`, `rocky-prism/src/automations.rs`, and `android/.../OutboundMessages.kt` + `Outbound.kt`.
   - Remove Bun packaging from `worker/Dockerfile`, `.github/workflows/worker.yaml`, and `flake.nix`.
   - Remove `/v1/outbound-messages/*` and `/v1/automations*` HTTP/FFI endpoints and client automation UI. Keep the retired `automations` and `outbound_messages` tables defined in `rocky-prism` (`SCHEMA_VERSION = 14`) so existing live replicas open cleanly until a future schema bump.
   - Outbound Matrix messaging uses CLIProxy's `matrix__*` MCP tools directly rather than a separate Prism approval queue.

2. **Expose Prism's own capabilities via a Prism MCP server at `/mcp`.**
   - Served by both `prism-worker` pods (`https://prism.example.org/mcp`) and `prism host` (`http://127.0.0.1:7412/mcp`) through `api_routes` (`worker/src/mcp.rs`, `SurfacePermission::Mcp`).
   - Supports both **MCP Streamable HTTP** (`initialize`, `notifications/initialized`, `ping`, `tools/list`, `tools/call`, `DELETE /mcp`, `GET /mcp` → `405`) for dev-host harnesses and **stateless MCP `2026-07-28`** (direct `tools/list` / `tools/call` without `initialize`) for the Android phone assistant.
   - Exposes 12 tools covering Prism's unique capabilities (`docs/prism-mcp.md`):
     - Subscriptions: `subscriptions_list`, `subscriptions_test`, `subscriptions_save`, `subscriptions_delete`
     - Notifications: `notify` (`silent`, `normal`, `urgent`, `ring`)
     - Thread status: `status_set` (dev hosts only), `status_get`, `status_clear` (dev hosts only)
     - Shared memory: `memory_search`, `memory_get`, `memory_save`, `memory_delete`
   - Authenticated with either a configured dev-host machine bearer token (full 12 tools) or a configured device `upload_token` (`device:<name>.<sig>`, 10 tools — `status_set` and `status_clear` are omitted and refused because thread ownership belongs to dev hosts).

3. **Connect Prism MCP as a second MCP endpoint in the Android assistant.**
   - `GatewayTools.kt` queries both CLIProxy (`assistant_url/mcp` with `assistant_api_key`) and, when `upload_token` is configured, Prism MCP (`prism_url/mcp` with `upload_token`), prefixing Prism tools as `prism__<tool>` behind `integration_tools` / `integration_call`.
   - Native on-phone `SubscriptionTools.kt` remain intact for offline/local-replica UX.

## Consequences

- Agents need only two MCP servers: **CLIProxy** for external accounts/integrations and **Prism** for personal infrastructure (scheduled watchers, phone notifications/ringing, thread status surfaces, and cross-machine shared memory).
- No TypeScript/Bun build, runtime, or host deployment pipeline is needed in Prism.
- The existing HTTP REST endpoints (`/v1/notify`, `/v1/memories*`, `/v1/agent-status*`, `/v1/subscriptions*`) remain intact for the `prism` CLI and Rocky FFI clients.
- Supersedes `@prism/sdk` alignment in [ADR 0003](0003-koog-prism-sdk.md) (the phone's `prism_run` batch tool keeps its dotted aliases for local Koog turns) and removes the `prism.messages.send` flow noted in [ADR 0004](0004-integrations-through-mcp-gateway.md).
