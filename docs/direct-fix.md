# Devices route requests to hosts

T3 requests don't take this way. They go to a host over HTTP
([Direct requests](prism-api.md#direct-requests)). This page is about alert
fixes.

The phone and Macs write each fix into Rocky. A live host can claim it
up front, otherwise the mesh leader routes it after sync. Only hosts launch
work in T3.

## Pairing: automatic

Nobody pairs by hand. Every fleet T3 host (`dev-host` and `prism-client`)
runs fleet's hourly `prism-t3-client-session` timer. The timer registers the
workers' own client session (`prism register-t3`), the workers' own MCP
session when they want one from that machine (`prism register-t3-mcp`,
docs/worker.md) and, with
`prism register-t3-devices http://<host>.netbird.cloud:3773`, each Prism
device's sessions:

| Kind | What it is | Used for |
| --- | --- | --- |
| `client` | `t3 auth session issue`, orchestration read and operate, 30 days | T3's client API |
| `mcp` | full-access MCP session, 30 days, from T3's MCP OAuth with a pairing code the host mints with a five-minute `access:write` session | Fix |

The devices are `devices` in the workers' config (demo-pixel, demo-mb,
demo-mm). `GET /v1/t3/device-sessions` tells the host when each
device's sessions with it expire. The host mints only the missing ones and
those with under 15 days left, so two sessions per device and kind exist at
most, and a device always holds one that outlives a two-week outage.
`PUT /v1/t3/device-session` checks the session against the host's T3 (its
environment and, for `client`, its permissions; for `mcp`, an MCP call)
and stores it in the replicated `settings` table as
`t3.device.<device>.<machine>.<kind>`. Each device reads its own from its
replica. T3's access settings list them as "Prism on <device>". Revoking one
there is safe: the host mints a new one within the hour.

The leader also publishes what targets and prompts need from its config
(`t3.config`: the machines, the cluster's workspace, the instructions and
the devices' public keys), without the workers' T3 URLs and credentials.

## How a device routes a request

`Replica.call` (`rocky-prism-ffi/src/api.rs`) writes the request row
itself. A fix whose execution host is live to the device is written already
claimed `host:<machine>`: its `/health` (port 7412 on its NetBird address)
answered and says it runs fixes (docs/worker.md, "prism host"). The device probes those hosts before it
writes, all at once and bounded to 2 seconds, so a cold probe cache during a
cluster outage still finds a live host. The host acknowledges the request as
it picks it up and runs it; its outcome reaches the device by sync. The
host runs it as soon as it syncs in, and the device's call reads the outcome
as soon as it syncs back (both watch the request tables with Rocky's
observe), so neither waits for a poll.

### A new thread from the assistant: the phone picks its project

A host picks an `auto` project with a model call (`pick_project` in
`worker/src/magic.rs`). The Android assistant picks a new thread's project
itself before it asks a host
(`android/src/at/quickme/prism/assistant/core/ProjectPick.kt`): the
same prompt over the project catalog in its replica and the same reading of
the answer, through its own assistant gateway with the phone's text model
(else dictation's, a fast one), for at most 2 seconds. The host then asks T3
where Auto starts the thread ([worker.md](worker.md), "The machine of an
`auto` agent"). The picked project is kept on the thread's card in the
chat, so a retried start sends the same request.

While the request runs, the chat already shows the thread's card as
starting and binds it to the thread once the start answers (Open in T3 then
opens it). The chat stays the assistant's
([ADR 0007](decisions/0007-chat-stays-the-assistants.md)).

For an unclaimed request the replica checks the registered hosts in parallel
over NetBird. If none answers after registration has synced, the app returns
`202` immediately. The request stays queued. A claimed request still waits
for its host. The Mac warns after two failed rounds, normally 30 seconds apart,
and clears the warning on the next success.

A device never claims a request as `device:<name>` and never calls T3 to
launch or answer anything. A `device:` claim an older app wrote
goes back to the leader (or a host it routes it to) once it is older than
the claim timeout (5 minutes). An older app launched without the marker a
thread is looked for by, so the runner never launches such a request
unasked: before it claims the request, and without calling T3, it records
the attempt as `uncertain` and asks the owner whether to launch it, as for
a launch whose outcome is unknown (docs/worker.md, "Launch records"). The
record comes first because the claim overwrites who held the request.

New alerts sync through Rocky. The leader sends a wake-up through ntfy.
