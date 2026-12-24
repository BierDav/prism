# Devices route, the workers and hosts run

The workers are how Prism normally acts: a device writes a request row, and
the leading worker runs it in T3 (docs/worker.md). A `prism host` runs the
requests for its own machine, with or without the cluster. The phone and the
Macs never launch T3 work themselves: when the workers are unreachable they
only route a request, pre-claimed for a live host or unclaimed for the
leader, and it runs once a host or the leader gets it. This page covers the
devices' T3 sessions, which the T3 hosts still register, and how a device
routes.

## Pairing: automatic

Nobody pairs by hand. Every fleet T3 host (`dev-host` and `prism-client`)
runs fleet's hourly `prism-t3-client-session` timer. The timer registers the
workers' own approval session (`prism register-t3`), the workers' own MCP
session when they want one from that machine (`prism register-t3-mcp`,
docs/worker.md) and, with
`prism register-t3-devices http://<host>.netbird.cloud:3773`, each Prism
device's sessions:

| Kind | What it is | Used for |
| --- | --- | --- |
| `client` | `t3 auth session issue`, orchestration read and operate, 30 days | approvals (T3's client API) |
| `mcp` | full-access MCP session, 30 days, from T3's MCP OAuth with a pairing code the host mints with a five-minute `access:write` session | Fix, Do…, follow-ups, stop, question answers |

The devices are `devices` in the workers' config (david-pixel, david-mb,
david-mm). `GET /v1/t3/device-sessions` tells the host when each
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

`Replica.call` (`rocky-prism-ffi/src/api.rs`) writes every request row
itself. A request for a dev host that runs `prism host` is written already
claimed `host:<machine>` when that host is live to the device: its
`/health` (port 7412 on its NetBird address) answered and says it runs that
kind of request (docs/worker.md, "prism host"). That covers a new agent for
that host (unless its project is `auto`), a follow-up or stop for an agent
on it, a question answer for its T3, an approval answer for its machine and
a fix whose execution host it is. The device probes those hosts before it
writes, all at once and bounded to 2 seconds, so a cold probe cache during a
cluster outage still finds a live host. The host acknowledges the request as
it picks it up and runs it; its outcome reaches the device by sync. The
host runs it as soon as it syncs in, and the device's call reads the outcome
as soon as it syncs back (both watch the request tables with Rocky's
observe), so neither waits for a poll.

### A new thread from the assistant: the phone picks its project

The leader picks an `auto` project with a model call (`pick_project` in
`worker/src/magic.rs`), and an `auto` request goes through the leader before
its host gets it: a second sync hop, the leader's tick and the call. So the
Android assistant picks a new thread's project itself before it writes the
request (`android/src/at/quickme/prism/assistant/core/ProjectPick.kt`): the
same prompt over the project catalog in its replica and the same reading of
the answer, through its own assistant gateway with the phone's text model
(else dictation's, a fast one), for at most 2 seconds. A project on one
machine (`host:<machine>/<id>`) sends target `auto` to that machine first
(`first_machine` in `rocky-prism/src/hosts.rs`): the request is written
pre-claimed for its live host, which asks its T3 where Auto starts the
thread and hands the request on when that is another machine
([worker.md](worker.md), "The machine of an `auto` agent"). A repository
project or scratch still goes to the leader, which asks T3 the same (without
a model call); so does `auto` when the phone's pick fails or takes too
long. The picked project is kept on the thread's card in the
chat, so a retried start sends the same request.

While the request runs, the chat already shows the thread's card as
starting and binds it to the thread once the start answers (Open in T3 then
opens it). The chat stays the assistant's
([ADR 0007](decisions/0007-chat-stays-the-assistants.md)).

Anything else is written unclaimed, for the leader, which routes it by the
same rules or runs it itself. The device checks the workers' health first
(`GET https://prism.quickme.at/v1/health`, remembered for 30 s when up,
10 s when down): while they answer, or a host holds the request, the call
waits for the outcome as before; while they don't and no host holds it,
the call answers `202` at once with the reason and the request waits for
the leader.

A device never claims a request as `device:<name>` and never calls T3 to
launch, answer or approve anything. A `device:` claim an older app wrote
goes back to the leader (or a host it routes it to) once it is older than
the claim timeout (5 minutes). An older app launched without the marker a
thread is looked for by, so the runner never launches such a request
unasked: before it claims the request, and without calling T3, it records
the attempt as `uncertain` and asks the owner whether to launch it, as for
a launch whose outcome is unknown (docs/worker.md, "Launch records"). The
record comes first because the claim overwrites who held the request.

New alerts and approvals still reach the devices through the workers, who
watch every T3 for approvals with their own sessions and push them.
