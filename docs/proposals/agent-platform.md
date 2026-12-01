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
| Tunnel types | Only `http`, `window` and `port`. Terminals, logs, files and device screens are already covered by T3 (its terminal, file viewer and device panel). |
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
consumes. The design for that is the slice "Prism leaves the cluster".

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
4. **Tunnels.** `publications` becomes `tunnels` with `kind` `http`, `window`
   or `port`. Opening a suspended Space's `http` tunnel serves a holding page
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
   other, and nothing runs twice. Status: implemented in Prism PR #56 (local
   acceptance test passes); fleet rollout and the live acceptance test
   follow.
3. **Quick questions.** First Koog's baseline: end of speech to the first
   audible word on 20 questions. Then warm Claude Code in the phone's container, started on
   the press, streaming into speech, phone tools through `prism-tool`.
   Measured against the baseline; Koog and A2UI go when the target is met.
2b. **Prism leaves the cluster (P10).** Every worker duty moves to the
   `prism host` mesh (leader chosen inside the mesh, not by a Kubernetes
   Lease); the owner identity and root key move to fleet's secrets; the
   cluster keeps only consumed services. Verified by scaling the worker pods
   to zero: requests, approvals, pushes and alerts keep working.
4. **Spaces and `http` tunnels**, then PR preview links (stories 1-5).
5. **macOS slots and `window` tunnels.**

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
