# Proposal: Prism around T3 — moving threads, scheduling, auto project

Owner decisions of 2026-12-04. This replaces the earlier lobby-and-Spaces
proposal (2026-12-03) and narrows Prism's role around T3 Code.

The goal: agents do not get in the way of the owner's own work on `david-mb`,
work spreads well across the dev hosts, and the owner can evacuate `david-mb`
before turning it off — without replacing T3's own workspaces, sessions or
transcripts.

## Owner decisions

1. **Prism wraps T3; it never replaces T3's paradigms.** No Spaces, no tunnels,
   no micro-apps, no PR previews, no lobby thread, and no separate thread
   status surfaces (the Android and macOS apps' overlay and full-screen views
   show the T3 thread's own transcript natively). Threads run bare in T3's own
   per-thread git worktrees.
2. **Move threads, don't offload compilation.** Remote compilation
   (`sccache-dist` and similar) was considered and rejected as the main
   mechanism: it only offloads compiler CPU, cannot evacuate a machine, and
   Rust cannot cross-compile macOS targets on Linux workers. A fleet-wide
   shared build cache per OS is a possible later add-on, not part of this
   design.
3. **T3 performs moves; Prism decides when and where.** Cross-environment
   thread moves (export thread + provider session, transfer worktree state,
   import on the target, resume) live in the owner's T3 fork
   (`github.com/BierDav/t3code`). Prism runs the scheduler on the mesh leader,
   collects the load and workload signals, and triggers moves and drains.
4. **A learned scheduler without host rules.** The scheduler picks hosts for
   new threads (`auto`) and rebalances running ones between turns. No host
   names, OS rules or fixed weights in code — only hard constraints (online,
   not draining, disk, capabilities, OS pin), predicted time to finish, and an
   interference penalty when the owner is active on a machine.
5. **Auto machine and auto project are T3's defaults.** T3's new-thread dialog
   defaults to machine `"auto"` and project `"auto"`. Project routing and
   start-time workload classification call `decide.quickme.at` (the cluster's
   NetBird-only TypeSafe System One proxy, also used for Level 1 assistant
   routing in `android/src/at/quickme/prism/assistant/JevClient.kt`).
6. **Lean orchestrator capabilities.** `orchestrator_capabilities` returns only
   placement profiles; listing pinnable models becomes a separate explicit
   step. Profiles are right almost every time; pinning is for explicit owner
   overrides.
7. **Sends use agent guidance, not an approval gate.** There is no
   owner-approval queue for outbound email or Matrix sends. Agents get
   guidance to be careful and ask the owner for consent (a T3 question) before
   sending on the owner's behalf.

## Moving a thread

T3 moves a thread between two linked environments over NetBird. The agent
never has to commit its work first, and unfinished work never touches GitHub
(`prism` is a public repository).

### Snapshot and transfer

1. **Stop or wait.** If the thread is idle, the move starts immediately. If a
   turn is running, T3 waits at most **1 minute** for the turn to finish, then
   interrupts it.
2. **Snapshot without touching working files.** On the source host, T3 checks
   the thread's scratch folder size (below), then builds a hidden commit using
   a temporary `GIT_INDEX_FILE` (`git add -A`, plus `git add -f` for the
   scratch folder, `git write-tree`, `git commit-tree -p HEAD`) and points a
   hidden ref `refs/t3/move/<threadId>` at it. Tracked changes, untracked
   files and the scratch folder are captured; git-ignored build outputs
   (`target/`, `node_modules/`, `.gradle/`) are left out and rebuild on the
   target. The working tree on the source stays untouched.
3. **Fetch over T3's environment link.** The target fetches
   `refs/t3/move/<threadId>` directly from the source host. The source's T3
   serves `git-upload-pack` over the authenticated link T3 already keeps
   between linked environments (over NetBird), so no host-to-host SSH keys are
   needed (owner decision). Git object negotiation transfers only objects
   missing on the target — usually tiny when both hosts are near `origin`'s
   default branch.
   If the target has no checkout of the repository yet, T3 clones it on
   demand first (from its remote, or from the source host over the same link
   for a repository the target can't reach) and creates the T3 project, so any
   host can take any thread (owner decision).
4. **Reconstruct worktree and session.** The target creates a T3 worktree on
   the thread's branch at the real `HEAD` (the snapshot commit's parent, so
   unpushed commits stay real commits), overlays the snapshot
   (`git checkout <snap> -- . && git reset`, also removing any tracked files
   deleted in the snapshot), and imports the exported thread metadata and
   provider session, rewriting the session's `cwd`/worktree path when the
   target path differs, such as `/Users/…` ↔ `/home/…`. Sessions move
   **natively for Claude Code, Codex and Antigravity** (owner decision), so
   those agents resume with their exact context. Other harnesses (opencode)
   resume from T3's transcript-handoff summary, as cross-model placement moves
   already do.
5. **Resume and clean up.** If the thread was interrupted or had queued work,
   T3 resumes it on the target with a continuation prompt stating that it was
   moved to the new host (and interrupted mid-turn, if so) and that any
   background processes on the old host (dev servers, emulators, watchers)
   were stopped. Only after the target confirms does the source archive/remove
   its old worktree and delete `refs/t3/move/<threadId>`.

**Failure.** If any step fails, the thread stays on the source host and keeps
working. Any partial target worktree, imported thread state or temporary ref
is deleted.

### Scratch folder

Each thread worktree gets a `.t3/scratch/` directory for notes, logs or temp
files that must survive a move. It is git-excluded via the repo's
`.git/info/exclude` (so normal agent `git status` and commits never pick it
up) and explicitly added to the move snapshot.

- **Limit:** 10 MB per thread.
- **Over limit:** a normal move is refused with a clear reason naming the size
  and largest files, and the agent or owner is told to trim it. A host drain
  may force the move **without** `.t3/scratch/` after telling the thread in
  its continuation prompt that its oversized scratch folder was left behind on
  the source host.
- **Instructions:** agent instructions document `.t3/scratch/`, the 10 MB cap,
  and that `/tmp` and background processes do not survive a move.

### Children and cross-OS moves

- **Independent children.** Delegated subagent threads move independently,
  like any top-level thread. Orchestrator instructions must state that a
  parent cannot assume its children run on the same machine: no shared
  filesystem paths, `/tmp` handoffs or `localhost` sockets between parent and
  child — exchange work only through git branches, PRs and thread messages.
- **Cross-OS (`macOS ↔ Linux`).** Allowed unless the thread is **pinned**. A
  thread that uses something OS- or host-specific (`xcodebuild`/Xcode, iOS
  Simulator, a host-bound Android emulator, `osascript`, macOS keychain/GUI
  tools) is pinned to that OS (or host). "Move to…" keeps incompatible hosts
  disabled and displays the pin reason (for example, *"Pinned to macOS: used
  Xcode"*).

## Triggers

Four paths trigger thread placement or moves:

1. **Manual "Move to… (host / auto)".** Available in T3's thread menu and in
   the Prism apps (Android and macOS, alongside the live top-level thread list
   in `worker/src/threads.rs`). Choosing a host moves there explicitly;
   choosing `auto` asks the scheduler for the best other eligible host.
2. **Drain a host ("turn off david-mb").** A per-host **toggle in the Prism
   apps** (Android and macOS) is the only control (owner decision): no CLI
   command. The `prism host drain` command and its `prism-host-drain.json`
   file (`worker/src/host.rs`, `DRAIN_FILE`) are removed; the host reads its
   drain state from the replica instead, and the binary-downgrade procedure in
   docs/worker.md uses the toggle (draining also gives back recorded launches,
   as the old command did). The drain lasts until the owner turns the toggle
   off; a reboot does not clear it. A draining host stops
   accepting new threads immediately (advertised in `/health`), moves idle
   threads off right away, and moves running threads as soon as their current
   turn ends (or after the 1-minute interrupt cap when forced). Pinned threads
   with no other compatible host are reported explicitly rather than dropped.
   New threads avoid the host until the toggle is turned off.
3. **Auto placement at start.** Machine `"auto"` is the default in T3's
   new-thread selector (matching `AUTO_CHOICE` in `worker/src/magic.rs` and
   `worker/src/agents.rs`). T3 asks Prism's scheduler for the target host
   before creating the thread, falling back to the local host if Prism is
   unreachable.
4. **Automatic rebalancing.** The mesh leader evaluates running and active
   threads between turns only (never interrupting a running turn). It moves a
   thread only when the predicted gain is large (at least a third of the
   thread's predicted work over the next window, or when the owner becomes
   active on a host running a heavy movable thread) and **at most once an hour
   per thread**, with hysteresis so threads never flap.

## Estimating a thread's resource use

The scheduler combines four signals, reusing what Prism already collects:

1. **Prompt prediction at start (`decide.quickme.at`).** Before placing a new
   thread, Prism asks the cluster's TypeSafe System One proxy
   (`https://decide.quickme.at/v1/systemone`, the same NetBird-only proxy
   `JevClient.kt` uses for Level 1 assistant routing) to classify the opening
   prompt (plus repository, if resolved) into coarse work classes: `light`,
   `build-heavy`, `device`, or `long-running`. If `decide.quickme.at` is
   unreachable, placement falls back to the repository's historical average.
2. **History per repository and command (`worker/src/workloads.rs`).** Already
   built (`docs/worker.md`, "Workload records and host load"). Each
   `prism host` harvests its T3's thread activity into ClickHouse
   (`observability.prism_workloads`), keyed by normalized repository
   (`normalize_repository`, matching T3's `repositoryIdentity.canonicalKey`)
   and normalized build/test command (`cargo test -p prism-worker`,
   `./kotlin test -m android`, `nix build`, `agent turn`). This gives each
   repository's usual workload cost and each host's learned speed factor.
3. **Live per-thread usage (`worker/src/host_load.rs`).** Today each
   `prism host` samples whole-host CPU, load average, memory and running
   thread count every 15 seconds (`rocky-prism/src/hosts.rs`, `HostLoad`) and
   answers it in `GET /health` (and once a minute to
   `observability.prism_host_load`). Extend this so each host also measures
   **CPU, RAM and disk** per thread across the thread's full process tree
   (harness + shells + builds/tests it spawned, attributed via the harness PID
   or a thread-id environment marker/cgroup, plus the worktree's disk size).
   The per-thread totals stay in memory and `/health` (never replicated through
   Rocky) and fill in `cpu_seconds` on `observability.prism_workloads`
   (currently `NULL`).
4. **Owner activity on interactive hosts.** Extend the Mac presence signal
   (`macos/Presence.swift` and `rocky-prism/src/presence.rs`, which already
   tracks keyboard/mouse idle time, lid/clamshell state, lock and display
   sleep) with two local readings: whether a heavy foreground app is active
   (IDE, call/video, Xcode, high foreground CPU/GPU) and whether the machine
   is on battery. The host reports this summary in its `/health` load payload
   (keeping high-frequency changes out of Rocky history), where it counts as
   load and triggers an interference penalty so new threads avoid the host and
   rebalancing moves heavy threads off it.

## The scheduler

- **Where it runs.** On the mesh leader, reading every host's `/health` load
  and owner-activity summary (already collected in `HostLiveness` in
  `rocky-prism/src/hosts.rs`), host capabilities/drain state, and learned
  factors fit from ClickHouse `observability.prism_workloads`.
- **Hard constraints only.** No host names, OS rules or fixed weights in code.
  A candidate host is eligible only if it is online, not draining, has enough
  free disk for the repository/build, advertises the required capabilities
  (Xcode, iOS Simulator, KVM/Android emulator), and satisfies any OS/host pin
  on the thread.
- **What it learns.** For each `(host, workload_key)` a speed factor relative
  to the fleet average, fit from `observability.prism_workloads` with an
  exponential moving average (so hardware changes or thermal throttling show
  up within days) and an uncertainty estimate. Unseen workload keys borrow the
  host's average factor over all keys. Load penalty as a function of CPU/RAM
  utilization is fit from the load columns already on each workload row.
- **How it decides.** For each eligible host it predicts time to finish: the
  repository and prompt-class cost times the host's sampled speed factor times
  its current load penalty, **plus** an interference penalty whenever the host
  reports active owner input, a heavy foreground app or battery power. To keep
  learning without dedicated benchmarks, factors are drawn via **Thompson
  sampling** from their uncertainty so under-measured hosts still get work.
- **Cold start.** Every host starts at the fleet average with wide
  uncertainty; ordinary daily work calibrates the fleet within days.
- **Decision log.** Every start-time placement and every move/rebalance
  decision is written to ClickHouse (same pattern as model placement in
  `docs/placement.md` and `worker/src/placement_log.rs`,
  `observability.placement_decisions`), storing the trigger, thread,
  repository, prompt class, eligible/excluded hosts with reasons, sampled
  scores, pick and move outcome.

## Auto project

T3 gets an `"auto"` project option and makes it the default in its new-thread
dialog. Today `worker/src/magic.rs` (`pick_project`) routes `"auto"` requests
from the Prism apps through an OpenAI-compatible chat call that sees only
`(project_id, name, machines)`. This design replaces that with
`decide.quickme.at` backed by rich per-repository metadata in Prism's Rocky
replica.

Because T3 projects are per machine (`host:<machine>/<id>` in
`worker/src/agents.rs`, `ProjectRow` in `rocky-prism/src/phase3.rs`), Prism
stores one row per repository, keyed by the normalized remote URL
(`normalize_repository` in `worker/src/workloads.rs`, matching T3's
`repositoryIdentity.canonicalKey`, e.g. `github.com/bierdav/prism`):

1. **Generated description.** A short summary generated from the default
   branch's `README*`, `AGENTS.md`, package manifests (`Cargo.toml`,
   `package.json`, `flake.nix`, `module.yaml`, `pyproject.toml`, etc.) and
   top-level tree. Regenerated only when the combined hash of those blobs
   changes (stored on the row), so stable repositories cause zero churn.
2. **Routing examples.** A bounded ring of recent first prompts and titles of
   threads opened in that repository. New prompts are matched against both the
   description and these examples, keeping routing current automatically as
   work in a repository shifts.
3. **Owner corrections.** When the owner moves a thread to a different project
   or overrides an `"auto"` pick, Prism stores the `(prompt → corrected repo)`
   pair as a correction example on the repository row and weights corrections
   higher than ordinary examples.
4. **Explicit override.** An optional one-line `description:` field in the
   repository's `AGENTS.md` overrides the generated description directly.

When T3 starts a thread with project `"auto"`, Prism resolves the project
first so the scheduler can use that repository's workload history when machine
is also `"auto"`: it queries `decide.quickme.at` (`/v1/systemone`, `choice`
question over candidate repositories plus `"none"` for scratch/no-repo tasks),
picks the host, maps the normalized repository to that host's T3 project ID,
and returns both `(host, projectId)` to T3.

## Changes in the T3 fork (`github.com/BierDav/t3code`)

Prism keeps scheduling, workload history, repository descriptions and drain
policy; the T3 fork adds only what must live inside T3:

1. **Cross-environment thread move.** Export/import of thread state and
   provider sessions (with `cwd`/worktree path rewriting across hosts/OSes),
   the temporary-index git snapshot under `refs/t3/move/<threadId>` including
   `.t3/scratch/` with its 10 MB check, direct fetch over NetBird, worktree
   reconstruction, 1-minute mid-turn wait/interrupt + continuation prompt,
   clean rollback on failure, and OS/host pin recording.
2. **Move UI and control API.** "Move to… (host / auto)" in the thread menu
   (showing pin reasons on disabled hosts), plus an MCP/RPC endpoint so Prism
   (leader, Android, macOS) can trigger moves and inspect progress.
   `git-upload-pack` over the environment link, and clone-on-demand of a
   missing repository with automatic T3 project creation.
3. **Machine `"auto"` and project `"auto"` defaults.** New-thread dialog
   defaults to both, calling Prism (local `prism host` or the existing
   T3 ⇄ Prism channel in `docs/placement.md`, `worker/src/placement_stream.rs`)
   to resolve `(host, projectId)` before thread creation, with local fallback
   if Prism is unreachable.
4. **`orchestrator_capabilities` split.** Return only placement profiles by
   default; move the full list of pinnable models to a separate explicit step
   so orchestrators use profiles unless the owner explicitly overrides.
5. **Agent & orchestrator instructions.** Document `.t3/scratch/` and its
   10 MB limit, that background processes do not survive a move, that
   delegated children may run on (or move to) other machines (no shared
   filesystem or localhost assumptions — communicate via git branches/PRs and
   messages), and that agents must ask the owner for consent (a T3 question)
   before sending email or Matrix messages on the owner's behalf.
6. **Per-thread process attribution.** Expose each active thread's harness PID
   and worktree path (or tag spawned processes with a `T3_THREAD_ID` marker)
   so `prism host` can measure per-thread CPU, RAM and disk without guessing.

## Slices

Each slice ships and is verified on its own.

1. **`orchestrator_capabilities` split and agent guidance.**
   - *T3 fork:* split pinnable models out of `orchestrator_capabilities`; add
     the instructions for `.t3/scratch/`, multi-machine children, and asking
     for consent before email/Matrix sends.
   - *Prism:* remove any remaining prompt guidance that references an
     outbound-send approval flow.
   - *Verification:* a fresh orchestrator turn receives only placement
     profiles from `orchestrator_capabilities`, can still fetch pinnable
     models explicitly when asked, and asks a T3 question before sending a
     test email/Matrix message.
2. **Live per-thread usage and owner activity signals.**
   - *T3 fork:* expose active thread harness PID and worktree path (or tag
     harness child processes).
   - *Prism:* extend `worker/src/host_load.rs` and `rocky-prism/src/hosts.rs`
     to sample per-thread CPU/RAM/disk into `/health` and fill `cpu_seconds`
     in `worker/src/workloads.rs`; extend `macos/Presence.swift` and host
     sampling with foreground-app load and battery state in `/health`.
   - *Verification:* running a `cargo test` in a T3 thread on `david-mb` shows
     its process-tree CPU/RAM and worktree disk in `/health` and non-NULL
     `cpu_seconds` in `observability.prism_workloads`; unplugging `david-mb`
     or typing in a foreground app flips the owner-activity signal in
     `/health` within one sample interval.
3. **Cross-environment thread move and manual "Move to…".**
   - *T3 fork:* snapshot/fetch/reconstruct move mechanics, `.t3/scratch/` 10 MB
     enforcement, 1-minute mid-turn wait/interrupt + continuation prompt,
     OS-pin tracking, and "Move to… (host)" in T3's thread menu + RPC.
   - *Prism:* "Move to…" action in the Android and macOS apps forwarding to
     the source/leader move RPC.
   - *Verification:* a thread on `david-mb` with an unpushed commit, an
     uncommitted edit, an untracked file and a file in `.t3/scratch/` moves to
     `david-tp` (Linux) and back with zero pushes to GitHub, resumes its
     conversation, rejects a > 10 MB scratch folder with a clear reason,
     interrupts and continues cleanly when moved mid-turn, leaves the thread
     intact on the source if the target fails mid-fetch, and disables Linux
     targets with a reason after running `xcodebuild`.
4. **Host drain ("turn off david-mb").**
   - *Prism:* a replicated per-host drain flag set by a toggle in the Android
     and macOS apps (no CLI; `prism host drain` and `prism-host-drain.json` are
     removed and docs/worker.md's downgrade procedure switches to the toggle).
     `/health` reports it; the leader stops placing new threads on a draining
     host, evacuates idle and finishing threads onto eligible hosts (with
     optional force mode that drops an oversized scratch folder after telling
     the thread), and reports pinned threads that cannot move. The drain lasts
     until the toggle is turned off, across reboots.
   - *T3 fork:* none beyond slice 3's move RPC.
   - *Verification:* draining `david-mb` with two movable threads (one idle,
     one mid-turn) and one Xcode-pinned thread moves both movable threads off
     without losing work, routes a newly started thread elsewhere, and reports
     the pinned thread clearly.
5. **Auto placement at start (machine `"auto"` default).**
   - *T3 fork:* default machine selector to `"auto"` and call Prism before
     thread creation (local fallback on timeout/error).
   - *Prism:* first wire the endpoint using the existing load pick in
     `worker/src/magic.rs` plus hard constraints and owner-activity penalty;
     then swap in the learned Thompson-sampling scheduler fit from
     `observability.prism_workloads`, `decide.quickme.at` prompt
     classification, and ClickHouse decision logging (following
     `worker/src/placement_log.rs`).
   - *Verification:* starting a new thread on `"auto"` while `david-mb` is on
     battery with active input places it on another host; replaying recorded
     `observability.prism_workloads` rows chooses the faster host for heavy
     builds without any host rule in code, and every decision appears in
     ClickHouse with its full ranking and reason.
6. **Auto project with repository descriptions via `decide.quickme.at`.**
   - *Prism:* add the Rocky repository-description table keyed by normalized
     remote URL (`normalize_repository`), blob-hash-gated summary generation
     with `AGENTS.md` `description:` override, recent thread title/first-prompt
     examples, higher-weighted owner corrections, and a `decide.quickme.at`
     router replacing `pick_project` in `worker/src/magic.rs`.
   - *T3 fork:* default project selector to `"auto"` and report manual
     project-reassignment corrections back to Prism.
   - *Verification:* prompts referencing each repo's domain (without naming the
     repo) route to the right project; editing a repo's `AGENTS.md`
     `description:` updates its stored description on the next scan while
     unrelated commits do not; overriding a misrouted thread fixes the same
     prompt on the next attempt.
7. **Automatic rebalancing.**
   - *Prism:* leader loop evaluates active threads between turns using live
     per-thread usage, owner activity, learned factors, the gain threshold and
     a 1-hour per-thread cooldown, triggering slice 3 moves and logging every
     decision to ClickHouse.
   - *T3 fork:* none beyond slice 3.
   - *Verification:* with `david-mb` busy or active with the owner, a heavy
     thread moves between turns to an idle host, a light thread stays put, no
     running turn is interrupted, and no thread moves twice within an hour.

## Decided (2026-12-04)

- **Git transport:** `git-upload-pack` over T3's authenticated environment
  link, not SSH.
- **Sessions:** native moves for Claude Code, Codex and Antigravity; others
  resume from T3's transcript-handoff summary.
- **Missing checkout:** clone on demand and create the T3 project.
- **Drain:** only a toggle in the Prism apps; `prism host drain` is removed;
  the drain lasts until turned off.

## Open questions

1. **Candidate count for `decide.quickme.at` auto project.** `JevClient.kt`
   uses System One `choice` questions with option descriptions. Once the fleet
   has dozens of repositories plus routing examples and corrections, will every
   repo fit in one `/v1/systemone` call within target latency? Proposed: Prism
   pre-filters locally to the top few repositories by similarity to their
   routing examples, and asks `decide.quickme.at` to choose among those.
2. **Overriding a false-positive OS pin.** Heuristic detection of OS-specific
   commands (`xcodebuild`, `simctl`, `osascript`) can pin a thread that only
   ran a quick check. Proposed: "Move to…" offers an explicit *"Unpin and move
   anyway"* confirmation rather than a hard block.
