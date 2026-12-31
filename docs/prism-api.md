# Prism API

Prism has Android and macOS clients (`android/` and `macos/`). This
document is the contract between the apps and **Prism's data**: the paths,
the JSON and the errors the apps' shared client (`shared/`'s `PrismClient`)
speaks.

Since phase 6 of the move to Rocky there is no server behind it. Every
device holds a full replica of Prism's Rocky database (`rocky-prism`,
docs/worker.md), and `rocky-prism-ffi`'s `Replica.call` answers each request
of this contract on the device, from that replica
(`rocky-prism-ffi/src/api.rs`):

- **Reads** (`GET`) come from the replica's tables, which the worker leading
  the cluster keeps current: alerts from Alertmanager and `prism run`, the
  agents it started and their latest steps, the questions waiting
  in every T3 it reaches, machines, metrics, projects.
- **T3 requests** (starting a thread, messages, stops, answers) go to a
  Prism host over HTTP, and so do the reads of what T3 runs now. Rocky keeps
  what came of them. See [Direct requests](#direct-requests) and
  [ADR 0014](decisions/0014-t3-requests-are-direct-calls.md). A device without
  hosts or a token for them gets a `503`.
- **Other actions** (`POST`, and `PUT` of the model settings) write a request
  row into the replica (`alert_actions`, `settings`). The leader claims it,
  runs it (asks T3, ends an alert) and records how it
  ended; `call` waits for that outcome to sync back and answers with it, as
  the server did. While no worker is reachable it answers **`202`** with
  `"pending": true` after about 20 s, and the request stays queued: the
  leader runs it once the device syncs again. A retry with the same
  `requestId` waits for the same request. See [request routing](direct-fix.md).

## Private connections

Fleet runs the API on loopback and on each host's NetBird address at port
7412. Admin routes require loopback. Fleet clients try the local host first
when present, then the configured peers on connection failure. The app's
`GET /v1/mesh/health` checks the registered hosts' `/v1/health` endpoints
in parallel. The first ready host can also supply metrics.

Android connects to the HTTPS listeners in `prism_hosts` on port 7414.
If configured, `prism_ca` authenticates these listeners. `PrismHosts`
probes them in order before dispatch. Health uploads, health queries and
recordings require a private host even with a custom API origin.
The phone keeps both parts of a recording on
one host per attempt. After a transient write failure, the upload job
retries later with the same record IDs and can choose a different host.
The A2UI catalog ID is a stable identifier and is never fetched.

Change this contract only together with both apps. New fields may appear in any
response at any time, so ignore fields you don't know. Removing or changing a
field needs a new version (`/v2`).

## At a glance

| What | Where |
| --- | --- |
| API | On the device: `PrismReplica.client(device)` (`shared/`), no network call per request |
| Sync | Rocky contacts on the hosts' NetBird addresses, TCP 7411 |
| Push | ntfy topic `prism-events` on `relay_url`, read with your existing relay token; it wakes the app |
| Identity | Rocky invitation from the owner host, set by Fleet |
| Updates (Android) | [GitHub Releases and Overdub](android-updates.md) |
| Phone metrics | Prometheus remote write to `telemetry_url` over NetBird |
| Open a thread on the Mac | `t3code://threads/<environmentId>/<threadId>` |
| Open a thread on the phone | `t3code://threads/<environmentId>/<threadId>` in T3 Code's app, else `https://<host>.netbird.cloud:3774/<environmentId>/<threadId>` |

## Direct requests

`Replica.use_hosts` gives a device its hosts (origins, the preferred one
first), its token there and the certificate their TLS is checked against. The
phone takes them from `prism_hosts`, `upload_token` and `prism_ca`, a Mac from
`/etc/prism/client.json`, which fleet writes for the `prism` CLI, and the
e-reader from its config. The token goes only to `https://*.netbird.cloud`,
loopback and NetBird addresses.

These routes exist on the hosts (`worker/src/device_api.rs`,
`worker/src/live_threads.rs`). They take a configured device's token or a dev
host's machine token:

| Route | What the host does |
| --- | --- |
| `POST /v1/threads/start` | Starts the thread in T3 and answers with its agent |
| `POST /v1/threads/{id}/messages` | Sends the message, to where the thread is now |
| `POST /v1/threads/{id}/stop` | Stops the thread's run, if it has one |
| `POST /v1/threads/{id}/organize` | Snoozes, settles, pins, archives, renames the thread or marks it unread ("Organize a thread" below) |
| `POST /v1/threads/{id}/questions/{question}/answer` | Answers the thread's question |
| `GET /v1/threads/{id}/activity` | The thread's status and steps, read from T3 now |
| `GET /v1/threads/live?since=&wait=` | What T3 runs now, below |

The bodies are the device's own (`POST /v1/agents` and so on, below). All paths
are under `/v1/threads/`, which the hosts' HTTPS listeners pass to the phone.

An error's `code` says whether the request may be sent again:

| `code` | Meaning |
| --- | --- |
| `not_started` (503) | Nothing was done. The next host may be asked. |
| `unknown` (504) | It may have been done. Only this host is asked again, with the same `requestId`. |
| any other | Final |

The device keeps each request in a file (`<replica>.outbox`) until it has a
final answer. While no host can take it, or the answer is out, the call answers
`202` with `"pending": true` and a `detail`, and the device tries again by
itself, up to once a minute. The same `requestId` again gives that request's
answer, for six days. A request no host took in six days ends as `expired`.
The file names the host before the request goes out, so a request the app's
end cut off goes to the same host again. A host whose replica is stuck
(`/v1/health` says `ok: false`) takes requests too, after the others.

The host keeps a launch in `<data>/device-requests/` before T3 gets it, and
writes the agent to Rocky once the replica takes it. For when the replica
refuses reads it also keeps the paired T3 sessions, the projects and the
default model, in `<data>/t3-sessions.json`, `projects.json` and
`default-model.json`.

### Live threads

`GET /v1/threads/live` answers `{revision, threads, questions, ended, answered,
unanswered}`: the rows of `running_threads` and `questions` as T3 has them now,
the last turns that ended (`{id, status}`), and the machines that did and
didn't answer. With `since` (a `revision`) and `wait` (at most 25 seconds) it
answers as soon as something changed. The host asks T3 every 5 seconds, and only
while a device waits.

While a device's replica is open it follows one host. `GET /v1/threads`,
`/v1/questions`, `/v1/agents` and an agent's activity then show T3's word for
every machine that answered, and the replica's rows for the others. Changes
reach the apps through the same stream as the replica's.

## Identity and enrollment

Each replica joins with a Rocky invitation and dials the seed contact.
It discovers additional peers from registered hosts. HTTP uploads use
separate credentials.

| Device | Invitation | Peers | Where from |
| --- | --- | --- | --- |
| Phone | setting `rocky_provisioning` | setting `rocky_peers` (one per line) | `prism-phone-enroll` over USB (`--settings-only` to rotate) |
| Mac | `rocky.provisioningFile` in the app's config (a file only the owner reads) | `rocky.peers` | fleet's Prism config (`--config FILE`) |

Phones and Macs only dial (`Options::dialer()`), so no worker lists them in
`PRISM_WORKER_PEERS`; an old dial-only contact (route `tcp://127.0.0.1:9`)
there is skipped.

The device name is also who requested an action (`requestedBy`).

A device's identity in Rocky is its replica's provisioning. At the hosts it is
its device token (`prism token --device <name>`, valid while `<name>` is in
their config's `devices`), or a dev host's machine token for the Mac app.

## Conventions

- JSON in and out, `Content-Type: application/json`.
- Times are Unix seconds (integers). `0` or a missing field means none.
- Errors return a non-2xx status with `{"error": "<text to show the owner>", "code": "<code>"}`.
  The codes are `invalid` (400), `unauthorized` (401), `not_found` (404),
  `conflict` (409, e.g. a fix without instruction on an alert that ended),
  `unavailable` (503, e.g. the target machine is offline or T3 does not
  answer; `error` says which). The leader's error for a request it ran
  arrives as text; `call` gives it the server's status (`not_found`,
  `conflict`, `unavailable`, else `invalid`). The
  `error` text is written for the owner and safe to show verbatim.
- Actions that start agents take some seconds (a host asks the target's T3
  first). An action answers `202` with `"pending": true` when its outcome
  isn't known in time (above); a pending agent start has an empty agent `id`.
- Every action takes an optional `requestId` (any string, at most 200
  bytes). The leader performs an action only once per `requestId` and a
  retry waits for the same request. Send a fresh UUID per user tap and reuse
  it when you retry.

## Alerts

An **alert** is one episode of something that fires. It comes from one of two
places:

- `kind: "alert"`: a cluster alert from a vmalert rule or a CronJob, through
  Alertmanager.
- `kind: "machine_event"`: a failed check a machine reported with
  `prism run <check> -- …`, an alert the server keeps itself (`HostCheckFailed`).
  The next successful run of the same check resolves it.

### The Alert object

```json
{
  "id": 42,
  "kind": "machine_event",
  "name": "brew-update",
  "alertname": "HostCheckFailed",
  "category": "Machines",
  "brief": "Nightly Homebrew update",
  "severity": "warning",
  "host": "demo-mb",
  "check": "brew-update",
  "summary": "brew-update failed on demo-mb (exit code 1)",
  "description": "",
  "command": "/path/to/brew-update",
  "output": "…the last 4,000 characters of output…",
  "labels": {"alertname": "HostCheckFailed", "machine": "demo-mb", "check": "brew-update", "severity": "warning", "source": "prism"},
  "state": "open",
  "startsAt": 1763470000,
  "createdAt": 1763470012,
  "updatedAt": 1763470012,
  "endedAt": 0,
  "agents": [ { "…": "Agent objects, newest first" } ]
}
```

| Field | Meaning |
| --- | --- |
| `id` | The alert's number, the owner's `#42`. Unique per episode, never reused. |
| `kind` | `alert` or `machine_event`. |
| `name` | What to show as the title: the check for a machine event, otherwise the alert name. |
| `alertname` | The `alertname` label. |
| `category` | One of `Machines`, `Cluster nodes`, `etcd and DNS`, `Workloads`, `Storage`, `Databases`, `Backups`, `Public websites`, `Monitoring`, `CI and updates`, `Other`. Group by it in this order. |
| `brief` | A short description of what this alert means, from the server's catalog. It may be empty. |
| `severity` | `critical`, `warning` or `info` (other values are possible from custom rules; treat them as `warning`). |
| `host` | The machine it concerns (the `machine` label), or `""` for the cluster. |
| `check` | The machine check's name, or `""`. |
| `summary`, `description` | From the alert's annotations. Untrusted text: show it as plain text, never as markup or links. |
| `command`, `output` | For machine events: the command and the tail of its output. Show them in monospace. |
| `labels` | Every label. |
| `state` | `open`, `resolved` (it recovered), `gone` (Alertmanager no longer had it; cluster alerts only) or, on episodes from before alerts could only end by themselves, `dismissed`. |
| `startsAt` | When the episode started (Alertmanager's `startsAt`, or the first failed run of a machine event), never later than `createdAt`. |
| `createdAt` | When the server first saw this episode. |
| `updatedAt` | When the alert last changed. |
| `endedAt` | When it left `open`, or `0` while it is open. |
| `agents` | The agents started for this alert. |

### List

`GET /v1/alerts?state=open|recent|all` returns `{"alerts": [Alert…]}`, newest
first:

- `open` (the default): every open alert.
- `recent`: every open alert, plus those that ended in the last 7 days.
- `all`: everything the server still has (it keeps the latest episode of each
  alert).

`GET /v1/alerts/{id}` returns one Alert, or `404`.

### Actions on an alert

An alert ends only when its condition does; there is no dismiss or resolve.
The one action takes `POST` with an optional JSON body.

| Request | Body | What happens | Answer |
| --- | --- | --- | --- |
| `POST /v1/alerts/{id}/fix` | `{"instruction": "…"?, "requestId": "…"?}` | Starts an agent for the alert on the least busy dev host that has its project (docs/worker.md, "Requests for a host"). Without `instruction` it investigates the alert and fixes it where appropriate. With one, it follows the instruction. | `201 {"agent": Agent}` |

A `fix` without instruction on an alert that is no longer open answers `409`;
with an instruction it is allowed on any alert the server still has.

## Agents

### Start one

`GET /v1/agent-options?target=<machine>` lists the available `models` and
`projects` for the T3 environment that will run the agent. Omit `target`
or use `cluster` for the cluster host. The response includes the `machine`
name, the configured `defaultModel`, and `defaultProject` (its ID, or null
if the configured project is missing). Each project has an `id` and a
`name`, and its `icon` from T3 or null (`{"kind": "emoji", "emoji"}`, or
`{"kind": "monogram" | "lucide", "text" | "name", "color"}` with a Tailwind
colour name; without one, show the name's monogram); the empty ID means a
scratch folder. A project with a git remote has the ID `repo:<canonical key>`, one without
`host:<machine>/<its T3 ID>`; a repository's ID
(`repo:gitea.example.org/owner/name`) is the same on every machine. The list
also has the repositories of every other T3 Prism reaches, marked
`"clone": true`: starting an agent in one clones it from its remote next to
the machine's own project (or most of its repositories) and registers it in
that T3 first. SSH targets list only their workspace. SSH targets keep the runner's
configured workspace. `models` and `profiles` are empty: T3 owns its model
catalog and placement profiles (docs/placement.md). A launch in a T3 profile
sends the model `{"instanceId": "placement", "model": "<profile id or
label>"}`, which reaches T3 as `placementProfile`, and T3 picks the account.

`GET /v1/agent-options?target=auto` answers for the cluster machine, named
in `picked`: the machine is picked when the agent starts (`"target": "auto"`
below).

`GET /v1/projects` lists every project on every machine Prism reaches, the
same whichever machine an agent will run on: `{"projects": [{"id", "name",
"icon", "machines", "repository"}]}`, sorted by name, the scratch folder (ID
`""`) last. A project with a git remote (`"repository": true`, ID
`repo:<canonical key>`) is listed once with the machines that have it, and is
cloned on any other machine an agent starts in it. A folder without one has
the ID `host:<machine>/<its T3 ID>` and works on that machine only. Two
projects of one name are told apart by the repository's owner
(`owner/name`) or the folder's machine (`name · machine`).

`POST /v1/agents`:

```json
{"task": "do", "target": "demo-mb", "request": "update Xcode's command line tools", "requestId": "…"}
```

| Field | Meaning |
| --- | --- |
| `task` | `"do"`. Kept for the apps that send it; the request alone says what the agent does. |
| `target` | A machine name or alias from `GET /v1/machines`, or `"cluster"` / omitted for the cluster, or `"auto"`: the machine T3's own Auto picks among those that have the project or can get it, the one a folder's ID names being only where T3 is asked. With no answer from T3 the agent starts on the folder's machine, else on the cluster. T3 may move it to another machine later. `"via/machine"` picks the machine whose T3 link to use, or the SSH runner. |
| `request` | What to do, at most 10,000 characters. Required. |
| `model` | Optional `{instanceId, model}` from the target's options, or a T3 placement profile as `{"instanceId": "placement", "model": "<profile id or label>"}`. Used only for this launch, with the model's default reasoning. When omitted, use the saved model and reasoning. |
| `projectId` | Optional project ID from the target's options, or `"auto"`: the server's text generation model (`text_generation` in its config: an OpenAI-compatible `url` and a `model`, with the key PRISM_TEXT_GENERATION_KEY) reads the request and picks one of `GET /v1/projects`, or a scratch folder when its answer names none of them. An empty string starts in scratch; omitting it uses the configured workspace. Picking another project on the cluster host targets the machine rather than the cluster. |

It answers `201 {"agent": Agent}`. A target that is offline or has no route
answers `503` with an `error` that says so. No agent is started.

### The Agent object

```json
{
  "id": "mcp:launch:9e47…",
  "task": "investigate",
  "title": "Investigate: #42 HostCheckFailed",
  "alertId": 42,
  "target": "demo-mb",
  "state": "running",
  "runStatus": "running",
  "questionPending": false,
  "lastMessage": "",
  "createdAt": 1763470100,
  "updatedAt": 1763470160,
  "requestedBy": "demo-pixel",
  "t3": {
    "environmentId": "65bb4709-a12d-4923-9b69-89f7f77f0fc9",
    "threadId": "mcp:launch:9e47…",
    "host": "demo-mb",
    "link": "https://app.t3.codes/threads/…"
  }
}
```

| Field | Meaning |
| --- | --- |
| `id` | The T3 thread ID. It is also the agent's ID in this API (percent-encode it in paths). |
| `task` | `fix`, `do`, `alert`, `deploy`, `retire`, `investigate` (fix without instruction on an alert) or `instruct` (fix with instruction on an alert). |
| `title` | The T3 thread's title. |
| `alertId` | The alert it works on, or `0`. |
| `target` | `cluster` or the machine it works on. |
| `state` | `running` (a turn is in progress), `waiting` (it asks the owner a question, see `questionPending`), `finished` (the last turn completed), `failed` (the last turn failed or was interrupted) or `stale` (no activity for three days; the server stopped watching it). |
| `runStatus` | T3's thread status as last seen, for display only. |
| `questionPending` | The agent waits for an answer. Answer it in the app ("Questions" below) or open the thread to answer it in T3. |
| `lastMessage` | The final message of the last finished turn: Markdown, untrusted, at most 4,000 characters (it ends with `…` if cut). Render it with links disabled or shown as plain text. |
| `createdAt`, `updatedAt` | Unix times. |
| `requestedBy` | The device that started it, or `""` for one started before Prism. |
| `t3.environmentId` | The T3 environment the thread lives in. |
| `t3.threadId` | The thread. |
| `t3.host` | The fleet machine that runs the thread, which is not always `target`: an agent for a machine without T3 runs on its SSH runner. |
| `t3.link` | T3's own link as it returned it, for reference only. Build your own link (below). |

### Follow its activity

`GET /v1/agents/{id}/activity` reads the agent's thread from its T3 now and
answers:

```json
{
  "agent": Agent,
  "status": "running",
  "items": [
    {"id": "…", "position": 12, "runId": "…", "type": "command_execution",
     "status": "completed", "title": "du -sh /var/cache", "text": "4.1G\t/var/cache", "truncated": false}
  ]
}
```

| Field | Meaning |
| --- | --- |
| `agent` | The Agent. While T3 says a turn runs, its `state` is `running` or `waiting` even before the server's watcher notices. |
| `status` | T3's thread status now. |
| `items` | The latest steps, oldest first, at most 40. |
| `items[].type` | T3's item type: `user_message`, `assistant_message`, `command_execution`, `file_change`, a tool call (`mcp_tool_call`, `dynamic_tool_call`, `web_search`, …), `plan` and others. Show unknown types plainly. Reasoning is left out. |
| `items[].status` | `running`, `completed` or `failed`. |
| `items[].title`, `items[].text` | Untrusted. Messages are Markdown, at most 4,000 characters; every other step's text is cut to 300. `truncated` says the text was cut. |
| `items[].embed` | Optional, only on a step that showed a page with T3's `html_render` (a chart, a diagram, a mockup); left out on every other step and by workers before it. `{"title", "height", "state", "html"}`: `height` the frame height T3 was asked for in CSS pixels (80 to 2,000); `state` `ok` with `html` (untrusted, at most 64 KB), `too_large` (over 64 KB: point the owner to T3) or `unavailable` (the worker couldn't read it, or it is one of the thread's older pages: only the newest three carry their HTML). Show it sandboxed as T3 does: scripts may run, but no storage, files, app bridge or navigation (Android: assistant/HtmlPage.kt, core/PageSandbox.kt). |
| `putAway` | How the owner put the thread away in T3: `snoozed`, `settled` or `archived`. Empty when they didn't. Left out when T3 wasn't asked now and the replica answers. |
| `statusSurface` | Optional. The thread's own status, which it published via Prism MCP (`status_set`, docs/prism-mcp.md "Thread status") and can replace at any time: an A2UI v1.0 surface `{surfaceId, catalogId, components, dataModel}` in Prism's catalog, display-only (no actions). Left out while the thread has published none. Untrusted, like `items`. Android's overlay accepts display-only components (`Text`, `Icon`, `Row`, `Column`, `List`, `Card`, `Divider`, `Progress`, `Metric`, `Checklist`). It shows links as text, draws icons locally, and blocks network fetches and actions from the surface. Other components, including `Image` and `Tabs`, trigger the fallback with the state, title and latest line. |

The prompt Prism launched the agent with is not shown: the thread's first
message is the owner's request instead, or left out when the agent had none
(an alert investigated without instruction). Poll it every few seconds while
the agent runs. A T3 that does not answer gives `503`.

### Send a follow-up

`POST /v1/agents/{id}/messages` with `{"text": "…", "requestId": "…"}` sends
the owner's message into the agent's thread: it starts a new turn when the
agent is idle, or steers the running one. `text` is required, at most 10,000
characters. `attachments`, optional, are up to 10 files sent with it, as
`[{"id", "name", "mimeType", "sizeBytes", "type"}]`: each is staged on the
thread's T3 first through the workers' `POST /v1/agents/{id}/attachments`
(below), whose answer gives each of them. `type` is T3's attachment type:
`image` (a JPEG, PNG, WebP or GIF of at most 10 MB) or `file` (any MIME
type, at most 50 MB); without it, the type the upload would have chosen.
The references travel with the message. The worker verifies each
reference's signature against the agent ID, unwraps its raw T3 attachment ID,
and sends them with the text as one message (`t3_thread_send_attachments`).
If the reference does not verify, the thread is linked through another T3, or
T3 refuses the attachments, it gets the text with a note that the
attachments are missing. It answers `200 {"agent": Agent}` with the agent `running`; the
server follows the turn and pushes `agent.finished` when it ends, as for the
first. A T3 that does not answer gives `503` and nothing is sent.

### Stage an attachment for a follow-up (workers)

`POST /v1/agents/{id}/attachments?name=<file name>` on the workers (or `prism
host`, not the local replica), with the original file itself as the body (a
photo at full resolution, a PDF, any file; `Content-Type` its MIME type, at
most 50 MB; whatever says it is an image, JPEG, PNG, WebP, GIF, HEIC/HEIF or
AVIF, is verified against the body's magic bytes; `.` and `..` file names
are refused), stages it on the T3 the agent's thread runs on via the same
`thread_route` used by follow-up delivery (`t3_attachment_prepare_upload`):
a JPEG, PNG, WebP or GIF of at most 10 MB as an `image`, anything else as a
`file`. It answers
`201 {"attachment": {"id", "name", "mimeType", "sizeBytes", "type"}}`,
where `id` is a worker-signed reference (`<rawId>.<hmac>`) binding the T3
attachment ID to `{id}`. It attaches nothing by itself. It takes a per-device
upload bearer token (`device:<name>.<sig>`, minted with `prism token --device
<name>` and delivered to the phone as `upload_token` through its replicated
`android.settings.<device>` row, so every replica can read it; it is valid
only while `<name>` is in the worker config's `devices`, and removing the
device revokes it once the workers and `prism host`s restart or roll out
with the new config, since they read it once at start; a worker or host
whose `devices` is empty refuses every device upload), or a machine token
belonging to the agent's own machine (`403` for another machine's token; the
shared telemetry login is not accepted). Uploads are rate-limited per caller
(`429` with `Retry-After`). `Idempotency-Key` replays the original response
on the same worker for up to ten minutes. The worker returns `409 linked` if
the thread runs through another T3's link and `503` if `PRISM_EVENT_KEY` is
missing or T3 can't stage the file.

### Stop it

`POST /v1/agents/{id}/stop` with `{"requestId": "…"}` interrupts the agent's
run through a T3 that reaches it (`t3_thread_interrupt`, `stop: true`). It answers `200 {"ok": true}`,
also when the agent is not running (then nothing is sent), `404` for an
unknown agent and `503` when its T3 does not answer. The watcher records
the outcome when T3 reports it.

### Open the thread

The apps answer an agent's questions and send follow-ups through the server.
For anything else they open the thread in T3:

- **macOS:** `t3code://threads/<environmentId>/<threadId>`, with each part
  percent-encoded (`:` becomes `%3A`). This opens the T3 desktop app.
- **Phone:** the same `t3code://threads/<environmentId>/<threadId>` link, in
  T3 Code's Android app (`com.t3tools.t3code`). Without that app, T3's web app
  on the machine that runs the thread, over NetBird:
  `https://<host>.netbird.cloud:3774/<environmentId>/<threadId>`, each part
  percent-encoded. `<host>` is `t3.host`. (`GET /v1/machines` gives
  `t3WebOrigin` per machine.)

### List

`GET /v1/agents?state=active|recent|all` returns `{"agents": [Agent…]}`, newest
first:

- `active` (the default): `running` and `waiting`.
- `recent`: also the agents that finished in the last 7 days.
- `all`: also `stale` ones (at most 200).

`GET /v1/agents/{id}` returns one Agent.

## Threads

`GET /v1/threads` lists every top-level T3 thread running on every dev host,
newest first (by when it started): the threads the owner or an agent
started as threads of their own, never subagents (`parentThreadId`) or
delegated work (`delegatedFrom`). Prism's own agents are among them. The
scans that collect questions (below) list them every 30 seconds: the
leader for the T3s no `prism host` scans, each `prism host` for its own
(docs/worker.md, "Running threads"). The list is read from the replica, so
it is fast and lags T3 by up to half a minute; a thread no scan confirmed
for 15 minutes (its host and the leader both lost its T3) is left out.
Reload it when the replica's `running_threads` or `project_icons` change.

`GET /v1/threads/recent` lists up to 200 top-level threads that Prism
observed finish outside its agent list over the last seven days. It uses
the same response shape, with `updatedAt` set to the last finish time and
project fields omitted.

`GET /v1/threads/search?q=&limit=` on the worker searches every machine's T3
with T3's own search: titles, branches, pull requests, projects and messages,
without archived and subagent threads. It answers `{threads, more, unanswered}`.
Each thread has `id`, `environmentId`, `host`, `title`, `source` (`title`,
`user` or `assistant`: where it matched), and for a message `snippet` and
`at`. A query of several words also finds threads with only some of them,
after those with all; their `words` name them, rarer words first in rank.
`more` says that others match too. `unanswered` names the machines that
weren't searched. It needs a configured
device's token and logs neither the query nor what it found.

Without `q` it lists every open thread on every machine, read from T3 now:
those the owner has not settled, snoozed or archived, without subagents and
the copies left behind when a thread moves. Each has `id`, `environmentId`,
`host`, `title`, `status` (T3's), `updatedAt` and `state`: `asks` (a question
or an approval), `ended` (its turn is over, so it waits for the owner) or
`working` (a turn runs, or its own background work will start the next one).
Those that wait for the owner come first, each group newest change first,
with the start and end of what they last said (`starts`, `ends`; the first 40,
and empty when T3 didn't answer in time). The list is never cut short;
`unanswered` names the machines that are missing from it.

For a thread started directly in T3, Prism Live uses
`GET /v1/threads/{id}/conversation` on the worker to read its title, current
status and up to eight recent user or assistant messages. The worker calls
the T3 that the running-thread or thread-finish records name. When they name
none, name a machine it has no session with, or can't be read because the
replica is busy, and when that T3 doesn't answer a read, it asks every T3 it
reaches: this host's own, the paired ones, and those they link
(`worker/src/thread_reach.rs`). So a thread opens by its ID however old it is,
and a busy replica doesn't make reads fail. `404` means every T3 answered and
none has the thread; `502` names the machines that didn't answer.

Send a follow-up with `POST /v1/threads/{id}/conversation` and a JSON body containing `text`
and `requestId`, and optionally `mode`: `queue` (a new turn after the running
one), `steer` (into the running turn), `restart` (interrupts it) or `auto`
(T3 decides; the default, for older apps). Live sends `queue` unless the owner
asked to interrupt or redirect. Reuse the request ID when retrying the same
message. A successful response means T3 accepted the message, and its
`delivery` says how (`started`, `queued`, `steered`, `restarted`). These
endpoints require a configured device's bearer token. Use the agent endpoints
above for threads Prism launched.

`POST /v1/threads/{id}/retry` (`{"requestId"}`, a device's token) has T3
prepare the thread's workspace again after that failed ("Workspace
preparation failed") or was stopped, so its task never started: the Retry
button on the thread's status page in a chat, and the assistant's and Live's
`retry_thread`. It works for the agents Prism launched and for any thread on
a T3 Prism reaches. The worker sends T3 the command T3's own Retry sends
(`prepared-run.retry`, through the client API session of the thread's
machine), for the newest run that failed before it started. `200`: T3 is at
it, in the same thread and run. `409`: T3 has nothing to prepare again there.
`502`: T3 didn't confirm, so look at the thread first. `503`: Prism has no
client session for that machine now. A preparation the thread has gone on
without (a later message ran) isn't retried either. T3 keeps the run's ID, so
the push of its failure carries the time in its key, and how the retried run
ends is pushed too.

### Organize a thread

`POST /v1/threads/{id}/organize` takes `{"action": "…"}` and does what T3's own
thread menu does (`t3_thread_organize`, `t3_thread_update`):

| `action` | Also takes |
| --- | --- |
| `snooze` | `snoozedUntil`, an RFC 3339 time to come. Without it only the owner wakes the thread |
| `unsnooze`, `settle`, `unsettle`, `pin`, `unpin`, `archive`, `unarchive`, `mark_unread` | |
| `rename` | `title`, 1 to 200 characters |
| `regenerate_title` | |

It answers `200 {"ok": true, "title"}` once T3 has done it. `409 refused` carries
T3's reason, for example that a running thread can't be settled. The host refuses
to archive a thread whose turn runs, as T3's apps do. `504 unknown` means T3
didn't confirm. Like the other direct requests it takes a device's or a dev
host's token, and nothing waits for later: a request that found no host fails.

`GET /v1/threads/search?state=snoozed|settled|archived&limit=` without `q` lists
the threads put away so, newest change first, with `snoozedUntil`.
A thread's `GET /v1/threads/{id}/activity` says the same in `putAway`.

`GET /v1/threads/{id}/read?view=messages|changes&before=&limit=` reads one
bounded page of a thread, found the same way, newest first, with
`earlierPosition` to read on; `changes` keeps its file changes, diffs and commands. Live's watches,
reports and inbox (`/v1/live/*`, `POST /v1/threads/{id}/reports`) are in
[live-watches.md](live-watches.md).

```json
{
  "threads": [
    {
      "id": "mcp:launch:9e47…",
      "environmentId": "65bb4709-a12d-4923-9b69-89f7f77f0fc9",
      "host": "demo-mb",
      "projectId": "repo:gitea.example.org/demo/prism",
      "project": "prism",
      "projectIcon": null,
      "projectFavicon": "1f3a…",
      "title": "Fix the failing test",
      "status": "running",
      "agentId": "",
      "createdAt": 1763470000,
      "updatedAt": 1763470100,
      "seenAt": 1763470120
    }
  ]
}
```

| Field | Meaning |
| --- | --- |
| `id`, `environmentId`, `host` | The thread, where it lives and the machine that runs it: open it as an agent's thread ("Open the thread"). |
| `projectId`, `project` | Its project as `GET /v1/projects` names it (`repo:<key>` or `host:<machine>/<id>`), and the project's name; both empty for a thread without a project. |
| `projectIcon` | The icon chosen for the project in T3 (`{"kind": "emoji", "emoji"}`, `{"kind": "monogram" \| "lucide", "text" \| "name", "color"}`, as in the agent options), or null. |
| `projectFavicon` | When no icon is chosen: the revision of the picture T3 shows for the project, the favicon it finds in the workspace, to load with `GET /v1/projects/{projectId}/favicon`; empty when there is none, or it is larger than 48 KiB. |
| `title` | T3's title of the thread. |
| `status` | `preparing`, `queued`, `starting`, `running`, or `waiting` (it asks the owner: a question or an approval). |
| `agentId` | The thread's ID when Prism started it (`GET /v1/agents/{id}`), else `""`. |
| `createdAt`, `updatedAt` | T3's times of the thread, as the scan last wrote them (`updatedAt` up to 5 minutes behind). |
| `seenAt` | When a scan last confirmed it. |

Draw a thread's project as T3 does: the chosen icon, else the favicon, and
for a thread without either, the app's own icon. `GET
/v1/projects/{projectId}/favicon` (percent-encode the ID) answers
`{"projectId", "revision", "mime", "data"}`: the file as T3 served it
(`image/png`, `image/x-icon`, `image/svg+xml`, …), base64 in `data`, or
`404` when Prism keeps none. It comes from the replica too, so keep the
decoded picture per project and revision rather than on disk.

Start a thread with `POST /v1/agents` (`"target": "auto"`, `"projectId":
"auto"`), as the phone's assistant does; it shows in the list at the next
scan.

## Questions

The server collects every pending T3 user question (an agent asking the owner
with its ask-user-question tool) from **every thread** on every T3 it reaches:
the machines it calls directly and every machine their T3 links reach, not only
the agents Prism started. It scans them about every 30 seconds. A thread that a
machine reaches both directly and through a link is counted once. Prism doesn't answer
T3's permission approvals: a thread that waits for one shows as waiting, and
the owner answers it in T3.

### List

`GET /v1/questions` returns the open questions, oldest first:

```json
{
  "questions": [
    {
      "id": "c0b6…",
      "threadId": "mcp:launch:9e47…",
      "environmentId": "65bb4709-a12d-4923-9b69-89f7f77f0fc9",
      "host": "demo-mb",
      "title": "Clean up Homebrew",
      "createdAt": 1763470000,
      "agentId": "",
      "questions": [
        {
          "id": "colour",
          "header": "Colour",
          "question": "Which colour should the test use?",
          "multiSelect": false,
          "options": [{"label": "Red", "description": "Warm"}, {"label": "Blue", "description": "Cold"}]
        }
      ]
    }
  ]
}
```

| Field | Meaning |
| --- | --- |
| `id` | T3's request ID. It may contain `:` or `/`; percent-encode it in paths. |
| `threadId`, `environmentId`, `host` | Where the thread is, as in the Agent's `t3` ("Open the thread"). `host` is the machine that runs the thread. |
| `title` | The thread's title. |
| `createdAt` | When the server first saw the question. |
| `agentId` | The thread ID when Prism started this agent (`GET /v1/agents/{id}`), else `""`. |
| `questions` | One request may ask several questions; answer all of them at once. `options` may be empty (free text only). `multiSelect` allows several options. |

The list is read from the server's database, so it is fast. It lags T3 by up to
half a minute: a question answered in T3 meanwhile answers `404` (below).

### Answer

`POST /v1/questions/{id}/answer`:

```json
{"answers": {"colour": "Blue", "parts": ["A", "B"], "note": "free text"}, "requestId": "…"}
```

`answers` maps each question's `id` to:

- an option's `label`, or free text, as a string;
- for a `multiSelect` question, a list of option labels (or free text as a
  string).

The server sends it to the thread's T3 (`t3_pending_request` `respond`),
naming options as T3 expects. Free text goes to the agent as written (trimmed).
It answers:

- `200 {"ok": true}`: answered. The question is closed and `question.closed` is pushed.
- `400 invalid`: a question is not answered, an answer is not a string or a
  list of strings, a list names something that is not an option, or the
  question takes options only. `error` says which.
- `404 not_found`: the question is no longer pending (answered in T3 or on
  another device, or the run ended). It is closed; reload the list.
- `503 unavailable`: the thread's T3 does not answer now. The question stays
  open; try again.

## Machines

`GET /v1/machines` returns:

```json
{
  "cluster": {"name": "cluster", "runsOn": "demo-server", "workspace": "/home/…/selfhosted-platform"},
  "machines": [
    {
      "name": "demo-mb",
      "aliases": ["mb", "macbook"],
      "description": "",
      "t3": true,
      "route": "direct",
      "via": "",
      "reachable": true,
      "state": "reachable",
      "detail": "",
      "sshRunner": true,
      "openAlerts": [42],
      "t3WebOrigin": "https://demo-mb.netbird.cloud:3774"
    }
  ]
}
```

| Field | Meaning |
| --- | --- |
| `t3` | The machine runs T3. Otherwise its agents run on an SSH runner. |
| `route` | How the server reaches it: `direct` (it calls the machine's T3), `link` (through `via`'s T3 link), `ssh` (no T3; agents run on `via`, the SSH runner), `none` (no route: not paired, or no runner answers) or `reports` (it only reports events). |
| `reachable` | An agent can start there now. |
| `state` | T3's word for it: `reachable`, `not reachable`, `not paired`, a link status, … Show it as is. |
| `detail` | e.g. `session expires in 3 days`; may be empty. |
| `openAlerts` | IDs of its open machine events. |
| `t3WebOrigin` | Where its T3 web app is over NetBird, or `""` without T3. |

From the replica, a machine has the fields the leader records in its
`machines` row (`name`, `aliases`, `description`, `t3`, `reachable`,
`t3WebOrigin`) and `openAlerts`; `cluster`, `route`, `via`, `state`,
`detail` and `sshRunner` are absent (the apps default them). The leader
refreshes the rows every 30 s; the call itself is local and cheap.

The worker serves the same view at `GET /v1/machines` to the admin token only
(`prism machines` in a worker pod prints it as text); the apps read machines
from their Rocky replica.

### Metrics

`GET /v1/machines/metrics` returns the performance of every host that
reported metrics in the last week: the fleet hosts and the cluster nodes,
from node-exporter through the cluster's metrics store (ClickHouse's
`observability.metrics`, read with PromQL). Names are the hosts' names
(`instance`), the same as in `GET /v1/machines` for machines Prism knows.

```json
{
  "time": 1763470000,
  "hosts": [
    {
      "name": "demo-mb",
      "online": true,
      "metricsDelayed": false,
      "lastSeen": 1763469990,
      "os": "Darwin 27.2.0",
      "arch": "arm64",
      "bootTime": 1762946714,
      "cpu": 0.64,
      "cores": 18,
      "load": [17.62, 26.13, 31.66],
      "memory": {"used": 31756042240, "total": 51539607552},
      "swap": {"used": 767492096, "total": 2147483648},
      "disk": {"mount": "/System/Volumes/Data", "used": 638755143680, "total": 994610155520},
      "filesystems": [{"mount": "/System/Volumes/Data", "used": 638755143680, "total": 994610155520}],
      "network": {"receive": 325822.09, "transmit": 967289.99},
      "battery": {"level": 0.59, "charging": true},
      "history": {"start": 1763462760, "step": 120, "cpu": [0.21, 0.2, null, …], "memory": [0.61, …]}
    }
  ]
}
```

| Field | Meaning |
| --- | --- |
| `time` | When the server read the metrics. |
| `hosts` | Sorted by name. |
| `online` | The host reported within the last 3 minutes, or the answering worker's own `/health` probes find it live (a registered `prism host`). An offline host keeps `name`, `lastSeen`, `bootTime` and `history`; its current values are `null` or empty. |
| `metricsDelayed` | `online` by the probes only: its newest sample is older than 3 minutes (a metrics backlog, slow ingest). Its current values are `null` or empty, as for an offline host. |
| `lastSeen` | The host's own clock at its last report. |
| `os`, `arch` | uname's system and release (`Linux 7.3.4`), and the machine (`x86_64`, `arm64`). |
| `bootTime` | When it booted; uptime is `time - bootTime`. |
| `cpu` | The busy share of all cores over the last 5 minutes, 0–1, or `null`. |
| `cores` | Logical CPUs. |
| `load` | Load averages over 1, 5 and 15 minutes, or `[]`. |
| `memory` | Bytes in use and installed. Linux: what `MemAvailable` does not cover. macOS: Activity Monitor's "Memory Used" (app memory, wired and compressed). |
| `swap` | Bytes of swap in use and configured, or `null` without swap. |
| `disk` | The main filesystem (`/`, or the data volume on macOS), or `null`. |
| `filesystems` | One per disk, `disk` first, then by mount: filesystems of at least 1 GiB that are writable (mounted disk images and the sealed macOS system volume are left out; `/` always counts) and not tmpfs. Mounts that share a disk (APFS volumes of one container, bind mounts, btrfs subvolumes) are listed once, by the main mount or else the shortest. The apps draw a bar for each. |
| `network` | Bytes per second received and sent over the last 5 minutes, all interfaces except loopback, containers and VPN tunnels. |
| `battery` | A laptop's charge (0–1) and whether it charges, or `null`. |
| `history` | CPU and memory use (0–1) over the last two hours, one value per `step` seconds from `start`; `null` where the host reported nothing. |

From the replica, `hosts` are the metrics the leader stored in each
`machines` row and `time` is when it last stored them; a host without
metrics is left out.

## Model and reasoning

`GET /v1/settings/model` returns:

```json
{
  "model": {"instanceId": "codex", "provider": "codex", "model": "codex-demo/gpt-6.1-sol"},
  "reasoning": {"current": "xhigh", "default": "medium", "levels": ["low", "medium", "high", "xhigh"]},
  "models": [{"instanceId": "codex", "provider": "codex", "model": "codex-demo/gpt-6.1-sol"}, …]
}
```

`model` is the `model` setting (`{}` when unset). `models` is empty and
`reasoning` is `null`: the model catalog came from the T3 hosts' placement
reports, and T3 owns it now (docs/placement.md).

- `PUT /v1/settings/model` `{"instanceId": "codex", "provider": "codex", "model": "codex-demo/gpt-6.1-sol"}`
  stores the model (the replica's `settings`, key `model`) that agent
  launches omitting `model` start with; `instanceId` and `model` are
  required. Alert fixes name no model or profile: T3 places them with its
  own default. It returns the same object as the GET.
- `PUT /v1/settings/reasoning` `{"level": "high"}` (or `"default"`) stores
  the level for the current model (key `reasoning:<instanceId>/<model>`).
  Each model keeps its own. The worker does not pass it to T3 yet. It returns
  the same object as the GET.

`GET /v1/agent-options?target=` answers the machine, the `model` setting as
`defaultModel`, and the machine's projects from the replica's `projects` plus
the scratch folder.

## Placement profiles

T3 owns them (docs/placement.md): the phone API's `/v1/placement` routes
and the `placement.changed` push are gone.

## Subscriptions

A subscription is a small JavaScript script the assistant writes for the
owner ("tell me when Theo updates t3skills", "ring my phone when the
ticket sale opens"), which the leading worker runs on a cron schedule in a
sandbox (`worker/src/subscriptions.rs`). When it finds what the owner waits
for, it calls `notify()`, and the apps notify with the subscription's
urgency. Rocky tables: `subscriptions` (what devices write),
`subscription_state` (what the leader writes after each run),
`subscription_events` (what they sent) and `subscription_tests` (dry runs).
Scripts can also read with the owner's tools and propose actions, kept in
`subscription_options` and `subscription_actions`: [automations.md](automations.md).

| Call | What |
| --- | --- |
| `GET /v1/subscriptions` | `{"subscriptions": [Subscription], "events": [SubscriptionEvent], "actions": [SubscriptionAction]}`: every subscription, newest first, the latest 100 notifications, newest first, and the actions they proposed: open ones, the next to happen first, then those over in the last week. |
| `POST /v1/subscriptions` | Body `{"id"?, "requestId"?, "title", "description", "script", "schedule", "timezone", "urgency", "enabled", "config"?, "access"?}` (without `config` or `access` they stay as they are): creates one when no `id` is given (its id comes from `requestId`, fresh per create; a retry with the same one saves the same subscription), or replaces the one `id` names; its state stays. The schedule and time zone are checked. Answers `{"subscription"}`. |
| `PUT /v1/subscriptions/{id}/enabled` | `{"enabled": bool}`: pauses or resumes it. `{"subscription"}`. |
| `POST /v1/subscriptions/{id}/run` | Runs it at the leader's next tick, as its schedule would. `{"subscription"}`. |
| `DELETE /v1/subscriptions/{id}` | Deletes it. Its sent notifications stay until they are a week old. |
| `PUT /v1/subscriptions/{id}/access` | `{"accessDigest", "allowed": [accessId]}`: the owner's opt-in. Exactly this access goes without asking from now on. `409` when the script, config or access changed since `accessDigest`. `{"subscription"}`. |
| `POST /v1/subscriptions/actions/decide` | `{"approve": [{"id", "revision"}], "dismiss": [id]}` (at most 200): the owner's decision. Answers `{"decision": {"approved", "dismissed", "changed"}}`, lists of ids; `changed` were no longer what the owner saw, or over, and are left alone. |
| `POST /v1/subscriptions/events/dismiss` | Body `{"ids": [eventId]}` (at most 200): dismisses those notifications, subscriptions' and machines' alike. They leave the Inbox on every device, and the leader no longer posts one it hasn't yet. Answers `{"dismissed": n}`, the number there were; an id with none is no error. |
| `POST /v1/subscriptions/test` | Body `{"script", "requestId", "state"?}`: a dry run on the leader, from `state` (default `{}`). Nothing is sent and no state is kept. Answers `{"test": {"done", "ok", "error", "logs", "notifications", "state", "durationMs"}}` once the leader ran it, or `202` with `"done": false` (call again with the same `requestId`). |

Machines notify the owner the same way, without a subscription: `prism
notify [--urgency U] [--url URL] <title> [body|-]` and `prism ring <title>
[body]` on any fleet host (`POST /v1/notify`
with the machine's token, the event API, not part of this contract). Their
notifications are SubscriptionEvents with no `subscriptionId` and the
machine as `source`, pushed as `subscription.fired` with the machine in
`host`. So any agent can ring the owner's phone.

A Subscription: `id`, `title`, `description`, `script`, `schedule`,
`timezone`, `urgency`, `enabled`, `createdBy`, `createdAt`, `updatedAt`, and
from its runs `lastRunAt`, `lastStatus` (`""`, `ok`, `error`), `lastError`,
`lastLog`, `nextRunAt` (0 while paused), `runs`, `failures` (in a row) and
`fired`; and `config`, `access` (`[{"id", "kind", "tool", "arguments",
"allowed"}]`) and `accessDigest`. A SubscriptionAction: `id`,
`subscriptionId`, `key`, `kind` (`tool`, `ring`), `title`, `detail`, `tool`,
`arguments`, `at`, `expiresAt`, `revision`, `state` (`pending`, `approved`,
`applying`, `applied`, `failed`, `unknown`, `dismissed`, `expired`),
`automatic`, `approvedBy`, `result`, `error`, `createdAt`, `updatedAt`. A
SubscriptionEvent: `id`, `subscriptionId`, `title`, `body`, `url`,
`urgency`, `at`, `source` (the machine that sent it, or `""`).

**Schedule.** Five cron fields, `minute hour day-of-month month day-of-week`
(`*/15 * * * *`, `0 8 * * 1-5`), in the subscription's IANA time zone. Runs
are at most once a minute; a run the leader missed (no leader for a while)
runs once when it is back, not once per missed slot.

**Urgency.** `silent` (in the tab, a notification without sound), `normal`,
`urgent` (heads-up, with sound) and `ring` (the phone rings like an alarm,
full screen and through Do Not Disturb, until dismissed; a Mac repeats its
sound until the notification is clicked). `notify()` may name another
urgency for one notification.

### The script

Plain JavaScript (QuickJS, ES2023), run top to bottom on each tick. Every
call is synchronous; there is no `await`, no timers, no modules, no file
system and no process. What it has:

| Name | What |
| --- | --- |
| `state` | An object kept between runs (JSON, at most 64 KB). Starts as `{}`. Change it in place or assign `state = {...}`. A failed run keeps the state from before it. |
| `fetch(url, {method, headers, body})` | HTTP(S), returns `{status, ok, headers, text, json()}`. At most 20 a run, 2 MB each, 20 s each; `body` a string or an object (sent as JSON). Only public `http(s)` addresses: no cluster-internal or private ones. |
| `notify({title, body, url, urgency, key})` or `notify(title, body)` | Sends a notification. At most 5 a run. One with a `key` is sent once. |
| `log(...)` / `console.log(...)` | Lines shown with the run (the last 50). |
| `now` | The run's time, seconds since 1970. |
| `first` | `true` on the subscription's first run, so it can remember what exists without notifying. A dry run is a first run when it starts from no state (`{}`). |

Automations have more: `config`, `tools.read`, `write`, `propose`, `action`, `time`
and `fresh` ([automations.md](automations.md)).

A run may take 30 seconds. Throwing fails the run: its error shows on the
subscription, and after 3 failures in a row the leader opens a warning
alert, `SubscriptionFailing` ("Subscriptions"), with the latest error. The
next successful run ends it, as does pausing or deleting the subscription.

```js
// Theo's t3skills: notify on every new commit on the default branch.
const r = fetch("https://api.github.com/repos/t3dotgg/t3skills/commits?per_page=5");
if (!r.ok) throw new Error("GitHub answered " + r.status);
const commits = r.json();
const latest = commits[0].sha;
if (!first && state.sha && latest !== state.sha) {
  const seen = commits.findIndex(c => c.sha === state.sha);
  const fresh = commits.slice(0, seen > 0 ? seen : 1);
  notify({
    title: "Theo updated t3skills",
    body: fresh.map(c => c.commit.message.split("\n")[0]).join("\n"),
    url: "https://github.com/t3dotgg/t3skills/commits",
  });
}
state.sha = latest;
```

## Push

### Channel

Push goes through the owner's relay: ntfy at `push.url`, topic
**`prism-events`**.

- The server publishes there as its own ntfy user (`prism-server`), which may
  only write `prism-events`.
- Each app reads it **with its relay token** (`relay_token` on the phone,
  `relayTokenFile` on the Macs), which may only read `prism-events`.
- Keep one stream open: `GET /prism-events/json`.
- After a reconnect, catch up with `?since=<id of the last message you saw>`
  (ntfy keeps messages for a week), or `since=1h` on first start. Each message
  carries a `key`. Drop one whose `key` you have handled.

Why ntfy and not FCM: the relay is self-hosted, authenticated and reachable
without NetBird. The
Android app is distributed outside Google Play (it updates itself from this
server, "The Android app" below), and FCM would add
a Google project, a server credential and Google as a third party seeing every
alert, and gain nothing. The apps already use ntfy's catch-up. Push is only a
notification: the API stays the source of truth, so a lost push is repaired by
the next list call.

### Messages

The ntfy message's `message` field is a JSON string:

```json
{"v": 1, "type": "alert.firing", "key": "alert.firing:42", "time": 1763470012, "title": "#42 brew-update · demo-mb", "body": "brew-update failed on demo-mb (exit code 1)", "severity": "warning", "alertId": 42}
```

The server also sets ntfy's `title`, `priority` and `tags`, so a stock ntfy
client shows something useful. Priority: 5 for a critical `alert.firing`, 4 for
a warning one and for `agent.question`, 1 for `alert.ended`,
`agent.started`, `app.release`, `app.settings` and `question.closed`, 3 for everything else. The apps build their
own notification from the JSON.

| `type` | When | Extra fields | Suggested handling |
| --- | --- | --- | --- |
| `alert.firing` | A new alert episode starts | `alertId`, `severity`, `host` | Notify. Critical is high priority. Tap opens the alert. |
| `alert.ended` | An alert left `open` | `alertId`, `state` (`resolved`/`gone`) | Remove its notification and refresh. Don't notify. |
| `agent.started` | An agent started (from any device) | `agentId`, `alertId` | Refresh. Don't notify. |
| `agent.question` | A T3 thread asks the owner, whether Prism started it or not | `questionId`, `agentId`, `alertId`, `host`, `environmentId`, `threadId` | Notify. Tap opens the question (`GET /v1/questions`) or the thread in T3. For a thread Prism did not start, `agentId` is the thread ID and `title` is "Agent asks: <thread title>". |
| `question.closed` | A question was answered (in the app or in T3) or is no longer pending | `questionId`, `host`, `environmentId`, `threadId` | Remove the notification whose `agent.question` had this `questionId` and refresh the questions. Don't notify. |
| `agent.finished` | A turn ended | `agentId`, `alertId`, `state` (`finished`/`failed`), `host`, `environmentId`, `threadId` | Notify quietly. `body` is the start of `lastMessage`. Tap opens the thread. |
| `thread.finished` | A T3 thread Prism did not start finished a turn while the owner was away from their Macs (see "Presence") | `state` (`finished`/`failed`), `host`, `environmentId`, `threadId` | The phone notifies (one notification per thread, the newest turn's); a Mac ignores it. `title` is "Finished: <thread title> · <host>", `body` the turn's final message. Tap opens the thread. |
| `thread.cleared` | A turn the phone heard of in `thread.finished` no longer matters: the thread runs again, or in T3 the owner read it after the turn ended (`lastVisitedAt`, where T3 reports it), settled, snoozed or archived it | `host`, `environmentId`, `threadId` | Remove the thread's notification if it is still that turn's: the `key`s are `thread.finished:<turn>` and `thread.cleared:<turn>`, with the same `<turn>` (`<thread>:<run>`, and `:<time>` for one that failed). Don't notify. |
| `app.settings` | A phone's settings changed | `device` | The phone with that name applies its settings. Don't notify. No values in the push. |
| `notice` | Something the owner should do (e.g. a T3 session expires soon) | — | Notify quietly. |
| `app.release` | A new version of an Android package is published | `package`, `versionCode` | The app with that package checks for its update. Don't notify. |
| `subscription.fired` | A subscription's script called `notify()`, or a machine ran `prism notify`/`prism ring` (see "Subscriptions") | `subscriptionId` (empty for a machine's), `urgency` (`silent`/`normal`/`urgent`/`ring`), `url`, `host` (the machine) | Notify by urgency: `silent` without sound, `normal` as usual, `urgent` heads-up with sound, `ring` rings until dismissed (full screen on the phone). Tap opens `url` if any, else the Subscriptions tab. The `key` is the event's id. |
| `live.update` | News that ends a watch or needs the owner ([live-watches.md](live-watches.md)): never progress | `watchId`, `threadId`, `state` (the news' kind), `device` (whose watch it is) | Continue what waits for that watch, if anything does. Don't notify. The `key` ends in the inbox row's key and version. |

`title` and `body` are plain text, at most 200 and 1,000 characters. For
`agent.question`, `agent.finished` and `thread.finished` the message carries what the app needs to
open the thread without asking the API. An `agent.question`'s `body` lists the
questions, one per line.

## The Android app

The phone's Prism is its own Device Owner (`android/src/.../Dpc.kt`;
enrollment in [Android enrollment](android-enrollment.md)). The phone reads
settings from its replica. The publisher writes them to the host on loopback.

**Publishers** are the machines listed in `android_publishers` in the
workers' config. They authenticate with their machine event token (`prism token
<machine>`, the one `prism run` uses), sent as a bearer token to this API.
Fleet uploads the phone's settings with `android-publish --settings-only`.
Release builds use [GitHub Releases and Overdub](android-updates.md).
The endpoints below remain available to worker-hosted clients.

### Releases

Each Android package has its own channel, named by `?package=`
(`at.quickme.prism` when left out), so a debug build next to the
release app updates from its own. The release app has one channel per kind
of device, each with its own APK cut from the same build
(`android/variants.py`): `at.quickme.prism.phone` (arm64, the only one with
Rocky's library), `.tv` (32-bit) and `.watch` (32-bit, without NetBird).
`at.quickme.prism` has the universal APK, for a Prism from before the
channels and for a device whose channel has nothing published yet.

- `GET /v1/android/release?package=P` (anyone, no token) returns the
  published version, or `404`:
  `{"package", "versionCode", "versionName", "sha256", "size", "uploadedAt", "uploadedBy"}`.
- `GET /v1/android/release.apk?package=P[&versionCode=N]` (anyone, no
  token) returns the APK (`Content-Length`, `X-Version-Code`,
  `X-Content-SHA256`, `ETag`). The response is cut short if a newer version
  replaces it meanwhile. One byte range (`Range: bytes=a-b`, `a-`, `-n`)
  gets `206` with just those bytes, which is how a device downloads only
  what changed since its installed APK (`android/src/…/ApkDelta.kt`). With
  `versionCode`, another published version answers `409`.
- `PUT /v1/android/release?package=P&versionCode=N&versionName=V&sha256=H`
  (publisher only) takes the signed APK as the body, with a
  `Content-Length` of at most 200 MB. It returns `201` and the release, or
  `409` unless `versionCode` is higher than the published one, also if a
  newer upload finished first. It pushes `app.release`.

The device checks the size, the SHA-256, the package, the version code and
that the APK is signed with its own key before it installs it.

### Settings

A phone's settings are the keys of `android/res/xml/app_restrictions.xml`.
`prism-phone-enroll` writes them over USB (`--settings-only` rotates them),
and fleet's publisher may change most of them later:

- `PUT /v1/android/settings` (publisher only, on the workers):
  `{"device": "demo-pixel", "settings": {"relay_token": "…", "t3_url": null}}`.
  It replaces the device's settings and returns `{"device", "changed"}`. A
  string sets a key on the phone, `null` removes it (its default applies
  again), and a key left out stays as the phone has it. The workers keep them
  in the replicated `settings` table (`android.settings.<device>`), and the
  leader pushes `app.settings` (with `"device"`) once per change. They may
  set every key except how the phone reaches Prism and NetBird's enrollment
  (`prism_url`, `rocky_provisioning`, `rocky_peers`, `netbird_setup_key`,
  `netbird_management_url`) and `remote_buttons`.
- `GET /v1/android/settings` returns the calling device's own settings,
  `{"device", "settings", "updatedAt", "updatedBy"}`, or `404`. The phone
  asks its replica (`Replica.call`, for its `device_name`), so it needs no
  token. The workers don't serve it over HTTP.

The phone applies them when `app.settings` names it, when its replica's
`settings` change, every 6 hours and after a boot. Values are never logged.

### Metrics

- `POST /v1/telemetry/write` takes the phone's metrics as Prometheus remote
  write (snappy-compressed protobuf, at most 2 MiB; android/METRICS.md) and
  forwards the body with its `Content-Encoding`, `Content-Type` and
  `X-Prometheus-Remote-Write-Version` to `telemetry_url` in the workers'
  config. It needs basic auth: `telemetry_user` (`prism_phone`) and the
  phone's `telemetry_password`, which the worker compares with its own copy
  (`PRISM_TELEMETRY_PASSWORD`) and sends upstream; it reads no database.
  It answers with the upstream's status and an empty body: `401` for a
  wrong credential, `413` for a larger body, `502` when the upstream refuses
  the worker's credential or can't be reached, `504` after 10 s, and `503`
  while the worker has no `telemetry_url` or password.

## The assistant's conversations

The phone's assistant keeps every conversation in the replica, so it outlives
the app and reaches the other devices (the history screen,
`android/src/.../assistant/AssistHistory.kt`). These routes are only on the
device (`Replica.call`); the workers serve none of them. Times are Unix
seconds. A conversation is `{"id", "device", "title", "createdAt",
"updatedAt", "revision"}`; `device` is the one it was started on, `revision`
the committed one.

- `GET /v1/assistant/conversations?limit=N` returns
  `{"conversations": [...]}`, every device's, the most recently updated first
  (`limit` 1 to 500, default 500); deleted ones are left out.
- `GET /v1/assistant/conversations/{id}` returns `{"conversation", "entries":
  [{"id", "body"}], "history": ["…"]}` at the committed revision, or `404`
  (also once deleted). `entries` are the transcript's entries in order and
  `history` the model's messages in order, each the app's own JSON as a
  string.
- `PUT /v1/assistant/conversations/{id}` stores the conversation as it is
  now: `{"revision", "saveId", "title", "createdAt", "updatedAt", "entries",
  "history"}`, where `revision` is the committed one it builds on (0 for a
  new conversation) and `saveId` the app's ID for the revision it makes (a
  new one for every version). It returns `{"conversation": {"id",
  "revision"}}` with the new committed revision (the same when nothing
  changed). When the committed revision is already that `saveId`'s, the
  answer is the same as the first time: a save that committed but whose
  answer was lost (the replica timed out) succeeds when sent again. It writes only
  the rows that changed, under the new revision, and commits it last, so a
  save cut short is never read and the same `PUT` again is safe. `409`
  (`conflict`) when the conversation moved on since `revision` (another
  device saved it), `410` (`gone`) once it was deleted. The calling device
  started it if it is new. An ID is 1 to 100 letters, digits or `-_.:`; each
  entry's and message's JSON is at most 16 KiB (`400` otherwise): the app
  cuts long texts and never stores image or file bytes, only their names.
  A conversation may have any number of entries. Concurrent writers from
  several devices are not reconciled: the later save gets `409`.
- `DELETE /v1/assistant/conversations/{id}` deletes it with its rows and
  leaves a tombstone, which refuses every later save of that ID; it returns
  `{"ok": true}`, also for an ID the replica never had.

### Screen privacy

Before the phone assistant attaches screen context or a screenshot to a turn
(`ScreenPrivacy.kt`), it requires an active Prism assistant session, an
unlocked screen, `FLAG_SECURE` explicitly absent (`secure == false`), and a
foreground app not on the exclusion list. Both Android's `onHandleAssist`
callback and the shell-level task capture (`PRISM_CAPTURE_TASK`) check the
exclusion list and treat a match like `FLAG_SECURE` (returning no screen text,
URL, or screenshot). The exclusion list is seeded with common password
managers, authenticators, and banking/payment apps and can be edited or reset
in the Phone tab under **Screen privacy**. Page URLs included in screen
context have `?query` and `#fragment` stripped before leaving the phone.

## Presence

A Mac tells the leader whether the owner is at it, so the phone hears of a
finished T3 thread (`thread.finished`) only while they are not:

- `PUT /v1/presence` with `{"present": true, "reason": "input",
  "last_input_at": 1795255300}` writes the calling device's `presence` row
  and answers `{"ok": true}`. `reason` is `input` (present), `idle` (no
  keyboard or mouse input for 60 seconds), `lid` (lid closed, not in
  clamshell mode), `sleep`, `locked` (screen locked or another session in
  front) or `display` (displays asleep); `last_input_at` is the last input,
  in seconds since 1970. The Mac writes it on every change and every 10
  minutes while present; a row older than 15 minutes counts as away. The
  leader skips a write that changes nothing within those 10 minutes.

The leader sends a finished turn at once when no Mac is present. While one
is, it holds the turn: input on any Mac after the turn ended drops it (the
owner was there), a Mac going away without such input sends it then, and
after 15 minutes it is sent anyway (docs/worker.md, "Finished threads").

## Health

`GET /v1/health` returns `200 {"ok": true}` from the device's replica.

## Admin routes

The apps never call these. A host accepts them on loopback only with an
admin token derived from `PRISM_EVENT_KEY`. Owner operations also require
the root key in the body.

- `GET /v1/rocky/admins` → `{self: {person, node, admin, owner}, pending,
  stale, superseded}`: whether this worker is a Rocky admin, the persons (hex) of the
  live worker pods (`prism-worker-*`) and `prism host`s (`prism-host-*`)
  that aren't admins yet, of the gone ones (no live device) that still
  are, and (`superseded`) of those a later member with the same label
  replaced. All are `null` on a worker that can't list the members.
- `POST /v1/rocky/admins` `{root, people?, demote?}` → `{promotions,
  demotions}`, each `[{person, outcome, error?}]`: makes `people`, or
  without them every pending member, Rocky admins, and then demotes every
  stale one, signed with the database's root key phrase `root`. With
  `demote`, it demotes exactly those persons first and then promotes
  `people` or every pending member not among them, and demotes no one else. `outcome` is `promoted`,
  `alreadyAdmin`, `demoted`, `notAdmin`, `unknownPerson` or `refused` (with
  Rocky's `error`). `400 invalid` when `root` is not a root key phrase; `403
  not_admin` on a worker that isn't an admin. The root key is used for this
  one call and never stored, logged or returned.

`prism-worker make-admins` and `deploy/jobs/rocky-make-admins.yaml` call the
`POST` route (docs/worker.md, "Admin promotion").

## Sources and rollout

- The contract on the device: `rocky-prism-ffi/src/api.rs` (`Replica.call`),
  with `shared/`'s `PrismReplica.client` and `PrismClient`.
- The leader that runs the requests and keeps the tables: `worker/`
  (docs/worker.md).
- Fleet runs `prism host` on dev hosts (docs/worker.md).
- The `prism` command (`cli/`, Rust) is packages.<system>.prism in this
  flake, which fleet installs, and `/prism` in the worker image.
- Fleet machines report with `prism run` to `/v1/events` over loopback or
  NetBird using per-machine tokens.
