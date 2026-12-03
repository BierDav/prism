# Proposal: Prism as the agent platform

Status: requirements settled with the owner (2026-11-30). Next: architecture
design through the council, then development cycles. Nothing here is
implemented yet unless "Today" says so.

In one sentence: agents that live in Prism, work in Spaces on any machine or
OS, expose typed tunnels to apps that render on whatever device the owner is
using, and keep working when a dev host or the whole cluster is down. Roughly
"Kubernetes for agents and their workspaces", so scope must stay small per step.

## Principles

- **P1 Free for commercial use.** Everything reused must be free for the
  owner's commercial products (this ruled out StackBlitz/WebContainers).
- **P2 Few components, monolithic.** Prism is the monolith: `prism host` on
  every dev host, the `prism` CLI, the apps. Add libraries and tools,
  not services. No patchwork ("Fleckenteppich") of small services.
- **P3 Reuse, then rewrite, then fork.** Reuse existing projects as they are.
  If they don't fit, write new code (cheap with agents). Fork only as the last
  resort: forks are the most expensive to maintain (see `forks.md`,
  `fork-kit.md`). New features go into Prism rather than into the T3 fork
  where both are possible.
- **P4 Model-native harnesses.** Claude Code, Codex, opencode, unmodified. No
  custom harness.
- **P5 Configuration in Git.** Opted-in repositories are an allowlist; each
  repository carries its own config (dev container / Score-like files).
- **P6 Rolls out to every project**, nothing Heller-specific in the platform.
- **P7 Nothing runs that nobody uses.** Build on demand, suspend when idle.
- **P8 Owner-only and safe by default.** Everything behind the owner's
  sign-in; builds and agents sandboxed; secrets injected, never baked into
  images; debug bridges bound to localhost.
- **P9 Existing features are not sacred.** If a Prism feature (for example
  the A2UI cards) stands in the way of a simpler design, rework or remove it.
- **P10 Prism is client-only (owner decision of 2026-12-01).** Prism runs no
  workers in the cluster. It runs on the owner's own devices (the dev hosts,
  Macs and the phone, meshed over NetBird) and consumes the cluster's services
  like any other client: ClickHouse, mail, ntfy, Alertmanager, Gitea, the
  CLIProxy gateway. When the cluster is gone, Prism keeps working and only
  those services are missing. Duties the workers have today (the leader's
  scans, push, alert numbering, webhooks, the public endpoint, enrollment and
  the root key) move to the mesh; see "Prism leaves the cluster" below.

## User stories

Reviewing changes
1. Every PR, branch and commit has a link that opens a demonstration of
   exactly that state, on any device.
2. Nothing is built until the link is opened; then it builds fast from shared
   caches (e.g. a warm `main` checkpoint per repository).
3. While the owner looks, the preview stays alive and reloads on each push;
   when nobody looks, it is suspended.
4. Previews use the same data the owner works with, without harming it. For
   Heller (local-first, data in the browser per origin): one fixed preview
   origin, a Reviewer identity holding a review copy of the books.
5. Previews of server apps with a database get a copy (per branch or a shared
   review copy).

Agents
6. **One entry** for every task: development, server maintenance, status,
   research and personal things ("call mum", "weather tomorrow"). No
   Work/Personal switch: each task gets only the scopes it needs, and each
   thread carries a visible label.
7. Agents start **homeless in the lobby** and choose the Spaces they need. The
   same entry covers local work ("move into my MacBook").
8. Agents act like people: they **create** Spaces, **invite** each other,
   **visit** other Spaces through tunnels, **move** to another machine or OS,
   and **queue** for scarce resources (macOS slots, the phone's NFC).
9. Agents keep working when a laptop sleeps, and never prefix their commands
   for remote work (the harness runs inside its current Space).
10. Risky actions wait for the owner's approval in Prism (`kubectl` changes,
    payments, messages to people, root).

Spaces
11. Linux Spaces from the repository's config are the default.
12. macOS Spaces from a leased pool (Xcode, iOS Simulator, macOS Tauri build,
    signing). Apple allows two macOS VMs per Mac; no SIP workarounds.
13. Windows only if ever needed.
14. Moving to another machine keeps state (checkpoint); moving to another OS
    carries the work (Git, the native harness session) and rebuilds the
    environment.
15. Spaces start fast from prebuilt checkpoints.

Apps, tunnels, devices
16. Every Space offers **typed tunnels**: `http`, `tauri-ui`,
    `window`/`desktop`, `android`, `terminal`, and `tauri-mcp` for agents only.
17. Each tunnel renders natively where the owner looks: phone, Mac, watch, T3.
18. A Tauri app's Rust core runs on Linux while its UI renders on the
    owner's device ("Tauri puppet").
19. Agents test Android apps without blocking each other or the owner's
    phone: virtual phones by default; the real phone through per-agent virtual
    displays with side-by-side debug builds (`applicationIdSuffix`).

UIs
20. Several UIs on one system: the full T3 UI (desktop, web, Android/Expo),
    Prism on Android and macOS, a basic Wear OS app.
21. Every UI sees every thread on every machine, live.

Resilience
22. When a dev host or the whole cluster fails, the owner can keep working and
    repair things from any other dev host or the phone (peer to peer).
23. Model access survives a cluster outage of days (direct sign-ins on a
    dev host, switched by hand).
24. A bad change to the gateway can't lock out every agent at once.

## Decisions so far

| Question | Decision |
| --- | --- |
| Shared state | Rocky (Prism already runs on it). |
| Hosts that provide Spaces | The dev hosts in `fleet`; david-mb is nearly always on; hosts that are down are skipped. |
| Where builds and Spaces run | Dev hosts, not the cluster: a boundary between development and deployment. |
| Home of the platform | Prism. |
| The phone | A dev host too: a proot Nix container in the Prism app with T3 headless and Claude Code, Prism's phone tools as `prism-tool` commands (measured in the thread "Lightweight NixOS agent container impact"). A task starts on the device that started it and moves to a proper dev host for builds. |
| Quick questions ("weather tomorrow") | Must get faster than today's Koog assistant, not slower, without a second agent stack. |
| Model access during a cluster outage | Must last days, so token refresh has to work without the cluster. |
| Sync during a cluster outage | Rocky as a mesh over NetBird between all devices is fine. |
| Every dev host holds a full replica, including all T3 tokens | Acceptable. |
| Tunnel types | Only `http`, `desktop` (full-screen remote desktop over QUIC, as Cua does — no per-window tunnels) and `port`. Terminals, logs, files and device screens are already covered by T3 (its terminal, file viewer and device panel). |
| Rocky coordinator voters | Stay in the cluster (revised). Prism no longer uses the coordinator, and every voter move so far reset the stores. Revisit only if a feature needs agreement between hosts. |
| Model access during a multi-day outage | Claude and Codex must keep working. Recovery by hand with a bypass: the owner signs Claude Code and Codex in directly on a dev host, without any gateway (2026-12-01; replaces the local CLIProxy, which was built and drilled first). |
| Quick-question target | At most 2.5 s from the end of speech to the first spoken word; a warm assistant may use at most 1% battery per hour. |

## Today (Prism `main` at 3c08968) and what that already covers

- The workers, the phone and the Mac app each hold a full Rocky replica, but
  devices sync only with the workers: they dial `wss://prism.quickme.at`
  and list the workers as their peers (`docs/worker.md`, "Network";
  `rocky-prism/src/client.rs`, `add_peers`). A device can't be a Rocky node
  without a listening transport. So in a cluster outage the replicas are cut
  off from each other. The `prism` CLI on the dev hosts is an HTTP client
  with no replica (`cli/Cargo.toml`). Kotlin/Swift bindings exist
  (`rocky-prism-ffi`).
- Placement profiles schedule models across all T3 hosts; the workers see
  every host's running threads (`docs/placement.md`; T3 side is the
  `placement-profiles` fork).
- Every fleet T3 host registers Prism's sessions hourly, so nobody pairs by
  hand; devices fall back to T3 directly over NetBird when the workers are
  unreachable (`docs/direct-fix.md`).
- Approvals queue on both apps; `prism publish` tunnels; watching agents
  (questions, finished).
- The phone assistant (power button, Pixel Buds; conversations,
  subscriptions, A2UI cards) is its own harness: a Koog tool loop on the
  phone (`android/.../assistant/Harness.kt`, about 12.5k lines in
  `assistant/`). That conflicts with P4.
- Prism pins Rocky `v0.1.0-beta.14`, which already contains upstream
  `27dfd00ce` ("remove coordinator finality from the core"), and no Prism
  code uses the coordinator any more. The "Sealing" section of
  `docs/worker.md` still describes the old coordinated sealing and is out of
  date. So Prism itself doesn't depend on where the voters run. Seals and
  history pruning need an admin or issuer: a replica refuses writes once
  it holds 64 MiB or 65,536 handles of retained history, and only pod 0 was an
  admin (see Decision 5). The leading worker is chosen by a Kubernetes Lease.
- Fleet owns the gateway URL and client key in every harness config
  (`fleet/agents/profiles/lib.nix`, rendered by `apply-config.sh` into
  `~/.claude/settings.json`, `~/.config/claude-t3/settings.json`,
  `~/.codex/config.toml` and `~/.config/codex-t3/config.toml`) and re-applies
  them on activation.
- NetBird's control plane is netbird.io, so the mesh survives a cluster
  outage, but Prism's sync doesn't use NetBird today.
  Still single points in the cluster: CLIProxy (models), Gitea, ntfy, the Rocky
  coordinator voters and relay, the leading worker.

## Evidence collected

- macOS need, last 30 days, from T3's command history: david-mb 519 tasks,
  81.7% no macOS, 8.5% host admin on that Mac, 7.1% macOS build only, 2.7%
  macOS screen; david-mm-linz 140 tasks, 91.4% no macOS. Peak concurrency of
  macOS work: 3 for moments, 2 for about 3 hours, 1 for about 30 hours.
  A leased pool of 2-3 macOS slots covers it.
- Hosts: david-mb M5 Pro 18 cores 48 GB; david-mm-linz M4 10 cores 16 GB
  (38 GB free disk); david-server x86_64 12 cores 11 GB, KVM; david-tp x86_64
  6 cores 6 GB, KVM.
- Heller web build on david-mb with a warm cargo cache: database wasm 23 s
  (3 s unchanged), report wasm 8 s, `vite build` 2-3 s, `tsc` 2.4 s. Output
  about 10 MB JS plus 145 MB wasm (content-hashed, reusable across PRs).
- unkernel (Linux in wasm): JS workload 31x slower than native; not a build
  host and not a cheaper lobby.
- Native harness sessions are path-bound: Claude Code under
  `~/.claude/projects/<cwd>/`, Codex records `cwd` and account, opencode uses
  SQLite. Moving needs identical paths (`/work/<repo>`) and the same pinned
  harness version; resume natively between turns.
- Security finding: Heller's debug desktop builds bind
  `tauri-plugin-mcp-bridge` 0.13.0 to 0.0.0.0:9223 without authentication
  (`src-tauri/src/main.rs`); fix with `bind_address("127.0.0.1")`. Not yet
  changed.

## Reuse candidates

| Need | Candidate | Notes |
| --- | --- | --- |
| Spaces, macOS VMs, checkpoints, streaming | Cua (MIT; Spaces app, daemon, streaming client FSL-1.1-MIT) | Direct mode over NetBird avoids the relay and plan limits. Checkpoint, then create from it elsewhere, is a move; "durable" Spaces restart fresh. Repo cache is public repos only. |
| Harness protocol | ACP (`claude-agent-acp`, opencode, Gemini CLI) | Remote and multi-client sessions are not in the protocol; Prism fills that. |
| Tauri puppet | `tauri-remote-ui` (no auth: tunnel only) | Plus the MCP bridge agents already use. |
| Android | Emulator, Cuttlefish (WebRTC), redroid; scrcpy virtual displays | Android 17 on the Pixel 11 Pro has a reported virtual-display launch issue: test first. |
| Ideas only | OpenClaw (device nodes, channels), Paseo (idempotent agent creation, cross-host delegation) | Adopting either would replace Prism and T3. |

## Architecture (council rounds 1 and 2, owner decisions of 2026-11-30)

The open questions below are settled here; the list stays for history.

### What runs where

```text
Cluster (normal path; may be gone for days)
  prism-worker x N   Rocky replicas, ingress prism.quickme.at, push, webhooks,
                     alerts; leader by Kubernetes Lease
  CLIProxy (HA)      the gateway, its PostgreSQL and refresh journal
  Gitea, ntfy, Rocky coordinator (not used by Prism)

Each dev host (david-mb, david-mm-linz, david-server, david-tp)
  prism host         the `prism` binary as a resident service: Rocky replica,
                     NetBird listener, syncs with workers and other hosts, runs
                     requests addressed to this machine through local T3,
                     owns this host's scarce slots, Spaces and tunnels
  T3                 runner and UI server for native harnesses (fork frozen)
  Spaces             /work/<space> worktrees with a pinned Nix devshell
  [on demand]        direct Claude Code and Codex sign-ins (bypass)

Phone (a dev host too)
  Prism app          Rocky replica (mesh over NetBird), voice, phone tools
  proot Nix          warm Claude Code for quick questions (started on press),
                     T3 headless only for real tasks; builds move to a dev host

Watch                mic and speech; relays through the phone, no own state
```

New moving parts: `prism host` (an existing binary in a new mode). Nothing
else is a new service.

**Superseded in part by P10:** the `prism-worker` pods above go away. Their
duties move to the `prism host` mesh; the cluster keeps only services Prism
consumes. The design is "Prism leaves the cluster (P10)" below; the
`prism host` there also serves Prism's HTTP API, can be the mesh leader
and, on david-server, holds the owner's device.

### Decisions

1. **Lobby and claiming.** A task starts on the device that started it.
   Whoever writes `agent_requests` names a concrete machine in `target`
   (`rocky-prism/src/schema.rs`) and, when that machine runs `prism host`,
   writes the row already claimed as `host:<machine>`. The leader skips
   `host:%` rows both when claiming and when reclaiming stale claims, as it
   already skips `device:%` (`rocky-prism/src/phase3.rs`,
   `claimable_agent_requests` and the claim update). An empty or `auto`
   target stays with the leader as today; during an outage the device must
   pick a machine. A pre-claimed row sets `claimed_at` too, needs a new
   insert path (`insert_agent_request` always writes NULL today), and the
   device fallback (`worker/src/direct.rs`) skips `host:%` like the leader.
   The leader's change ships before any host writes such rows. Only the
   current machine hands a thread on, between turns. The owner re-targets
   only when the old machine acknowledges or is confirmed unable to run it
   (a partitioned host still acts on its replica). Risk: a dead machine holds its task until the owner re-targets
   it.
2. **Runner.** T3 stays the per-host runner, driven only through its existing
   MCP and WebSocket APIs. No new T3 fork features (P3). No ACP runner. The
   quick-question path talks to the harness directly, not through T3
   (T3 headless costs 416 MB and about 11 CPU-s to start on the phone).
3. **Spaces.** Prism's own small layer: a Space is a row plus a worktree at
   the same `/work/<space>` path on every host, a pinned Nix devshell and
   pinned harness versions. Moving: push the work in progress, copy the
   native session file, resume. Moving to another OS carries Git and the
   session and rebuilds the environment. Cua's `lume` later, only for macOS
   VMs. Before the first Space runs, its builds and agents get filesystem
   and credential isolation (P8); how is decided in slice 4. Risk: path and
   toolchain drift between macOS and Linux.
4. **Tunnels.** `publications` becomes `tunnels` with `kind` `http`, `desktop`
   (full-screen remote desktop over QUIC, as Cua does) or `port`. Opening a suspended Space's `http` tunnel serves a holding page
   and writes a wake request to that Space's host. Terminals, logs, files and
   device screens stay with T3.
5. **Resilience.** Every dev host runs `prism host`; the replicas form a mesh
   over NetBird (control plane api.netbird.io, outside the cluster), so
   threads, approvals and requests keep flowing without the cluster. Rocky
   only syncs with listed peer contacts, so every replica needs every other
   peer's NetBird contact. Approvals and questions are found today by the
   leader's scans of T3 (`worker/src/leader.rs`, `tick_scans`); each
   `prism host` runs the same scans for its own T3, so new approvals still
   appear during an outage.
   Cluster-only duties (alert numbering, push through ntfy) pause.
   (Superseded by P10: the mesh leader numbers alerts and posts pushes; only
   what needs a cluster service pauses. See "Prism leaves the cluster".)
   **Seals and pruning (researched, owner decision of 2026-12-01):** Rocky
   seals have no quorum; competing seals resolve by precedence (Owner >
   Trusted > Issuer, then the lowest id), and only an admin or issuer seals
   and prunes. A replica refuses local writes and incoming sync once it
   retains 64 MiB or 65,536 handles of history (about 28 MiB a day today), so
   a replica that cannot prune fills up within 2-3 days of an outage. Every
   worker pod and every `prism host` is therefore promoted to a trusted Rocky
   admin (`prism-worker make-admins`, root key lent for that one call), so
   any replica can seal and prune on its own.
6. **Gateway.** CLIProxy stays unmodified in the cluster. For a long outage,
   a bypass by hand on a dev host (owner decision of 2026-12-01):
   - **Switch:** `fleet-gateway use direct` (in fleet, which owns every
     harness config) writes a private override file that fleet's apply reads
     on every run, the boot and activation unit included, and re-applies.
     Claude Code (its CLI and T3's) loses `ANTHROPIC_BASE_URL`, the gateway
     key and the gateway headers; Codex (its CLI and T3's) uses its built-in
     OpenAI provider instead of the `cliproxy` one; T3's Claude and Codex
     instances list the plain model IDs (`claude-opus-5-5`, `gpt-6.2-sol`)
     instead of the gateway's account IDs (`claude-david/...`). Instances
     that only work through the gateway (Antigravity, OpenCode, GitHub
     models) stay as they are and fail until the cluster is back. The usage
     cards keep the cluster URL and its management key.
   - **Sign-in:** the owner signs each harness home in with the provider's
     own login (`claude` `/login`, `codex login`), one login per home; a
     credential file is never copied between homes, because refresh tokens
     are single-use and two refreshers revoke each other. The harnesses
     refresh their own tokens, so access lasts as long as the outage. Works
     on macOS too.
   - **Back:** `fleet-gateway use cluster` re-applies without the override
     under the same lock as ordinary applies, with the cluster client key
     (`FLEET_CLIENT_KEY_FILE`, else the installed key); without a usable key
     it refuses and keeps the override. Inference files are saved first and
     restored if any step fails. Only after success it deletes the override
     and the direct sign-ins' credential files, so no local refresher stays
     behind.
   - Kept from the drilled gateway work: `apply-config.sh` reads the overlay
     from its file and creates key-holding outputs with mode 0600.
   Rejected: a local CLIProxy on a dev host (built and drilled on
   2026-12-01: extra binary, config snapshot, user, firewall rule and switch
   for the same result; dropped by the owner), a standby holding only access
   tokens (expires in hours), a lease in the Rocky mesh (not partition safe),
   moving refresh into Prism (a rewrite), a permanently running standby with
   its own sign-ins (P7).

### Features changed or removed

- **Koog assistant:** replaced by a warm native harness once that meets the
  quick-question target (2.5 s to the first spoken word, at most 1% battery
  per hour while warm) on the same 20 questions. Today Koog doesn't stream
  (`Harness.kt`, `requestLLM`), which costs most of its latency.
- **A2UI cards:** removed with Koog. Answers are Markdown, plus native views
  for what Prism already stores (approvals, questions, agent status).
- **Deferred:** Windows (13), the Tauri puppet (18), agents on the real
  phone's virtual displays (19).

### Prism leaves the cluster (P10)

Design of 2026-12-01. It builds on `prism host` as Prism PR #56 adds it: a
replica with a NetBird listener on every dev host, requests pre-claimed as
`host:<machine>`, every worker pod and host a Rocky admin. Nothing here is
implemented yet. Every device holds the same replica, so an entry point or a
duty can move from the workers to the hosts on its own while the rest stays
where it is. That is what keeps the slices small.

#### What the workers do today

From `worker/src/*`, Prism's `deploy/` and selfhosted-platform's manifests
(Prism `main` at 3ba66b1, PR #56 at 40f74e8):

| # | Duty | Code and configuration | Runs on |
| --- | --- | --- | --- |
| 1 | Choosing the leader: Kubernetes Lease `prism-worker-leader`, renewed every 3 s, 15 s long; only a pod whose replica reads `alerts` and `alert_numbers` campaigns. | `lease.rs`, `health.rs`; Role in `deploy/worker.yaml` | every pod |
| 2 | Numbering alert episodes (`#42`), every 2 s. | `leader.rs` `tick`, `assign_alert_numbers` in `rocky-prism/src/alerts.rs` | leader |
| 3 | Alertmanager's webhook `POST /alerts/cluster`, bearer token `prism-alerts`. Alertmanager posts to `prism-worker-http.monitoring.svc`, not through the Ingress. | `http.rs`; `manifests/alerting/alertmanager-config.yaml` | any ready pod |
| 4 | Reconciling with Alertmanager every 60 s (`/api/v2/status`, `/api/v2/alerts`): ends alerts Alertmanager no longer has. | `leader.rs` `reconcile`; `alertmanager_url` in `prism-config.json` | leader |
| 5 | Pushes to ntfy topic `prism-events`: alert fired and ended, agent and thread finished, questions, approvals, publications, app release and settings, subscriptions, expiry reminders. An outbox (`pushed_keys`); an event older than an hour is recorded without being posted. | `push.rs`, `leader.rs`; token `prism-push` (ntfy user `prism-server`) | leader |
| 6 | T3 scans every 30 s over every T3 host: agents, questions, finished threads, approvals, the machine and project catalogue, credential expiry reminders, pruning after 7 days. Other hosts are reached with the `t3_sessions` fleet registers hourly (`traits/agent-host/prism-approvals.nix`), david-server with `alerting-t3`. | `leader.rs` `tick_scans`, `agents.rs`, `questions.rs`, `threads.rs`, `approvals.rs` | leader |
| 7 | Running requests: alert fixes, new agents, follow-ups and stops, approval and question answers. Claimed with `claimed_by`, claimed again after 5 minutes; `device:` and (PR #56) `host:` claims are skipped. | `leader.rs` `tick`, `agents.rs`, `approvals.rs`, `questions.rs` | leader |
| 8 | Choosing project and machine for `auto`: text generation through `cliproxy.ai-gateway.svc:8317` (key `prism-text-generation`), host load from ClickHouse. | `magic.rs` | leader |
| 9 | Starting each account's weekly window: a prompt through the gateway, usage from ClickHouse. | `activate.rs`, `usage.rs` | leader |
| 10 | Fork Kit checks (15 min) and watched CI workflows (5 min) on GitHub; they open and end `ForkKitSyncFailed` and `CiWorkflowFailed`. | `fork_kit.rs`, `ci_watch.rs`; token `prism-fork-kit` | leader |
| 11 | Refreshing the owner's QuickMe session every minute. Only one holder may refresh: each refresh rotates the refresh token. | `quickme.rs`; `hostAliases` to edge-https-internal | leader |
| 12 | The owner's subscriptions (QuickJS scripts, `mail.search` over IMAP and JMAP), every 15 s. | `subscriptions/` | leader |
| 13 | Publications: `POST/PUT/DELETE /v1/publications` (machine token, any pod); pushes and expiry (leader); `GET /traefik` on port 8081, which edge Traefik's HTTP provider polls every 5 s. | `publications.rs`; selfhosted-platform `values/traefik.yaml` | any pod, leader |
| 14 | Publishing the devices' T3 config (`t3.config`) and trimming the profiles' padding once. | `direct.rs`, `leader.rs` | leader |
| 15 | `prism.quickme.at` and `prism-events.quickme.at` (Ingress in `deploy/worker.yaml`): the apps' Rocky links (`/rocky/<pod>`, forwarded between pods); T3's placement sync and stream (`placementSource` in fleet's `agents/profiles/full.nix`); `/v1/events`, `/v1/ping`, `/v1/notify` for `prism run`, `report`, `notify` and `ring` on every fleet host (`/etc/prism/client.json`, trait `prism-client`); T3 session registrations; publications; the APK download (phone, TV `flaty-linz`) and upload (david-mm-linz, `android/publish.py`); phone settings; the phone's metrics; health. | `http.rs`, `rocky_route.rs`, `android.rs`, `android_settings.rs`, `telemetry.rs` | any pod |
| 16 | Admin routes for the admin token (derived from the event key `prism-events`): pair, machines, account limits, Rocky contact, invite, peers, members, unlink, link requests, and (PR #56) admins. Called through `kubectl exec` or a port-forward. | `admin.rs`, `pairing.rs` | any pod; invitations on pod 0 |
| 17 | Enrollment and the owner: pod 0 created the database, holds the owner's person and the root phrase (`prism-root.key` on its volume), and issues every invitation; pods 1, 2 join it by themselves. | `provision.rs`, `admin.rs`; `docs/rocky-v72-migration.md` | pod 0 |
| 18 | Rocky's status in the log (every 30 min in the cluster), and approving members' checkpoints that Rocky holds back (`UnlistedCheckpoint`). | `rocky_status.rs`, `rocky-prism/src/client.rs` | every pod; approvals on an admin |
| 19 | Sealing and pruning history: every pod is an admin (PR #56). | Rocky | every pod |
| 20 | Writes to cluster services: placement decisions into ClickHouse `observability.placement_decisions` as `prism_phone` (whichever pod answers a sync); the phone's metrics passed on to ClickHouse's remote write; ntfy. Reads: ClickHouse PromQL and SQL as `telemetry_reader`, Alertmanager. Outside the cluster: GitHub, QuickMe tokens, mail servers, the T3 hosts. | `placement_log.rs`, `telemetry.rs`, `metrics.rs`, `usage.rs` | any pod, leader |
| 21 | APK files on each pod's volume, fetched from another pod when missing. | `android.rs` | every pod |

Not there today: no Gitea or other webhook (Fork Kit and the CI watch poll
GitHub); no Matrix mirror (selfhosted-platform's README names
`matrix_alerts`, which the worker doesn't read); the Jobs in `deploy/jobs/`
run only by hand.

#### Where each duty goes

| # | P10 home | While the cluster is gone |
| --- | --- | --- |
| 1 | The mesh leader, chosen by probes and precedence, with a mark in Rocky written only when the leader changes (below). | Works. |
| 2 | The mesh leader. | Works, for host checks. |
| 3, 4 | **Pull.** The leader reads `GET /api/v2/alerts?active=true&silenced=false&inhibited=false` every 15 s from `alertmanager.quickme.at` (NetBird only), starts an episode for each new label set and ends the ones that are gone, with the guards `reconcile` has today (Alertmanager's uptime, the grace period). The webhook receiver goes; Alertmanager keeps one receiver without configs. | No cluster alerts: Alertmanager is gone. |
| 5 | The leader posts to `https://ntfy.quickme.at` (already public) with the `prism-server` token from fleet. | Paused. The outbox posts what is less than an hour old once ntfy is back. |
| 6 | **Each host scans its own T3, always** (PR #56 does that only while the cluster is away). The leader no longer scans other hosts, so `alerting-t3` and the scan's use of `t3_sessions` end. | Works. |
| 7 | **Pre-claimed by whoever writes the request.** PR #56 covers new agents, follow-ups and stops. Added: approval and question answers go to the host whose T3 holds them; an alert fix goes to the host that runs it today (the alert's `machine`, else `cluster_machine`; machines without T3 through an `ssh_runners` host). The leader keeps only `auto` and hands it on by rewriting the claim to `host:<machine>`. | Works. |
| 8 | The leader, through `https://ai.quickme.at/v1` with fleet's gateway client key (`sops/agents.yaml`, already on the dev hosts), load from `clickhouse.quickme.at`. | Machine by load from the replica's last readings; project = that machine's configured workspace. |
| 9 | The leader, through `ai.quickme.at`. | Paused. |
| 10 | The leader; GitHub token from fleet. | Works (GitHub is outside). |
| 11 | **Not a leader duty:** david-server's host refreshes, named in the config (`quickme_refresher`). Moving it is a config change. | Paused: QuickMe (Logto) runs in the cluster. |
| 12 | The leader. The script's `fetch` also refuses loopback and the host's LAN. | Works; QuickMe mail accounts wait. |
| 13 | `prism publish` asks its own host (loopback). The leader pushes and expires. Every host answers `GET /traefik`; edge Traefik polls a Service `prism-hosts` in `edge` without a selector, whose EndpointSlice lists the dev hosts' NetBird addresses. A poll that hits a host that is down fails, and Traefik keeps its last routes until the next poll 5 s later. | No publications: the edge is in the cluster. |
| 14 | The leader. | Works. |
| 15 | **Removed.** Every `prism host` serves the HTTP API on its NetBird address (port 7412) and on loopback. On the dev hosts the CLI and T3 use loopback; the other fleet hosts (every one runs NetBird) list the dev hosts' NetBird URLs, and the CLI tries the next one when a connection fails. The phone and the Macs sync Rocky with the hosts' contacts (`tcp://<NetBird address>:7411`, addresses rather than names, so no device depends on NetBird's DNS). The phone and the TV download APKs from the hosts over NetBird; david-mm-linz uploads to its own host. The phone sends its metrics straight to `telemetry.quickme.at/write`, which already admits it. | Works. NetBird's control plane is api.netbird.io. |
| 16 | On loopback only, on every host, for the same admin token. `prism pair`, `machines` and `account-limit` run on a dev host. | Works. |
| 17 | **The owner's device moves to david-server's `prism host`**, by `prism-worker link-owner` (approved on pod 0) and the swap pod 0 did in the v72 migration. The root phrase moves to fleet's `sops/prism-rocky.yaml` as `root-phrase`, readable by the owner's admin keys only; it replaces the obsolete v71 `root` there. The owner's person phrase (derived from the root, enough to sign invitations and links, not to make admins) goes to `sops/prism/owner.yaml`, readable by david-server and the admins. Any admin host issues invitations (fleet asks david-server's, which is always on); a joiner needs the issuer online only while it redeems. | Works. |
| 18 | Every host logs its status and reports `prism-host-replica` (PR #56); admins approve checkpoints. | Works. |
| 19 | Every host seals, and prunes itself under retention pressure (below). | Works. |
| 20 | Each host writes its own placement decisions through `clickhouse.quickme.at`; the phone writes its metrics itself. | Lost while away; they are a log. |
| 21 | Each host's data directory, fetched from another host when missing (the existing peer fetch, with host URLs). | Works. |

Secrets and config move to fleet's sops (P5):

| From the cluster | To fleet |
| --- | --- |
| `prism-events` (event key) | `sops/prism/mesh.yaml` `event-key`; dev hosts and admins |
| `prism-push` (ntfy `prism-server`) | `sops/prism/mesh.yaml` `push-token` |
| `observability-clickhouse` `reader-password` | `sops/prism/mesh.yaml` `clickhouse-reader` |
| `prism-telemetry` (`prism_phone`) | `sops/telemetry/prism-phone.yaml`, also encrypted to the dev hosts |
| `prism-text-generation` | the gateway client key already in `sops/agents.yaml` |
| `prism-fork-kit` | `sops/prism/mesh.yaml` `github-token` |
| `prism-worker` (`PEERS`) | `PRISM_HOST_PEERS`, rendered by fleet |
| `prism-root.key` on pod 0's volume | `sops/prism-rocky.yaml` `root-phrase`; admins only |
| `prism-alerts`, `alerting-t3` | dropped (pull; each host's own T3 session) |
| ConfigMap `prism-config` | `/etc/prism/config.json` on the dev hosts, rendered by fleet, with the NetBird-only and public hostnames instead of `*.svc.cluster.local` |

What stays in the cluster as a service Prism consumes: ntfy, Alertmanager
and vmalert, ClickHouse, CLIProxy, Gitea, QuickMe and `publish-auth`, edge
Traefik. shizuku-bootstrap and the Google Messages bridge talk to the phone
through ntfy and never used the workers. The Rocky coordinator stays unused.
New in the cluster: two NetBird-only hostnames (the pattern of
`manifests/edge/netbird-hosts.yaml` with the dev hosts' `ipAllowList`) and
the `prism-hosts` Service. Plain configuration, no Prism code.

Public entry points without a Prism pod: `prism.quickme.at` and
`prism-events.quickme.at` go. No webhook is left; Alertmanager is polled. A
future webhook polls first; if one must push, it gets a NetBird-only
Ingress to `prism-hosts`. Publication links keep working through the edge,
which already sends their traffic to the publishing host over NetBird.

#### The mesh leader

Nothing about leading is written on a timer. Every replicated write stays in
the history of every replica, the phones included, and Rocky beta.16 keeps
at most 64 MiB and 65,536 handles of it; routine seals don't compact, and
past the limit a replica refuses commits and sync. A lease row renewed every
20 s would be about 4,300 writes a day on every replica (PR #56's second
review measured about 2 KB of history per settings write), so the leader is
chosen without one.

- **Candidates:** the `prism host`s whose replica reads (the eligibility
  check of `health.rs`). The phone and the Mac app never lead.
- **Precedence:** a list in the config, david-server, david-mb,
  david-mm-linz, david-tp. david-server is a server that doesn't sleep;
  david-mb is nearly always on.
- **Liveness by probes, in memory:** every host probes every registered
  host's `GET /health` (NetBird address, port 7412) every 30 s and keeps the
  answers in memory, as PR #56 does. To a host, another is live when it
  answered within 2 minutes, and down once it hasn't answered for 2 minutes
  of probing and Rocky heard nothing from its node in that time; a probe
  that couldn't even try (no DNS, no route) says nothing either way.
  `/health` also says whether that host leads.
- **Who leads:** an eligible host leads when every candidate ahead of it in
  the precedence is down to it. A host that outranks the leader takes over
  only once it has been eligible and live to itself for 2 minutes, and the
  leader steps down as soon as it sees a higher candidate live and leading,
  so a flapping host doesn't take the role back and forth. A host that
  can't read its replica stops leading at once.
- **The mark:** the setting `mesh.leader`, `{holder, node, since}`, written
  by a host as it starts leading, and only when the mark names another host.
  It is never renewed: one write per change of leader. Devices read "who
  leads" from it, and a host that scanned during an outage hands back once
  it has proof of data from the holder's node since the outage ended (a
  newer mark, or Rocky's last exchange with that node, as PR #56 does with
  the workers' mark); without it, it keeps scanning.
- **Not partition safe, by choice.** Both sides of a partition can lead.
  When they meet again each sees the other within 30 s, the lower one steps
  down, and Rocky's order leaves one mark; the leader rewrites it only if
  the merged mark names another host. Every leader duty stays correct when
  it runs twice, or only duplicates:
  - alert numbers: two episodes can get one number; it belongs to the
    earlier row, as in a handover today (`alert_numbers` in the schema);
  - pushes: the leader records a push's key before it posts, so a crash or
    a failover loses a push rather than posting it twice; two leaders apart
    can each post one, and the outbox syncs later;
  - `auto` requests: both leaders can hand one request to different hosts,
    so two agents start; rare, and visible to the owner;
  - subscriptions: a due one runs on both sides and can notify twice;
  - Fork Kit: a sync workflow is dispatched twice and runs twice.
  The one duty that must not run twice, QuickMe's refresh, isn't the
  leader's.
- **Until step 5 the leader is a cluster pod.** PR #56's host duties
  (posting the hosts' pending pushes, taking back what a down host holds,
  forgetting retired hosts, the `prism-host-requests` check) run in the
  leader's tick, which today only a pod holding the Kubernetes Lease runs.
  While the cluster is down they wait; devices and hosts keep running
  requests meanwhile. The code is written against "the leader", so step 5
  moves it unchanged.
- **Rejected:** the Kubernetes Lease (P10); a lease row in Rocky renewed
  every 20 s (its renewals fill every replica's history, the phone's
  included, within days on beta.16); the Rocky coordinator (voters in the
  cluster, and every move so far reset the stores); a consensus protocol
  between the hosts (a new component, P2); choosing by probes with no row at
  all (devices would see no single answer to "who leads"; the mark written
  on change gives them one).

#### Failure and sealing

- **Sealing.** Rocky beta.15 seals without a quorum: of two seals of one
  tip, the one with higher authority wins, Owner over Trusted over Issuer,
  then the lowest seal ID (`TipAuthority`, `rocky-credentials/src/tips.rs`).
  After step 11 of slice 2b the Owner is david-server's host; the other
  hosts are Trusted admins. Every admin seals routinely; routine seals
  don't compact. Prism never asks a host to compact (beta.16 offers no
  production call for it), but Rocky compacts on every admin after member
  changes such as a promotion or demotion. Once Rocky exposes compaction
  behind finalized seals and `set_retention_limits`, a host compacts above a
  configurable share of the limit. Until then the mesh stays under 64 MiB
  and 65,536 handles of history by writing little: nothing on a timer (an
  idle mesh adds no history; PR #56 measures it).
- **After a partition** a host whose compaction followed the losing seal
  reports `LostCompaction` or `SealRebootstrap` and refuses reads until it
  syncs with an admin; `prism-host-replica` fails meanwhile and resolves
  itself.
- **Credentials** last 180 days and renew at every sync with any admin, so
  no device depends on the owner's device for them.
- **The owner's device down:** nothing stops; other admins seal, invite and
  renew. Making an admin needs the root phrase (sops, by hand) and any
  admin host. Lost for good: an admin unlinks it and invites the owner's
  person again (`Invite::for_identity`); the new device joins on another
  host with the person phrase from sops.
- **The leading host down:** once it has missed its probes for 2 minutes,
  the next eligible host in the precedence leads and writes the mark.
  Pushes less than an hour old still go out.
- **The cluster down:** hosts run requests and scans and number host
  checks; pushes, cluster alerts, publications, QuickMe, ClickHouse and the
  gateway's duties pause. Models through the bypass (decision 6).
- **No host up, the cluster up:** Alertmanager holds the current alerts and
  the leader picks them up when a host returns, but an episode that starts
  and ends in between never reaches Prism, and nothing is pushed. Accepted;
  four hosts make it rare.
- **Only the phone up:** it reads its replica as last synced, writes answers
  and requests (pre-claimed to their host), which run when that host
  returns, and gets no pushes and no new alerts. It stays an ordinary
  member (decision of 2026-12-01): it doesn't seal or prune, and it refuses
  writes only once its history reaches the limit. Its own writes are small;
  step 12 of slice 2b measures them. If the phone alone would reach the
  limit within seven days, it becomes an admin as well.
- **Retention.** Prism's own retention is unchanged (requests, approvals and
  questions 7 days). The cluster's restic copy of the pods' volumes ends.
  The replica lives on four hosts, the phone and the Macs; losing all of
  them loses Prism's history, as was accepted at the phase 7 cutover. No
  separate backup.

### Development slices

1. **Gateway bypass.** Replace the drilled local CLIProxy in fleet with
   `fleet-gateway use direct` and `use cluster` as in decision 6, and remove
   the recovery CLIProxy package, its user, service, firewall rule, snapshot
   tool and recovery key. Verified on david-tp with its drill user (own home,
   own loopback-only T3, nftables drop to every cluster address: `ai`,
   `prism`, `gitea`, `ntfy`, `ai-admin` and the cluster nodes):
   - cluster requests from the drill user fail;
   - `fleet-gateway use direct`, then the owner signs in T3's Claude and
     Codex homes of the drill user;
   - fresh T3 turns for Claude and for Codex, cluster still blocked;
   - a plain fleet apply keeps the bypass (test and live);
   - block lifted, `fleet-gateway use cluster`: fresh turns go through the
     cluster and the direct credential files are gone.
   Then remove the drill users and the block from both hosts. Ordinary hosts
   render byte-identical configs without an override (test).
   **Status (owner decision of 2026-12-01):** fleet #127 merged and deployed;
   the recovery CLIProxy and its data are gone. The live drill is skipped and
   the drill removed: during a long outage the owner signs in to the real
   Claude and Codex apps (the default `~/.claude` and `~/.codex`, or the
   desktop apps) by hand, as an external workaround. `fleet-gateway use
   direct` stays merged but unused.
2. **`prism host` mesh.** A decentralized version of xAI's Grok Bot. Grok
   Bot runs always-on AI teammates on a computer in xAI's cloud: a chief of
   staff orchestrates specialist bots, they pass work in shared threads, and
   pull the owner in only for approvals and judgment calls. Here every dev
   host's orchestrator (its T3 and agents) is such a bot, running on the
   owner's own hosts; Prism's replicated threads and requests are how they
   talk to each other and to the owner, so they keep working without the
   cluster and no central service sits in between. Replica plus NetBird listener
   on every dev host; requests addressed to a host are pre-claimed as
   `host:<machine>`; every pod and host is a Rocky admin. Verified by blocking
   `prism.quickme.at` on two hosts: a request written on one runs on the
   other, and nothing runs twice. Status: Prism PR #56 squash-merged as 75303ed
   (local acceptance test passes; idle growth 0 bytes/hour on every
   replica); fleet rollout and the live acceptance test in progress. Slice 2b
   runs in parallel streams from here (2026-12-01): steps 3-4, 5+7, 6 and 10
   as separate Prism PRs, step 1 with the fleet rollout.
3. **Quick questions.** First Koog's baseline: end of speech to the first
   audible word on 20 questions. Then warm Claude Code in the phone's container, started on
   the press, streaming into speech, phone tools through `prism-tool`.
   Measured against the baseline; Koog and A2UI go when the target is met.
2b. **Prism leaves the cluster (P10)**, as designed in "Prism leaves the
   cluster". It starts once slice 2 is rolled out (every dev host runs
   `prism host` and is an admin). Each step ships and is verified on its
   own; the workers keep running beside the hosts until the last one.
   1. **Secrets and config in fleet.** The sops entries in the table above,
      the root phrase copied from pod 0, `/etc/prism/config.json` on the dev
      hosts. Nothing reads them yet. Verified: a machine token that `prism
      token` derives on a dev host from fleet's event key passes `prism ping`
      against the workers, and the person the root phrase derives is the
      owner pod 0 names (`GET /v1/rocky/admins`).
   2. **NetBird-only endpoints in the cluster.** `alertmanager.quickme.at`
      (`/api/v2/alerts`, `/api/v2/status`) and `clickhouse.quickme.at` (SQL
      and PromQL) for the dev hosts' addresses. Verified from each dev host:
      the alert list, a PromQL and an SQL query as `telemetry_reader`, an
      insert as `prism_phone`; refused from the phone's address and from the
      internet.
   3. **The host's HTTP API.** `prism host` serves the worker's routes on
      its NetBird address, port 7412, and on loopback; admin routes on
      loopback only. fleet opens 7412 on the NetBird interface. Verified on
      each host: `prism ping`, then a failing and a passing `prism run`,
      which open and end an alert the workers push to the phone.
   4. **Clients use the hosts.** `/etc/prism/client.json` lists URLs:
      loopback on the dev hosts, the dev hosts' NetBird URLs on the others;
      the CLI tries them in order. T3's `placementSource` is loopback.
      Verified: each host logs its T3's placement syncs; `prism run` on
      ccs-oracle-1 still reports with david-server's host stopped; `prism
      publish` on david-tp still gets its link.
   5. **The mesh leader.** Precedence over live candidates, decided from
      each host's in-memory probes of the others' `/health`, and the
      `mesh.leader` mark written only when the leader changes, in workers and
      hosts alike; no row is renewed, and the Kubernetes Lease goes. The
      workers come first in the precedence at first, then the hosts.
      QuickMe's refresh moves to david-server. Verified: `mesh.leader` names
      david-server; a new alert is numbered and pushed; an `auto` agent
      starts; with david-server's host stopped, david-mb leads within 3
      minutes and writes the mark once; started again, david-server takes it
      back after its 2-minute hold; only david-server logs QuickMe refreshes;
      over an idle day every replica's retained history (`secure_retained`)
      stays flat.
   6. **Each host scans its own T3.** Always, and the leader no longer scans
      other hosts; approval and question answers and alert fixes are
      pre-claimed for their host. Verified: an approval on david-tp reaches
      the phone and approving it runs on david-tp; a question is answered;
      `agent.finished` and `thread.finished` are pushed; then `alerting-t3`
      is removed from selfhosted-platform.
   7. **Alerts by pull.** The leader polls Alertmanager; selfhosted-platform
      drops the webhook receiver and its token mount. Verified: a test alert
      posted to Alertmanager with a short `endsAt` is numbered and pushed
      within 30 s and ends when it expires; an Alertmanager restart ends no
      live alert.
   8. **Publications through the hosts.** The `prism-hosts` Service and
      edge Traefik's provider pointed at it. Verified: publications from
      david-mb and david-tp, the short link's redirect, an `--authenticated`
      one; with one host stopped the routes stay.
   9. **APK, settings and telemetry.** Uploads go to david-mm-linz's host;
      the phone and the TV update from the hosts; the phone writes its
      metrics to `telemetry.quickme.at`. Verified: a published release
      reaches the phone and the TV; the phone's metrics arrive in
      ClickHouse.
   10. **The apps sync with the hosts.** The phone's `rocky_peers` and the
       Macs' peers are the hosts' contacts; the apps only dial
       (`Options::dialer()`), so the hosts list no contact for them; the apps
       add newly registered hosts by themselves (`HostPeerSync`, add-only:
       retired hosts stay as peers until a later change cleans them up).
       Verified: with the worker that issued the invitation offline, an
       approval and an agent request make the round trip through the hosts.
   11. **The owner to david-server.** `link-owner` on david-server's host,
       approved on pod 0, then the swap. Verified: `GET /v1/rocky/admins` on
       david-server says `owner`; a test device joins with an invitation from
       david-server; `make-admins` runs from a host; checkpoints are approved.
   12. **Workers to zero, then out of GitOps.** First `replicas: 0` in
       Prism's `deploy/` for two days. Verified: requests, approvals, pushes
       and alerts (a test alert in Alertmanager and a failing `prism run`),
       publications and an APK update all work; replica sizes stay flat; a
       drill with every `prism host` stopped for an hour, the phone writing
       answers and requests, then the hosts back, measures the phone's growth
       and runs what it wrote. Then selfhosted-platform's
       `scripts/retire.sh` retires `prism` (the Ingress, so the DNS names
       `prism.quickme.at` and `prism-events.quickme.at`, the volumes after the
       grace period), the Sealed Secrets and `prism-config` go, the worker
       nodes are unlinked from Rocky, and Prism drops `deploy/`, the image
       workflow and the worker-only code (Kubernetes Lease, `/rocky/<pod>`
       forwarding, the webhook, the telemetry pass-through). Verified again
       after Argo CD has synced, and both names no longer resolve.
4. **Spaces and `http` tunnels**, then PR preview links (stories 1-5).
5. **macOS slots and `desktop` tunnels (full-screen remote desktop over QUIC).**

## Platform primitives (Kody study, owner decisions of 2026-12-03)

Settled decisions from reviewing Kody's architecture and adapting what fits Prism's owner-only, local-first model:

1. **Scripting-first Prism SDK + on-demand API docs.** Instead of a large static MCP tool catalog or a remote MCP `execute` sandbox, Prism exposes a typed TypeScript SDK (`@prism/sdk`) and progressive on-demand API docs discovery. Agents write and run normal scripts in their native shell/runtime. The SDK and its HTTP contract: [docs/prism-sdk.md](../prism-sdk.md).
2. **Zero-secret-exposure credential proxy.** Raw OAuth tokens and API keys never enter agent prompts or Space filesystems. Outbound credentialed requests go through Prism's authenticated proxy, which injects secrets server-side and enforces a strict **per-integration host allowlist** to prevent token exfiltration.
3. **One authorization gate on every surface.** Every HTTP route, SDK operation, and capability declares its required permission at definition time and passes through a single `authorize()` check.
4. **Strict vendor-agnostic platform rule.** No provider-named types, branches, or handlers (e.g. `github-*`, `google-*`) in Prism's core platform code. Provider differences are expressed as generic configuration/presets over the credential proxy and SDK (see [ADR 0001](../decisions/0001-vendor-agnostic-platform.md)).
5. **Space isolation (Slice 4, P8).** Spaces enforce a strict **credential & filesystem denylist** (`~/.ssh`, `~/.gnupg`, `sops`/admin keys, `prism-root.key`, and other Spaces' worktrees are never accessible). Named host escape-hatch capabilities are not included for now.
6. **Micro-App Exposure primitive (replaces `prism publish`).** Every project a Space owns defines how it exposes itself as a micro-app in a config file using Prism's exposure primitives:
   - PR previews launch a Space *without* an agent and start its micro-app.
   - Temporary orchestrator dashboards and status views are just temporary projects with the same micro-app exposure definition.
   - `prism publish` is dropped and unified into this primitive.
7. **Saved Scripts / Packages as First-Class Tools (v1):**
   - **Storage & sync:** Pure Rocky (`saved_tools` table: `name`, monotonic `version`, `description`, `tags`, TS signature, declared `scopes`, compact TS `source` with no `node_modules` blobs, revision history for rollback). Syncs P2P over NetBird even when Gitea/the cluster is down.
   - **Runtime & surface:** TypeScript on Bun, **SDK-only** (no `prism tools` CLI).
   - **Discovery & invocation:** `prism.tools.search / info / save / run` is the core bridge (`run()` is the single execution, auth-gate, and audit boundary). `prism host` watches Rocky and materializes thin typed ES wrappers (`@prism/tools`) into each Space so agents get `import { myTool } from '@prism/tools'` with full TS typechecking.
   - **Lifecycle:** Frictionless `prism.tools.save(...)` validates types/metadata, bumps the version in Rocky, and publishes immediately; safety is enforced at execution time by the single auth gate and credential proxy. Purely on-demand in v1.
8. **Automation Layer.** A collection of background scripts with access to the Prism SDK that can also carry the same micro-app definition (e.g. to receive webhooks or render a status card). All automations are listed in Prism clients with their micro-app cards. Explicitly *"flexible, temporary Kubernetes"*: anything that needs long-term stability and reliability graduates to real Kubernetes.
9. **Observability & Memory.**
   - **Unified Run Records + side-effect-safe retries** stored in ClickHouse (tracking outbound non-idempotent writes so a step that fails after a side effect never silently retries and double-sends).
   - **Shared cross-agent memory (verify-first)** decoupled from individual chat threads or harness sessions.
10. **Explicitly dropped:** Hierarchical agent profiles, trigger enablements, and a versioned file store (anything needing versioning becomes a Git repo).

## Open questions for the council

1. Lobby: a Prism role that runs native harness turns per message on any
   healthy runner, or something else? How do turns claim work without a
   coordinator during a cluster outage?
2. Harness runner: keep T3 as the per-host runner (today), or let `prism` run
   native harnesses over ACP directly? How much belongs in the T3 fork (P3)?
3. Spaces: Cua as is, or a smaller own layer? Same paths and pinned versions
   for moving sessions.
4. Tunnels: one registry in Rocky, rendered by the Prism apps; how the
   `http` tunnel wakes a suspended Space.
5. Resilience: which roles each dev host takes when the cluster is gone
   (runner, lobby, push, standby gateway); Rocky voters on dev hosts.
6. Standby CLIProxy: safe with token refresh at all?

## Process

1. **Architecture design** through the council (rounds 1-9, 2026-11-30/12-01); the
   result is the Architecture section above. Decision 6 changed afterwards by
   owner decision (bypass instead of a local CLIProxy, 2026-12-01).
2. **Development cycles**, one slice at a time from "Development slices":
   implementation, deployment, verification on the live system.
