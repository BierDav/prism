# ADR 0003: Koog agents use a batched Prism SDK surface

- **Status:** accepted
- **Date:** 2026-12-04
- **Superseded in part by:** [ADR 0004](0004-integrations-through-mcp-gateway.md) (`mail.*` and `moodle.*` replaced by `integrations.tools` / `integrations.call`) and [ADR 0005](0005-prism-mcp-replaces-sdk.md) (`@prism/sdk` retired in favor of Prism MCP; `prism_run` keeps its dotted aliases for local Koog turns).

## Context

T3 agents write short TypeScript scripts against `@prism/sdk` (`fetch`, `docs`, `memory`, `mail`, `status`, `messages`) instead of loading a large tool catalog. By contrast, the phone's Koog assistant (`android/src/at/quickme/prism/assistant/AssistantSession.kt`) previously exposed up to 13 individual tools in foreground quick-answer mode and 56 tools in background mode. Each step required a separate LLM round-trip, inflating latency and prompt size.

Three options were weighed for giving Koog the same scripting-first, low-tool-call surface:

1. **Worker QuickJS runtime over HTTP** (`worker/src/subscriptions/runtime.rs`): reuses `rquickjs` without new Android dependencies, but fails offline, adds a network hop on every tool call (hurting the 2.5 s quick-question latency target), and cannot directly reach phone-only state (contacts, calendar, Matrix E2EE keys, call history, screen capture).
2. **On-device JS engine (QuickJS/V8 JNI in Android)**: works offline and executes real JS, but adds a native JNI/NDK binary to the APK (against P2, "Few components, monolithic") and duplicates the SDK surface in JS bindings for a harness that P4 plans to replace with a warm native harness.
3. **Thin Kotlin `prism_run` batch tool with `@prism/sdk`-aligned namespaces**: exposes a single `prism_run` tool accepting a JSON array of SDK-shaped calls (`mail.accounts`, `mail.search`, `mail.get`, `mail.send`, `matrix.*`, `web.*`, `t3.*`, `subscriptions.*`, `wait.*`, `contacts.*`, `calendar.*`, `calls.*`, `weather.*`, `home.*`, `moodle.*`, `phone.*`). Multiple operations run sequentially in one tool call, directly against the phone's local implementations and Rocky replica.

## Decision

Adopt **Option 3**: Koog agents call a single `prism_run` tool with `@prism/sdk`-aligned namespace/method names and batched steps.

- **Foreground quick-answer mode** collapses from **13 tools → 3 tools** (`prism_run`, `take_screenshot` when screen capture is available, and `escalate_to_t3`).
- **Background/full mode** collapses from **56 tools → 13 tools** (`prism_run`, `uiTools` (`show_ui`, `update_ui`, `remove_ui`) for interactive A2UI surfaces, and the `browser_*` tools that require per-step page-state round-trips).
- **L1/L2/L3 routing** (`AssistantSession.runTurn` / `core/AssistantRouting.kt`) remains unchanged.

## Consequences

- One model turn can search mail, check contacts or memory, and send a message in a single tool call.
- Works offline for all on-device capabilities with zero extra network round-trips and zero new Android native dependencies.
- Keeps the surface aligned with `@prism/sdk` (`mail.search`, `mail.get`, `mail.send`, `matrix.*`, etc.) so prompts and mental models match T3 agents.
- When Koog is eventually retired under P4, `PrismScriptTool.kt` is a small self-contained Kotlin file with no native build baggage to remove.
