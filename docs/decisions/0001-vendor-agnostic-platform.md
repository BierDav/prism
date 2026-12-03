# 0001: Vendor-agnostic platform core

- **Status:** accepted
- **Date:** 2026-12-03

## Context

As Prism grows its SDK, credential proxy, saved tools, and automation layer, it will interact with many external services (GitHub, Google, Home Assistant, mail providers, etc.). Hardcoding service-specific types, handlers, or branches into Prism's core platform bloats the core and couples platform releases to third-party APIs.

## Decision

Prism's core platform code and schemas stay **vendor-agnostic**:

- Do not add service-named types, handlers, or branches (e.g. `github-*`, `google-*`, `homeassistant-*`) in core platform code.
- Express provider differences as generic configuration/presets on top of the credential proxy (e.g. OAuth/API-key config + host allowlist) and reusable saved tools / SDK helpers.

## Consequences

- Adding a new external integration requires configuration and/or a saved tool, not a core platform code change.
- Core authorization, credential-proxy host allowlists, and ClickHouse run records apply uniformly to every integration.
