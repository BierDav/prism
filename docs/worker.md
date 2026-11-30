# Prism worker: Prism on Rocky

The **prism worker** (`worker/`, Rust) is Prism's server. It replaced the
Go server and its Postgres database in phase 7. Every Prism device (the workers, the phone and the Macs)
holds a full replica of one Rocky database and syncs it peer to peer with
`rocky-tcp` over NetBird. There is no central database. The workers alone
make placement decisions and talk to the outside world.

Postgres's data was dropped at the cutover: there was no migration. The
workers started empty, and the owner sets profiles up again on the phone.

## Decisions

| Question | Decision |
| --- | --- |
| Who decides placement | The workers. Phones and Macs only edit settings and answer. |
| Scaling | Workers scale horizontally: any number, each a full replica. |
| Permissions | None inside the database. Every enrolled device can read and write everything. |
| Outside HTTP | `prism.quickme.at`, served by every worker behind one Service. Alertmanager and T3 keep using it. |
| Notifications | ntfy stays as the wake-up path to the phone (see below). |
| Enrollment | Automatic. Fleet mints every device's Rocky provisioning; no QR codes or pairing codes. |
| Data from Postgres | Dropped. |
| Frontends | Android stays Compose, and the Mac app stays SwiftUI. Both use the KMP `shared/` module for logic only, with no Compose Multiplatform. The Mac app moves into this KMP project. |
| Transport | `rocky-tcp` over WebSockets through `prism.quickme.at`; plain TCP between workers in the cluster. Rocky encrypts and authenticates above both. |

## Pieces

```
cli/               Rust: the `prism` command (packages.<system>.prism; also /prism in the worker image)
worker/            Rust: the prism worker (HTTP + Rocky peer + placement engine)
rocky-prism/       Rust: the schema and the client API, shared by the worker and the apps
rocky-prism-ffi/   Rust: rocky-prism's UniFFI surface for the apps (cdylib for JNA, staticlib for the Mac)
uniffi-bindgen/    Rust: gobley's bindgen, generating the Kotlin Multiplatform bindings
                   (Android and the JVM through JNA, macOS through Kotlin/Native's cinterop)
shared/            KMP logic: view models and state on top of rocky-prism, no UI
android/           Compose UI
macos/             SwiftUI UI, consuming shared/ as an XCFramework
```

`rocky-prism` owns the Rocky `Schema` and typed reads and writes, so the
worker and the apps can't disagree on tables. The apps reach it through
`shared/`'s `PrismReplica` (`shared/README.md`, "The Rocky replica"): gobley's
bindgen without its Gradle plugins, because this project builds without
Gradle. The apps never speak HTTP to
Prism for their data; they read and write their local replica.

## Data model

All tables are replayed Rocky tables. Ids are Rocky ids unless noted.

- `profiles(slug, label, position)`: `slug` matches `^[a-z0-9][a-z0-9-]*$`
  and is what T3 sees as `Profiles/<slug>`.
- `profile_entries(profile, position, instance_id, model, reasoning, enabled, session_share_of_weekly)`
- `actions(action, profile)`: `alert-fix`, `text-generation`, and one row per
  role from `docs/placement.md`.
- `policy(key, value)`: the placement policy knobs.
- `hosts(name, seen_at, models_json)`: what each T3 host last reported.
- `threads(host, thread_id, profile, model, state, updated_at)`: running
  placed threads, which the load per account is counted from.
- `instructions(host, thread_id, kind, selection_json, reason, created_at, done_at)`:
  moves and interrupts the workers decided and T3 has yet to apply.
- `alerts(key, fingerprint, episode, payload, name, check_name, severity, machine, summary, state, received_at, resolved_at, missing_since)`:
  one row per episode. `key` is derived from the label fingerprint (the Go
  server's) and Alertmanager's `startsAt`; `state` is `open`, `resolved` or
  `gone` (`dismissed` on older episodes). Only the alert's condition ends it. Any worker may insert the same episode, so reads keep
  the row with the smallest Rocky id per key, and updates name the key.
- `alert_numbers(key, number, at)`: the owner's `#42`. Only the leader numbers
  episodes; if two leaders in a handover give one number twice, the earlier
  row keeps it and the leader numbers the other key again.
- `alert_actions(request_id, alert, kind, instruction, requested_by, requested_at, claimed_by, claimed_at, done_at, thread_id, link, error)`:
  fix (the only kind; an older app's dismiss or resolve ends with an error
  saying why). A device writes the request (the same
  `request_id` again is the same request), and the leader claims, runs and
  finishes it. A fix records the launched thread; a failure records the text
  the owner sees.
- `pushes(key, at)`: the ntfy wake-ups the leader posted, kept 8 days.
- `t3_sessions(machine, url, token, label, updated_at)`: paired T3 MCP sessions
  (from `prism pair`, `POST /v1/t3/pair`, or registered by the machine itself,
  `prism register-t3-mcp`, `PUT /v1/t3/mcp-session`).
- `t3_client_sessions(machine, url, token, environment_id, updated_at)`: T3
  client API sessions registered by T3 hosts via `PUT /v1/t3/client-session`
  for scanning and answering command approvals.
- `approvals(id, machine, environment_id, thread_id, request_id, payload_json, created_at, updated_at)`:
  pending T3 command approvals collected by the leader from `t3_client_sessions`.
- `approval_answers(request_id, approval_id, message, signature, requested_by, requested_at, claimed_by, claimed_at, done_at, error)`:
  owner answers to an approval. `message` is the base64 of the approval as
  the app shows it with the chosen `decision`; an accept needs `signature`,
  the SSHSIG (namespace `approval@prism.quickme.at`, `ecdsa-sha2-nistp256`
  from the apps, or `ssh-ed25519`) of that message, made by the key
  configured for `requested_by` in `devices` and embedding exactly that key.
  The leader checks that the approval is still open and unchanged, rereads
  the thread and dispatches `runtime-request.respond` over T3's WebSocket RPC
  only while T3 still asks exactly that; otherwise the approval closes.
- `questions(id, machine, environment_id, thread_id, request_id, payload_json, created_at, updated_at)`:
  pending T3 agent questions collected by the leader across all reachable T3s.
- `question_answers(request_id, question_id, answers_json, requested_by, requested_at, claimed_by, claimed_at, done_at, error)`:
  owner answers to a pending question. The leader calls `t3_pending_request`
  (`respond`) and posts a `question.closed` push.
- `agents(id, alert_id, machine, host, project_id, project_name, thread_id, environment_id, title, prompt, link, state, created_at, updated_at)`:
  Prism-started agents (both alert fixes and ad-hoc assistant runs).
- `agent_requests(request_id, prompt, machine, project_id, profile, requested_by, requested_at, claimed_by, claimed_at, done_at, agent_id, thread_id, link, error)`:
  device requests to start a new agent. When `machine` or `project_id` is empty
  and `text_generation` is configured, the leader picks them automatically
  (magic picks).
- `agent_messages(request_id, agent_id, kind, text, requested_by, requested_at, claimed_by, claimed_at, done_at, error)`:
  `kind` `message` (the default): a follow-up sent into an existing agent
  thread via `t3_thread_send`; `kind` `stop`: the agent's run is stopped with
  `t3_thread_interrupt` (`stop: true`), as Go's `StopAgent` did. An agent
  that is not `active` is left alone.
- `presence(device, present, reason, last_input_at, changed_at, updated_at)`:
  whether the owner is at each Mac, written by that Mac (`PUT
  /v1/presence`, docs/prism-api.md "Presence").
- `thread_finishes(thread_id, environment_id, host, client, via, title, run_id, state, status, body, finished_at, updated_at)`:
  the T3 threads the leader may tell the phone about ("Finished threads").
- `subscriptions(subscription_id, title, description, script, schedule, timezone, urgency, enabled, created_by, created_at, updated_at, run_requested_at, deleted)`:
  the owner's subscriptions, which devices write (a save replaces the row;
  a delete leaves a tombstone for 30 days, so a late save from another
  replica can't bring it back). `subscription_state(subscription_id,
  state_json, last_run_at, last_status, last_error, last_log, next_run_at,
  schedule_key, handled_run_request, runs, failures, fired, updated_at)`:
  what the leader keeps of their runs. `subscription_events(event_id,
  subscription_id, title, body, url, urgency, at)`: the notifications they
  sent (a week). `subscription_tests(request_id, script, state_json, …,
  result_json, error)`: dry runs devices ask for (a day). See
  "Subscriptions".
- `agent_activity(agent_id, state, steps_json, updated_at)`: latest steps and
  run state of each agent, refreshed by the leader's agent watcher (which also
  posts `agent.finished` when an agent completes).
- `machines(name, metrics_json, updated_at)`: per-host metrics snapshot from
  ClickHouse PromQL (`metrics_url`, `metrics_user`, `PRISM_METRICS_PASSWORD_FILE`).
- `projects(machine, project_id, name, path, updated_at)`: T3 projects
  discovered across reachable machines.
- `settings(key, value)`: `model` (the apps' default launch model, `{"instanceId", "provider", "model"}`,
  which `agent_requests` without a model start with), `reasoning:<instanceId>/<model>`
  (its reasoning level, stored only), `cluster_machine` (the leader's
  `cluster_machine`, which the apps' placement view and model list rank by)
  `android.settings.<device>` (a phone's published settings, which the
  phone reads from its replica as `GET /v1/android/settings`),
  `t3.device.<device>.<machine>.<client|mcp>` (a device's own T3 sessions,
  which the T3 hosts register) and `t3.config` (what the devices run their
  own requests with; both in docs/direct-fix.md), `mail.accounts` and
  `moodle.sites` (what the apps set up), `quickme.session` and
  `quickme.access` (the owner's QuickMe session, "QuickMe session" below).
- `publications(...)`: services the dev hosts publish while `prism publish`
  runs ("Publications").
- `android_releases(package, version_code, version_name, sha256, size, uploaded_at, uploaded_by, stored_on)`:
  the published Android release per package. The APK (up to 200 MiB) stays
  off Rocky so it does not bloat phone and Mac replicas: the worker that
  takes the upload streams it to `<PRISM_WORKER_DATA>/android/<package>/<version_code>.apk`
  and records itself in `stored_on`. Another worker asked for it fetches it
  once from `http://<stored_on>.<PRISM_WORKER_PEER_DOMAIN>:<HTTP port>`,
  checks version, size and SHA-256 against the row and keeps the copy. Each
  volume keeps one version per package. The leader pushes `app.release` once
  per release.

- `assistant_conversations(conversation_id, device, title, created_at, updated_at, revision, entry_count, history_from, history_to, save_id, deleted)`,
  `assistant_entries(conversation_id, position, revision, entry_id, body)` and
  `assistant_history(conversation_id, seq, revision, body)`: the phone
  assistant's conversations (`rocky-prism/src/assistant.rs`), written by the
  devices only. One row per conversation, per transcript entry and per
  message of the model's history, never one that grows with the
  conversation: a body holds at most 16 KiB, and one transaction at most
  24 KiB of bodies, because Rocky refuses an intent frame over 128 KiB and
  encodes a SQL value's bytes as CBOR integers (about two bytes each). A
  save writes its changed rows under the next revision, commits it in the
  conversation's row, then deletes what it replaced; readers take the
  newest row per position up to the committed revision, so they never see
  half a save. A save names the revision it builds on and is refused when
  that is no longer the committed one, unless the committed revision is that
  save's own (`save_id`, the app's ID for it): then its retry gets the same
  answer. `deleted` marks a tombstone that refuses every save.

Request rows are written once per `request_id`, claimed like `alert_actions`
(unclaimed, stale after 5 minutes, or already the worker's) and finished only
by their holder. A device that can't reach the workers claims its own request
as `device:<name>` and runs it in T3 itself (docs/direct-fix.md); no worker
reclaims such a claim. The leader forgets finished requests and closed approvals and
questions after a week.

A device asks for anything with a side effect (start an agent, send a follow-up,
answer a question or approval, fix an alert) by **writing a
request row**. It never calls a worker directly. Requests become `claimed_by` a
worker, then `done_at`.

### App screen data sources (phases 5 & 6)

| App screen / action | Reads | Writes |
| --- | --- | --- |
| Alerts list & detail | `alerts`, `alert_numbers`, `alert_actions`, `agents` | `alert_actions` (`fix`) |
| Approvals | `approvals`, `approval_answers` | `approval_answers` (signed with device SSH key) |
| Questions | `questions`, `question_answers` | `question_answers` |
| Agents / Assistant | `agents`, `agent_activity`, `agent_requests`, `agent_messages`, `machines`, `projects` | `agent_requests`, `agent_messages` |
| Machines & metrics | `machines`, `hosts` | — |
| Placement & profiles | `profiles`, `profile_entries`, `actions`, `policy`, `hosts`, `threads` | `profiles`, `profile_entries`, `actions`, `policy` |
| Settings | `settings` | `settings` |
| Assistant history (phone) | `assistant_conversations`, `assistant_entries`, `assistant_history` | the same |
| Android self-update | `GET /v1/android/release`, `GET /v1/android/release.apk` (HTTP, before sync) | — |

The apps reach all of it through the HTTP API's paths and JSON
(docs/prism-api.md), answered on the device by `rocky-prism-ffi`'s
`Replica.call` (`rocky-prism-ffi/src/api.rs`): reads map the rows to the
API's objects, and an action writes its request row and waits up to 20 s for
the leader's `done_at` to sync back (`RequestOutcome`), answering `202
pending` otherwise. Stopping an agent is an `agent_messages` row of `kind`
`stop`. An approval answer's `request_id` is
`approval:<sha256(device:approval:message:signature)>`, so the same signed
answer is one request.

## Rocky's own status

Every worker logs Rocky's status for its replica once a minute when it
changed, and at least hourly (`worker/src/rocky_status.rs`): Rocky's alerts
(a due seal it skipped and why, an unreachable coordinator, a stalled
finality pass), what blocks reads, the coordination mode, and the size of
the replica's files:

```
prism-worker: rocky status: alerts [...], blockers [...], coordination "not_configured"; replica 912 MiB
```

Rocky reports these only through its status, and a replica that never
sealed went unnoticed until its history passed a gigabyte and transactions
timed out.

## Schema changes

The schema (`rocky-prism/src/schema.rs`) carries a version
(`SCHEMA_VERSION`). Adding a table, or a column with a default, is additive:
raise the version and add it, with no data migration. A Rocky issuer
publishes the new version when it opens its replica with the new schema.
Other replicas follow when they sync. A replica running the older
application can keep serving the tables it knows if the change is
additive. Removing or retyping a column needs a confirmed rollout.

Upgrade a verified issuer first and confirm the new schema has reached the
workers before deploying the new worker image. A worker running a newer
application against an older schema cannot serve requests and is marked
unready. If that happens during a rollout, pin the last compatible worker
image until the issuer publishes and replicates the new schema.

## Workers scaling out

Placement ranking is a pure function of the replicated rows, so any worker
can answer T3's `POST /v1/placement/sync`. It writes the host's report and
answers with the instructions it derives.

Work that must happen once runs only on the leader: numbering alerts,
claiming requests, launching fix threads, posting to ntfy and reconciling
with Alertmanager (deciding moves joins it later). The leader is a
Kubernetes `coordination.k8s.io/v1` `Lease`, the same pattern as the Go
elector but without Postgres: renewed every 3 s, 15 s long, and the leader
stops leading 10 s after its last successful renewal by its own clock, so it
has stopped before anyone else can take it. A worker shutting down releases
the lease at once. Outside a cluster (no service-account token) the worker
always leads, so local runs and tests need no API server.

Only a worker whose replica can do that work campaigns (`worker/src/health.rs`).
Every 5 s it reads `alert_numbers` and `alerts`. When Rocky refuses them as
incomplete (the replica is still importing, or its node's author log forked),
it releases the lease at once, never takes it, and answers 503 on `/ready`,
the readiness probe, so Alertmanager's webhooks reach another worker. It
counts as ready again after three good reads in a row. A busy database
(Preempted, Timeout) changes nothing. Until its first verdict a worker takes
a free lease only once it has been left for another 15 s past its expiry, so
a worker known to be ready gets it first. `/health` stays the liveness probe
and always answers 200.

The worker reaches the API server with its pod's service-account token and
CA from `/var/run/secrets/kubernetes.io/serviceaccount`, and needs `get`, `create` and
`update` on `leases` in its namespace.

The leader claims a request by setting `claimed_by` and `claimed_at`, and
acts only when the claim is its own. A request a former leader claimed but
never finished is claimed again after 5 minutes. Side effects are
idempotent per request id: a fix launch carries
`clientRequestId = prism:sha256(prism:<investigate|instruct>:<device>:sha256(request id))`,
so T3 returns the thread a former leader already launched.

### Fork Kit upstream checks

The leader checks each enrolled fork's default-branch `.fork-kit.toml` every
15 minutes. It resolves the tracked GitHub branch, matching tag, or latest
release and dispatches that fork's `fork-kit.yml` on its default branch when upstream still
needs to be merged or a sync PR needs reconciliation. A failed run or a
still-pending sync can be retried after two hours for the same upstream ref.
The fork's workflow uses Fork Kit to manage the merge and sync PR.

Prism records the run ID returned by GitHub. If a Prism-triggered sync fails,
the fork gets one `ForkKitSyncFailed` alert with the run link. The alert stays
open while a retry is queued or running, and closes when a tracked run succeeds.

The deployment sets `PRISM_FORK_KIT_FORKS` to a comma-separated list of
GitHub `owner/repo` names. To enable polling, create the
`monitoring/prism-fork-kit` Secret with a `token` key, preferably through the
platform's Sealed Secrets. Use a fine-grained GitHub token with **Actions:
Read and write** for the configured forks only. The worker reads the forks
and their upstreams as public repositories. It loads the token from
`PRISM_FORK_KIT_TOKEN_FILE` on each pass (`PRISM_FORK_KIT_TOKEN` works locally).

Install the dispatch workflow in each fork and restrict the `fork-kit`
environment to its exact default branch before adding the GitHub App key.
Roll out the worker and the Secret, confirm it can dispatch a run in a fork
and observe its result, then remove the central workflow's cron. Keep
`workflow_dispatch` for manual syncs and reviewed workflow changes. The T3 Code
fork's CLI and desktop build runs after a successful `Fork check` on
`placement-profiles` and can still be dispatched manually.

### Watched CI workflows

Some workflows hold back no release, such as `android.yaml`, which publishes
the APK before it runs the tests. The leader checks each one that
`PRISM_CI_WATCH` lists (comma-separated `owner/repo/workflow-file`; the
deployment sets `BierDav/prism/android.yaml`) every 5 minutes. It reads that
workflow's latest completed run on `main` that passed or failed; cancelled
and skipped runs don't count. A failed run opens one `CiWorkflowFailed` alert
per workflow, naming the run, its commit and the failed jobs and steps, with
the run link. A later failure updates the description, and a run that passes
ends the alert. The repositories are public; the worker sends the Fork Kit
token when it has one, which only lifts GitHub's anonymous rate limit.

### QuickMe session

The leader keeps the owner's QuickMe session (`worker/src/quickme.rs`,
docs/quickme.md): only it refreshes, because every refresh rotates the
refresh token. Every minute, when `quickme.session` exists, it refreshes
(`POST /oidc/token`, `grant_type=refresh_token`, `client_id=quickmeprism`,
no secret) if `quickme.access` has less than 20 minutes left, is missing or
empty, or the session's refresh token isn't the one this leader last saw (a
new sign-in, or a new leader). It writes the rotated refresh token back into
`quickme.session` first, unless the owner signed out or in again meanwhile,
then the new access token into `quickme.access`, with the profile and the
linked accounts from `/oidc/me` (the `identities` claim; Microsoft's address
may only be in `rawData`). When the linked accounts change (or the leader
reads them for a sign-in's first token), it adds a mail account for each
linked Gmail and Microsoft address `mail.accounts` doesn't have, ignoring
case: `auth: "quickme"`, the hosts docs/quickme.md lists, a new UUID. It
never removes one. When QuickMe answers `invalid_grant`, `quickme.access`
gets the `error` and loses its token, and the leader asks no more until the
app signs in again. Other failures are logged and tried again a minute
later; tokens never are. `PRISM_QUICKME_URL` replaces
`https://auth.quickme.at` (tests); the pods reach it through a `hostAliases`
entry (`deploy/worker.yaml`).

### Subscriptions

The leader runs the owner's subscriptions (`worker/src/subscriptions/`,
docs/prism-api.md "Subscriptions"). Every 15 seconds it computes the next
run of each new or changed one from its cron schedule and time zone, and
runs those that are due or that a device asked to run now (four at a time).
A script runs in QuickJS on a blocking thread, with a 30-second deadline
(the interrupt handler stops it), 64 MB of memory and 1 MB of stack, and only
what the host gives it: `fetch` resolves each host itself and refuses
anything but public addresses (no cluster, pod, NetBird or LAN addresses,
also not through a redirect), and `mail.search` reads the accounts in the
`mail.accounts` setting read-only (IMAP `EXAMINE` and `BODY.PEEK`, or JMAP;
an account with `auth: "quickme"` signs in with `AUTHENTICATE XOAUTH2` and
the token QuickMe's Account API gives for its `quickmeTarget`, asked for
right before it connects).
A successful run keeps the script's `state`; the notifications it sent
become `subscription_events` rows, which the leader posts as
`subscription.fired` (a push outbox over the last hour, keyed by event, so
a failed post goes again on the next tick). A failed run keeps the state
from before it and sends nothing. Three failures in a row open a warning
alert, `SubscriptionFailing` (category "Subscriptions", labelled with the
subscription's id), which the worker owns as it does `CiWorkflowFailed`:
each further failure updates its description with the latest error, and the
next successful run ends it, as does pausing or deleting the subscription. Every second it also claims and runs the dry runs
in `subscription_tests`, which keep and send nothing.

The script engine is the worker's default `scripts` feature. The apps'
library (rocky-prism-ffi) builds the worker without it: a device never runs
a subscription, even while it can't reach the workers.

On its own, when an alert fires, the Go server did nothing but notify, and
so does the worker: the leader numbers the episode and posts its
`alert.firing` push; when it ends, `alert.ended`. Fixes start only on a
request.

## HTTP on prism.quickme.at

The worker keeps the paths that outside callers use:

- `POST /alerts/cluster`: Alertmanager, handled as the Go server did (400 for
  an invalid payload, which Alertmanager does not retry; 503 for a storage
  failure, which it does; 413 without a body or over 2 MiB). The Go server
  served it unauthenticated on a cluster-internal port. The worker serves it
  on its one HTTP port, which `prism.quickme.at` routes in full, so the
  cluster sets `PRISM_ALERTS_TOKEN(_FILE)` (the `prism-alerts` Sealed
  Secret), which the webhook carries as a bearer token (Alertmanager's
  `http_config.authorization.credentials_file`).
- `POST /v1/placement/sync`: T3 hosts (machine token)
- `POST /v1/events`, `GET /v1/ping`: `prism run` host check events and its
  token check (machine token; 202 and plain-text errors, as in Go)
- `POST /v1/notify`: `prism notify` and `prism ring` (machine token;
  `{id, title, body, url, urgency}`, 202 with the event's id, plain-text
  errors, 429 past 30 an hour per machine): a `subscription_events` row with
  the machine as `source`, which the leader posts within a second
- `PUT /v1/t3/client-session`: T3 hosts registering their client API session
  for approvals (machine token)
- `GET /v1/t3/device-sessions`, `PUT /v1/t3/device-session`: T3 hosts
  pairing every device with their T3 (`prism register-t3-devices`, machine
  token; docs/direct-fix.md)
- `GET /v1/t3/mcp-session`, `PUT /v1/t3/mcp-session`: a T3 host registering
  the workers' own MCP session with its T3 (`prism register-t3-mcp`, machine
  token), the `t3_sessions` row `prism pair` stores by hand. `GET` answers
  `{machine, wanted, reason}` or `{machine, wanted, access, paired,
  expiresAt}`: only a machine in the config with a T3 of its own wants one,
  not the cluster machine, one with a `t3_token`, or one with `via`. `PUT`
  takes `{origin, token, access, expiresAt}`; the origin must be the
  machine's NetBird name, and the worker checks the token with an MCP call
  where it reaches the machine (`t3_url`, else the origin) before it stores
  it. A renewal keeps the session's access.
- `GET /v1/android/release`, `GET /v1/android/release.apk`: APK updates. The Go
  server wanted a device token; Rocky provisioning has none, so these are
  public. The phone installs only an APK of its own package signed with its
  own certificate (Updater.kt, and Android itself), so a public download
  discloses the app but cannot change what runs.
- `PUT /v1/android/release`: publish a new APK (machine token in
  `android_publishers`; Content-Length of at most 200 MiB, `sha256` required,
  a zip, a higher `versionCode`)
- `PUT /v1/android/settings`: a publisher (`android/publish.py`) sets a
  phone's settings (machine token in `android_publishers`), as Go did. The
  phone reads its own from its replica (`GET /v1/android/settings`,
  rocky-prism-ffi); the workers no longer serve it over HTTP. They live in
  the `settings` table under `android.settings.<device>`, and the leader
  pushes app.settings once per change.
- `POST /v1/telemetry/write`: the phone's metrics (Prometheus remote write,
  at most 2 MiB), forwarded unchanged to `telemetry_url` in the config with
  basic auth `telemetry_user` (default `prism_phone`) and
  `PRISM_TELEMETRY_PASSWORD(_FILE)`. The phone sends the same credential,
  which the worker compares with its copy; no database read, so a push
  never waits on Rocky's storage. It answers with the upstream's status
  (`502` when the upstream refuses the worker's credential or is
  unreachable, `504` after 10 s, `503` until configured).
- `POST /v1/publications`, `PUT|DELETE /v1/publications/{id}`: `prism
  publish` creates, renews and ends a publication (machine token, "Publications")
- `GET /health`, `GET /v1/health` (`503` only while the replica is
  incomplete; it reads nothing, so a busy database never delays it)

The owner's admin routes, what `prism pair`, `machines` and `account-limit`
call. The Go server ran these commands in its pod against PostgreSQL; the
worker serves them to the admin token, `admin:<hex HMAC-SHA256(event key,
"prism-admin-v1")>`, which `prism` derives from
`PRISM_EVENT_KEY(_FILE)`. So they run where the key is, in a worker pod
(`kubectl exec prism-worker-0 -- /prism machines`), against the worker at
`PRISM_URL` (default `http://127.0.0.1:8080`):

- `POST /v1/t3/pair` `{machine, link, access?}` → `{paired, answer}`: Go's
  pairing (`pairing.rs`): T3's MCP OAuth flow with the pairing code, stored
  as a `t3_sessions` row. Refusals are 200 with `paired: false` and the
  owner's text. `prism` never sends a code twice.
- `GET /v1/machines` → Go's machines view (`machines.rs`), which `prism
  machines` prints as Go did.
- The `prism_` device tokens (`prism device-token`, `POST|DELETE
  /v1/devices/{device}/token`) are gone: the phone and the Macs read
  everything from their own replica, the TV only fetches the public APK
  updates, and nothing sent one any more.
- `PUT|DELETE /v1/placement/account-limits/{account}` → `{account, limit}`:
  an account's temporary placement limit (`prism account-limit`,
  `docs/placement.md`).

Every other `/v1/*` route the phone and Mac use today becomes a read or a
request row.

## Which binary serves what

| | Rust |
| --- | --- |
| `prism run`, `report`, `ping`, `token`, `register-t3`, `register-t3-devices`, `register-t3-mcp`, the Mac app's subcommands | `prism` (`cli/`), packages.<system>.prism |
| `prism pair`, `machines`, `account-limit` | `prism` in a worker pod, over the admin routes above |
| The sealing rollout (`coordinate`) | `prism-worker coordinate`, the one-shot Job in `deploy/jobs/` |
| The server | `prism-worker` (`worker/`), the image's entrypoint |

## ntfy

Keep it, but only as a **wake-up**. Android stops background sockets, so a
phone with a full replica still needs a push to learn that something
happened. Rocky sync can't wake it. The leader posts a short ntfy message:
the same JSON the apps read today (docs/prism-api.md, "Push"), with the
alert's title, so today's apps keep working. The phone wakes up, syncs over
Rocky, and shows the notification from its replica. Without ntfy, alerts
arrive only when the app happens to be running.

The server and topic are `push.url` and `push.topic` in `PRISM_CONFIG`
(default `https://ntfy.quickme.at`, `prism-events`), and the token is
`PRISM_PUSH_TOKEN(_FILE)`, read on every post. Without a token, or for an
event over an hour old, the push is recorded unposted, as in Go.

## Enrollment from fleet

Every device (the workers, `david-pixel`, the Macs) is enrolled the same way,
with Rocky's instant (0-RTT) provisioning. Fleet creates the database once and
mints one provisioning per device. A device opens from its provisioning on
its first start, without contacting anyone, and reuses its data directory
after that. There are no QR codes and no pairing.

A Rocky release with a new replica format makes every device join again
with a fresh file. For Rocky beta.14 (format v72), that is
[rocky-v72-migration.md](rocky-v72-migration.md).

Every device gets Rocky's `Issuer` profile: it can read and write every
table and renew other devices' credentials. That matches "no permissions
inside the database". It also keeps credentials alive without the root.
Rocky credentials last 30 days, and any running issuer (in practice a worker)
renews the others.

### What fleet stores and renders

| What | Where | Secret |
| --- | --- | --- |
| The root (`prism-root-v1:...`, about 320 KB) | sops, once | yes |
| One provisioning per device (`prism-device-v1:...`, about 64 KB) | sops, one per device | yes |
| One peer contact per worker and route (`rocky://peer/...`, under 1 KB) | plain config | no |
| One dial-only contact per phone and Mac (`prism-worker peer -`) | the workers' peers | no |

The root is the creator device's data directory and root key, packed into one
string. It never syncs, and fleet only reads it: each `provision` opens a
scratch copy. The root key inside is needed only for what the database's
publisher alone may sign, such as revoking a device.

Provisionings are random, so mint each one once and keep it in sops; don't
mint a new one on every deploy. A device that already has a data directory
ignores its provisioning. To re-enroll a device, wipe its data directory and
give it a new provisioning.

The root is too large for an environment variable (Linux caps a single
string at 128 KiB), so pass it as a file. Provisionings fit either way.

### Commands

```sh
# Once, on a dev host: create the database. fleet keeps the root in
# sops/prism-rocky.yaml (key root, admins only).
prism-worker init prism-root            # never overwrites; mode 0600

# Per device (the name is a DNS label, e.g. prism-worker-0, david-pixel, david-mb).
# fleet keeps the workers' and the phone's in sops/prism-rocky.yaml (key: the
# device), each Mac's in sops/prism/<host>.yaml (key rocky-provisioning).
PRISM_ROOT_FILE=<(sops -d --extract '["root"]' sops/prism-rocky.yaml) \
  prism-worker provision prism-worker-0 > prism-worker-0.provisioning

# Per worker: its contacts (not secret), one for each audience.
prism-worker peer wss://prism.quickme.at/rocky/prism-worker-0 \
  < prism-worker-0.provisioning      # phones and Macs (fleet's traits/prism/rocky-peers.nix)
prism-worker peer prism-worker-0.prism-worker.monitoring.svc.cluster.local.:7411 \
  < prism-worker-0.provisioning      # workers (PEERS in the prism-worker Sealed Secret)

# Per phone and Mac: a contact the workers know it by (it can't be dialed).
prism-worker peer - < david-pixel.provisioning
```

`provision` prints the provisioning on stdout and the device's node key on
stderr. `peer` reads a provisioning on stdin and prints the contact.

### What each device gets

- **Workers**, as a Kubernetes Secret per pod mounted at
  `PRISM_WORKER_PROVISIONING_FILE` (or `PRISM_WORKER_PROVISIONING`). Every
  worker gets the same `PRISM_WORKER_PEERS` (or `PRISM_WORKER_PEERS_FILE`): the
  in-cluster contacts of all workers and the dial-only contacts of every
  phone and Mac, separated by whitespace. A worker skips its own contact.
  Rocky syncs only with peers it knows, so a device missing from this list
  can dial the workers but its rows never reach them (and theirs never reach
  it); adding a device means updating this list and restarting the workers. The data directory (`PRISM_WORKER_DATA`) must persist (a
  StatefulSet volume). A worker that loses it must get a new provisioning
  (a new node): enrolling the same node again on an empty volume restarts
  its Rocky author log from the start, which can fork its own old log, so
  that its operations never apply anywhere. Revoke the old node afterwards.
- **The phone**: the settings `rocky_provisioning` and `rocky_peers` (the
  workers' `wss://` contacts, one per line), written over USB by
  `prism-phone-enroll` (docs/android-enrollment.md).
- **The Macs**: `rocky: {"provisioningFile", "peers", "clusterMachine"?}` in
  the app's config (`--config FILE`, from fleet's activation); the file
  holds the provisioning and only the owner reads it.

The apps open through the same `rocky-prism` call as the worker:
`PrismClient::open_provisioned(directory, provisioning, network)`, then
`add_peers(contacts)` on every start. `open_provisioned` turns on Rocky's
automatic sync when a network is attached.

Without a provisioning the worker creates a database of its own, as before
(local runs and tests). Setting peers without a provisioning is an error,
because such a database can't sync with anyone.

### Peer routes: a config value, not part of the provisioning

A Rocky provisioning carries routes, but only the routes of the device that
minted it: the root, which never runs. Rocky also pins the node a route
leads to, and holds one route per transport kind (rocky-tcp is `tcp` for
both `wss://` and `host:port`). So a provisioning can't name the workers.
Peers are therefore a separate, public config value: one contact per worker,
`wss://` for phones and Macs and in-cluster for workers. A contact is fixed by
the worker's provisioning and address. Scaling out means provisioning the new
pod and adding its contact to the lists.

### Not done yet

- Seeding: an enrolled device seeds nothing, because each device would seed
  its own copy of the default profiles and every copy would sync. The owner
  sets up profiles on the phone, or the leader (phase 2) seeds them once.
- Revoking a device needs the root key and a running device. There is no
  command for it yet.
- A rocky-tcp node needs a transport that accepts connections. A dial-only
  attachment (`Options::dialer()`) is refused as a node's network, so the
  apps need a listening or external attachment.

## Sealing

Rocky prunes synced history only behind a *final seal*. Until this was set
up no Prism device ever sealed, so every replica kept every operation since
the database was created. Each Rocky transaction locks the whole replica, so
transactions got slower as history grew, until they timed out. A replica
refuses writes once it holds `RETAINED_HISTORY_BYTES` (512 MiB,
`rocky-prism/src/client.rs`). Three things make seals happen:

1. **Trusted workers.** Only devices whose identity the root trusts seal.
   Provisioned devices are issuers, not trusted, and Rocky skips them without
   an alert. The workers are trusted; the Mac and the phone are not.
2. **A coordinator.** In a database whose owner-signed settings name a
   coordinator, a seal is final once that coordinator acknowledged it.
   Without one, trusted devices refuse to seal (`coordinator_required`).
   Prism uses the public Rocky coordination service at rocky.quickme.at
   (three voters in the cluster's `rocky-coordinator` namespace, reached over
   iroh through `rocky-relay.quickme.at`). The database is its *domain*,
   registered with a coordination grant the root signs. The domain's control
   lists the trusted workers' identities and expires after at most 366 days.
3. **Routine seals and compaction.** A trusted, coordinated worker seals
   the followed tip every 128 replayed transactions (checked every 30 s).
   Every replica, the Mac and the phone included, receives the seal and its
   finality by sync. Rocky compacts on its own only up to the first final
   seal, so `rocky-prism` compacts every replica behind its latest final
   seal once a minute (`PrismClient::compact_history`). The apps need no
   coordinator. They need a build with this `rocky-prism` to compact
   their own replica.

The coordinator only orders metadata (which seal ended which tip). Rows,
schemas and keys never leave the devices.

The workers reach the coordinator with `PRISM_ROCKY_COORDINATOR_BUNDLE_FILE`
(the trust bundle, pinned in `deploy/rocky-coordinator-bundle.json` and
mounted from the `prism-rocky-coordinator` ConfigMap). The rollout Job
(`deploy/jobs/rocky-coordinate.yaml`, `prism-worker coordinate`) does the
steps that need the root, which no worker keeps:

| Route (admin token, refused through the Ingress) | Does |
| --- | --- |
| `POST /v1/rocky/trust` `{root}` (the 24-word root phrase) | Records the worker in its registry (renewing its credentials if the registry doesn't list it yet) and trusts its identity. |
| `POST /v1/rocky/coordinate` `{root, trusted, revision}` | Registers (revision 1) or renews (2, 3, ...) the domain, trusting `trusted`, and names the coordinator in the database's settings. |
| `GET /v1/rocky/seal` | This replica's `SealStatus`: `trusted`, `coordination`, `operationsSinceSeal`, `finalized`, `compacted`, `retainedBytes`, `sealSkipped`. |

The domain's tenant key is derived from the root and the database's scope,
so a renewal needs only the root. Run the Job with the next revision before
the control expires (the Job's log prints `expires`), and after adding or
replacing a worker (the control lists every trusted identity).

A database names its coordinator for good: Rocky never lets it change or
drop it. That coordinator is the public service's current certified genesis.
If the service is re-certified (a new genesis, as on 2026-11-21 and
2026-11-23) or upgraded past the Rocky release that removed coordinated
finality (upstream `27dfd00ce`), seals stop becoming final again. Prism's
database then needs to be recreated. A voter store reset that keeps the
genesis only drops the registration: run the Job again with revision 1.
See `docs/rocky-sealing-rollout.md`.

## Network

Every device reaches the workers through `prism.quickme.at` over WebSockets
(`rocky-tcp`'s `websocket` feature), on 443 behind Traefik's TLS. Phones
and Macs only dial; no device needs NetBird for Prism.

Rocky pins the node it dials, so one load-balanced URL can't stand for every
worker. Each worker advertises its own path, `wss://prism.quickme.at/rocky/<pod>`.
The workers run as a StatefulSet with a headless Service. Any worker
receiving `/rocky/<pod>` either admits the connection (if it is that pod) or
forwards the unwrapped byte stream to `<pod>.<headless>:7411`, the pod's
plain `rocky-tcp` port inside the cluster. Workers sync with each other on
those internal ports. Scaling out needs no manifest change beyond `replicas`.

Traefik's idle timeout for this route must outlast Rocky's long-lived link
sessions.

The worker reads `PRISM_WORKER_NODE` (default `$HOSTNAME`, the pod name),
`PRISM_WORKER_PUBLIC_URL` (e.g. `wss://prism.quickme.at/rocky`; it advertises
`<url>/<node>`), `PRISM_WORKER_PEER_DOMAIN` (the headless Service's domain,
for forwarding) and `PRISM_WORKER_BIND` (the plain rocky-tcp port, 7411).
For enrollment it reads `PRISM_WORKER_PROVISIONING(_FILE)` and
`PRISM_WORKER_PEERS(_FILE)` (see above).

## Fix threads

A fix launches through T3's MCP endpoint (`t3_thread_launch`), as the Go
server does, in the alert-fix placement profile (the `actions` row), with
the Go server's prompt. The target is the alert's `machine` label, else the
cluster (`cluster_machine`, `t3_workspace`). The worker reaches the cluster machine (`T3_ACCESS_TOKEN(_FILE)`, or its
`t3_token`), machines with a configured `t3_token`, paired sessions stored in
`t3_sessions` (registered by the machines themselves or by `prism pair`),
machines those link to, and machines without T3 over SSH from
`ssh_runners`. Launched fix threads are recorded in `agents` and watched by the
leader's agent watcher, which updates `agent_activity` and posts
`agent.finished` when the run completes.

## Finished threads

Every other T3 thread that ends a turn while the owner is away from their
Macs reaches the phone as `thread.finished` (`worker/src/threads.rs`). Each
scan (30 seconds) lists the active threads on every T3 Prism reaches once,
for the question scanner and for this, and keeps a `thread_finishes` row per
top-level thread: not one of Prism's agents (they post `agent.finished`),
not a subagent (`parentThreadId`) or delegated work (`delegatedFrom`). A
watched thread no longer listed active on a T3 that answered has ended its
turn; so has one of the 20 threads that changed last whose turn the scans
never saw running, if it ended within five minutes. The leader reads the
turn's end (`recentRuns[].completedAt`, T3's clock) and final message from
T3 and holds it. A turn that was interrupted, cancelled or rolled back, or
whose thread is snoozed, is skipped.

Every leader tick (2 seconds) decides the held turns by the Macs' `presence`
rows (`rocky_prism::finish_decision`):

- input on any Mac after the turn ended: `seen`, nothing is sent;
- no Mac present (no row, `present` false, or a row older than 100
  seconds, as when a Mac slept before its last write synced): sent;
- otherwise held, and sent after 15 minutes regardless.

So a turn that ends while the owner sits at the Mac waits; if the idle
minute then runs out without input, the Mac writes `present` false and the
turn is sent retroactively. A thread that runs again supersedes a turn still
held. Rows stay a week.

## Publications

`prism publish [--name NAME] [HOST:]PORT` on a dev host publishes a local
service at `https://<name>.quickme.at/` and the short link
`https://quickme.at/<code>` (four digits) for as long as that process runs,
for showing a project from abroad. It is never for lasting exposure: the
route exists only while the process holds the publication's lease, and the
process is the forwarder the edge reaches.

1. The process listens on the machine's NetBird address, on a port in
   `publish.port_min..=port_max` (default 47000-47099, which fleet opens on
   the dev hosts' NetBird interface), and forwards each connection to the
   service. It answers everything under `/.well-known/prism-publish/` itself
   (its nonce, or 404) and closes the connection, never forwarding it.
2. It asks for the publication (`POST /v1/publications`, machine token).
   Only the machines in `publish.machines` may publish, each from the
   NetBird address configured there (100.64.0.0/10 only, so a publication
   can never route into the cluster), and never a name in `publish.reserved`
   or the worker's own list, or one that is live already. The worker picks a
   code no publication of the last week used, so an old short link never
   leads to someone else's service. Without `--name` the process takes the
   working directory's name, or the next free `<name>-2`... It ends after
   `--for` or `publish.max_seconds` (default 7 days) regardless.
3. Edge Traefik polls `GET /traefik` on the workers' internal port
   (`PRISM_WORKER_EDGE_BIND`, default `:8081`, the `prism-worker-edge`
   Service; no Ingress routes it) every 5 seconds, its HTTP provider
   (selfhosted-platform's `values/traefik.yaml`). It routes `Host(<name>.<domain>)`
   at priority 2, so every Ingress of the cluster outranks a publication and a
   name that belongs to a service just doesn't reach the process. The short
   link is a 302 at priority 1000 on `short_host` (`Path(/<code>)`), above the
   homepage. TLS is the edge's wildcard certificate. Responses carry
   `X-Robots-Tag: noindex`. By default the service sees the forwarder's
   address as `Host` (dev servers such as Vite accept IP addresses), and the
   public name in `X-Forwarded-Host`; `--keep-host` passes the public `Host`.
   The answer is never empty (a placeholder router), because Traefik keeps a
   provider's last configuration when the next one is empty.
4. The process fetches its probe through the public URL until its forwarder
   answers (a name that belongs to a cluster service never does; the process
   keeps waiting and says so), then renews with `verified`: only then does the leader push
   `publication.live`, which the phone keeps in the shade with Open, Copy
   link and Stop. Both apps list the live ones, and those that ended in the
   last day, at the top of their Machines tab with each link's QR code
   (`GET /v1/publications` in the replica, docs/prism-api.md).
5. It renews the lease (120 seconds) every 30 seconds
   (`PUT /v1/publications/{id}`). Ctrl-C, SIGTERM or SIGHUP end it
   (`DELETE`, reason `closed`). Stop on the phone or `POST
   /v1/publications/{id}/stop` in the replica ends it as `stopped`; the next
   renewal answers `state: ended` and the process exits (code 3). A process
   that is killed outright stops renewing: the route lapses with the lease
   and the leader marks it `expired`. Every end pushes `publication.ended`.
6. The process never gives up on its own. Without the service, NetBird, the
   network or the workers it waits and keeps trying (backing off to 30
   seconds, one line per change of state). A renewal that answers `expired`
   (offline for longer than the lease, a laptop that slept) makes it ask
   again with `resumes`: the worker gives a publication of the same machine
   whose lease lapsed its name, code and deadline back, never one that was
   stopped, closed or ran out of time, and the phone is told it is live
   again. Only Ctrl-C/SIGTERM/SIGHUP, Stop, the deadline or a refusal that
   trying again can't change (403, 400) end it.

`--authenticated` lets only the owner through, signed in with QuickMe. The
row's flags say so (`PUBLICATION_AUTHENTICATED`, in the `keep_host` column),
written with the publication itself, so no worker ever sees the route
without it. A worker routes it only when `publish.auth_url` names the
sign-in, selfhosted-platform's `publish-auth` oauth2-proxy
(`manifests/auth-pilot/publish-auth.yaml`, Logto client `quickmepublish`,
whose redirect URI is `https://*.quickme.at/oauth2/callback`): its main
router gets the proxy as forwardAuth, `/oauth2/` on that host goes to the
proxy, and the probe gets a router and a service of its own without the
sign-in. That service's connections carry only probes, which the forwarder
answers and closes, so nothing on them reaches the service. The session is a
`__Host-` cookie of that one host. The process checks, before it reports the
publication and with every check after, that an anonymous request is sent to
`publish.sign_in_url` (or refused); if one ever reaches the service, it ends
the publication and exits. A worker that doesn't know the flag answers
without `authenticated`, and the process ends what it got at once.

`publications(publication_id, machine, name, code, address, port, target, title, keep_host, created_at, renewed_at, expires_at, deadline, verified_at, ended_at, end_reason, ended_by, updated_at)`
holds one row per publication, replaced on every write; reads merge the rows
a race between workers can leave, and an ended row always wins, so a
renewal can't bring a stopped publication back. Ended rows stay a week. While
no worker answers Traefik keeps its last routes, but a publication whose
process stopped has no forwarder left to reach.

## Environment

Beyond the network settings above:

| Variable | Use |
| --- | --- |
| `PRISM_CONFIG` | The config file (default `/config/config.json`; without it and without the file, defaults). The worker reads `push`, `cluster_machine`, `machines`, `ssh_runners`, `ssh_user`, `t3_url`, `t3_workspace`, `machine_instructions`, `alertmanager_url`, `reconcile_grace_seconds`, `reconcile_uptime_seconds`, `netbird_domain`, `t3_web_port`, `metrics_url`, `metrics_user`, `telemetry_url`, `telemetry_user`, `placement_log_url`, `usage_url`, `text_generation`, `android_publishers`, `devices` and `publish`. |
| `PRISM_EVENT_KEY(_FILE)` | The key machine tokens and the admin token derive from. `prism` in the pod reads it too. |
| `T3_ACCESS_TOKEN(_FILE)` | Prism's session with the cluster machine's T3 (or the secret its `t3_token` names). |
| `PRISM_PUSH_TOKEN(_FILE)` | ntfy's publish token. |
| `PRISM_ALERTS_TOKEN(_FILE)` | Optional: the bearer token Alertmanager's webhook must carry. |
| `PRISM_METRICS_PASSWORD(_FILE)` | Password of `metrics_user` (ClickHouse's `telemetry_reader`), for host metrics (PromQL, `metrics_url`) and the accounts' usage (`usage_url`, which needs `SELECT` on `ai_usage.account_limits`). |
| `PRISM_TEXT_GENERATION_KEY(_FILE)` | API key for OpenAI-compatible text generation (magic picks). |
| `PRISM_TELEMETRY_PASSWORD(_FILE)` | The phone's telemetry password (`telemetry_user`, default `prism_phone`): what `POST /v1/telemetry/write` checks and sends on to `telemetry_url`, and what the workers write their placement decisions with (`placement_log_url`, `docs/placement.md`). |
| `PRISM_ROCKY_COORDINATOR_BUNDLE(_FILE)` | The trust bundle of the coordinator that makes this worker's seals final ("Sealing"). Unset: no coordinator, and the worker never seals. |
| `PRISM_ROCKY_COORDINATOR_ROOT` | The key the bundle must be signed by (default: the public service's, `bd3c36e8...6bf0`). |
| `PRISM_ROCKY_COORDINATOR_RELAY` | The iroh relay the coordinator's voters are reached through (default `https://rocky-relay.quickme.at`). |
| `PRISM_LEADER_LEASE` | The Lease's name (default `prism-worker-leader`). |
| `PRISM_LEADER_NAMESPACE` | Its namespace (default: the pod's own). |
| `KUBERNETES_SERVICE_HOST`, `KUBERNETES_SERVICE_PORT` | Set by Kubernetes; with the service-account token they make the worker campaign. |

## Phases

1. `rocky-prism` schema and client API. The worker opens the database, serves
   rocky-tcp, and handles `POST /v1/placement/sync` and the placement
   ranking ported from Go.
2. Alerts: the Alertmanager webhook, alert rows, the leader, request
   claiming, fix-thread launches, ntfy.
3. Approvals, questions, agents, activity and machines from T3's RPC.
4. Enrollment: `prism-worker provision` and the fleet wiring.
5. `shared/` on rocky-prism (UniFFI, gobley). Android reads and writes its replica.
6. The apps move off the Go server's HTTP API onto their replicas:
   `Replica.call` answers the API's paths on the device; the phone gets its
   provisioning from its settings, the Macs from their config. Only the APK
   download stays HTTP.
7. Cut over `prism.quickme.at` and remove the Go server and Postgres (done:
   a new root, every device provisioned again, the workers serve all of
   `prism.quickme.at` and `prism-events.quickme.at`).
