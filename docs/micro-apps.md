# Micro-app exposure

A project declares its exposure in `prism-app.toml` or `prism-app.json` in
its root. A Space, PR preview, dashboard, or automation can use the same
declaration.

```toml
name = "build-status"
kind = "http"
port = 47000
command = "bun run dev"
auth = "owner"
space_id = "build-status-space"
ephemeral = true

[card]
title = "Build status"
subtitle = "Latest build for this branch"
icon = "activity"
```

| Field | Meaning |
| --- | --- |
| `name` | Unique across the registry. Use up to 40 lowercase letters, digits, or single inner hyphens. |
| `kind` | `http` uses the HTTPS edge. `port` and `desktop` describe endpoints reached directly over NetBird. |
| `port` | The port listening on the hosting machine's NetBird address, within `publish.port_min` and `publish.port_max`. |
| `command` | Optional start command for the project runner. Registration stores it as metadata. |
| `auth` | `owner` by default. Edge HTTP uses QuickMe sign-in, which requires `publish.auth_url`. HTTP apps can opt into `public`. Direct endpoints rely on NetBird access rules and their own protocol authentication. |
| `card` | Client display metadata. Supply a `title`. The `subtitle` and `icon` are optional. |
| `space_id` | Optional Space identifier on the registering machine. Apps sharing it follow the same suspension state. |
| `ephemeral` | Marks an app as temporary. The caller deletes its registration when the preview, dashboard, or automation ends. Defaults to `false`. |

JSON uses the same keys, with `card` as a nested object. The project loader
accepts one of the two files.

## Register and route a project

The project runner loads the declaration, starts the service in the project
environment, and makes the configured port reachable over NetBird. It posts
the declaration to the local Prism host or worker with its Prism machine
bearer token. The host resolves the backend address from `publish.machines`.
The registry syncs in Rocky and Traefik polls the existing `GET /traefik`
provider for routes. An HTTP app opens at
`https://<name>.<publish.domain>/`, normally `quickme.at`.

| Request | Result |
| --- | --- |
| `POST /v1/micro-apps` | Send the file as `application/toml` or `application/json`. Returns 201 on creation or 200 when the same machine updates its registration. |
| `GET /v1/micro-apps` | Returns the caller's registrations under `micro_apps`, with config, state, active NetBird address, and HTTP URL when applicable. |
| `DELETE /v1/micro-apps/{name}` | The registering machine removes the exposure. The edge applies the change on its next successful poll. |

Legacy publications use the same hostname namespace during rollout. If two
machines register a micro-app and a legacy publication under the same name
before their replicas sync, the edge withholds the hostname until one
registration is removed.

## Suspend and wake a Space

The host of the Space reports transitions with
`PUT /v1/micro-apps/spaces/{id}` and `{"state":"suspended"}` or
`{"state":"active"}`. An unreported Space starts active. Once the edge picks
up a suspension, opening an attached HTTP app shows a holding page and
queues a wake in Rocky for that Space's machine. Owner-only apps retain
QuickMe sign-in while suspended. The edge sends holding requests to the
configured NetBird hosts' Prism HTTP listeners on port 7412.

A Space runner reads `GET /v1/micro-app-wakes` with its machine token. The
response contains a `space_ids` list scoped to its machine. Repeated visits
share the pending request for that Space. After the runner starts the Space
and its apps, reporting it active clears the wake. The holding page reloads
until Traefik picks up the active route.

## Moving a Space

A Space's micro-apps follow it to another host. The Rocky write that
commits a move ([Spaces](spaces.md#moving-a-space-workersrcspace_movers))
also makes the target the registering machine of every micro-app the source
registered with that `space_id`, so the edge routes to the target's NetBird
address from its next poll, wakes are queued for the target, and only the
target may update or remove the registration. The target's project runner
starts the app there.

## PR previews

`pr_preview_config(repo, pr_number, branch)` returns a checkout description
for an agentless Space and an attached ephemeral HTTP app. Use a canonical
repository identifier to keep the preview name stable across branch changes
and distinct across repositories. The helper uses owner sign-in and port
47000. The preview runner can use the project's command and select an
available port before registering.

Rocky schema version 11 adds the registry and wake state. Follow the
[schema rollout procedure](worker.md#schema-changes) before deploying hosts
or workers that serve it.
