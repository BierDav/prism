# 0001: Vendor-agnostic platform core

- **Status:** accepted
- **Date:** 2026-12-03

## Context

As Prism grows its SDK, credential proxy, and automation layer, it will interact with many external services (GitHub, Google, Home Assistant, mail providers, etc.). Hardcoding service-specific types, handlers, or branches into Prism's core platform bloats the core and couples platform releases to third-party APIs.

## Decision

Prism's core platform code and schemas stay **vendor-agnostic**:

- Do not add service-named types, handlers, or branches (e.g. `github-*`, `google-*`, `homeassistant-*`) in core platform code.
- Express provider differences through generic credential proxy configuration (such as OAuth or API key settings and a host allowlist) and reusable SDK helpers.

## Consequences

- New external integrations use configuration and SDK helpers.
- Core authorization, credential-proxy host allowlists, and ClickHouse run records apply uniformly to every integration.
