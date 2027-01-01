# Prism host daemon

Fleet runs the Rust host daemon (`prism-worker` / `prism host`) on the dev
hosts. Each host keeps its own local SQLite database (`prism-state`) with no
replicated mesh. One configured host (`PRISM_JOB_OWNER`, defaulting to
`cluster_machine`, e.g. `david-server`) owns single-owner background jobs and
device API state; other hosts forward `POST /v1/device/api` to
`PRISM_OWNER_URL`. See [prism-without-rocky.md](proposals/prism-without-rocky.md)
and the [private API](prism-api.md#private-connections).

## Decisions

| Question | Decision |
| --- | --- |
| Who decides placement | Each T3 server, from its own placement profiles (docs/placement.md). Prism passes a named profile through. |
| Storage | Independent local SQLite (`prism-state`, WAL mode) per host. |
| Single-owner jobs | Configured owner (`PRISM_JOB_OWNER`); non-owners forward `POST /v1/device/api` to `PRISM_OWNER_URL`. |
| HTTP | Loopback and NetBird port 7412 (private HTTPS port 7414 for Android). Alertmanager sends directly to the owner host. |
| Notifications | ntfy stays as the wake-up path to the phone (see below). |
| Identity | Per-device tokens (`prism token --device <name>`) and dev-host machine tokens (`PRISM_EVENT_KEY_FILE`). |
| Dev hosts | Each runs `prism host`, serving its own T3 and forwarding device API calls to the owner host. |
| Android settings | Signed P-256 + AES-256-GCM bundles published to all hosts (`PUT`/`GET /v1/android/settings`); hosts verify `PRISM_SETTINGS_SIGNER` and never hold decryption keys. |
| Frontends | Kotlin with Compose on Android and the Mac ([ADR 0012](decisions/0012-the-mac-app-is-kotlin-and-compose.md)). Both use the KMP `shared/` module for logic only. |

## Pieces

```
cli/               Rust: the `prism` command (packages.<system>.prism; also /prism in the worker image)
worker/            Rust: the prism host daemon (HTTP + local SQLite + single-owner job loop)
prism-state/       Rust: the local SQLite schema and client API (`PrismClient`)
prism-client/      Rust: the UniFFI HTTP client surface for the apps (`open_client`, `Client`)
uniffi-bindgen/    Rust: gobley's bindgen, generating the Kotlin Multiplatform bindings
                   (Android and the JVM through JNA, macOS through Kotlin/Native's cinterop)
shared/            KMP logic: view models and state on top of prism-client (`HostClient`), no UI
android/           Compose UI
macos/             Compose UI on Kotlin/Native
overdub-ui/        Overdub's page and bar, for both
```

`prism-state` owns the local SQLite schema and typed reads and writes. The apps
reach the Prism hosts through `shared/`'s `HostClient` (`shared/README.md`),
backed by `prism-client` over authenticated HTTP (`POST /v1/device/api` and
`/v1/threads/*`).

## Data model

The local SQLite schema is defined in `prism-state/src/schema.sql`. Row IDs are opaque binary values. Imports preserve existing IDs exactly.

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
  the row with the smallest stored row ID per key, and updates name the key.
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
  for T3's own client API: a thread's favicon, retrying a failed preparation.
- `approvals`, `approval_answers`: unused since Prism stopped answering T3's
  permission approvals; the leader empties them of what older versions left.
- `questions(id, machine, environment_id, thread_id, request_id, payload_json, created_at, updated_at)`:
  pending T3 agent questions collected by the leader across all reachable T3s,
  and Prism's own "Launch again?" questions (`prism.relaunch.*`, client
  `prism`: no T3 lists or closes them; "Launch records").
- `question_answers`, `agent_requests`, `agent_messages`: unused since T3
  requests are direct calls ([ADR 0014](decisions/0014-t3-requests-are-direct-calls.md)).
  The leader ends what an older app still writes there with an error that
  says to update it.
- `agents(id, alert_id, machine, host, project_id, project_name, thread_id, environment_id, title, prompt, link, state, created_at, updated_at)`:
  Prism-started agents (both alert fixes and ad-hoc assistant runs).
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
  a delete leaves a tombstone for 30 days, so a delayed save cannot restore it). `subscription_state(subscription_id,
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
  `android.bundle.<device>` (the signed, encrypted Fleet envelope), and
  `prism.launch.<table>.<request_id>#…` (the launch history).
- `android_releases` stores release metadata. APK files stay outside SQLite.
  Release clients use GitHub Releases and Overdub.
- `assistant_conversations`, `assistant_entries` and `assistant_history` remain
  available for migration. The phone owns its [chat history](chats.md).

Request rows are written once per `request_id`, claimed like `alert_actions`
(unclaimed, stale after 5 minutes, or already the worker's) and finished only
by their holder. The apps never run a request themselves: a device that
can't reach the workers only routes it, pre-claimed `host:<machine>` for a
live host or unclaimed for the leader (docs/direct-fix.md). A `device:<name>`
claim an older app wrote is taken back once it is stale; since that app may
have launched it without a marker, the owner is asked before it is claimed
or launched ("Launch records").
The leader forgets finished requests and closed questions
after a week.

A device asks for an alert's fix by **writing a request row**. It becomes
`claimed_by` a runner, then `done_at`. What it asks of T3 (start a thread, a
message, a stop, an answer) goes to a host over HTTP
([prism-api.md](prism-api.md#direct-requests)); here only the results are kept.

### App screen data sources (phases 5 & 6)

| App screen / action | Reads | Writes |
| --- | --- | --- |
| Alerts list & detail | `alerts`, `alert_numbers`, `alert_actions`, `agents` | `alert_actions` (`fix`) |
| Questions | `questions`, the hosts' live ones | a host, over HTTP |
| Agents / Assistant | `agents`, `agent_activity`, `machines`, `projects`, the hosts' live threads | a host, over HTTP |
| Machines & metrics | `machines` | — |
| Settings | `settings` | `settings` |
| Assistant history (phone) | the phone's files ([chats.md](chats.md)) | the same, and a copy over HTTP |
| Android self-update | `GET /v1/android/release`, `GET /v1/android/release.apk` (HTTP, before sync) | — |

The [client API](prism-api.md) maps these records to app views. Direct T3 operations use the accepting host’s request journal. Shared operations use the configured owner’s SQLite database.

## Storage and ownership

Each installation opens its own SQLite database in WAL mode. A transaction publishes change notifications only after commit. The configured owner runs scheduled jobs, consumes approvals and retains delivery receipts. Hosts forward shared device requests with the original authenticated identity and reject forwarding loops.

Fleet sets `PRISM_REQUIRE_IMPORT=1` on the existing owner. Startup stops before the API, scans and background work begin unless the importer has committed its completion marker. See [migration and recovery](prism-state-migration.md).

## Background jobs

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
library (prism-client) builds the worker without it: a device never runs
a subscription, even while it can't reach the workers.

### Alertmanager

Alerts still arrive via the `POST /alerts/cluster` webhook and reconcile against
`alertmanager_url`, which can be an authenticated API in front of it
(`PRISM_ALERTS_READ_TOKEN`). Local host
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
`load` (`prism_state::HostLoad`), so the leader knows every host's load from
its probes without a database write. Once a minute it also writes the sample to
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

## Private HTTP

The [API reference](prism-api.md) describes authentication, device requests, settings, T3 calls and metrics. Hosts listen on loopback and NetBird. Fleet provides the private HTTPS endpoints used by Android.

## ntfy

The owner sends notification hints through `push.url` and `push.topic` using `PRISM_PUSH_TOKEN_FILE`. Clients refresh the corresponding views from Prism. An offline device can recover current information when it reconnects.

## prism host

Run `prism host` with `PRISM_HOST_MACHINE`, `PRISM_HOST_DATA` and `PRISM_HOST_CONFIG` configured. Fleet supplies `PRISM_JOB_OWNER` and `PRISM_OWNER_URL` consistently. `prism host check` verifies the local HTTP health endpoint.

The host uses `PRISM_HOST_T3_ORIGIN` and its configured T3 token files for local requests. `PRISM_HOST_HEALTH_BIND` selects listener addresses. `PRISM_SETTINGS_SIGNER_FILE` supplies the public key for verifying Fleet’s encrypted Android settings bundles.

The device request journal belongs to this host. Keep it together with the local T3 session files across upgrades and restore it only on the same installation.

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
[{"name": "demo-pixel", "address": "100.64.1.16", "check": 1800},
 {"name": "demo-tv", "address": "100.64.1.17", "start": 5555, "check": 300},
 {"name": "demo-watch", "address": "100.64.1.16", "adbd": 5557, "shizuku": null,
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

Follow [ADR 0020](decisions/0020-independent-prism-hosts.md) and the [migration guide](prism-state-migration.md). Verify direct T3 operations with the job owner offline. Verify shared actions only after the owner import succeeds. A host can serve its own work without joining another host or electing a leader.

## Network

Fleet supplies known host addresses, device tokens and the private certificate authority. The host API listens on port 7412 and the Android HTTPS endpoint uses port 7414.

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
rows (`prism_state::finish_decision`):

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
`prism-state/src/running_threads.rs`) for the phone's assistant overlay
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
`project_icons` (base64). For files over 48 KiB the apps draw their own icon.

## Android settings distribution

Fleet signs and encrypts one envelope per device and publishes identical copies to the configured hosts. The phone verifies and applies the newest valid revision. See [Android enrollment](android-enrollment.md) for bootstrap and key rotation.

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
The device configuration omits integration credentials.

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
| `PRISM_CONFIG` | The config file (default `/config/config.json`; without it and without the file, defaults). The worker reads `push`, `cluster_machine`, `machines`, `ssh_runners`, `ssh_user`, `t3_url`, `t3_workspace`, `machine_instructions`, `alertmanager_url`, `reconcile_grace_seconds`, `reconcile_uptime_seconds`, `netbird_domain`, `t3_web_port`, `metrics_url`, `metrics_user`, `telemetry_url`, `telemetry_user`, `placement_log_url`, `run_records_url`, `text_generation`, `android_publishers`, `devices`, `publish`, `proxy_integrations`, `tool_gateway` ([automations.md](automations.md)), `health_data` ([health-data.md](health-data.md)), and `chats` ([chats.md](chats.md)). |
| `PRISM_EVENT_KEY(_FILE)` | The key machine tokens and the admin token derive from. `prism` in the pod reads it too. |
| `T3_ACCESS_TOKEN(_FILE)` | Prism's session with the cluster machine's T3 (or the secret its `t3_token` names). |
| `PRISM_PUSH_TOKEN(_FILE)` | ntfy's publish token. |
| `PRISM_PROXY_TOKEN(_FILE)` | Bearer credential for the credential proxy. |
| `PRISM_ALERTS_TOKEN(_FILE)` | Optional: the bearer token Alertmanager's webhook must carry. |
| `PRISM_ALERTS_READ_TOKEN(_FILE)` | Optional: the bearer token the leader sends to `alertmanager_url`, for an alerts API that wants one. |
| `PRISM_METRICS_PASSWORD(_FILE)` | Password of `metrics_user` (ClickHouse's `telemetry_reader`), for host metrics (PromQL, `metrics_url`). |
| `PRISM_TEXT_GENERATION_KEY(_FILE)` | API key for OpenAI-compatible text generation (magic picks). |
| `PRISM_TELEMETRY_PASSWORD(_FILE)` | The password for `telemetry_user` (default `prism_phone`). Used for phone metrics and assistant routing decisions (SQL at `placement_log_url`), and run records and workload records (`run_records_url`). |
| `PRISM_HEALTH_WRITE_PASSWORD(_FILE)`, `PRISM_HEALTH_READ_PASSWORD(_FILE)` | The passwords of ClickHouse's `health_writer` and `health_reader` ([health-data.md](health-data.md)). On each trusted host that handles private health requests. |
| `PRISM_CHATS_PASSWORD(_FILE)` | The password of ClickHouse's `chats` ([chats.md](chats.md)), on the same hosts. |
