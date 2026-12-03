# Automation Layer

The Automation Layer provides **flexible, temporary Kubernetes** for Prism: background TypeScript scripts running on `prism host` (Bun) with `@prism/sdk` access and optional micro-app cards. Anything that needs long-term stability and reliability graduates to real Kubernetes.

## Storage (Rocky)

Automations are stored in the `automations` table in Rocky (introduced in schema version 9, `rocky-prism/src/automations.rs`) so they replicate P2P across dev hosts and Prism clients:

| Column | Type | Description |
| --- | --- | --- |
| `automation_id` | `TEXT` | Stable identifier (`[a-zA-Z0-9._-]`, max 128 bytes; exposed as `id` in JSON) |
| `name` | `TEXT` | Display name |
| `description` | `TEXT` | Short summary of what the automation does |
| `source` | `TEXT` | TypeScript script executed by Bun |
| `trigger_kind` | `TEXT` | `daemon` \| `interval` \| `webhook` |
| `interval_secs` | `INTEGER` | Interval in seconds (required `> 0` for `interval`) |
| `micro_app_json` | `TEXT` | Optional serialized `MicroAppCard` (`{ title, subtitle, url, status }`) |
| `enabled` | `INTEGER` | `1` if enabled, `0` if disabled |
| `host` | `TEXT` | Assigned host name |
| `status` | `TEXT` | `stopped` \| `running` \| `error` |
| `last_error` | `TEXT` | Last start/runtime error message |
| `updated_at` | `INTEGER` | Unix timestamp (seconds) |

## Runtime (`AutomationManager`)

`worker/src/automations.rs` implements `AutomationManager` for `prism host`:

- Materializes each automation's TypeScript source under `<data_dir>/automations/<id>.ts`.
- Spawns `bun run <script>` with:
  - `PRISM_URL`: local `prism host` HTTP URL
  - `PRISM_AUTOMATION_ID`: the automation's `id`
  - `PRISM_TOKEN`: scoped token derived from the host's event key (`automation:<id>`) for `@prism/sdk`
- Tracks live child processes in memory and merges live running state into each automation's status and micro-app card.

## HTTP API

All routes require a dev-host machine bearer token (`publish.machines`):

- `GET /v1/automations` — list all automations with parsed `microApp` cards and live `running` state
- `GET /v1/automations/{id}` — get a single automation
- `PUT /v1/automations` — create or update an automation (`id` in JSON body)
- `PUT /v1/automations/{id}` — create or update an automation (`id` in URL path)
- `DELETE /v1/automations/{id}` — stop (if running) and delete an automation
- `POST /v1/automations/{id}/start` — start the automation and persist `running` (or `error`) status
- `POST /v1/automations/{id}/stop` — stop the automation and persist `stopped` status
