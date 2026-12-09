# 0002: Unified Inbox and Garden

- **Status:** accepted
- **Date:** 2026-12-03
- **Amended:** 2026-12-09: `prism publish` and the micro apps were removed
  (T3's share replaces them). Garden has no Apps list and a Space no app URL;
  the micro-app rules below describe the retired design. An automation's
  status card (`MicroAppCard`) stays.

## Context

Prism's client surfaces previously split user-facing workflows across separate **Alerts**, **Subscriptions**, and **Automations / Micro-Apps** views. In practice, these map to two distinct mental models:

1. **Actionable items needing attention right now** (system health checks, T3 approvals and questions, and the notifications automations send).
2. **Ongoing workspaces and background rules** (Spaces running on hosts with their micro-apps and T3 threads, alongside the rules that run in the background).

Keeping Alerts, Subscriptions, and Automations as separate concepts fragments navigation and hides the relationship between Spaces, their micro-apps, and attached T3 threads.

## Decision

**Automations are rules: a trigger and an action.** A subscription is an automation whose action is "notify"; a background automation's action runs a script (and may serve a micro-app). Clients render both as one list.

Unify the client information architecture into two primary surfaces:

- **Inbox** (replaces **Alerts**): the one feed of things needing the owner — system health checks, T3 approvals/questions, agents, and the notifications automations send (subscriptions' and machines'). A notification without a link opens the Inbox, never Garden.
- **Garden** (replaces **Subscriptions & Automations**):
  - **Spaces**: each Space's `running` / `suspended` / `creating` status, host, its own micro-app URL, and its attached **T3 threads**, each opening in T3 Code (`t3-thread://v2/<env>/<thread>`: T3's app on Android and macOS, else its web app).
  - **Automations**: subscriptions and automations as one list of trigger → action rules ("every 15 minutes → Notify", "Every 5 min → Run script"), with status, enable/disable, and links.
  - **Apps**: micro-apps no Space owns, listed apart — they are not rules.

What Garden shows is joined from explicit, replicated data only — never guessed:

- **Thread → Space** is the `space_threads` table (rocky-prism/src/space_threads.rs, schema version 13), written wherever a thread is started in or attached to a Space (`PrismClient::attach_thread_to_space`, or a worker's `POST /v1/spaces/{id}/threads`). Threads started directly in T3 attach the same way; their title and status come from T3's `running_threads`, the hosts' reported `threads` and the leader's `thread_finishes`, not only Prism's `agents`.
- **Micro-app → Space** is the registration's `space_id` plus the registering machine being the Space's host. Names never match.
- **URLs** use the domain the leader publishes as `publish.links` (the worker's configured `publish.domain`), as the worker routes them: `https://<app>.<domain>/`.

## Consequences

- Android and macOS clients present **Inbox** and **Garden** tabs while keeping internal module names stable for minimal churn.
- `rocky-prism-ffi` and `shared/` expose `list_spaces()` / `SpaceOverview` (Spaces with their own micro-app and attached threads, each with host and T3 environment) and `Rule` / `Rules` (one rule list, standalone apps).
- The clients refresh Garden when `spaces`, `space_threads`, `automations`, `micro_apps` or `micro_app_spaces` change in the replica.
- Anything that delegates a thread into a Space (e.g. a lobby) must attach it with `attach_thread_to_space`; a thread that isn't attached does not show under any Space.
- Future inbox items and garden resources (e.g. Space lifecycle actions) land in a single coherent surface on every client.
