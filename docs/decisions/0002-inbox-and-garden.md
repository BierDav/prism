# 0002: Unified Inbox and Garden

- **Status:** accepted
- **Date:** 2026-12-03

## Context

Prism's client surfaces previously split user-facing workflows across separate **Alerts**, **Subscriptions**, and **Automations / Micro-Apps** views. In practice, these map to two distinct mental models:

1. **Actionable items needing attention right now** (system health checks, T3 approvals and questions, and automation notifications).
2. **Ongoing workspaces and background rules** (Spaces running on hosts with their micro-apps and T3 threads, alongside scheduled/daemon automations and subscriptions).

Keeping Alerts, Subscriptions, and Automations as separate concepts fragments navigation and hides the relationship between Spaces, their micro-apps, and attached T3 threads.

## Decision

Unify the client information architecture into two primary surfaces:

- **Inbox** (replaces **Alerts**): a unified feed of actionable items — system health checks, T3 approvals/questions, and automation notifications.
- **Garden** (replaces **Subscriptions & Automations**): a unified workspace and automation tab with two sections:
  - **Spaces**: shows each Space's `running` / `suspended` / `creating` status, host, micro-app URL (`https://<name>.quickme.at`), and attached **T3 threads**.
  - **Automations**: unifies Subscriptions and Automations into Trigger → Action rules with status badges, enable/disable toggles, and clickable URLs.

## Consequences

- Android and macOS clients present **Inbox** and **Garden** tabs while keeping internal module names stable for minimal churn.
- `rocky-prism-ffi` and `shared/` expose `list_spaces()` / `SpaceOverview` (joining Space rows, registered micro-app URLs, and attached T3 threads from the local Rocky replica).
- Future inbox items (e.g. automation notifications) and garden resources (e.g. Space lifecycle actions) land in a single coherent surface on every client.
