# Prism worker: Prism on Rocky

The **prism worker** (`worker/`, Rust) is Prism's server. It replaced the
Go server and its Postgres database in phase 7. Every Prism device (the workers, the phone and the Macs)
holds a full replica of one Rocky database and syncs it peer to peer with
`rocky-tcp` over NetBird. There is no central database. The workers alone
talk to the outside world. Placement (profiles, moves, delegate restarts)
is T3's own (docs/placement.md).

Postgres's data was dropped at the cutover: there was no migration. The
workers started empty.

## Decisions

| Question | Decision |
| --- | --- |
| Who decides placement | Each T3 server, from its own placement profiles (docs/placement.md). Prism passes a named profile through. |
| Scaling | Workers scale horizontally: any number, each a full replica. |
| Permissions | None inside the database. Every enrolled device can read and write everything. |
| Outside HTTP | `prism.quickme.at`, served by every worker behind one Service. Alertmanager and T3 keep using it. |
| Notifications | ntfy stays as the wake-up path to the phone (see below). |
| Enrollment | Automatic. Every device joins with an invitation from pod 0, which worker pods ask for themselves and fleet gets for the other devices; no QR codes or pairing codes. |
| Dev hosts | Each runs `prism host`, a replica of its own that runs the requests addressed to it, with or without the cluster. |
| Data from Postgres | Dropped. |
| Frontends | Android stays Compose, and the Mac app stays SwiftUI. Both use the KMP `shared/` module for logic only, with no Compose Multiplatform. The Mac app moves into this KMP project. |
| Transport | `rocky-tcp` over WebSockets through `prism.quickme.at`; plain TCP between workers in the cluster. Rocky encrypts and authenticates above both. |

## Pieces

```
cli/               Rust: the `prism` command (packages.<system>.prism; also /prism in the worker image)
worker/            Rust: the prism worker (HTTP + Rocky peer + leader loop)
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

- `profiles`, `profile_entries`, `actions`, `policy`, `hosts`, `threads`,
  `instructions`, `move_acks`, `samples`: Prism's former placement tables,
  still declared by schema 15 and no longer read or written; a later schema
  drops them (docs/placement.md).
- `live_watches`, `live_inbox`, `live_inbox_acks` (schema 15): Live's watches
  on T3 threads, the reports and observations they bring, and the phone's
  acknowledgements (docs/live-watches.md). Every transition is a guarded
  update or an idempotent insert keyed by watch, `key` and version.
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
  pending T3 agent questions collected by the leader across all reachable T3s,
  and Prism's own "Launch again?" questions (`prism.relaunch.*`, client
  `prism`: no T3 lists or closes them; "Launch records").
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
- `running_threads(thread_id, environment_id, host, client, via, project_id, project_name, project_icon, title, status, created_at, updated_at, seen_at)`:
  every top-level T3 thread running on every host, for the phone's
  assistant overlay, and `project_icons(project_id, revision, mime, data, checked_at)`:
  their projects' favicons ("Running threads").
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
  "Subscriptions". `subscription_options(subscription_id, config_json,
  access_json, allowed_json, allowed_for, updated_at)`: a script's config, the
  access it asks for and what of it the owner allowed.
  `subscription_actions(action_id, subscription_id, action_key, kind, title,
  detail, tool, arguments_json, run_at, expires_at, revision, state,
  approved_by, claimed_by, result_json, error, created_at, updated_at,
  seen_at)`: what they propose to do and what became of it (docs/automations.md).
- `agent_activity(agent_id, state, steps_json, updated_at)`: latest steps and
  run state of each agent, refreshed by the leader's agent watcher (which also
  posts `agent.finished` when an agent completes). A step that showed a page
  with T3's `html_render` carries it as `embed` (`worker/src/html_embeds.rs`,
  docs/prism-api.md "Follow its activity"): the page T3 stored, through the
  host's T3 client session (`assets.createUrl`), else the inline `html` it
  was called with, read from the step's whole text (`t3_thread_read` by
  `itemId`, 20,000 characters a page). Each page is read once per watcher
  process; one over 64 KB is `too_large`, and only a thread's newest three
  pages carry their HTML.
- `machines(name, metrics_json, updated_at)`: per-host metrics snapshot from
  ClickHouse PromQL (`metrics_url`, `metrics_user`, `PRISM_METRICS_PASSWORD_FILE`).
- `projects(machine, project_id, name, path, updated_at)`: T3 projects
  discovered across reachable machines.
- `settings(key, value)`: `model` (the apps' default launch model, `{"instanceId", "provider", "model"}`,
  which `agent_requests` without a model start with), `reasoning:<instanceId>/<model>`
  (its reasoning level, stored only), `cluster_machine` (the leader's
  `cluster_machine`, the machine the apps' agent screen launches on by default)
  `android.settings.<device>` (a phone's published settings, which the
  phone reads from its replica as `GET /v1/android/settings`),
  `t3.device.<device>.<machine>.<client|mcp>` (a device's own T3 sessions,
  which the T3 hosts register) and `t3.config` (the routing the devices
  read; both in docs/direct-fix.md), `prism.launch.<table>.<request_id>#…`
  (a request's launch record, one row per attempt, state and writer,
  "Launch records").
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
by their holder. The apps never run a request themselves: a device that
can't reach the workers only routes it, pre-claimed `host:<machine>` for a
live host or unclaimed for the leader (docs/direct-fix.md). A `device:<name>`
claim an older app wrote is taken back once it is stale; since that app may
have launched it without a marker, the owner is asked before it is claimed
or launched ("Launch records").
The leader forgets finished requests and closed approvals and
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
| Machines & metrics | `machines` | — |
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
(such as a due seal it skipped and why), what blocks reads, and the size of
the replica's files. `PRISM_ROCKY_STATUS_EVERY` sets the seconds between
checks; `0` turns them off.

```
prism-worker: rocky status: alerts [...], blockers [...]; replica 912 MiB
```

What loses or holds back writes also gets a line of its own
(`replica_trouble`): a committed write of this replica that Rocky dropped on
replay (`WriteDropped`; an admin sees every node's drops, but each node
reports its own), and a replica that lost a compaction race or waits to
start again from a seal (`LostCompaction`, `SealRebootstrap`). A `prism
host` reports the same through its machine check `prism-host-replica`
("prism host").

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

A Rocky release that changes its bundled SQLite (beta.33: 3.53.2 to 3.54.1)
changes the replay engine the tip names, which works like a schema change
with the same tables. A replica on the new engine refuses writes until the
owner (pod 0) opens on it and publishes a tip naming the new engine; Rocky
does that at open, but not while the followed tip still has a seal waiting
to finalize, so pod 0 may need a second restart once that seal finalizes.
After the publish, replicas still on the old engine (the phone, the Macs,
`prism host`s not yet repinned) follow read-only until they upgrade. Roll
pod 0 first, then pods 2 and 1, then let fleet repin the dev hosts and
publish the apps.

## Workers scaling out

Work that must happen once runs only on the leader: numbering alerts,
claiming requests, launching fix threads, posting to ntfy and reconciling
with Alertmanager.

### The Lease

By default the leader is a Kubernetes `coordination.k8s.io/v1` `Lease`, the
same pattern as the Go elector but without Postgres: renewed every 3 s, 15 s
long, and the leader stops leading 10 s after its last successful renewal by
its own clock, so it has stopped before anyone else can take it. A worker
shutting down releases the lease at once. Outside a cluster (no
service-account token) the worker always leads while `mesh.leader` is
`"lease"`, so local runs and tests need no API server.

Only a worker whose replica can do that work campaigns (`worker/src/health.rs`).
Every 5 s it reads `alert_numbers` and `alerts`. When Rocky refuses them as
incomplete (the replica is still importing, or its node's author log forked),
it releases the lease at once, never takes it, and answers 503 on `/ready`,
the readiness probe, so Alertmanager's webhooks reach another worker. The
same goes for a replica that refuses writes: once its retained history
reaches Rocky's `RetentionLimits::hard_bytes`, Rocky refuses every new row
(`HistoryFull`) until an admin seals and the replica installs the newer
checkpoint or compacts, while reads still work. A write refused so in the
last 2 minutes fails the probe (`PrismClient::leader_ready`), so a worker
whose replica still takes writes leads instead. A full leader used to keep
the lease, and nothing it wrote landed, such as resolving a CI alert whose
workflow had passed again. It counts as ready again after three good reads
in a row. A busy database
(Preempted, Timeout) changes nothing. Until its first verdict a worker takes
a free lease only once it has been left for another 15 s past its expiry, so
a worker known to be ready gets it first. `/health` stays the liveness probe
and always answers 200.

The worker reaches the API server with its pod's service-account token and
CA from `/var/run/secrets/kubernetes.io/serviceaccount`, and needs `get`, `create` and
`update` on `leases` in its namespace. `PRISM_LEADER_LEASE` and
`PRISM_LEADER_NAMESPACE` name the Lease ("Environment").

The leader's generation is the Lease's `spec.leaseTransitions + 1` (the
worker logs it: `leading as prism-worker-0 (generation N)`).

### Mesh leadership

Mesh leadership is controlled by one replicated Rocky setting, `mesh.leader =
{leader, epoch, previous}`. `leader` is either `"lease"` (the default: cluster
workers lead through the Lease above) or a registered `prism host`'s machine
name. `epoch` grows by one on every change, and `previous` names the one
leader that may still be doing leader work until the epoch is acknowledged.
The three live in one setting so no replica sees a new leader without its
epoch. A missing setting means `"lease"` at epoch 0. There is no automatic
host election or failover: only the named host ever does leader work in mesh
mode, and if it dies the owner switches by hand.

Switch-on and handoff are fenced with acknowledgements (`mesh.idle = {epoch,
by}`). Only the leader that `previous` names acknowledges an epoch, and only
once it has stopped all leader work; the new leader starts only after seeing
an ack for the current epoch.
- **lease → host**: the Lease-holding worker keeps holding and renewing the
  Lease (so no other worker can acquire it), stops all leader work as soon as
  it sees `mesh.leader` name a host, and then, because `previous` is
  `"lease"`, writes `mesh.idle` for that epoch. A worker that newly acquires
  the Lease completes one sync round with its Rocky peers and re-reads the
  switch before doing any leader work. Any read error on the switch fails
  closed (no leader work) on both workers and hosts.
- **host → lease** and **host A → host B**: the previous host stops all
  leader work, then writes `mesh.idle` for the new epoch. The Lease holder
  never acknowledges a handoff between hosts.
- **Switching again before the ack**: the unacknowledged leader never
  started, so the new epoch keeps its `previous`. Switching back to that
  previous leader needs no ack.
- **No-op**: naming the current leader changes nothing (no new epoch).
- **Registration check**: a named host leads only when it has a current,
  non-retired host registration matching its local Rocky node identity.
- **Force**: `PUT /v1/rocky/mesh-leader {"leader": "...", "force": true}`
  writes `mesh.idle` immediately to skip the ack wait. Use `force: true` **only
  when you know the old leader is down**.

Switch-on order:
1. Roll out the new worker image to all worker pods.
2. Roll out the new `prism` binary to all dev hosts via `fleet`.
3. Switch leadership live via the admin route on loopback in a worker pod
   (using the admin token):
   `PUT /v1/rocky/mesh-leader {"leader": "david-server"}`.

The same leader loop numbers alerts, reconciles them with Alertmanager,
posts ntfy pushes,
handles requests and `auto` picks, watches
Fork Kit and CI, runs subscriptions, and
publishes `t3.config`. The leader writes `prism.leader` with `holder`, `node`
and `since` when the holder or its Rocky node changes (bypassing the 60 s
anti-oscillation cooldown on a genuine leadership acquisition). Probes and
steady leadership write no heartbeat.

The leader runs the owner's requests (new agents first, then follow-ups,
fixes and answers) at the start of every two-second tick, before the rest of
the tick's work, and at once when one of the request tables changes in its
replica (Rocky's observe; `crate::leader::Wake`), so a device's request
waits for no tick. It claims a request by setting `claimed_by` and
`claimed_at`, and acts only when the claim is its own. A request a former leader claimed but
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
its default branch and can still be dispatched manually.

### Watched CI workflows

Nobody would notice when some workflows fail: `android.yaml` publishes the
APK and Overdub updates independently of the tests, and the hosts just stay on an older Prism until
`worker.yaml` and `mac-programs.yaml` have built a newer one. The leader
checks each one that `ci_watch` (or `PRISM_CI_WATCH`, comma-separated
`owner/repo/workflow-file`) lists every 5 minutes; fleet's `prism-host`
config and the deployment set these three. It reads that
workflow's latest completed run on `main` that passed or failed; cancelled
and skipped runs don't count. A failed run opens one `CiWorkflowFailed` alert
per workflow, naming the run, its commit and the failed jobs and steps, with
the run link. A later failure updates the description, and a run that passes
ends the alert. The repositories are public; the worker sends the Fork Kit
token when it has one, which only lifts GitHub's anonymous rate limit.

### Subscriptions

The leader runs the owner's subscriptions (`worker/src/subscriptions/`,
docs/prism-api.md "Subscriptions"). Every 15 seconds it computes the next
run of each new or changed one from its cron schedule and time zone, and
runs those that are due or that a device asked to run now (four at a time).
A script runs in QuickJS on a blocking thread, with a 30-second deadline
(the interrupt handler stops it), 64 MB of memory and 1 MB of stack, and only
what the host gives it: `fetch` resolves each host itself and refuses
loopback, private, NetBird and directly attached LAN addresses at every
redirect hop.
A successful run keeps the script's `state`; the notifications it sent
become `subscription_events` rows, which the leader posts as
`subscription.fired` (a push outbox over the last hour, keyed by event).
A failed post uses the pending queue's backoff. A failed run keeps the state
from before it and sends nothing. Three failures in a row open a warning
alert, `SubscriptionFailing` (category "Subscriptions", labelled with the
subscription's id), which the worker owns as it does `CiWorkflowFailed`:
each further failure updates its description with the latest error, and the
next successful run ends it, as does pausing or deleting the subscription. Every second it also claims and runs the dry runs
in `subscription_tests`, which keep and send nothing.

The script engine is the worker's default `scripts` feature. The apps'
library (rocky-prism-ffi) builds the worker without it: a device never runs
a subscription, even while it can't reach the workers.

### Alertmanager

Alerts still arrive via the `POST /alerts/cluster` webhook and reconcile against
`alertmanager_url` as on `main`. Moving alerts out of Prism's leader logic onto
the cluster's authenticated alerts API is tracked for a follow-up PR. Local host
checks, Fork Kit, CI and subscription alerts keep their own resolution paths.

## Run records

`worker/src/run_records.rs` follows one run of a step that writes to the
outside world (such as an automation or a push), as the platform
proposal's item 9 asks. The step calls `RunTracker::record_external_write()`
for each non-idempotent write (a message sent, a payment made), before the
write when its outcome may stay unknown, and ends with `finish_ok()` or
`finish_with_error()`:

| Ends | Writes so far | `safe_to_repeat` | Status | `should_retry()` |
| --- | --- | --- | --- | --- |
| ok | any | any | `succeeded` | no |
| error | 0 | any | `failed` | yes |
| error | ≥ 1 | true | `failed` | yes |
| error | ≥ 1 | false | `failed_after_side_effect` | no |

A caller must check `should_retry()` before retrying. When it sees
`failed_after_side_effect`, it can surface the failure for inspection or
reconcile the external write before deciding what to do next.

Call `RunLog::started()` with the tracker at the start and
`RunLog::finished()` with the final record. The writer sends both rows to
ClickHouse's `observability.prism_run_records` at `run_records_url` with
the telemetry credential.
Rows go in the background. An unreachable ClickHouse leaves a diagnostic
in the worker log. A lone `running` row means the outcome is unknown. The
run may still be active, or the final row may have been lost. The retry
decision uses the tracker's in-memory state.

Provision the table in selfhosted-platform's
`manifests/cliproxy-analytics/schema.sql` before setting `run_records_url`.

```sql
CREATE TABLE observability.prism_run_records (
  run_id String,
  kind LowCardinality(String),
  name String,
  status Enum8('running' = 1, 'succeeded' = 2, 'failed' = 3,
               'failed_after_side_effect' = 4),
  external_write_count UInt32,
  safe_to_repeat Bool,
  started_at DateTime64(3, 'UTC'),
  duration_ms UInt64,
  error String,
  host LowCardinality(String)
) ENGINE = MergeTree
ORDER BY (started_at, run_id)
TTL toDateTime(started_at) + INTERVAL 180 DAY
```

This query lists runs from the past day whose final row has yet to arrive.

```sql
SELECT run_id, kind, name, host, started_at FROM observability.prism_run_records
WHERE started_at > now() - INTERVAL 1 DAY
GROUP BY run_id, kind, name, host, started_at
HAVING countIf(status != 'running') = 0
```

## Workload records and host load

Measurements feeding [the scheduler proposal](proposals/lobby-and-scheduler.md)
("Estimating a thread's resource use" and "The scheduler"): a later slice fits
each host's speed per workload from these rows. Nothing here names a host or an
OS for the scheduler; it learns from these numbers.

**Live load.** Every `prism host` samples its load every 15 seconds
(`worker/src/host_load.rs`): logical CPUs, the share of them busy since the
sample before, the one-minute load average, memory total and in use (`/proc`
on Linux; Mach host statistics and `sysctl` on macOS), the threads running on
its T3 (status `preparing`, `starting` or `running`, subagents included) and
its Spaces in status `running`. It answers the last sample in `/health` as
`load` (`rocky_prism::HostLoad`), so the leader knows every host's load from
its probes without a replicated write. Once a minute it also writes the sample to
ClickHouse, `observability.prism_host_load`.

**Workload records.** Every 30 seconds a host with an MCP session reads its
own T3's thread activity (`t3_thread_read`, view `activity`) for the threads
that changed: every active thread and every thread that ended in the last 10
minutes, subagents and delegated work included (`worker/src/workloads.rs`).
It records:

- each command whose normalized key is a build or a test
  (`normalize_command`: `cargo`, `./kotlin`/`amper`, `gradle`, `nix build`,
  `nix flake check`, `go`, `swift`, `xcodebuild`, `npm`/`pnpm`/`yarn`/`bun`
  scripts, `make`, `pytest` and the like). The key keeps the program, the
  subcommand and the target selectors (`cargo test -p prism-worker`,
  `./gradlew :android:testAndroidHostTest`, `nix build .#x`, a test filter) and drops
  environment assignments, wrappers (`time`, `timeout`, `nix develop -c`,
  `bash -c`), redirections, output filters after a pipe and output-only
  flags; worktree paths become relative (a `cd worker &&` stays), and temp
  paths, home directories, hashes, UUIDs, ports and timestamps are replaced.
  The raw command line is never stored.
- each turn (`recentRuns`), with the key `agent turn` and its model.

Each record carries the host, the repository (T3's
`repositoryIdentity.canonicalKey` of the thread's project, such as
`github.com/bierdav/prism`, else the Space's repository, else the project's
title), wall seconds, the exit code and success, and the host's load while it
ran (the mean of the samples in that span, the most threads running at once).

What T3's activity can't give: a command item has no start time, so its
start is the end of the item before it (the model's reasoning or the
previous command), never before its turn started (`start_estimated`). That
includes the moment the model took to issue the command, a second or two,
and two commands run in parallel may be shortened by their overlap. A
command started in the background ends, for T3, when it starts, and is left
out. CPU seconds are not available, so `cpu_seconds` is NULL; the host's
CPU load over the span is recorded instead. A thread's first read after the
host starts takes its newest 100 items only.

The rows go to `run_records_url` with the telemetry credential, as the run
records do, from the host's own config file (`PRISM_HOST_CONFIG`). Without
it a host still answers its load in `/health`. Re-reading the same activity
after a restart writes the same rows again, which `ReplacingMergeTree`
collapses, keeping the copy with the most load samples.

Provision both tables in selfhosted-platform's
`manifests/cliproxy-analytics/schema.sql` before setting `run_records_url`
on the hosts (a separate step on the cluster):

```sql
CREATE TABLE observability.prism_workloads (
  host LowCardinality(String),
  thread_id String,
  item_id String,
  repository LowCardinality(String),
  kind Enum8('build' = 1, 'test' = 2, 'turn' = 3),
  workload_key String,
  model LowCardinality(String),
  started_at DateTime64(3, 'UTC'),
  ended_at DateTime64(3, 'UTC'),
  wall_seconds Float64,
  cpu_seconds Nullable(Float64),
  start_estimated Bool,
  exit_code Nullable(Int32),
  succeeded Bool,
  load_samples UInt32,
  load_cpus UInt32,
  load_cpu_busy Nullable(Float64),
  load_avg1 Nullable(Float64),
  load_memory_used Nullable(Float64),
  load_running_threads Nullable(UInt32),
  recorded_at DateTime64(3, 'UTC')
) ENGINE = ReplacingMergeTree(load_samples)
ORDER BY (host, thread_id, item_id)
TTL toDateTime(ended_at) + INTERVAL 365 DAY;

CREATE TABLE observability.prism_host_load (
  at DateTime64(3, 'UTC'),
  host LowCardinality(String),
  cpus UInt32,
  cpu_busy Float64,
  load_avg1 Float64,
  memory_total_bytes UInt64,
  memory_used_bytes UInt64,
  running_threads UInt32,
  running_spaces UInt32
) ENGINE = MergeTree
ORDER BY (host, at)
TTL toDateTime(at) + INTERVAL 180 DAY;
```

The same workload on two hosts, with both hosts' times (verifying workload
history collection):

```sql
SELECT repository, workload_key, host, count() AS runs,
       round(median(wall_seconds), 1) AS median_s,
       round(avg(load_cpu_busy), 2) AS cpu_busy
FROM observability.prism_workloads FINAL
WHERE kind != 'turn' AND succeeded AND ended_at > now() - INTERVAL 7 DAY
  AND (repository, workload_key) IN (
    SELECT repository, workload_key FROM observability.prism_workloads
    WHERE kind != 'turn' AND succeeded AND ended_at > now() - INTERVAL 7 DAY
    GROUP BY repository, workload_key HAVING uniqExact(host) > 1)
GROUP BY repository, workload_key, host
ORDER BY repository, workload_key, median_s
```

## Assistant routing decisions

Android sends one routing decision or a nonempty JSON array to
`POST /v1/telemetry/assistant-routes`, with the same Basic auth as phone
metrics and a 64 KiB request limit. The worker validates the whole request
before accepting it. It returns `400` for invalid records, `413` for a body
over the limit, and `202` when it starts a background ClickHouse write.
Failed inserts are logged by the worker.

The worker uses the existing `telemetry_user` and password for the insert.
When `telemetry_url` ends in `/write` or `/api/v1/write`, the worker uses
`placement_log_url` (a historical name: the SQL listener) for SQL. Without
it, on a shared listener, it removes the remote-write suffix. A SQL URL in `telemetry_url` can
also be used directly.

Use Unix milliseconds in `ts_ms` and `overlay`, `watch`, or `buds` in
`source`. Send Noul probabilities as a JSON object encoded in a string,
with capability names as keys and values from 0 to 1. Send the Call 2
result as a JSON value encoded in a string. Either JSON field can be an
empty string when the data is unavailable. Use an empty branch name when
Call 2 was skipped. When Jev falls through, `route_taken` is `koog` for
Koog inference or `t3_fallback` for a direct T3 thread. Both carry the local
router's reason.

The phone sends one row per completed local routing attempt in the background
when telemetry credentials are configured. `device` identifies the phone that
ran the router, including when a request came from the watch or earbuds.
When both Call 2 branches run, the row lists their names separated by a comma,
sums their token counts, reports the longer call's duration, and stores the
results by branch. `total_ms` covers routing and local execution up to the
handoff to T3 or the local response.

Provision the table in ClickHouse before sending decisions. The worker never
creates it: the cluster's ClickHouse schema is `selfhosted-platform`'s
`manifests/cliproxy-analytics/schema.sql` (Argo CD app `cliproxy-analytics`),
which must carry this table.
Until it does, ClickHouse rejects the writes with `UNKNOWN_TABLE` and the
worker logs the failed insert's HTTP status.

```sql
CREATE TABLE IF NOT EXISTS observability.prism_assistant_routes (
  ts_ms Int64,
  device String,
  source LowCardinality(String),
  utterance_len UInt32,
  deictic_screen Bool,
  jev_call1_ms UInt32,
  jev_call1_input_tokens UInt32,
  jev_call1_output_tokens UInt32,
  jev_call1_probs_json String,
  jev_call2_branch LowCardinality(String),
  jev_call2_ms UInt32,
  jev_call2_input_tokens UInt32,
  jev_call2_output_tokens UInt32,
  jev_call2_result_json String,
  route_taken LowCardinality(String),
  fallback_reason String,
  total_ms UInt32,
  outcome LowCardinality(String)
) ENGINE = MergeTree
ORDER BY (ts_ms, device);
```

Compare seven days of Jev decisions by Call 2 branch, including decisions
that skipped Call 2. Supply input and output prices in dollars per million
tokens as ClickHouse query parameters to estimate the combined cost of both
Jev calls. The fallback counts show where to look when tuning thresholds.

```sql
WITH per_reason AS (
  SELECT if(empty(jev_call2_branch), '(no Call 2)', jev_call2_branch) AS branch,
         route_taken = 't3_fallback' AS fell_back,
         if(fell_back, fallback_reason, '') AS reason,
         count() AS decisions,
         sum(total_ms) AS latency_ms,
         sum(jev_call1_input_tokens) + sum(jev_call2_input_tokens) AS input_tokens,
         sum(jev_call1_output_tokens) + sum(jev_call2_output_tokens) AS output_tokens
  FROM observability.prism_assistant_routes
  WHERE ts_ms >= toUnixTimestamp64Milli(now64(3) - INTERVAL 7 DAY)
  GROUP BY branch, fell_back, reason
)
SELECT branch,
       sum(decisions) AS branch_hits,
       round(100.0 * branch_hits / sum(branch_hits) OVER (), 2) AS hit_pct,
       round(sum(latency_ms) / branch_hits, 1) AS avg_total_ms,
       sum(input_tokens) AS branch_input_tokens,
       sum(output_tokens) AS branch_output_tokens,
       round((branch_input_tokens * {input_usd_per_million:Float64}
            + branch_output_tokens * {output_usd_per_million:Float64}) / 1000000, 6)
         AS estimated_cost_usd,
       groupArrayIf((reason, decisions), fell_back) AS fallback_reason_counts
FROM per_reason
GROUP BY branch
ORDER BY branch_hits DESC;
```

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
- `POST /v1/events`, `GET /v1/ping`: `prism run` host check events and its
  token check (machine token; 202 and plain-text errors, as in Go; 429 only
  when nothing was written, which `prism` sends again, and 503 when part of
  it may be written, which it doesn't)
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
  not one with a `t3_token` or one with `via`. The cluster machine wants one
  too: its unexpired session replaces the configured `T3_ACCESS_TOKEN`,
  which stays the fallback. `PUT`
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
- `POST /v1/telemetry/assistant-routes` records Android Assistant decisions
  in ClickHouse using the phone's telemetry credential. See
  [Assistant routing decisions](#assistant-routing-decisions).
- `POST /v1/agents/{id}/attachments` stages a file the phone (with its
  per-device bearer `upload_token`, `device:<name>.<sig>` from `prism token
  --device <name>`, kept in the replicated `android.settings.<device>` row
  and valid only while the device is in `devices`: removing it revokes the
  token once the workers and `prism host`s restart or roll out with the new
  config, which they read once at start; an empty `devices` refuses every
  device upload) or the agent's own machine (scoped machine token, `403`
  otherwise; telemetry login is rejected) sends with a follow-up on the
  agent's T3 using `thread_route` (including `prism host`). The body is the
  original file the owner attached (a photo at full resolution, a PDF, any
  file; at most 50 MB, `Content-Type` its MIME type): a JPEG, PNG, WebP or
  GIF of at most 10 MB goes to T3 as an `image`, anything else as a `file`
  (`rocky_prism::attachment_type`, T3's own limits). It checks the magic
  bytes of everything that says it is an image (JPEG, PNG, WebP, GIF,
  HEIC/HEIF, AVIF), the MIME type's form and file names, enforces a
  per-caller rate limit (`429`, 20 a minute), and answers a worker-signed
  attachment reference (`<rawId>.<hmac>`) with its `type`. The follow-up
  (`agent_messages`) refers to it through a `settings` row
  (`agent.message.attachments.<request_id>`, each reference with its
  `type`; pruned periodically when stale or finished), never the file, and
  the worker verifies the signature against the agent ID before handing the
  raw ID to `t3_thread_send_attachments` with that type. See
  `docs/prism-api.md`.
- `POST|GET|DELETE /mcp`: Prism's own MCP server (docs/prism-mcp.md,
  `worker/src/mcp.rs`, `SurfacePermission::Mcp`). Speaks both MCP Streamable
  HTTP and stateless MCP `2026-07-28`. Accepts a dev-host machine bearer token
  (full 12 tools: `subscriptions_*`, `notify`, `status_*`, `memory_*`) or a
  configured device `upload_token` (`device:<name>.<sig>`, 10 tools without
  `status_set` / `status_clear`).
- `GET /v1/memories[?q=]`, `GET|PUT|DELETE /v1/memories/{key}`: the
  agents' shared memory (machine token of a dev host, one in
  `dev_hosts`; worker/src/memories.rs, rocky-prism/src/memories.rs,
  table `memories`). It is the owner's, tied to no chat thread or harness
  session. A key is letters, digits, `.`, `_`, `-` and `:` (at most 128
  bytes). `GET ?q=` keeps the memories whose key, content or tags hold all
  the words (those found by key or tag first, then the newest). A memory is
  `{key, content, tags, version, verifiedAt, updatedAt, sourceAgent}`.
  Writes are verify-first: `PUT` takes `{content, tags?, expectedVersion?,
  sourceAgent?}`, where `expectedVersion` is the version the agent read and
  checked; without it the key must be new (`201`). A missing or stale
  version answers `409` with `current`, the memory as it is now, to verify
  before writing again; a successful write raises the version by one and
  sets `verifiedAt`. `DELETE` takes an optional `?expectedVersion=` (`409`
  when stale) and leaves a tombstone, so a re-created key's versions keep
  counting and a writer holding an old version can't overwrite it.
  `sourceAgent` is the machine, then `/<sourceAgent>` when given (header
  `X-Prism-Agent` for a `DELETE`). One worker serialises its own writes;
  two workers accepting the same version before they sync keep the newer
  row everywhere
- `GET /health`, `GET /v1/health` (`503` only while the replica is
  incomplete; it reads nothing, so a busy database never delays it)

The owner's admin routes, what `prism pair` and `machines` call. The Go server ran these commands in its pod against PostgreSQL; the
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
- `GET /v1/rocky/admins`, `POST /v1/rocky/admins` `{root, people?,
  demote?}`: promotes worker pods and `prism host`s to Rocky admins ("Admin
  promotion").
- `GET /v1/rocky/sync` → `{pass: [{node, reconciled, pulled, pushed,
  refusedScopes, unsyncedScopes}], peers: [{node, connected,
  lastExchange}]}`: runs one Rocky sync pass and answers what it moved with
  each peer, and when each known peer last exchanged with this replica. A
  completed exchange with a node that pulled nothing and synced every scope
  means this replica holds everything that node held then: the check before
  a replica is retired (docs/rocky-v73-migration.md). `503` when the pass
  reached no peer.
- `GET /v1/rocky/mesh-leader`, `PUT /v1/rocky/mesh-leader` `{"leader": "lease" | "<machine>", "force"?: bool}`:
  reads or switches the replicated `mesh.leader` setting live (with
  `mesh.idle`); naming the current leader changes nothing.

Every other `/v1/*` route the phone and Mac use today becomes a read or a
request row.

## Which binary serves what

| | Rust |
| --- | --- |
| `prism run`, `report`, `ping`, `token`, `register-t3`, `register-t3-devices`, `register-t3-mcp`, the Mac app's subcommands | `prism` (`cli/`), packages.<system>.prism |
| `prism pair`, `machines` | `prism` in a worker pod, over the admin routes above |
| Admin promotion (`make-admins`) | `prism-worker make-admins`, the one-shot Job `deploy/jobs/rocky-make-admins.yaml` |
| The server | `prism-worker` (`worker/`), the image's entrypoint |
| `prism host` on a dev host | `prism-worker host`, which `prism host` runs in its place |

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
`PRISM_PUSH_TOKEN`, read from the configured file or environment at delivery.
A leading host without a token queues recent pushes. Events older than an
hour expire without posting. Whoever leads, the push of an owner's open
question (Prism's "launch again?" among them) stays pending without a token
as long as the question is open, and is posted once the token is back.

## Enrollment from fleet

Every device (the workers, `david-pixel`, the Macs, each dev host's `prism
host`) joins Prism's Rocky database with an online **invitation** from pod 0,
the device that created the database. There are no QR codes and no pairing.
A device redeems its invitation on its first start and reuses its data
directory after that. Each invitation gives full access to every table: there
are no permissions inside the database.

An invitation carries a label, which becomes the member's label in Rocky.
The labels name the device:

| Device | Label | How it gets its invitation |
| --- | --- | --- |
| Worker pod 1, 2, ... | `prism-worker-<n>` | It asks pod 0 itself on its first start (`POST /v1/rocky/invite`, below) |
| Dev host (`prism host`) | `prism-host-<machine>` | fleet, from pod 0; `PRISM_HOST_INVITATION(_FILE)` |
| Phone | `david-pixel` | fleet, from pod 0; the setting `rocky_provisioning` |
| Mac | its fleet host name | fleet, from pod 0; `rocky.provisioningFile` in the app's config |

The `prism-worker-` and `prism-host-` labels also mark who becomes a Rocky
admin ("Admin promotion"). The phone and the Macs stay ordinary members.

A Rocky release with a new replica format makes every device join again
with a fresh file. For Rocky beta.25 (format v73), that is
[rocky-v73-migration.md](rocky-v73-migration.md). Rocky beta.42 (format v74)
also changed the wire formats, so Prism started a new database on
david-server's host (`prism host create`):
[rocky-v74-migration.md](rocky-v74-migration.md). Rocky beta.43 (format v78)
did the same: [rocky-v78-migration.md](rocky-v78-migration.md).

### Commands

Invitations come from pod 0's admin route, with the admin token (derived from
`PRISM_EVENT_KEY`, "HTTP on prism.quickme.at"):

```sh
# In pod 0: an invitation for a device, redeemable for 30 days.
POST /v1/rocky/invite {"name": "prism-host-david-mb", "validForSeconds": 2592000}
# -> {"invitation": "...", "contact": "rocky://peer/..."}
```

`name` is the label. `validForSeconds` is 60 s to 30 days; without it Rocky's
default of ten minutes applies. fleet keeps a device's invitation in sops
until the device has joined: the phone's in `sops/prism-rocky.yaml`, each
Mac's in `sops/prism/<host>.yaml` (`rocky-provisioning`). An invitation not
redeemed in time has to be issued again. To re-enroll a device, wipe its data
directory and give it a new invitation.

### What each device gets

- **Workers**: pod 0 holds the database it created. Pods 1, 2, ... join on
  their first start: with `PRISM_WORKER_NODE` not ending in `-0`,
  `PRISM_WORKER_PEER_DOMAIN` and `PRISM_EVENT_KEY` set, a pod asks pod 0 for
  an invitation labelled with its name (`POST /v1/rocky/invite`), joins, and
  registers its own contact back (`POST /v1/rocky/peers`).
  `PRISM_WORKER_INVITATION(_FILE)` gives a worker its invitation by hand
  instead. Every worker gets the same `PRISM_WORKER_PEERS` (or
  `PRISM_WORKER_PEERS_FILE`): the in-cluster contacts of all workers and the
  dial-only contacts of every phone and Mac, separated by whitespace. A
  worker skips a contact it can't read. Rocky syncs only with peers it
  knows, so a device missing from this list can dial the workers but its rows
  never reach them (and theirs never reach it); adding a device means
  updating this list and restarting the workers. The registered `prism
  host`s are the exception: every worker adds their contacts by itself
  ("prism host"). The data directory (`PRISM_WORKER_DATA`) must persist (a
  StatefulSet volume). A worker that loses it must join again as a new node:
  enrolling the same node again on an empty volume restarts its Rocky author
  log from the start, which can fork its own old log, so that its operations
  never apply anywhere. Unlink the old node afterwards (`POST
  /v1/rocky/unlink`).
- **Dev hosts**: `PRISM_HOST_INVITATION(_FILE)` on the first start of `prism
  host`, and `PRISM_HOST_PEERS(_FILE)`, the first peers to dial ("prism
  host").
- **The phone**: the settings `rocky_provisioning` (its invitation) and
  `rocky_peers` (the workers' `wss://` contacts, one per line), written over
  USB by `prism-phone-enroll` (docs/android-enrollment.md).
- **The Macs**: `rocky: {"provisioningFile", "peers", "clusterMachine"?}` in
  the app's config (`--config FILE`, from fleet's activation); the file
  holds the invitation and only the owner reads it.

The apps open through the same `rocky-prism` call as the worker:
`PrismClient::open_invited_with_peers(directory, invitation, network,
peers)` on every start. With the invitation the replica joined with, it
opens the replica (or finishes an unfinished join). It turns on Rocky's live
sync when a network is attached. A different invitation re-enrolls the
device without clearing its directory in place:

1. It records the invitation's digest in `<dir>-invite-stage/joining`
   (synced) before Rocky is called.
2. It joins in `<dir>-invite-stage/replica`, reopens it there, and writes a
   synced `ready` marker holding the same digest.
3. The old replica moves to `<dir>-invite-backup`, and the staged replica
   moves into place. Each rename is synced.
4. The backup goes, then the staging.

The next open with the same invitation checks the installed replica first.
If `<dir>` already holds that invitation's replica, a stop cut the cleanup
after the swap short, and the backup and staging go without another join.
Otherwise it picks up a stop at any step, since Rocky may have spent the
invitation by then. Before `ready`, it resumes the staged join. After
`ready`, it finishes the swap. A failed attempt keeps its staging for the
same reason.

The next open with another invitation clears staging that is still joining.
It deletes nothing that is `ready`: if a swap to that invitation stopped
halfway and the backup belongs to the invitation presented now, as when an
operator goes back to the old one, the backup moves back into place.

The names are fixed, so nothing leaks. The volume needs room for two
replicas while this runs.

Every digest file (`prism-invitation.sha256`, `prism-joining`, `joining`,
`ready`) is written whole: to `<name>.tmp`, synced, renamed into place, and
the directory synced. One that is empty or cut short anyway (written in
place by an older Prism, or damaged) is unknown: never a match and never a
valid marker. A replica whose digest is unknown opens in place and is not
re-enrolled on a guess. A whole `prism-joining` restores its digest.

A replica with no digest and no `prism-joining` at all is what an older
Prism left when it stopped between Rocky's join and writing the digest.
Before re-enrolling such a directory, Prism asks Rocky to open it in place,
and Rocky's error kind decides:

- It opens: an installed replica whose invitation is unknown. It opens in
  place with any invitation, and no digest is guessed.
- `JoinUnfinished` (Rocky's own join intent is there): the join resumes in
  place with the invitation presented.
- `NoDatabase` or `UnsupportedGeneration`: no current replica, so it
  re-enrolls through the staged join above.
- Any other failure is returned, and nothing is staged.

An
unknown `ready` counts as ready only next to this invitation's `joining`.
With an unknown `joining`, the staged replica's own digest decides. A
staged replica whose invitation stays unknown is kept, and re-enrolling
then needs a person to remove the staging.

A worker with a configured invitation (`PRISM_WORKER_INVITATION(_FILE)`)
opens in place the replica that invitation joined, or one whose digest is
empty or cut short (logged), resumes in place a join
with it that a stop cut short (its `prism-joining` record names that
invitation, or only the person key is there), or joins into an empty data
directory. A join staged in `/data/prism-invite/replica` for another
invitation then goes so it can't block that replica. A replica moves to
`/data/prism-old-<unix seconds>` intact. A join Rocky never finished is no
replica: its `identity.join.json` is still there, and Rocky, asked to open
it, reports `JoinUnfinished` by its error kind. It is removed with the
staging and takes no aside slot. One whose join Rocky did finish, with its
intent left behind by a stop, opens, so it moves aside as a replica.

Otherwise (another replica, a staged join, or a recovery in progress in
`/data/prism-rejoin`), `install_configured_invitation` joins in
`/data/prism-invite/replica` and verifies the join while every existing
replica stays where it is. A staged join Rocky never finished (its
`identity.join.json` is still there) is resumed over in place with the
configured invitation, as Rocky replaces another invitation's unfinished
join itself. A staged join whose digest is empty or cut short is resumed
the same way, and its whole `prism-joining` restores the digest. A staged
replica of another invitation moves to `/data/prism-old-<unix seconds>`
intact before the join. If Rocky had finished the staged join and a stop
left its intent behind, opening it records the other invitation. That
replica then moves aside and the configured join runs again in the same
start.

Only once the join is verified do the recovery (journal and replacement
included) and the replica in `/data/prism` move to
`/data/prism-old-<unix seconds>`, never deleted, and the new replica into
place. Before anything moves, the replicas this sets aside (the one in
`/data/prism`, a recovery, and a staged replica of another invitation)
are counted. When they would take the total past three, the start stops
and keeps every replica where it is. An empty `/data/prism` is removed
rather than set aside, so it never counts against that limit. A failed
join keeps its staging for the next start, and a stop at any point resumes
from the verified staged replica without asking the issuer again.

One exception to the limit: when `/data/prism` already holds the
configured invitation's replica, a recovery it supersedes, or a replica
staged for another invitation, still moves aside. That is a rename of what
is already on the volume and adds no disk. The start logs when more than
three replicas are set aside, and an operator deletes the ones nobody
needs by hand.

Before calling Rocky, a first join records Prism's intent in the directory
(`prism-joining`, holding the invitation's digest). Rocky writes its
bootstrap SQLite files before its own join intent, so a join cut short in
between leaves a directory Rocky reports as `NoDatabase`. With that record,
Prism treats such a directory as an unfinished join and retries it in
place. Once Rocky opens the replica, the record's digest becomes the
invitation digest (`prism-invitation.sha256`, synced) if a stop came
between Rocky's join and Prism writing it. Then the record goes, so the
spent invitation keeps opening the replica.

Without an invitation the worker opens or creates a database of its own
(pod 0, local runs and tests). A `prism host` never does: without an
invitation and without a joined replica it stops with an error, since a
database of its own would sync with nobody.

### A replica Rocky won't open

Prism classifies open failures by Rocky's typed `ErrorKind`.
`UnsupportedGeneration` identifies an older replica format (`OldReplica`).
`is_broken_replica` identifies divergence (`BrokenReplica`). A replica that
Rocky repairs during open continues normally.

`is_broken_replica` is true only for `ErrorKind::ReplicaDiverged` (Rocky
v0.1.0-beta.28, code `replica_diverged`, never retryable), raised only when
open-time verification finds a replica contradicting its own history. That
includes replicas broken by Rocky's own upgrade bugs, which a later Rocky
release may open again, so the directory is set aside and never deleted.
The classifier keys on that kind alone, never on the generic `Storage` kind
(which real I/O and SQLite failures share), on `Rejected` (which a peer's
rejected message shares) or on error message text. beta.28 also repairs
identity ledgers that beta.25 and beta.26 left below their history while
opening, so those replicas open normally instead.

Rejoining makes the pod a new Rocky device. Writes the old replica had not
synced to another peer are not carried over: they stay only in the
set-aside directory.

Pod 0 can install the owner device prepared by `prism-worker link-owner`.
Otherwise it stops with the open error. When `PRISM_WORKER_INVITATION` or
`PRISM_WORKER_INVITATION_FILE` is set and opening with that invitation
fails with `OldReplica` or `BrokenReplica`, startup asks for a fresh
invitation and keeps the existing replica in place.

Other pods recover as follows:

1. Take the provisioning lock and open any existing non-empty replica. A
   missing invitation hash is insufficient to identify an unfinished join.
   Automatic initial joins use an empty directory or a positively identified
   interrupted enrollment.
2. Check `/data/prism-rejoined` for a successful automatic swap in the
   past 24 hours. Investigate a repeat failure before clearing the marker.
   Startup also refuses recovery if three replicas are already set aside.
   It logs their names, count, and total size for manual cleanup.
3. Check the volume's available space. It must cover the current data
   directory's logical size, plus the greater of 128 MiB or 25% of that
   size. The replacement and the current replica share the volume while
   recovery runs.
4. Obtain an invitation from pod 0 (`POST /v1/rocky/invite`, up to five
   tries), then recheck available space. Join and verify that the new replica
   reopens in `/data/prism-rejoin/replica`. A failed join removes only that staging
   directory and leaves the active replica in place.
5. Persist the swap journal, move the old replica to
   `/data/prism-old-<unix seconds>`, and install the verified replacement.
   Startup can resume the swap without an event key and restores the
   original if the replacement fails to reopen at its final path. An
   invalid journal or a missing journal with ambiguous staging leaves all
   replica directories in place. Staging that holds only the preparation
   marker's temporary file (a stop while writing it) is discarded. A
   rollback syncs the volume directory before it retires its journal, even
   when an earlier start already moved the original back. After the swap, startup persists its
   timestamp before retiring the journal and restores Android releases.

Nothing deletes a set-aside replica. Keep them for diagnostics, and because
a later Rocky release may open a replica broken by a Rocky upgrade bug
again, with its unsynced writes. Only an operator removes them.
After a follower rejoins, use `prism-worker make-admins` to restore its admin
role if needed (see [Admin promotion](#admin-promotion)).

### Peers: contacts, apart from the invitation

An invitation lets a device join, but names no one to sync with afterwards.
Rocky syncs only with the peer contacts it lists (`PrismClient::add_peers`;
a contact is `rocky://peer/...`, pinning the node it leads to and its
address). The lists, by device:

- **Workers**: `PRISM_WORKER_PEERS(_FILE)` on every start, the same list for
  every pod. A pod that joins by itself registers its in-cluster contact with
  pod 0 (`POST /v1/rocky/peers`), so scaling out needs no edit to the list.
- **Dev hosts**: `PRISM_HOST_PEERS(_FILE)` seeds the first peers; after that
  every host and every worker adds every registered host's contact itself
  ("prism host").
- **Phone and Macs**: `rocky_peers` / `rocky.peers` (hosts' `tcp://<NetBird
  address>:7411` contacts and, until they are taken out, the workers'
  `wss://` contacts). While the replica is open, `rocky-prism`'s
  `HostPeerSync` adds every registered host (`prism.host.<machine>`) as it
  registers. It keeps one contact per node: a host's current registration
  wins over a configured contact for the same node, at every open too, so a
  host that moved keeps its new address across restarts even while the
  configuration still names the old one. A changed registration is added
  again, and Rocky replaces that node's route.

  It only adds; it never removes a peer. The peer the device joined through,
  peers added by hand, peers Rocky learned on its own, and retired or
  forgotten hosts all stay. A retired host's peer only costs failed dials
  under Rocky's backoff; cleaning those up is a later change (or remove the
  peer by hand). A failed add that Rocky marks retryable (`Busy`, a conflict)
  is tried again after a backoff (1 s, doubling to a minute); only a contact
  Rocky refuses for good is skipped, until it changes. Peer changes are local
  settings, never Rocky's replicated history, and an idle replica reads and
  writes nothing.

  The apps only dial (`rocky_tcp::Options::dialer()`), advertising no route,
  so no host or worker has a route to them and none tries to dial them; their
  links carry the sync both ways. Workers and hosts skip an app's old contact
  (route `tcp://127.0.0.1:9`, from before the apps only dialed) in
  `PRISM_WORKER_PEERS` / `PRISM_HOST_PEERS`, so those entries can go.
  Rocky offers no way to drop just that route from a peer it already saved:
  `remove_peer` would also keep the app from being learned again.

A contact changes only with the device's node (a new replica) or its
address.

### Not done yet

- Seeding: an enrolled device seeds nothing, because each device would seed
  its own copy and every copy would sync.
- Revoking a device needs the root key and a running device. There is no
  command for it yet.

## Sealing

Sealing is Rocky's own work (the workspace `Cargo.toml` pins its version);
there is no coordinator. A host can leave routine seals to the other admins
(`PRISM_HOST_ROUTINE_SEALS=off`).

Rocky prunes synced history only behind a seal. A replica that never seals
keeps every operation since the database was created. Each Rocky transaction
locks the whole replica, so transactions get slower as history grows, until
they time out. Before sealing worked, a replica's history passed a gigabyte.

- **Who seals.** A seal is signed by an admin or an issuer; any other device
  can't sign one. Routine seals (`seal_routinely`, on every sync pass) run
  only on an admin: it seals the followed tip once 128 replayed transactions
  are unsealed. Every replica, the Mac and the phone included, receives the
  seals by sync.
- **Who doesn't.** With `PRISM_HOST_ROUTINE_SEALS=off` a host makes no
  routine seals, for one that seals late: its seal can win over newer ones of
  the other admins, which then start again from a seal, and a retired
  identity's changes that still wait on a replica are rejected there for good.
  At least one admin must keep sealing.
- **No quorum.** A seal needs no vote or acknowledgment. When several
  devices seal the same tip, every replica picks the same winner by
  precedence: Owner over Trusted over Issuer, then the lowest seal ID.
- **Retention.** A replica keeps at most 64 MiB of history and 65,536
  handles. Past that Rocky answers `HistoryFull` (not retryable): it refuses
  local commits and incoming sync until history is pruned. A member device
  raises `AlertKind::HistoryNearLimit` at three quarters of the limit and
  clears it below half.
- **Pruning.** Only compaction prunes, and it runs only on admin and issuer
  replicas. From Rocky beta.23 (#109) Rocky runs automatic routine compaction
  and disk reclamation on admins, in addition to compacting after member
  changes (revocations, key epochs) and schema publications; Prism never asks
  it to.

Every worker pod and every `prism host` is promoted to a trusted admin
("Admin promotion"), so each seals its own history while the cluster or a
host is away, unless the host has `PRISM_HOST_ROUTINE_SEALS=off`. Prism
never asks a host to compact, but Rocky does on every
admin, hosts included, after member changes such as a promotion or
demotion; otherwise the host only watches its replica against the retention
limit (`PRISM_HOST_COMPACT_PERCENT`, "prism host"). Partition tests
(`worker/src/host.rs`) cover a host and pod 0 sealing apart, with and
without pod 0 compacting, and two hosts sealing against each other: every
write on any side must end on every replica with no trouble left, or the
test fails.

Since every replicated write stays in every replica's history (phones
included) until a compaction, and routine seals don't compact, nothing in
the mesh writes on a timer: registrations change only when a host's
contact, node, aliases or health URL do, liveness is probed and kept in
memory, and the leader's mark changes only with the leader. A test runs an
idle mesh (pod 0 and three hosts) for a simulated hour and requires under
50 KB of history growth; it measures 0 bytes, against about 2.4 KB for one
registration change.

The earlier coordinated sealing (the `coordinate` command, the
`/v1/rocky/trust`, `/v1/rocky/coordinate` and `/v1/rocky/seal` routes, the
`PRISM_ROCKY_COORDINATOR_*` variables and its one-shot Job) is gone.

## Admin promotion

Owner decision of 2026-12-01: every worker pod and every `prism host` is a
Rocky admin. Which members those are comes from their invitation labels,
`prism-worker-*` and `prism-host-*` (`ADMIN_LABEL_PREFIXES`,
`worker/src/admin.rs`). The phone and the Macs stay ordinary members.

Only members with a live (linked) device are promoted. A replaced pod or
host (its PVC or data directory rebuilt) leaves a person with no device,
and such admins are demoted again, so rebuilds don't fill Rocky's 32 admin
places. So is a host the leader forgot (`prism.retired.<machine>`, "prism
host"): it is never promoted again, and once demoted (which ends its Rocky
identity and devices) its mark is cleared. The owner and the asking
device's own person are never demoted.

Making or ending an admin takes the database's root key (the 24-word phrase
in the `prism-root.key` of the replica that created the database), and only
an admin replica can ask Rocky to do it. The worker serves two routes for this on its internal edge port (8081,
`PRISM_WORKER_EDGE_BIND`), which no Service or ingress exposes (the job
reaches it by the pod's name in the headless `prism-worker` Service), so the root key never
passes through prism.quickme.at. They take the admin token, derived from
`PRISM_EVENT_KEY`; the root key is the real gate.

| Route | Does |
| --- | --- |
| `GET /v1/rocky/admins` | `{self: {person, node, admin, owner}, pending, stale, superseded}`: this worker's own standing, and (on an admin) the persons of the live pods and hosts that aren't admins yet, of the gone ones that still are, and of the replaced ones (a later member carries the same label: a pod or host that joined again); all three are `null` on a worker that can't list the members. A superseded person is never pending; it is stale only once its devices are gone. |
| `POST /v1/rocky/admins` `{root, people?, demote?}` | Without `demote`: promotes `people` (hex person keys), or without them every pending pod and host, and then demotes every stale and retired one and finishes the retired hosts. With `demote`: demotes exactly those persons first (which ends their Rocky identities, their devices with them), then promotes `people`, or every pending pod and host not in `demote`, and demotes no one else; a person in both is `400`. Answers `{promotions, demotions, unlinked}` (`unlinked`: the retired machines now gone from the mesh), each `[{person, outcome, error?}]`, `outcome` being `promoted`, `alreadyAdmin`, `demoted`, `notAdmin`, `unknownPerson` or `refused` (with Rocky's `error`). One refusal doesn't stop the others. A text that isn't a root key phrase is `400`; a worker that isn't an admin answers `403` `not_admin`. |

`prism-worker make-admins <worker url> [person...] [--demote <person>...]`
calls the `POST` route (`http://<pod>:8081`). It reads the root key phrase
from `PRISM_ROOT_FILE`, more persons to demote from `PRISM_DEMOTE_FILE` if
that file exists (separated by whitespace, commas or lines; `#` comments),
and derives the admin token from `PRISM_EVENT_KEY(_FILE)`, prints the
answer, and fails if the worker answers an error or refuses a promotion or
demotion.

A pod or host that joined again (a new replica file) is a new person under
its old invitation label, and its old device stays linked until it is
unlinked. Plain `make-admins` never promotes the old person, but doesn't
demote it either, and Rocky refuses to unlink an admin's device: name the
old persons in `demote` (the Job's Secret takes them as its `demote` file).
Demoting an admin ends its identity, its devices with it, so its old
nodes need no unlink (and Rocky refuses one); unlink only the old nodes of
persons that were never admins.

`deploy/jobs/rocky-make-admins.yaml` runs it once against an admin replica
(it names pod 0, which holds the owner's device, an admin from the start), with the
root key from a short-lived Secret, `prism-rocky-root`. It is not part of
`deploy/kustomization.yaml`, so Argo CD never runs it. Apply it by hand after
a pod or a dev host joins, filling in the worker image digest; the file's
header has the commands. The Secret is created owned by the Job, so
Kubernetes deletes both ten minutes after the Job ends, whether it
succeeded or not. Running it again changes nothing for those already
promoted; a finished Job of the same name starts nothing when applied
again, so delete it first.

The root key is never stored, logged or returned. The worker lends it to
Rocky for the one call. Its log and its answer list only each person and
the outcome, and a rejected root key's error doesn't repeat the text.

## prism host

`prism host` runs a dev host's part of the Prism mesh until SIGTERM or
Ctrl-C (`worker/src/host.rs`, `rocky-prism/src/hosts.rs`). The mesh is a
decentralized version of xAI's Grok Bot: each dev host's T3 with its agents
is one bot, on the owner's own machines rather than in one vendor's cloud.
You address a host from any device, and that host's own agent answers in
place. Prism's replicated threads and requests carry the messages between
the hosts and you, so the hosts keep working while the cluster is down, with
no central service in between.

`prism host` takes no arguments; `prism host check` prints the host's check
("Its own health"). The CLI has no Rocky in it, so it runs `prism-worker
host` in its place (`PRISM_WORKER`, default `prism-worker` on `PATH`). Its
settings are environment variables:

| Variable | Use |
| --- | --- |
| `PRISM_HOST_MACHINE` | Required: this machine, fleet's host name (a DNS label). |
| `PRISM_HOST_ALIASES` | Other names requests may use for it, separated by commas or spaces. `cluster`, `auto` and the machine's own name are refused at start; only aliases the workers' published config lists for this machine are registered (the others are logged and left out). |
| `PRISM_HOST_DATA` | The replica's directory (default `./local/prism-host`). |
| `PRISM_HOST_INVITATION(_FILE)` | The invitation for the first start, labelled `prism-host-<machine>` ("Enrollment from fleet"). |
| `PRISM_HOST_PEERS(_FILE)` | Contacts to dial on every start, separated by whitespace: the workers' and other hosts'. |
| `PRISM_HOST_BIND` | The Rocky TCP listener (default: the host's NetBird address and `127.0.0.1`, port 7411). An explicit value selects one bind address. A wildcard such as `0.0.0.0:7411` requires an explicit value and logs a warning. |
| `PRISM_HOST_NETBIRD_ADDRESS` | Override the detected NetBird IPv4 address for the default binds and advertised addresses. |
| `PRISM_HOST_ADVERTISE` | The contact's address (default `tcp://<NetBird address>:<port>`, an address so no peer depends on NetBird's DNS). |
| `PRISM_HOST_HEALTH_BIND` | HTTP API listeners, including `GET /health` (default: this host's NetBird address and `127.0.0.1`, port 7412). Accepts a comma-separated list. An explicit wildcard binds every interface, logs a warning, and always serves `/health` only. |
| `PRISM_HOST_APK_STORE` | Where uploaded APKs are stored: `relay` (default during rollout, passes uploads to `PRISM_HOST_CLUSTER_URL` so `stored_on` names a worker pod) or `local` (stored on this host once every serving worker can relay from hosts). |
| `PRISM_HOST_CONFIG` | The HTTP API settings file (default `/etc/prism/config.json`). Its `machines.<name>.prism_url` entries are the only addresses this host fetches other hosts' APKs from. |
| `PRISM_EVENT_KEY(_FILE)` | The worker event key from fleet. Machine tokens and admin tokens work on both servers. |
| `PRISM_HOST_MACHINE_TOKEN(_FILE)` | This host's own machine token (fleet's `token_file` in `/etc/prism/client.json`). Without the event key, the host accepts this exact token as itself on its machine, dev-host and memory routes. The Prism SDK on the host uses those routes, and every other token gets 401. A token issued for another machine name is ignored. A dev host never needs the event key, which can mint every machine's token. |
| `PRISM_HOST_HEALTH_URL` | The health URL it registers for others to probe (default `http://<NetBird address>:7412/health`; the `<machine>.netbird.cloud` name is registered beside it for people to read only). |
| `PRISM_HOST_T3_ORIGIN` | This host's T3 (default `http://127.0.0.1:3773`). |
| `PRISM_HOST_T3_TOKEN(_FILE)` | A full-access T3 MCP session: launches, follow-ups, stops, alert fixes, questions, and local T3 scans. |
| `PRISM_HOST_T3_TOKEN_EXPIRES_AT` | Optional Unix expiry timestamp for the host's MCP credential, for expiry reminders. |
| `PRISM_HOST_T3_CLIENT_TOKEN(_FILE)`, `PRISM_HOST_T3_ENVIRONMENT` | A T3 client API session and its environment ID, for scanning and answering approvals. |
| `PRISM_HOST_T3_CLIENT_TOKEN_EXPIRES_AT` | Optional Unix expiry timestamp for the host's client credential, for expiry reminders. |
| `PRISM_HOST_ROUTINE_SEALS` | `off`: this host leaves routine seals to the other admins ("Sealing"). |
| `PRISM_HOST_COMPACT_PERCENT`, `PRISM_HOST_RETENTION_BYTES`, `PRISM_HOST_RETENTION_HANDLES` | When the replica counts as under retention pressure: its files at 75% (default) of 64 MiB (default; 65,536 handles), Rocky's limits. |
| `PRISM_HOST_HISTORY_LIMIT_BYTES` | How much history Rocky keeps before it refuses writes, instead of its 64 MiB. Rocky seals by size at a quarter of it. Set `PRISM_HOST_RETENTION_BYTES` to the same value, or the host still reports pressure at 75% of 64 MiB. |
| `PRISM_ROCKY_STATUS_EVERY` | As for a worker ("Rocky's own status"). |
| `PRISM_HOST_ADB_DEVICES` | adb to the owner's devices (below): the devices, a JSON list. Without it, the host keeps no adb. |
| `PRISM_HOST_ADB`, `PRISM_HOST_ADB_PORT`, `PRISM_HOST_ADB_DIR` | The adb binary (default `adb` on `PATH`), the adb server's loopback port (default 5037, the host's own; 5038 with a key of its own) and the directory for `status.json` (default `<PRISM_HOST_DATA>/../adb`). |
| `PRISM_HOST_ADB_KEY_FILE`, `PRISM_HOST_ADB_SERVER` | The devices' key, copied to `<PRISM_HOST_ADB_DIR>/home/.android/`: pairing pairs it through a short-lived adb server on port 5039 (the host's shared server would pair its own key). With `PRISM_HOST_ADB_SERVER=own`, the host runs an adb server of its own with it (port 5038, no USB) in place of the shared one. |
| `PRISM_HOST_SHIZUKU_RELAY_TOKEN(_FILE)` | The relay token that reads the topic `prism-shell` (the user `shizuku-bootstrap`). Without it, the devices are checked on a timer only. The relay's URL comes from a device's settings (`relay_url`), else `PRISM_HOST_SHIZUKU_RELAY_URL`. |

### adb to the owner's devices

`prism host` keeps the owner's Android devices connected on the host's own
adb server (`worker/src/shizuku.rs`, `127.0.0.1:5037`), so every tool on the
host sees them as it sees a USB device: fleet's `adb`, `agent-device` and
T3's device panel, the agents and the owner alike, from wherever the host
is. fleet gives that server the shared key (`ADB_VENDOR_KEYS`), which the
phone has paired and the TV has allowed, and no TCP keepalive, which would
keep the phone's radio awake; the devices' `adb_keys` list each host's own
key as well, since the shell server's endpoint asks for no particular key and
adb then offers the host's own. With `PRISM_HOST_ADB_SERVER=own` it runs an
adb server of its own instead (port 5038, no USB, no emulators, no mDNS
connections, the key only).

Each device in `PRISM_HOST_ADB_DEVICES` gets a keeper:

```json
[{"name": "david-pixel", "address": "100.123.37.9", "check": 1800},
 {"name": "flaty-linz", "address": "100.123.41.157", "start": 5555, "check": 300},
 {"name": "david-watch", "address": "100.123.37.9", "adbd": 5557, "shizuku": null,
  "pair": 5558, "abi": "armeabi-v7a", "retry_max": 3600}]
```

| Field | Meaning |
| --- | --- |
| `address` | its NetBird address (never taken from its messages) |
| `adbd` | adbd's TLS port when fixed (the watch's, through the phone's bridge, which leads to the shell server's endpoint while adbd doesn't listen); unset: the port its `down` reports, or the one the shell server finds |
| `shizuku` | the shell server's adb endpoint (default 15555); `null` without one |
| `start` | a plain adbd port used only to start the shell server (the TV's network debugging) |
| `pair`, `abi` | a fixed pairing port; the starter's ABI |
| `check`, `retry_max` | seconds between checks while connected (default 900), and the longest wait while nothing answers (default 900) |

It keeps one transport per device on the server, so that agent-device lists
each device once: wireless debugging (adbd over TLS) while the device has it,
else the shell server's endpoint on 15555, which is the way in on cellular
(`android/shizuku/README.md`). Beside adbd the endpoint is only probed (CNXN →
STLS), and connected only to find adbd's port. When the endpoint doesn't answer it starts
the shell server over adbd, behind a lock on the device so that only one
host runs the starter. It never runs `adb tcpip`, and it connects only to
ports that answer adb's CNXN with STLS (or to the fixed `start` port). A
`down` or `pair` on the relay topic `prism-shell` wakes the device's keeper
at once; a `pair` is paired by the first host to get there. Every minute it
looks for its transport on the local server only and reconnects it when it is
gone (an agent's `adb kill-server`); every `check` seconds it runs a command
through it, since without keepalive a dead one would otherwise stay
`device`, and looks for adbd's port again.

`<PRISM_HOST_ADB_DIR>/status.json` has, per device, the serial to use
(`serial`, and `transport`: `adbd`, `shizuku` or `start`), adbd's serial, the endpoint's while it answers,
adbd's port and the last start, pairing and signal. fleet's `adb` reads it to
give the devices their names, and `phone-adb status` prints it.

### HTTP API and client rollout

**Deploy order.** Workers first, then hosts; mixed versions are tolerated
only in that order, and nothing negotiates versions across them:

1. Merging a Prism change makes Prism CI pin the new worker image in
   `deploy/`, and Argo CD applies it.
2. The worker StatefulSet uses `updateStrategy: OnDelete`, so nothing
   restarts by itself: delete the worker pods one at a time (wait for each
   to be ready) so every pod runs the new image.
3. Only then does fleet repin the dev hosts to the new Prism (`prism host`
   and the `prism` CLI).

Why the order matters: an old worker cannot fetch an APK stored on a host
(see the APK steps below).
Transient effects in the window between steps 1 and 3 are accepted.

On port 7412 a host serves the machine and device routes listed under
"HTTP on prism.quickme.at", including public APK
downloads, phone settings updates and remote write. Its peers still get
`{machine}` from `GET /health`. The app's `GET /v1/health` reflects replica
readiness. The cluster still serves the `/rocky/<pod>` links,
Alertmanager's webhook and pod readiness.

A host serves the admin API only when both ends of the TCP connection use
loopback addresses. Any local reverse proxy in front of the listener must
exclude the admin paths, because proxied connections arrive from loopback. The
same admin token is required for pairing, machines, account limits, Rocky
contact, invitations, peers, members, unlink, link requests, link approval and
admin promotion. Run these commands on a dev host using
`http://127.0.0.1:7412`, or keep using the worker pod during rollout. An admin
request to the NetBird listener gets 403.

Fleet provides the event key (`PRISM_EVENT_KEY_FILE`) and `/etc/prism/config.json`
using the same JSON schema as the worker's `/config/config.json`, with URLs
reachable from the dev hosts:

```json
{
  "cluster_machine": "david-server",
  "netbird_domain": "netbird.cloud",
  "t3_web_port": 3774,
  "machines": {
    "david-server": { "aliases": ["server"], "t3_url": "http://100.64.x.x:3773", "t3_token": "T3_TOKEN_DAVID_SERVER" },
    "david-mm-linz": { "prism_url": "http://100.64.x.y:7412" }
  },
  "dev_hosts": { "david-tp": "100.64.x.x" },
  "android_publishers": ["github-actions", "david-mm-linz"],
  "devices": { "phone": { "key": "ssh-ed25519 ..." } },
  "metrics_url": "https://clickhouse.quickme.at",
  "metrics_user": "prism",
  "placement_log_url": "https://clickhouse.quickme.at",
  "telemetry_url": "https://metrics.quickme.at/api/v1/write",
  "telemetry_user": "prism"
}
```

It keeps dev-host, machine and publisher settings aligned with the workers;
omit optional URLs (`metrics_url`, `placement_log_url`, `run_records_url`,
`telemetry_url`) when not enabled. Only local fleet config is trusted: the host
never loads publisher allowlists, dev hosts or server connections from
replicated Rocky settings. Without `/etc/prism/config.json`, those features stay
off (safe defaults) and the host logs it once at startup until fleet renders the
file and the host restarts.

`dev_hosts` names the dev hosts and their NetBird addresses (100.64.0.0/10):
the machines whose agents may use the dev-host routes (the SDK's memory,
status and messages). It replaces the retired `publish` block. A config that
still has `publish` loads: its `publish.machines` stands in for `dev_hosts`
while `dev_hosts` is absent, and its other keys are ignored. The config the
leader publishes mirrors `dev_hosts` into `publish.machines`, so a worker or
host that predates the rename keeps reading it. Remove the fallback once no
config carries `publish`.

APK files live under `PRISM_HOST_DATA`. A server missing a file fetches it once
and verifies the size and SHA-256 against the release row before caching it.
It fetches only from addresses in its own fleet config, never from a
replicated row: a file stored on a host comes from that host's
`machines.<name>.prism_url` (`http://<NetBird address>:7412`, an origin
without a path), in the workers' `/config/config.json` and in every host's
`/etc/prism/config.json`. Without that entry a host asks the workers'
ingress (`PRISM_HOST_CLUSTER_URL`) and a worker fails the fetch; a file
stored on a pod comes from that pod by name. A host's registered health
URL is never used, so a replica that can write hosts or settings cannot
point a server's outbound request elsewhere. Rollout order for APK uploads:
1. Deploy updated worker images that can relay APKs from `prism host` peers,
   with `prism_url` set for every publishing host in the workers' config.
2. While any older worker still serves phones, keep `PRISM_HOST_APK_STORE=relay`
   (the default): host uploads are forwarded unchanged to
   `PRISM_HOST_CLUSTER_URL` so `stored_on` names a worker pod that older workers
   can resolve. The host checks the `Content-Length` (at most 200 MiB) before
   it forwards anything and never forwards more than that.
3. Once every serving worker supports host relay, set
   `PRISM_HOST_APK_STORE=local` on dev hosts to store uploads locally.
4. Before slice 2b's step 12 scales the workers to zero
   (`docs/proposals/agent-platform.md`), every channel's current APK (each
   package with a release row, `at.quickme.prism` and the others) must be
   host-backed: a host-stored release (uploaded with `local`, so the release
   row's `stored_on` names a host whose `prism_url` every host's config
   lists), or a verified copy on every host that will serve phones (a
   release a pod stores is fetched through the workers' ingress, which is
   about to go). Check each package on every such host; a peer fetch is
   answered only from the host's own disk. The check downloads that copy
   and compares its SHA-256 with the release row's, so it passes only when
   the host holds exactly the published APK, not merely some answer:

   ```sh
   host=http://<host>:7412 pkg=<pkg>
   rel=$(curl -fsS "$host/v1/android/release?package=$pkg")
   code=$(printf '%s' "$rel" | jq -r .versionCode)
   want=$(printf '%s' "$rel" | jq -r .sha256)
   got=$(curl -fsS -H 'x-prism-peer-fetch: 1' \
     "$host/v1/android/release.apk?package=$pkg&versionCode=$code" | shasum -a 256 | cut -d' ' -f1)
   [ -n "$want" ] && [ "$got" = "$want" ] && echo "$pkg $code: ok" || echo "$pkg $code: MISSING or WRONG ($got)"
   ```

   For a host that fails the check (a 404 makes `curl -f` fail, so `got`
   is the hash of nothing), download the APK through that host once
   without the header (it fetches, verifies and keeps the copy) and check
   again, or publish the next version with `PRISM_HOST_APK_STORE=local`.
   Scaling to zero before every check passes leaves phones on that channel
   without updates.

Fleet opens TCP 7412 on each dev host's NetBird interface and renders
`/etc/prism/client.json`. During transition, include both `"url"` (used by older
readers) and
`"urls"` (the ordered failover list used by `prism`):

- Dev hosts (local host API):
  ```json
  {
    "url": "http://127.0.0.1:7412",
    "urls": ["http://127.0.0.1:7412"],
    "token_file": "/run/secrets/prism-token"
  }
  ```
- Other fleet machines (dev hosts' NetBird addresses in preferred order):
  ```json
  {
    "url": "http://100.64.x.1:7412",
    "urls": ["http://100.64.x.1:7412", "http://100.64.x.2:7412"],
    "token_file": "/run/secrets/prism-token"
  }
  ```

`prism` tries the next URL only when the connection to one failed before
any byte of the request was sent (refused, unreachable, no DNS, connect
timeout). A POST (`prism run`'s report, `prism notify`) is
never sent again once it may have arrived: a timeout after sending is
reported as an error, because behind the workers' ingress a resend can reach
another pod, and the `Idempotency-Key` it carries is deduplicated only in one
server's memory. Only 429 is retried: Prism answers it only before it
writes anything (too many open events, or Rocky busy before the report's
first write). A 503 or any other 5xx may follow a write (an `ok` report ends
duplicate episodes in separate writes), so it is reported, never resent; a
resend with the same `Idempotency-Key` gets that answer again. GET, PUT and
DELETE are retried on the server that may have taken them, after a 5xx too.

The legacy single `"url"` key still works. T3 no longer syncs placement
with Prism (docs/placement.md). The pod leader continues
to push the alerts opened or ended by hosts. Health probes
perform no replicated writes.

### The replica and the mesh

The host holds a full Rocky replica, joined once with its invitation like a
worker pod. It never creates a database of its own: without an invitation
and without a joined replica it stops with an error. By default, Rocky
listens on the host's NetBird address and loopback. Only the NetBird address
is advertised to peers. Address detection prefers NetBird's interface
(`wt0` or `nb-wt0` on Linux, `utun100` on macOS) and falls back to the
first address in `100.64.0.0/10`.

The host registers itself in the replicated `settings` table as
`prism.host.<machine>`: its machine name, aliases, Rocky contact and node,
its health URL, whether it runs requests (it has a T3 MCP session), and when
it first registered (`registeredAt`). It checks every minute, but writes the
row only when one of these changed; there is no heartbeat. Rocky syncs only
with the peers it lists, so every host and every worker adds the contact of
every registered host it hasn't added yet, once a minute. Only the first
peers come from `PRISM_HOST_PEERS`; the hosts find each other through the
replica, and the replicas keep syncing with each other while the cluster is
unreachable.

### Liveness: probes, never writes

Each host serves `GET /health` on its NetBird address and `127.0.0.1`, port 7412,
in a task of its own, so nothing the host runs can hold it up (a wildcard bind
only when `PRISM_HOST_HEALTH_BIND` says so). It answers `{machine, scans, runs}`:
`scans` lists what this binary scans and answers itself (`t3` with an MCP
session, `approvals` with a client session; left out by a binary from before
P10 step 6, and while the leader's published config doesn't hand hosts their
scans, see "Local T3 scans"); `runs` lists what it can run of what it holds
besides agents and follow-ups, whatever the config says (`fixes`,
`fixes-anywhere` and `questions` with an MCP session, `approvals` with a client session; a binary
from before P10 step 6 says nothing and runs only agents and follow-ups).
Probers keep both in memory with the answer; neither is registered in the
replica. A host with a config file also answers `leading`: it runs the
leader's work when `mesh.leader` names it. A host also answers its live
`load` (see "Workload records and host load"), which probers keep in memory
(`PrismClient::host_load`) like `scans`.
Every worker pod and every host probes every registered host every 30 seconds;
the phone and the Macs probe a host when they need to know (before writing a
request for it, a fix or an answer that may go to it, and before taking one
over). For a fix the phone probes every host the fix may run on (the alert's
machine's, or each SSH runner's) at once; for a question or approval answer,
the host of its T3. So a phone with nothing probed yet and the cluster down
still writes them pre-claimed for a live host, which reads only its own
claims. Each keeps what it found in its own
memory (`rocky_prism::HostLiveness`) and writes nothing. To that process a host
is **live** when it answered within two minutes and **down** once every
probe in a two-minute interval has failed. If the probes lack that evidence,
the host is **unknown**. An unresolved name is unknown. A no-route error
to a NetBird IP counts as a failure when the prober's NetBird interface has
an address and another host answered in the current or previous probe
round. Worker pods route through their nodes and use the other host's
answer as evidence that the route works. Each probe has two seconds for
name lookup, connection and response.

Rocky's own per-peer status couldn't stand in for the probes on beta.16:
its last exchange moves only when a link opens or an inbound sync runs, and
an idle link has no keepalive, so a host that lost power can look connected
for long. It does veto false "down" calls (a host Rocky recently heard from is
never treated as down) and serves the handover (below), where only a recent
receipt matters.

The leader records when a host stopped answering
(`prism.down.<machine>`, one write per outage, cleared when it answers
again). It writes the mark after an hour of failed probes or an hour
without an answer when probes are inconclusive, provided Rocky saw no
activity from the host in the last two minutes. Thirty days after the
recorded time, it forgets the host if Rocky saw no activity from its node
throughout that window, another host is live, and the leader's Rocky peer
view is healthy. This also applies if every probe was inconclusive. Removing
the registration stops new requests and peer discovery for the host. Its node
is kept as `prism.retired.<machine>`. Rocky lets nobody unlink an admin's
device and only the root key demotes, so the next `make-admins` run demotes it,
which ends its Rocky identity and devices: it frees its admin place and stops
being a peer everywhere, and the mark is cleared. A host that comes back and
registers or answers again clears `prism.retired.<machine>`, and `make-admins`
never demotes a currently registered node. A host that never became an admin is
unlinked by the leader at once.

### Requests for a host: `host:<machine>`

A request addressed to a registered host is written already claimed as
`host:<machine>`, with `claimed_at` equal to `requested_at`. Pre-claimed are:

- a new agent whose target is a live host's name or one of its aliases (any
  case, with or without `@`), unless its project is `auto`: picking the
  machine or project takes the workers' text generation, so that request
  stays the leader's and the leader hands it off once chosen, rewriting
  target, project and claim (`host:<machine>`) in one write. A target
  `auto` with a project on one machine (`host:<machine>/<id>`) goes to that
  machine's host first, which picks the machine ("The machine of an `auto`
  agent" below): the phone picks a new thread's project itself, so its
  request skips the leader;
- a follow-up or stop for an agent whose T3 is a live registered host;
- an approval answer for an approval whose machine's host is live to the
  writer and says `approvals` in `/health`;
- a question answer for a question whose T3's host is live to the writer
  and says `t3`;
- an alert fix, for the least busy host, which may hand it on (by the `load` in `/health`: a
  lightly used machine first, then the biggest, then the least loaded) that
  is live to the writer, runs requests, says `t3` and `fixes`, and whose T3
  has the project the fix works in: `t3_workspace`'s for a cluster alert,
  else the machine's `workspace`, matched by folder name. The agent works on
  another machine over SSH, and its first message says so. A machine
  without T3 gets one of its `ssh_runners` only. A host that doesn't say
  `fixes-anywhere` (an older binary) gets only the fixes of its own machine
  (`cluster_machine`'s for the cluster). The device probes those hosts at
  once and stops 300 ms after one can take the fix, so a host that is off
  costs it nothing.

Only a live host is ever chosen, so a host that is down, unknown to the
writer, or runs an older binary gets no answer or fix; the request is written
unclaimed and the leader routes it by the same rules (and hands it to the
host with a conditional write, `claimed_by IS NULL`), or runs it itself. A
leader that just took over leaves unclaimed answers, fixes and agent requests
alone until it has probed every registered host that runs requests once (at
most 30 seconds): the leader before it may have handed one to a host in a
write that hasn't reached its replica, and it routes the request to the same
live host rather than run it itself. A host that leads never probes itself:
it notes its own `/health` answer each round instead, or it would wait for
that first probe forever.

Every two seconds, and at once when one of the request tables changes in
its replica (Rocky's observe on `agent_requests`, `agent_messages`,
`alert_actions`, `approval_answers` and `question_answers`: a device's
pre-claimed write or the leader's handoff syncing in), the host runs the
requests it holds, oldest first: approval and question answers, alert
fixes, new agents, then follow-ups and stops. It keeps the T3 MCP session of
its request runs while the published config stays the same, and a launch
skips its `orchestrator_capabilities` check when that T3 answered a call in
the last 30 seconds, so a launch is one `t3_thread_launch` call. It
acknowledges each as it picks it up (`claimed_at` moves past
`requested_at`), then runs it with the leader's code and the published
config, with only its own T3 reachable, through its local sessions. One it
acknowledged and never finished (it crashed, or the run failed) it runs
again once the acknowledgement is older than the claim timeout (five
minutes), acknowledging it afresh; after six failed retries
(`HOST_RUN_RETRIES`) it finishes the request as failed with the error so it
stops rewriting every five minutes. A host without `PRISM_HOST_T3_TOKEN`
registers as running no requests, so nothing is claimed for it. The request
loop runs in a task of its own, apart from `/health`, the local scans, the
registration and the check.

The leader's ordinary claims skip `host:` as they skip `device:`. Two
things take one over:

- **The leader**, for a host that is down to it (failed probes and no Rocky
  activity for two minutes), or isn't registered: it releases the host's
  claims in every table (fixes and answers as well as agents and
  follow-ups), and its ordinary pass routes them again, never to that host
  while it is down, or runs them itself. A host that runs no requests gives
  back only what needs MCP (it still answers approvals). A live host whose
  `/health` doesn't say it runs fixes, questions or approvals (rolled back to
  an older binary) gives those back. It never takes back a request the host
  acknowledged less than the claim timeout ago: the host may be launching it
  right now. A down host keeps a request whose launch it started (below);
  one that is live but can't run it, or isn't registered any more, gives it
  to the leader, which only looks for its thread.
- **The leader, for a host that doesn't read launch records**: a live host
  whose `/health` doesn't say it runs `launches` (an older binary, which
  would launch a request again whatever its record says) gives back the
  agent requests it holds whose launch is recorded. The leader reads the
  record like any runner: it reuses a known thread, looks for an unknown
  one and asks the owner, never launching again unasked.

Devices take over nothing: they only route.

Whoever runs it launches with the same request-keyed `clientRequestId`
(`prism:agent:sha256(requested_by:request_id)`), on every route, including a
launch through another machine's T3 link. T3 scopes that key to the MCP
session it arrives on, and a call forwarded through a T3 link arrives
re-keyed (`fwd:sha256(namespace, key)`), so it deduplicates only the retries
of one runner on one session. T3's thread list leaves archived threads out,
filters by the current title and pages, so no runner can prove that a
thread wasn't launched. Prism therefore never launches a request a second
time by itself ("Launch records" below).

#### The machine of an `auto` agent

T3's own Auto picks it, so an agent Prism starts is spread by the same rule,
weights and machines as a thread started in T3's apps, and Prism keeps no
rule of its own. Whoever runs the request (the host of the machine its
project is listed on, or the leader) asks its T3 with `t3_thread_place`.
When that machine is off, another with a project of the same name is asked.
No T3 answering, or one too old to know the tool, leaves the agent on its
project's machine (`pick_machine` in `worker/src/magic.rs`).

A host reaches only its own T3, and a thread launched through another T3's
link is a restricted one. So a request whose machine is another one is not
launched but handed over: its launch record is written as attempt 0,
`unsent`, with the route and arguments for that machine, and then its claim
moves to that machine's host, which sends attempt 1 as it would after any
unsent one. An alert fix is handed over the same way, among the hosts that
can take it.

The launch names the model or profile T3 picked the machine for (another
machine's default may differ) and says `autoPlaced`, so T3 may move the
thread to another machine later, as it does its own. A moved thread has a
new ID there. The runner that finds it moved (`movedTo` in `t3_thread_read`,
on its scan or before a follow-up or stop) writes a row for the new thread
and leaves the old one `done` with a link that names the new thread;
`get_agent` follows that link, so an ID a phone or a chat's card kept still
leads to the agent. While T3 says `moving`, a stopped turn is not reported
as the agent's end.

#### Launch records

A request that starts a thread (a new agent, an alert fix) has one launch
record (`rocky-prism/src/launches.rs`, `worker/src/launches.rs`), the one
authoritative assignment of the request and the history of its attempts:

1. The runner resolves the launch once: the target's route (the T3 it
   calls, the link, the T3 the thread runs on), the project, and the exact
   `t3_thread_launch` arguments (project, workspace strategy, model or
   profile, title, message). Right before it calls T3 it checks that T3
   answers at all (a T3 that is down costs no write), then records the
   attempt as `started` with all of that, the runner, its MCP session and
   the attempt number. Every attempt's first message names it on its second
   line (`Prism request: <clientRequestId>`): attempt 1 uses the request's
   key (`prism:agent:sha256(requested_by:request_id)` for agents), attempt
   n `<key>:attempt-<n>`, so neither T3's dedupe nor a lookup ever takes one
   attempt's thread for another's. The lookup matches the marker as a whole
   line.
2. When T3 answers with the thread it records `launched`. A call that never
   reached T3 (no connection, or an HTTP 4xx before the tool ran) is
   `unsent`: the next run sends the next attempt, without asking anyone. A
   408 or 499 is not: a proxy answers so after it forwarded the call, so the
   outcome is unknown, as for a timeout.
3. T3's failures keep their code (`OrchestratorMcpFailure`). Only a refusal
   (`capability_denied`, `invalid_request`, `provider_unavailable`,
   `model_unavailable`, the escalation denials, `thread_credential_required`,
   `target_required`, `parent_not_active`) or the owner's own input (a
   project on another machine, a missing project) ends a request with its
   error. Anything else (`orchestration_error`, no code, a timeout, a 5xx,
   a reply without a thread) may pass: before the launch the request just
   waits (a T3 that doesn't answer the link lookup while a fix is planned
   included); on the launch the outcome is unknown and the attempt stays
   `started`. Only `thread_not_found` tells a lookup that a thread is gone.
4. Whoever runs the request next (a retry, a restarted runner, a new
   leader, a host that takes it over) reads the record first: `launched` is
   reused. `started` without a thread is looked for on the recorded T3 by
   the attempt's marker: T3's search, then every thread created since the
   attempt, page by page (up to 1,000). Found, it is reused. Not found, the
   attempt becomes `uncertain` and the owner is asked through Prism's
   questions, with a push: "<request> may already be running on <host>.
   Launch again?". Only their "Launch again" (`relaunch`) sends the next
   attempt, with the recorded arguments on the recorded route, never
   resolved again; "Don't launch" (`abandoned`) ends the request with that
   answer. The phone applies the answer itself (it is a replica write); the
   leader or a host act on it.
5. A lookup T3 doesn't answer, or any failure that may pass, changes
   nothing: the request stays pending and is tried again with a backoff (10
   seconds, doubling to 5 minutes, in the runner's memory), with no new
   claim or acknowledgement. It never ends a request.

Every change of a record is a compare-and-set: it commits only if the
record is still the very row its writer read (attempt, state, writer node,
route, project, key and thread), checked and written in one transaction; a
writer that lost reads it again. Since the winner depends on the writer
node, a runner that read its own row while another replica's row of the
same attempt and state won loses, and never replaces the winning route
and project. Its rows are
only ever inserted, one per attempt, state and writer node
(`prism.launch.<table>.<request_id>#<attempt>.<state>.<node>` in
`settings`), so rows from replicas that wrote at the same time never
overwrite each other, and every replica reads the same winner: the highest
attempt, then the state (`launched` > `relaunch` = `abandoned` >
`uncertain` > `unsent` > `started`), then the writer node, never a
timestamp. So a lookup that finishes after the owner answered can't turn
the answer back: it loses, locally or in the merge, and a question it
reopens on a replica that hadn't seen the answer is stale (a "launch
again?" question counts as open only while its attempt is the record's and
uncertain). Within one process only one runner launches a request at a time
(an in-memory guard per request).

A request with a record keeps its assignment. No runner other than its
holder takes it over: the leader leaves it with a host that is down, and a
host doesn't acknowledge it again (its record keeps it there), so waiting
writes nothing. A fix the leader took over is handed back only to the host
that started it, and only once that host runs fixes again; otherwise, and
for an agent request, the leader looks for the thread itself, through its
own session with that T3. A request written before any launch started may
still go to another live host, as before. A request without a record whose
runner may have launched it without one (an older binary) is looked for by
its marker before it launches, as before; that lookup failing also leaves
it pending. One an older app held (a stale `device:` claim) may have been
launched without a marker: before the runner claims it (the claim
overwrites who held it), and without calling T3, it records the attempt
`uncertain` with no route and no arguments and asks the owner. It is never
launched unasked, whatever T3 does or however often the runner restarts.
On the owner's yes the request is planned (an agent's machine and project
picked) and sent as attempt 2. Records round 2 of this step wrote under the request's one key
(`prism.launch.<table>.<request_id>`, without arguments) are still read,
their key derived from the request: a thread they name is reused, the
owner's `declined` ends the request, and an owner's yes plans the
arguments again for the recorded machine and project. A fix's record is
read before the alert is checked, so a fix whose thread started is
recorded even when its alert resolved meanwhile. Records go with the
finished requests after a week.

Accepted, as in the mesh-leader design: two runners in a partition, each
blind to the other's record, can both launch; the merge then picks one
record, and the other thread is the owner's to close.

#### Rolling a host back below launch records

A `prism host` from before launch records reads no record and would launch
a recorded agent request again. Rolling a host back below this version is
not supported without draining it first:

```sh
prism host drain   # on the host, with the current binary running
prism host drain   # again, until it says "Drained"
```

The first call asks the running host (through `prism-host-drain.json` in
its data directory) to give back the recorded launches it holds, agents and
fixes, to the leader, to launch nothing more, and to stop saying it runs
`launches` and `fixes` in `/health`; the leader reads those records like any
runner. Fixes and `auto` agents are routed only to a host whose `/health`
says it runs `fixes` (`launches` for agents), so a draining host, which
still scans its T3, is handed no new one. The command succeeds once the host holds no recorded launch; only
then install the older binary. Deleting the file ends the drain. As a
second line of defence, the leader takes back the recorded agent requests
of any live host whose `/health` doesn't say it runs `launches` (above),
from its next probe on.

When a request has waited ten minutes and the leader leaves it with the
host, the check `prism-host-requests` fires. The alert resolves once no
requests meet that condition. Its text uses the oldest request's timestamp,
so probe changes and elapsed time alone leave the alert row untouched.

The elected worker or dev host also takes back requests from down hosts,
delivers pending pushes and maintains the `prism-host-requests` check when
the cluster is away. Services such as ntfy and Alertmanager still need to
be reachable for their respective duties.

### Local T3 scans

Every 30 seconds, whether the cluster is reachable or not, each `prism host`
scans its own T3: approvals (with its client session), agents' questions,
finished threads, active agents whose T3 is this machine, its machine and
project catalogue, local credential expiry reminders, and pruning after 7
days. Scans write to Rocky only on change, keeping idle history growth near
zero.

A host scans, and says so in `/health`, only while the leader's published
config (`t3.config`) names the current leader in `host_scans_by`
(`<worker>@<node>`, which a leader of this version always publishes) and
the replica's leader mark (`prism.leader`) names the same leader. A leader
rolled back to an older binary republishes the config without it (one
write), and one that takes over from another names itself in the mark at
once, so a stale value hands the hosts nothing and they leave the scans and
the project catalogue to that leader: an older leader replaces the whole
catalogue, which would delete what the hosts publish and churn history. A
leader of this version replaces the catalogue per machine (`host:<machine>/`
rows), so host and leader never erase each other's projects.

Known limitation: `t3.config` is a replicated setting, and every enrolled
replica (worker pods, hosts, the owner's devices) may write settings; the
trust model treats all of them as members. A member writing the config can
hand the hosts their scans or take them back, as it can already change how
the devices route. Tying the value to the leader mark keeps a stale or
copied value from taking effect under another leader, not a member that
writes both rows.

The leader stops scanning a T3 whose host's last answer to the leader's
probes says it scans it (`t3`, `approvals`), unless that host is down (failed
probes and no Rocky activity for two minutes). A host rolled back to an
older binary answers without `scans`, so the leader scans its T3 again from
its next probe; nothing replicated says otherwise. Ownership is per T3, not
per session: the leader still asks an owned host's T3 for its links, so a
legacy T3 reached only through it (david-mm-linz behind david-mb, say) stays
scanned, and it counts an agent by the T3 it runs on (`host`), not the one
Prism called it through (`client`).

#### Rollout order

Prism CI rolls the cluster workers on merge; fleet updates the hosts
afterwards. The hosts' new behaviour is gated twice, so an older executor
never meets a request routed to a host: a host advertises scans only once
the leader's published config names the current leader in `host_scans_by`
(a leader of this version leads), and answers and fixes are routed, and `auto` agents handed off, only
to a host whose live `/health` advertises them. Older workers and apps skip
`host:` claims as before. Rolling the workers back makes the hosts stop
scanning; rolling a host back makes the leader scan its T3 again.

#### Pushes

Alert numbering and reconciliation stay the leader's. Only the leader posts
to ntfy: the host's pusher writes each push it makes as a pending-push row in
the replica (`prism.push.pending.<key>` in `settings`), with the cluster up or
not, once per key: a key already pending (or recorded as posted) keeps its
row and its first time, so a reminder a host makes on every scan during an
outage writes nothing after the first. `agent.finished` and
`thread.finished`, the leader's included, are written together with their
pending-push row in one transaction (the agent's reported run, the thread's
`sent` state), so a crash can't keep one without the other, and the
pending-push loop is the one path that posts them.

That outbox is **at least once**. The leader posts each row once it sees
it, if what it announces still holds (an approval still open or an agent
not done, at most a day old; a question still open, whatever its age; an
event such as "agent finished" at most an hour old), and only then settles
it: it records the key and drops
the row in one transaction. A crash or a failover before that, even right
after the post, leaves the row, and the next leader posts it again; a post
ntfy timed out on is retried too. Duplicates cost nothing: the message
carries the event's `key`, and the phone (and the Mac) handle each key once
(`SeenKeys` in the shared Kotlin core, `PrismPush.kt`). A post ntfy refuses
stays pending and is retried with time-based exponential backoff (5 seconds
up to 5 minutes) without holding up the others; it is dropped after an hour
of failures (or once its condition is no longer current) with a log line.
A question's push is never dropped while the question is open, however long
ntfy fails: a request may be waiting on the owner's answer ("Launch
again?"). It settles once the question is answered or ends.
Retry state lives in the leader's memory; a new leader starts it afresh. So
"Agent started", `agent.finished` and `thread.finished` for a host's T3
arrive whether the cluster was up or came back later.

### Its own health: `prism-host-replica`

Every minute the host checks its replica ("Rocky's own status") and keeps
the result in `prism-host-check.json` in its data directory, never in the
replica, which may be the one refusing writes. It fails while:

- Rocky dropped a committed write of this replica (other nodes report their
  own): for an hour after it was first reported, after which the host
  acknowledges it in Rocky so its alert ends;
- the replica lost a compaction race or waits for a seal rebootstrap;
- the host could not register in the mesh for 20 minutes, as when its
  replica waits on frames no peer fills in ("storage busy … pending frames
  (Dependencies)"): the others no longer address it requests. A replica that
  just started, or waits a few minutes for a peer, registers again by
  itself, so shorter failures don't count;
- the replica's files are under retention pressure.

`prism host check` prints it and exits 1 while it fails, or when the host
hasn't written it for five minutes. fleet runs it as the machine check
`prism run prism-host-replica -- prism host check`. On start the host logs
whether it is a Rocky admin. A host that isn't can't seal its own history;
promote it ("Admin promotion").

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
server does, with no model or profile (T3 places it with its own default), with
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

A turn that was sent is taken back (`thread.cleared`, the row `cleared`)
once its notification no longer matters: the thread runs again (seen by a
scan, or a later turn that ended between two scans, whatever becomes of
that one), or T3's read of the thread shows the owner dealt with it: read
after the turn ended (`lastVisitedAt`, on T3s that report it), settled,
snoozed or archived. Each scan reads every thread sent in the last day for
that; older ones are left alone. The phone removes the notification only if
it is still that turn's, so a late `thread.cleared` never takes a newer
turn's.

## Running threads

The same scans keep `running_threads` (`worker/src/threads.rs`,
`rocky-prism/src/running_threads.rs`) for the phone's assistant overlay
(`GET /v1/threads`, docs/prism-api.md): one row per top-level thread listed
active (running, about to, or waiting for the owner), Prism's agents
included, subagents and delegated work not. The leader writes the threads
of the T3s it scans, each `prism host` those of its own T3. A row names
the route its scan reached it through (`client`, `via`), and keeps that
route while it still lists the thread, so a thread two routes see doesn't
flap between them.

A scan writes a row only when what the apps show changed (status, title,
project, host) or it last confirmed it 5 minutes ago (`seen_at`), so a
running thread costs a write every 5 minutes, not every 30 seconds. A row
whose route answered without listing it is deleted at once; one nobody
confirmed for 15 minutes (its host and the leader both lost its T3) is no
longer shown and is pruned.

Each scan asks every T3 with such a thread for its projects
(`t3_project_list`) for the project's ID as Prism names it, its name and
the icon chosen in T3 (`projectIcon`). For a project without one, T3 shows
the favicon it finds in the workspace (`faviconPath`); the scan fetches it
through T3's client API with the client session of the host the thread runs
on (`assets.createUrl` with `{"_tag": "project-favicon", "cwd":
<workspaceRoot>}`, then the signed `/api/assets/…` file), at most once an
hour per project and only when T3's `fileRevision` changed, into
`project_icons` (base64). A file over 48 KiB is not kept: Rocky's frames are
small, and the apps then draw their own icon.

## Publications (retired)

`prism publish` and the micro apps are gone; T3's share replaces them. The
`publications` and `micro_apps` tables stay in the Rocky schema, unused, so
live replicas still open, until a later schema version drops them. `GET
/traefik`, edge Traefik's HTTP provider for both, is gone from the hosts and
the workers' internal port (which keeps the admin promotion), and so are
`PRISM_HOST_TRAEFIK_TOKEN` and the `prism-worker-edge` Service. Traefik keeps a provider's last configuration
when the provider fails, so the edge's provider for it must go too
(selfhosted-platform), or its last routes to the dev hosts' ports
47000-47099 stay.

## Deploying mesh leadership

Fleet supplies `/etc/prism/config.json` on dev hosts. `PRISM_CONFIG`
overrides the path. A host without either file can still sync and run its
own requests. A host with a file leads once `mesh.leader` names it.
Distribute the machine, workspace and dev-host configuration to every
host that may be named so it can publish the same device config and take
over requests.

| Host config | Values |
| --- | --- |
| `alertmanager_url` | Worker's internal Alertmanager URL (alerts move to the cluster alerts API in a follow-up). |
| `push.url`, `push.topic` | `https://ntfy.quickme.at` and `prism-events` (defaults). |
| `text_generation.url`, `text_generation.model` | `https://ai.quickme.at/v1` and the model for project selection and for the texts of subscriptions (`write`, [automations.md](automations.md)). |
| `metrics_url`, `metrics_user` | The host-reachable ClickHouse HTTP endpoints and `telemetry_reader`. |
| `fork_kit_forks`, `ci_watch` | Arrays of `owner/repo` and `owner/repo/workflow.yaml` entries. Workers still accept `PRISM_FORK_KIT_FORKS` and `PRISM_CI_WATCH`. |
| `secret_files` | Maps credential names to sops file paths. Supply `PRISM_PUSH_TOKEN`, `PRISM_TEXT_GENERATION_KEY`, `PRISM_METRICS_PASSWORD` and `PRISM_FORK_KIT_TOKEN`. |

A configured file takes precedence over the existing `NAME_FILE` or
`NAME` environment variable. Credentials are reread on use. A missing
host credential is logged once. Before step 6, hosts also need a way to
reach other machines' T3 for the leader's scans and unclaimed requests.
Use paired sessions or configure the file named by `machines.*.t3_token`
(`T3_ACCESS_TOKEN` by default).

Pushes wait in the pending queue, an `auto` project falls back to the chosen
machine's workspace, and the GitHub polls wait for their token.

Keep the workers' Lease Role and RoleBinding (`get`, `create` and `update`
on `leases`): `"lease"` stays the default leader, and the Lease holder keeps
renewing it while a host leads. Keep Alertmanager's
webhook route and token mounted through the transition. Verify that every
host reaches Alertmanager and ClickHouse through NetBird and can probe each
worker via the existing Rocky ingress.

## Credential proxy

The Worker's HTTP router declares a permission for each route. The
`ProxyFetch` permission on `POST /v1/proxy/fetch` requires
`Authorization: Bearer <PRISM_PROXY_TOKEN>`. This token grants access to the
Worker's configured proxy integrations.

Add integrations to the Worker's `PRISM_CONFIG`:

```json
{
  "proxy_integrations": [
    {
      "name": "tickets",
      "allowed_hosts": ["api.example.net"],
      "auth_header_name": "Authorization",
      "secret_ref": "TICKETS_API_TOKEN"
    }
  ]
}
```

Set `PRISM_PROXY_TOKEN` and `TICKETS_API_TOKEN` through `secret_files`,
their corresponding `_FILE` environment variables, or environment variables
with those names. The integration secret is the complete upstream header
value, including a scheme such as `Bearer` when the service expects one.
The Worker reads the integration secret after it validates the destination.
The replicated device config omits the integration entries.

Send a JSON body with `integration` and `url`. Optional fields are `method`
(default `GET`), `body` (a UTF-8 string), `accept`, and `content_type`.
Methods are `GET`, `HEAD`, `POST`, `PUT`, `PATCH`, `DELETE`, and `OPTIONS`.
The Worker constructs the outbound headers from these fields and the
integration config.

The proxy accepts HTTPS on port 443. Each integration lists exact DNS names
or IP literals. An allowed DNS name must resolve only to public addresses
outside the Worker's directly attached networks. An explicitly listed IP
literal can also reach a private address. The Worker connects to the checked
addresses, verifies the server's TLS certificate, and refuses redirects.
Each listed host is trusted with that integration's credential.

A successful request returns JSON with the upstream `status` and UTF-8
`body`. Requests are limited to 256 KiB and upstream bodies to 2 MiB.
Proxy errors have an `error` message and a machine-readable `code`.
Upstream failures return a gateway error with a fixed message.

## Environment

Beyond the network settings above:

| Variable | Use |
| --- | --- |
| `PRISM_CONFIG` | The config file (default `/config/config.json`; without it and without the file, defaults). The worker reads `push`, `cluster_machine`, `machines`, `ssh_runners`, `ssh_user`, `t3_url`, `t3_workspace`, `machine_instructions`, `alertmanager_url`, `reconcile_grace_seconds`, `reconcile_uptime_seconds`, `netbird_domain`, `t3_web_port`, `metrics_url`, `metrics_user`, `telemetry_url`, `telemetry_user`, `placement_log_url`, `run_records_url`, `text_generation`, `android_publishers`, `devices`, `publish`, `proxy_integrations`, `tool_gateway` ([automations.md](automations.md)), and `health_data` ([health-data.md](health-data.md)). |
| `PRISM_EVENT_KEY(_FILE)` | The key machine tokens and the admin token derive from. `prism` in the pod reads it too. |
| `T3_ACCESS_TOKEN(_FILE)` | Prism's session with the cluster machine's T3 (or the secret its `t3_token` names). |
| `PRISM_PUSH_TOKEN(_FILE)` | ntfy's publish token. |
| `PRISM_PROXY_TOKEN(_FILE)` | Bearer credential for the credential proxy. |
| `PRISM_ALERTS_TOKEN(_FILE)` | Optional: the bearer token Alertmanager's webhook must carry. |
| `PRISM_METRICS_PASSWORD(_FILE)` | Password of `metrics_user` (ClickHouse's `telemetry_reader`), for host metrics (PromQL, `metrics_url`). |
| `PRISM_TEXT_GENERATION_KEY(_FILE)` | API key for OpenAI-compatible text generation (magic picks). |
| `PRISM_TELEMETRY_PASSWORD(_FILE)` | The password for `telemetry_user` (default `prism_phone`). Used for phone metrics and assistant routing decisions (SQL at `placement_log_url`), and run records and workload records (`run_records_url`). |
| `PRISM_HEALTH_WRITE_PASSWORD(_FILE)`, `PRISM_HEALTH_READ_PASSWORD(_FILE)` | The passwords of ClickHouse's `health_writer` and `health_reader` ([health-data.md](health-data.md)). Only on the host that serves the public address. |
| `PRISM_ROCKY_STATUS_EVERY` | Seconds between the checks of Rocky's status (default 60; `0` turns them off; "Rocky's own status"). |
| `PRISM_LEADER_LEASE` | The Lease's name (default `prism-worker-leader`). |
| `PRISM_LEADER_NAMESPACE` | Its namespace (default: the pod's own). |
| `KUBERNETES_SERVICE_HOST`, `KUBERNETES_SERVICE_PORT` | Set by Kubernetes; with the service-account token they make the worker campaign. |

## Phases

1. `rocky-prism` schema and client API. The worker opens the database, serves
   rocky-tcp, and handled `POST /v1/placement/sync` and the placement
   ranking ported from Go (since moved to T3, docs/placement.md).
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
