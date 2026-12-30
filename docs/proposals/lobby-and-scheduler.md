# Proposal: Prism around T3 — moving threads, scheduling, auto project

> **2026-12-05 Scope-Cut Update (Superseding Sections Below for v1):**
> Upstream `pingdotgg/t3code` now ships cross-environment thread moves (`#44774`/`#44775`) and Load Balancing (with per-machine **Manual only** toggles) natively. To keep Prism lean and ship v1 fast:
> 1. **All T3 scheduling, moves, profiles, and auto-project routing live inside `BierDav/t3code`:**
>    - **Thread moves & load balancing:** Use upstream `pingdotgg/t3code` natively (no custom Rocky-backed move protocol, no learned scheduler for v1).
>    - **Manual-only migration (`BierDav/t3code#37`):** Turning off a machine's Auto switch sets **Manual only** and automatically migrates server-tracked `autoPlaced` threads off that machine while leaving manually pinned threads put (no separate drain button).
>    - **T3-native Placement Profiles:** Stored in each T3 server's local config file, editable across all machines via T3's "All environments" Settings, with local delegate auto-restart and `PeerLinks`-based cross-server cooldown/usage sharing — **Prism's placement WebSocket sync and Prism placement-profile UI/worker code are removed** once native profiles merge.
>    - **Auto-project routing (`decide.example.org`):** Lives directly inside `BierDav/t3code`, so `prism-worker` has zero T3 scheduling/routing code.
> 2. **Removed from v1 scope:**
>    - Understudy / AgentJev-0.6B wiring.
>    - Separate Rocky `thread_reports` / `thread_answers` tables (`PR #129` closed — T3's native transcript/API is sufficient).
>    - Spaces, micro-apps, and PR previews (removed in the Scope-cut PR).

Owner decisions of 2026-12-04. This replaces the earlier lobby-and-Spaces
proposal (2026-12-03) and narrows Prism's role around T3 Code.

The goal: agents do not get in the way of the owner's own work on `demo-mb`,
work spreads well across the dev hosts, and the owner can evacuate `demo-mb`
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
   not draining, disk, capabilities, OS pin), predicted time to finish, and
   separate owner-interference and battery penalties.
5. **Auto machine and auto project are T3's defaults.** T3's new-thread dialog
   defaults to machine `"auto"` and project `"auto"`. Project routing and
   start-time workload/capability classification call `decide.example.org` (the
   cluster's NetBird-only TypeSafe System One proxy, also used for Level 1
   assistant routing in `android/src/at/quickme/prism/assistant/JevClient.kt`).
   Opening prompts, past prompts, routing examples and corrections may all be
   sent to `decide.example.org`, and the proxy may keep logging full request
   bodies.
6. **Lean orchestrator capabilities.** `orchestrator_capabilities` returns only
   placement profiles; listing pinnable models becomes a separate explicit
   step. Profiles are right almost every time; pinning is for explicit owner
   overrides.
7. **Sends use agent guidance, not an approval gate.** There is no
   owner-approval queue for outbound email or Matrix sends (removed in Prism
   PR #142). Agents get guidance to be careful and ask the owner for consent
   (a T3 question) before sending on the owner's behalf.

## Moving a thread

T3 moves a thread between two linked environments over NetBird. The agent
never has to commit its work first, and unfinished work never touches GitHub
(`prism` is a public repository).

### Durable ownership, quiescence, and transfer protocol

Every thread has a durable `(owner_env_id, owner_generation)` in Prism's Rocky
replica (`thread_owners`, starting at generation `1` and incrementing strictly
by `+1` on every committed move) mirrored in T3's local thread metadata. Every
move gets a unique `move_id` (UUID) and proposes `(thread_id, from_env, to_env,
from_gen, to_gen = from_gen + 1, state)` in Rocky (`thread_moves`).

1. **Serialize at the current owner and preflight.** The source T3 takes an
   exclusive per-thread move lock and rejects any concurrent move (manual move,
   drain, or rebalance) with `move_in_progress(move_id)`. Preflight checks the
   workspace contract (below), target provider/version/auth compatibility,
   `target → source` link validity, and target branch/submodule/LFS/disk
   readiness **before** interrupting or touching the thread. Temporary git refs
   are scoped to `refs/t3/move/<moveId>` so retries never collide.
2. **Stop, close admission, and verify quiescence.**
   - If the thread is idle, admission closes immediately. Automatic rebalancing
     uses an atomic `move_if_idle(move_id, expected_gen, expected_last_run_id)`
     RPC under the thread's turn mutex so a newly arriving turn never races
     with a rebalance.
   - If a turn is running (manual move or drain), T3 waits at most **1 minute**
     for the turn to finish, then interrupts it.
   - Once stopped, T3 marks the thread `moving` at `from_gen` (closing new
     turns, queued messages, and Codex `/goal` continuations), pauses any
     active Codex `/goal`, and handles any active local `isolation: "shared"`
     delegate (below).
   - Because an interrupt request alone does not stop child builds immediately,
     T3 waits up to **10 s** for all processes in the thread's tracked process
     tree / process group (and any quiesced shared-checkout child) to exit,
     sends `SIGTERM`, waits **5 s**, and `SIGKILL`s stragglers. Before
     snapshotting, T3 verifies zero tracked processes remain and the worktree
     is quiescent (unchanged across a short double-stat / status check). If
     processes cannot be stopped or files are still mutating, the move aborts
     cleanly and re-opens the thread on the source.
3. **Two-tree git snapshot (preserving index vs worktree).** On the source,
   without touching working files:
   - Record base `HEAD` commit `H` and enumerate tracked paths from the real
     index (`git ls-files --stage`).
   - Capture the **staged index tree** `T_index` directly from the real index
     via `git write-tree` (preserving staged adds/edits/deletions, modes, and
     tracked files matching `.gitignore`).
   - Copy the real index into a temporary `GIT_INDEX_FILE` (seeding it from the
     real index so tracked-but-ignored files stay tracked), run `git add -A`
     and `git add -f -- .t3/scratch` (when present and within budget), and
     write the **worktree tree** `T_worktree` via `git write-tree`.
   - Pack both trees in one reachable graph under `refs/t3/move/<moveId>`:
     commit `C_index` (tree `T_index`, parent `H`) and commit `C_worktree`
     (tree `T_worktree`, parent `C_index`). Git-ignored build outputs
     (`target/`, `node_modules/`, `.gradle/`) are left out and rebuild on the
     target.
   - Also enumerate all T3 checkpoint refs under
     `refs/t3/orchestration-v2/checkpoints/<scopeKey>/*` (below) and assemble
     the move manifest (`H`, `T_index`, `T_worktree`, staged/unstaged diff
     digests, upstream tracking config, submodule list, and exported thread +
     pending child + provider session bundle).
4. **Move-scoped bounded transfer over T3's environment link.**
   - **Link direction:** `PeerLinks` (`apps/server/src/peer/PeerLinks.ts`)
     stores unidirectional bearer-token pairings. Because the target pulls from
     the source, participating dev hosts keep bidirectional links, and
     preflight requires an active, unexpired `target → source` link (refusing
     early if missing or expired).
   - **Authorized scoped stream:** The source never exposes arbitrary
     `git-upload-pack`. It serves a move-scoped endpoint authorized by a
     short-lived capability token bound to `(move_id, target_env_id, repo_root,
     allowed_refs)`. The server spawns `git-upload-pack` with
     `uploadpack.allowAnySHA1InWant=false`,
     `uploadpack.allowReachableSHA1InWant=false`, and `transfer.hideRefs=refs/`
     explicitly un-hiding only `refs/t3/move/<moveId>` and the thread's
     checkpoint refs (plus `HEAD`/branch refs during a bounded remote-less
     clone-from-source), enforcing both byte budget and stream timeout.
   - **Clone on demand & credentials:** If the target has no checkout of the
     repository yet, T3 first clones from the repository's **credential-free
     remote locator** (`RepositoryIdentity.locator.remoteUrl` stripped of any
     embedded credentials) using the target's own git/SSH credentials and
     creates the T3 project. Only when the repo has no reachable remote does
     the target clone from the source over the bounded move stream (still
     configuring `origin` to the credential-free original remote URL, never the
     peer URL or source credentials). If the move succeeds but target
     credentials for `origin` are not set up yet, the move completes and T3
     surfaces a warning that later fetch/push on the target needs git/SSH
     setup.
5. **Reconstruct, verify, and prepare target inert.** On the target:
   - Create the worktree at `H` (on the branch or detached, per the contract
     below), restore upstream tracking (`branch.<name>.remote` and `.merge`)
     when that remote exists on the target, and materialize submodules or LFS
     pointers if required.
   - Apply the two-tree snapshot with deletion-aware semantics:
     1. `git read-tree --reset -u <T_worktree>` updates the worktree from clean
        `H` to `T_worktree` — deleting tracked files removed in the worktree,
        restoring exact modes and relative symlinks, and writing untracked
        files and `.t3/scratch/`.
     2. `git read-tree --reset <T_index>` (without `-u`) resets **only the
        index** back to `T_index`, preserving staged vs unstaged edits,
        staged deletions, and unstaged deletions.
   - **Pre-handoff verification:** Before declaring ready, the target verifies:
     (a) `git write-tree` equals `T_index` and staged diff `H → T_index`
     matches the source digest, (b) seeding a temporary index from the target
     index and running `git add -A && git add -f -- .t3/scratch && git
     write-tree` equals `T_worktree`, and (c) every exported T3 checkpoint ref
     exists locally.
   - Import the thread metadata, checkpoint rows, pending child/result state,
     and provider session (rewriting structured paths per adapter below).
   - Persist the thread on the target in **`inert` (standby)** state tagged
     with `(move_id, to_gen)` — accepting no turns, running no goals, and
     invisible to scheduling — and reply `prepared` (idempotent on `move_id`).
6. **Durable commit, generation fence, activation, and cleanup.**
   - Once the target is `prepared`, the coordinator atomically commits the
     ownership flip in Rocky `thread_owners` (compare-and-set on
     `owner_generation == from_gen` → `(to_env, to_gen, move_id, committed)`),
     and instructs the target to activate `move_id` at `to_gen`.
   - Once the target flips from `inert` to `active(to_gen)`, activation is
     irrevocable: any late rollback or delete request for `move_id` from the
     old source is rejected with `already_committed`.
   - **Lost acknowledgment and failover reconciliation:** Once the source
     requests commit/activation, it stays fenced at `from_gen` and **never**
     resumes locally or deletes the target on timeout. Retries and any
     replacement mesh leader read `thread_moves` / `thread_owners` and
     reconcile the same `move_id`:
     - If the target reports `active` (or Rocky shows `gen >= to_gen`), the
       move succeeded: the source removes its old worktree and
       `refs/t3/move/<moveId>` and persists a durable redirect
       `(thread_id → to_env, to_gen)`.
     - Only if the target explicitly reports `not_found`/`aborted` **and**
       writes a durable tombstone rejecting future activation of `move_id`, and
       Rocky is still at `from_gen`, may the source delete
       `refs/t3/move/<moveId>` and unfreeze locally.
     - If the target is unreachable during reconciliation, the move stays
       `reconciling` (neither side runs) until the target answers or the owner
       intervenes.
   - **Offline source:** If a move or drain targets a thread whose current
     owner is offline and holds the only copy, Prism and T3 surface an explicit
     **`blocked (source offline)`** state instead of failing silently or
     creating an empty copy elsewhere.
   - **Resume:** If the thread was interrupted mid-turn or has queued work (or
     a paused Codex `/goal`), the target resumes it after activation with a
     continuation prompt noting the new host, any mid-turn interruption, that
     old-host background processes were stopped, and (on forced drain) if an
     oversized `.t3/scratch/` was left behind.

### Git and workspace contract

Preflight enforces every case below **before** interrupting or modifying the
source thread. Unsupported states are refused with a clear, actionable reason.

| Case | Policy | Behavior |
| --- | --- | --- |
| Detached `HEAD` | **Transfer** | Target creates worktree with `git worktree add --detach <path> <H>`. |
| Branch already checked out or diverged on target | **Refuse** | If the target already has `<branch>` checked out in another worktree, or as a local ref at a commit != `H`, refuse naming the target worktree/ref. An unchecked-out target branch already at `H` is reused. |
| Original upstream tracking | **Transfer** | Export `branch.<name>.remote` and `.merge` in the manifest; restore on target when that remote exists, otherwise warn that fetch/push needs setup. |
| Submodules | **Transfer clean; refuse dirty/unpushed** | Preflight runs `git submodule status --recursive`. Clean submodules whose commits are reachable from configured remotes (checked on target in preflight) restore via `git submodule update --init --recursive`. Dirty submodules or unpushed submodule commits refuse, naming the submodule path. |
| Embedded git repos (untracked nested `.git`) | **Refuse** | Refuse before snapshotting (naming the nested path) so `git add -A` never turns an embedded repo into an orphan `160000` gitlink. |
| Git LFS | **Transfer if remote; refuse if local-only** | Preflight checks `.gitattributes` (`filter=lfs`) and `.git/lfs/objects`. If all required LFS objects exist on the remote and `git-lfs` is available/authenticated on the target, transfer pointers and run `git lfs pull`. Local-only/unpushed LFS payloads or missing target `git-lfs` refuse with a clear reason. |
| In-progress git ops (`rebase`, `merge`, `cherry-pick`, `revert`, `bisect`, `am`, conflict stages 1–3, `git add -N` intent-to-add) | **Refuse** | Git trees cannot store conflict stages or `.git/*_HEAD` / `rebase-merge` state; refuse naming the active operation so it can be finished or aborted first. |
| File modes and symlinks | **Transfer modes & relative; refuse absolute/escaping** | Executable bits (`100644`/`100755`) and in-worktree relative symlinks transfer natively. Absolute symlinks (starting with `/`) or symlinks escaping the worktree refuse naming path and target; symlinks inside `.t3/scratch/` are always refused. |
| Transfer size budget (all content) | **Bounded; refuse over cap** | `.t3/scratch/`: **10 MB** cap (droppable only on forced drain). Total move payload (git delta incl. untracked files + T3 checkpoints + provider session bundle): **100 MB** hard cap. Peer clone-from-source for remote-less repos: **500 MB** hard cap. Over-cap moves refuse before touching the source, reporting total bytes and largest files. Empty untracked dirs (other than `.t3/scratch/`) are not preserved. |
| No-project / non-git / unborn `HEAD` | **Transfer no-project; refuse non-git / unborn** | No-project scratch threads transfer their managed scratch folder (≤ 10 MB) + thread/session bundle without git. Plain non-git project folders and git repos with unborn `HEAD` (zero commits) refuse with a clear reason. |

### Native session adapters and T3 checkpoints

Sessions move **natively for Claude Code, Codex and Antigravity 1.5+** (owner
decision). Other harnesses (such as opencode) resume from T3's
transcript-handoff summary, as cross-model placement moves already do.

**Common target & path-rewriting rules:**
- **Target preflight:** The target must have an enabled, authenticated instance
  of the same `driverKind`, a compatible CLI/schema version (below), and the
  thread's model (or profile fallback) available; otherwise preflight refuses
  the native move with a clear reason. Never export provider credential files.
- **Structured path rewrites only:** Rewrite only structured workspace/cwd
  fields from `sourceWorktreeRoot` → `targetWorktreeRoot` (canonicalizing
  symlinked paths such as macOS `/var` → `/private/var` via `realPath`). Never
  blindly rewrite historical tool stdout/stderr or prose.
- **Historical link resolution:** T3 records `movedFromPaths`
  (`[{ oldRoot, newRoot, movedAt }]`) on the thread so clicking file citations
  or links in pre-move transcript items transparently resolves `oldRoot/<rel>`
  → `targetWorktreeRoot/<rel>`.
- **T3 checkpoints (`CheckpointService.ts`):** T3 stores turn checkpoints under
  `refs/t3/orchestration-v2/checkpoints/<base64url(sha256(scopeId)[0..32])>/ordinal/<n>`
  (plus baseline ref) and scope metadata in T3's orchestration DB. Every move
  transfers all checkpoint refs for the thread's scope(s) in the move git
  fetch, exports the scope/ordinal rows with updated `cwd`, and verifies all
  checkpoint refs exist on the target before `prepared` — so pre-move rollback
  and file history keep working after the move.

**Per-provider adapters:**

- **Claude Code (`ClaudeAdapterV2.ts`):**
  - *Export:* `<CLAUDE_CONFIG_DIR or ~/.claude>/projects/<encoded-cwd>/<nativeThreadId>.jsonl`
    plus the companion `<nativeThreadId>/` directory (`subagents/agent-*.jsonl`
    and tool-result sidecars, if present). Located by scanning `projects/*/`
    since Claude hashes long encoded paths.
  - *Import & rewrite:* Place into the target's Claude project directory for
    `targetWorktreeRoot`, rewrite only the structured `cwd` field on JSONL
    records, and resume via `--resume <nativeThreadId>`.
  - *Compatibility:* Authenticated Claude CLI / Agent SDK on target supporting
    the same JSONL resume schema.
- **Codex (`CodexAdapterV2.ts`, `CodexHomeLayout.ts`, `AgentSessionScanner.ts`):**
  - *Export:* From `sharedHomePath` (`CODEX_HOME` / `~/.codex`): rollout
    file(s) `sessions/**/...-<nativeThreadId>[_<rolloutId>].jsonl[.zst]` (and
    `archived_sessions/` if archived), matching `session_index.jsonl` line, and
    the thread's row(s) in `state_5.sqlite` (which holds the thread's project
    `cwd` independently of the rollout). Never export `auth.json`, lock files,
    or `models_cache.json`.
  - *Goal-turn safety:* Because Codex starts the next `/goal` turn within
    milliseconds (`CODEX_GOAL_CONTINUATION_GRACE = 5 s`), T3 explicitly
    pauses/holds any active goal before quiescing, exports the goal state in
    the thread bundle, and resumes it only after target activation.
  - *Import & rewrite:* Copy rollouts into target `CODEX_HOME/sessions/`,
    upsert the `state_5.sqlite` row with `cwd = targetWorktreeRoot` (and
    `session_index.jsonl`), rewrite only structured `cwd` in `session_meta` /
    `turn_context`, and resume via `thread/resume`.
  - *Compatibility:* Authenticated Codex CLI on target matching the
    `state_5.sqlite` v5 schema and `thread/resume` protocol.
- **Antigravity 1.5+ (`AntigravityAdapterV2.ts`, `AntigravitySessionFiles.ts`, `AntigravityChildWork.ts`):**
  - *Export:* From `<profileDirectory>/antigravity-acp/`: a consistent SQLite
    backup/checkpointed snapshot of `conversations/<sessionId>.db` (never split
    live `.db-wal`/`.db-shm` files), `brain/<sessionId>/` (artifacts,
    `.system_generated/logs/transcript.jsonl`, `messages/`, `subagents/`), and
    `annotations/<sessionId>.pbtxt` (if present).
  - *Import & rewrite:* Unpack into target `<profileDirectory>/antigravity-acp/`,
    rewrite `file://` workspace URIs in SQLite `trajectory_metadata_blob`
    (`TRAJECTORY_WORKSPACES` field 1 → `WORKSPACE_URI` field 1, and
    `TRAJECTORY_WORKSPACE_URIS` field 7) plus legacy `.meta` `cwd` if present,
    and resume via ACP `resume`.
  - *Compatibility:* Antigravity CLI **1.5+** on both hosts with matching
    `trajectory_metadata_blob` proto/DB schema and authenticated target
    profile (pre-1.5 falls back to transcript handoff or refuses native move).

**Gate before host drain:** Slice 3 verification must pass a native round-trip
(`macOS → Linux → macOS`) **and** a pre-move T3 checkpoint restore for all
three harnesses (Claude Code, Codex including active `/goal`, and Antigravity
1.5+) before Slice 4 (drain) is enabled.

### Scratch folder

Each thread worktree gets a `.t3/scratch/` directory for notes, logs or temp
files that must survive a move. It is git-excluded via `.git/info/exclude` (so
normal `git status` and commits ignore it) and explicitly added to `T_worktree`.
Symlinks inside `.t3/scratch/` are disallowed.

- **Limit:** 10 MB per thread.
- **Over limit:** Normal moves refuse with the size and largest files. A forced
  host drain may drop `.t3/scratch/` after telling the thread in its
  continuation prompt that its oversized scratch folder was left behind on the
  source host.
- **Instructions:** Agent instructions documenting `.t3/scratch/`, the 10 MB
  cap, and that `/tmp` and background processes do not survive a move ship in
  **Slice 3** alongside move support (not Slice 1).

### Children, delegates, and cross-OS pins

- **Stable thread identity and redirects (`RemoteDelegation.ts`, `PeerForwarding.ts`):**
  A moved thread keeps its exact `threadId` and `runId` history. After commit,
  the old host keeps a durable redirect `(threadId → newEnvId, to_gen)` (also
  in Rocky `thread_owners`). Peer waits, reads, replies, cancellations
  (`t3_thread_wait`, `t3_thread_read`, `t3_thread_send`, `t3_thread_interrupt`)
  and old links targeting `(oldEnvId, threadId, runId)` receive
  `thread_moved(newEnvId, ownerGeneration)`. `PeerForwarding` and
  `RemoteDelegation` update `remoteChild.environmentId` and retry seamlessly
  (bounded to 3 hops, guarded by monotonic `ownerGeneration`).
- **Pending task and result state:** Moves export and import active `subagents`
  (`remoteChild`, `runId`, `completionWake`, `stopCount`), undelivered child
  results, pending wakeups, and queued messages. On activation, the target
  resumes follower loops for live `remoteChild` tasks (preflight verifies the
  target has links to any active remote child's environment).
- **Local delegates sharing the parent's checkout (`isolation: "shared"`):**
  An active local delegate sharing the parent's worktree cannot be separated
  from the parent mid-edit. Rebalancing skips the parent while such a child is
  active; manual moves and drain wait up to the 1-minute cap for the child to
  finish or quiesce/interrupt it together with the parent before snapshotting
  (and note any interrupted child in the continuation prompt).
- **Independent worktree/remote children:** Delegated worktree and remote
  children move independently. Orchestrator instructions forbid assuming
  parent and child share a filesystem, `/tmp`, or `localhost` — communicate
  only through git branches, PRs and thread messages.
- **Complete inventory and route selection (`worker/src/threads.rs`):** Drain
  and move coordination query **all** threads hosted on a T3 instance
  (top-level threads **and** delegated/subagent threads), separate from the
  apps' top-level-only display list. `plan_running_threads` selects a thread's
  route by highest `owner_generation` (then direct route) instead of sticking
  to the previous route after a move.
- **Cross-OS (`macOS ↔ Linux`) and OS pin override:** Allowed unless pinned
  (e.g. `xcodebuild`/Xcode, iOS Simulator, host-bound Android emulator,
  `osascript`, macOS keychain/GUI tools). "Move to…" disables incompatible
  hosts with the pin reason and offers **"Unpin and move anyway"**, which
  clears the thread's OS pin **permanently** (heuristic detection does not
  re-pin it) until the owner switches the thread's machine back to `"auto"`
  (owner decision).

## Triggers

Four paths trigger thread placement or moves:

1. **Manual "Move to… (host / auto)".** Available in T3's thread menu and the
   Prism apps (Android and macOS), showing live move progress and any blocked
   or refusal reason. Choosing a host moves explicitly; choosing `auto` asks
   the scheduler for the best other eligible host.
2. **Drain a host ("turn off demo-mb") and safe downgrade.** A per-host
   **toggle in the Prism apps** (Android and macOS) is the only control (owner
   decision): no CLI command. Once rolled out, `prism host drain` and
   `prism-host-drain.json` (`worker/src/host.rs`, `DRAIN_FILE`) are removed;
   drain state lives in Rocky (`host_drains`: `host`, `draining`,
   `drain_generation`, `requested_at`, `force_drop_scratch`) and persists
   across reboots until turned off.
   - **Generation-specific downgrade acknowledgment:** On observing
     `draining = true`, the running `prism host` closes admission (dropping
     `launches` and `fixes` from `/health` **and** rejecting them locally),
     waits for in-flight launches to settle, returns all recorded agent launch
     claims (`release_journaled_agents`) and fix claims
     (`release_host_claims`) to the leader, and writes a generation-specific
     acknowledgment (`acked_generation == drain_generation`,
     `admission_closed = true`, `inflight_launches = 0`,
     `held_recorded_launches = 0`, `held_fix_claims = 0`,
     `safe_to_downgrade = true`) to Rocky and `/health`.
   - **Visible in the apps & leader enforcement across downgrade:** The apps
     show both thread-evacuation progress (including blocked/pinned and
     offline-source threads) and a distinct **"Safe to downgrade"** check once
     the current `drain_generation` is acknowledged with zero held claims.
     `docs/worker.md`'s downgrade procedure switches to waiting for this check.
     Even after an older binary that cannot read `host_drains` is installed,
     the **leader** keeps honoring `host_drains` and sends zero new threads,
     launches, or fixes until the toggle is turned off.
   - **Enforced at T3 admission too (`/health` is only an advertisement):**
     Prism pushes `(draining, drain_generation)` to local T3 over the placement
     stream, and T3 persists it locally. While draining, T3 itself rejects
     explicit new-thread launches, `AgentSessionImporter` imports, and `"auto"`
     local fallback when Prism is unreachable (showing a clear draining error
     instead of admitting local work).
   - **Evacuation:** Moves all hosted threads (top-level and delegated) — idle
     immediately, running when their turn ends or after the 1-minute interrupt
     cap when forced. Pinned threads with no compatible host are reported
     explicitly rather than dropped.
3. **Auto placement at start.** Machine `"auto"` is the default in T3's
   new-thread selector (matching `AUTO_CHOICE` in `worker/src/magic.rs` and
   `worker/src/agents.rs`). T3 calls a versioned launch-resolver method on
   `/v1/placement/stream` (`placement.resolveLaunch.v1`, plus HTTP
   `POST /v1/placement/resolve-launch`) which routes to the mesh leader. On
   mixed-version `-32601 Method not found` (or HTTP `404`) or when Prism is
   unreachable, T3 falls back to the local host **only if** local persisted
   drain state is not draining.
4. **Automatic rebalancing.** The mesh leader evaluates active threads between
   turns only (never interrupting a running turn), reserving the idle boundary
   atomically via `move_if_idle`, requiring sustained confidence-aware gains
   net of transfer and cold-rebuild cost, and enforcing a 1-hour per-thread
   cooldown persisted in Rocky across leader failovers.

## Estimating a thread's resource use

The scheduler combines four signals, reusing what Prism already collects:

1. **Start-time classification (`decide.example.org`).** Before placing a new
   thread, Prism asks `https://decide.example.org/v1/systemone` to classify the
   opening prompt (plus resolved project) into a coarse work class (`light`,
   `build-heavy`, `long-running`) **and** explicit capability hints
   (`needs_macos_xcode`, `needs_ios_simulator`, `needs_android_emulator`,
   `needs_gpu`, or `none`) — avoiding an ambiguous `"device"` bucket that
   cannot tell Xcode from an Android emulator before turn 1. On timeout or
   error, machine placement falls back to the repository's historical average.
2. **History per repository and command (`worker/src/workloads.rs`) with host
   provenance.** Each `prism host` harvests its T3's thread activity into
   ClickHouse (`observability.prism_workloads`, `ORDER BY (host, thread_id,
   item_id)`), keyed by canonical project key and normalized command. Because a
   moved thread carries pre-move history onto the target, T3 stamps every
   command/run item with `executedOnEnvironmentId` and records a move-in
   boundary (`movedInAt` / item ordinal) on imported threads. Each `prism host`
   harvests **only** items executed on its own environment so imported source
   activity is never double-harvested under the target host.
3. **Per-command/per-run accounting and live estimates.** A 15 s PID-tree walk
   on macOS misses short compiler children and reparented processes, and an env
   marker cannot assign CPU inside shared build daemons (Gradle daemon, Xcode
   build service, `sccache`). Therefore:
   - **Historical `cpu_seconds` (`observability.prism_workloads`):** Measured
     by T3 at process launch/exit using OS child accounting (`wait4` /
     `getrusage(RUSAGE_CHILDREN)` on macOS and Linux, plus per-run Linux cgroup
     `cpu.stat` where available). Whenever a command runs through a shared
     daemon or exact attribution is unavailable, `cpu_seconds` stays **`NULL`**
     rather than emitting a misleading partial figure. Publish
     `cpu_accounting_coverage` (share of completed commands/turns with exact
     `cpu_seconds`) per host and driver in `/health` and ClickHouse.
   - **Live per-thread load (`/health`, rebalancing only):** `worker/src/host_load.rs`
     extends its 15 s whole-host sample (`HostLoad`) with best-effort live
     process-group/cgroup CPU rate, RSS, and worktree disk per thread in memory
     and `/health` (never replicated through Rocky and never written as exact
     `cpu_seconds`).
4. **Owner activity and battery on interactive hosts.**
   - **Timestamped local feed (`macos/src/macosMain/kotlin/Presence.kt` → local `prism host`):**
     Because `Presence.kt` runs in the logged-in Mac user session while
     `prism host` runs as a host daemon, the Mac app posts a local heartbeat
     every **15 s** (and on state transitions) to local `prism host` with
     `{ sampled_at, presence_state, last_input_at, foreground_load }`. If no
     update arrives for **45 s** (e.g. app closed or crashed), `prism host`
     reports `owner_presence = "unknown"` (headless hosts report
     `"not_interactive"`). High-frequency samples stay in `/health`, keeping
     Rocky's `presence` table (`rocky-prism/src/presence.rs`) at its existing
     coarse transitions + 10-minute heartbeats.
   - **Battery as its own signal:** `prism host` reads power state directly
     from the OS (IOKit `IOPSCopyPowerSourcesInfo` on macOS,
     `/sys/class/power_supply` on Linux): `{ on_battery, charge_percent,
     low_power_mode }`. This works even when the Mac app is closed and is
     scored independently from keyboard/mouse presence.
   - **Foreground load without penalizing an idle IDE:** Foreground load is
     measured from active frontmost-app resource and media signals — rolling
     30 s frontmost process-tree CPU > 15% of a core or active GPU use, active
     microphone/camera/screen-share power assertions (calls/video), or recent
     interactive input (< 60 s) — **not** merely having an IDE or Xcode window
     open while idle.

## The scheduler

Scheduling runs on the mesh leader and separates **admission**, **learning**,
and **rebalancing**:

- **Admission (new-thread placement):**
  - *Requirements:* Required capabilities are the union of (a) explicit
    caller/project requirements (e.g. `AGENTS.md` or detected repo manifests
    such as `*.xcodeproj` / Android `module.yaml`), (b) `decide.example.org`
    capability hints (`needs_macos_xcode`, `needs_ios_simulator`,
    `needs_android_emulator`, `needs_gpu`), and (c) any explicit OS/host pin.
  - *Hard constraints:* No host names, OS rules or fixed weights in code. A
    host is eligible only if it is online, not draining (`host_drains`), has
    sufficient free disk (repo + build margin), advertises all required
    capabilities, and satisfies any pin.
  - *Stale `/health` handling:* Samples `≤ 60 s` old are used directly;
    `60–180 s` apply a conservative uncertainty/load penalty; `> 180 s` or
    unreachable makes the host ineligible for new placements.
  - *Thompson sampling (new placements only):* For each eligible host, predict
    time to finish = workload cost × host speed factor (drawn via Thompson
    sampling from its posterior uncertainty so under-measured hosts calibrate
    naturally) × current load penalty + owner-interference penalty + battery
    penalty (+ one-time clone cost if the host lacks the repo). Every host
    starts at the fleet average with wide uncertainty.
- **Learning (periodic model fit on the leader):**
  - Joins `observability.prism_workloads` (succeeded runs with verified host
    provenance) to `observability.placement_decisions` via `decision_id` and
    executed `work_class`, comparing **like workloads only**:
    `(project_key, workload_key)` for commands and `(project_key, work_class,
    model)` for turns.
  - Fits exponentially decayed mean and variance (~7-day half-life) with
    hierarchical backoff `(host, project_key, workload_key) → (host,
    work_class) → host`, fits the load-penalty curve from recorded
    `load_cpu_busy` / `load_memory_used`, and learns cold-vs-warm build
    overhead per project from first builds in fresh worktrees (using a
    conservative default until observed).
- **Rebalancing (running threads between turns):**
  - **No Thompson exploration:** Uses confidence-aware posterior bounds
    (target upper bound must beat source lower bound) so uncertainty never
    causes churn.
  - **Sustained trigger:** Load imbalance, owner interference, or battery
    pressure must hold across **≥ 3 consecutive load samples (~45 s)**.
  - **Net gain after transfer & cold rebuild:** Predicted remaining savings
    over the next window must exceed **transfer time + learned cold-rebuild
    cost** by at least **33%** at high confidence (or active owner
    interference / battery while a heavy movable thread runs on that host).
  - **Persisted cooldown & atomic handoff:** The **1-hour per-thread cooldown**
    is persisted in Rocky (`thread_owners.last_rebalanced_at`) so leader
    failovers cannot double-move a thread. Rebalancing reserves the idle
    boundary atomically via `move_if_idle`; if a turn started first, the leader
    backs off without interrupting.
- **Decision log:** Every auto-project pick, start-time placement, and
  rebalance writes a ClickHouse row (`observability.placement_decisions` /
  `routing_decisions`, following `docs/placement.md` and
  `worker/src/placement_log.rs`) keyed by a **`decision_id`** returned to T3
  and linked to the thread's outcome (trigger, thread, project, prompt class,
  capability hints, eligible/excluded hosts with reasons, timing, tokens,
  confidence, fallback, scores, pick, and final outcome).

## Auto project and auto-route latency

T3 gets an `"auto"` project option and makes it the default in its new-thread
dialog, replacing the OpenAI-compatible `pick_project` in `worker/src/magic.rs`
with `decide.example.org` backed by canonical project metadata in Rocky.

### Canonical project identity

- **Source of truth (`RepositoryIdentityResolver.ts`):** Prism uses T3's
  `RepositoryIdentity` directly (which handles SSH config aliases via `ssh -G`,
  `gh-resolved` marks, and port-preserving forge URLs) rather than re-parsing
  URLs with Prism's legacy `normalize_repository` (kept only as a fallback for
  historical rows).
- **Forks keep their own identity:** Key repositories by
  `repositoryGroupingKeyOf(identity)` = `identity.origin?.canonicalKey ??
  identity.canonicalKey` (`packages/contracts/src/environment.ts`), so a fork
  with an `upstream` remote stays distinct from its upstream repository.
- **Monorepo project roots preserved:** A canonical project row is keyed by
  `(repo_key, rel_project_root)`, where `rel_project_root` is the POSIX
  relative path from `RepositoryIdentity.rootPath` to the T3 project's
  `workspaceRoot` (`"."` for root projects). Multiple T3 projects inside one
  monorepo keep distinct descriptions, routing examples, and mappings.
- **Remote-less projects:** When `RepositoryIdentityResolver` returns `null`
  (no non-local remote or plain folder), T3/Prism assigns a durable
  `local:<uuid>` identity once on registration (replicated in Rocky), never
  keying by host path or mutable title, and aliases it if a remote is added
  later.
- **Host mapping & clone on demand:** Auto project resolves the canonical key
  `(repo_key, rel_project_root)`. Auto machine scores **all** eligible hosts.
  If the winning host lacks a mapped `host:<machine>/<projectId>`, T3 clones
  the repository on demand (credential-free remote locator, or bounded peer
  clone for `local:<uuid>`), creates the T3 project at
  `<cloneRoot>/<rel_project_root>`, and registers the new host mapping in Rocky
  before starting the thread.
- **Freshness source, rule, and expiry:**
  1. *Generated description:* The leader designates one online host holding the
     freshest default-branch ref to inspect `README*`, `AGENTS.md`, package
     manifests (`Cargo.toml`, `package.json`, `flake.nix`, `module.yaml`,
     `pyproject.toml`, etc.) and top-level tree under `rel_project_root` from
     the **default branch head** (never uncommitted worktree edits). It hashes
     `(rel_project_root, blob SHAs, generator_version)` and regenerates only
     when that hash changes (checked at most every 15 minutes per project).
  2. *Explicit override:* An optional one-line `description:` field in
     `AGENTS.md` overrides the generated description directly.
  3. *Routing examples & owner corrections:* A bounded ring of recent opening
     prompts and thread titles per project. **Every manual project pick** (both
     ordinary manual starts and owner picks after an unsure/timed-out auto
     route) is recorded as a routing example; overriding an `"auto"` pick is
     stored as a higher-weighted correction example.
  4. *Expiry:* A host mapping `host:<machine>/<projectId>` absent from **2
     consecutive host scans** (or reported deleted by T3) is removed. A
     canonical project with zero live host mappings for **30 days** is archived
     and excluded from auto-project candidates (preserving history if a host
     re-registers it later).

### Auto-route latency, candidate budget, and deterministic fallback

When both project and machine are `"auto"`, Prism runs project routing first so
the scheduler can use the resolved project's history and capabilities:

- **End-to-end deadline:** **4.0 s** total wall-clock budget from T3 calling
  `placement.resolveLaunch.v1` to returning `(decision_id, host, projectKey,
  projectId)`.
  - Step 1 (auto project via `decide.example.org`): **2.0 s** timeout.
  - Step 2 (workload + capability classification via `decide.example.org` +
    leader scoring): **1.5 s** remaining budget (**2.0 s** when project is
    already fixed; in-memory scoring takes < 50 ms).
- **Candidate byte budget:** Single `/v1/systemone` `choice` payload is capped
  at **≤ 20 candidates** (including `"none"` for scratch) and **≤ 24 KB** UTF-8
  (per candidate: ID, ≤ 240 B description, up to 3 weighted corrections + 3
  recent examples truncated to ≤ 160 B). When active projects exceed 20 or
  24 KB, Prism deterministically pre-filters locally (token/BM25 match over
  names, paths, descriptions, examples and corrections, reserving slots for
  recently used projects and `"none"`).
- **Deterministic fallback on unsure, low confidence, or timeout (owner
  decision):** Auto project never guesses randomly. Prism returns
  `project_pick_required(decision_id, reason, ranked_candidates)`, and T3 shows
  its existing **"error while starting the thread"** UI (keeping the drafted
  prompt) asking the owner to pick the project there. That manual pick is
  immediately recorded as a routing example so the router learns from it.
- **Telemetry:** Every call logs `decision_id`, per-step and total latency,
  candidate count, serialized request bytes, token usage (when returned),
  confidence, fallback reason, chosen project/host, and eventual outcome
  (`accepted`, `manual_pick_required`, `overridden`, `failed`) to ClickHouse.

## Changes in the T3 fork (`github.com/BierDav/t3code`)

Prism keeps scheduling, workload history, canonical project descriptions and
drain policy; the T3 fork adds only what must live inside T3:

1. **Cross-environment thread move & native adapters.** Two-tree git snapshot
   (`T_index` + `T_worktree`) under `refs/t3/move/<moveId>`, preflight
   workspace contract, quiescence enforcement, move-scoped bounded
   `git-upload-pack` over `target → source` `PeerLinks`, clone-on-demand with
   credential-free origin locator, deletion-aware restore + staged/unstaged
   verification, T3 `CheckpointService` ref/metadata transfer, native adapters
   for Claude Code, Codex (with `/goal` hold) and Antigravity 1.5+ (structured
   path rewrites + `movedFromPaths` link resolution), `inert` → `active`
   fencing with `owner_generation`, `move_if_idle`, redirects in
   `PeerForwarding` / `RemoteDelegation`, and OS-pin + permanent unpin override.
2. **Move UI, drain admission enforcement, and control API.** "Move to… (host /
   auto)" in the thread menu (pin reasons, "Unpin and move anyway", live move
   progress, blocked reasons), RPCs for Prism to trigger/reconcile moves and
   inventory all hosted threads (top-level + delegates), and locally persisted
   drain enforcement rejecting explicit launches, `AgentSessionImporter`
   imports, and local fallback while draining.
3. **Machine `"auto"` and project `"auto"` defaults.** New-thread dialog
   defaults to both, calling versioned `placement.resolveLaunch.v1` on the
   T3 ⇄ Prism stream (`worker/src/placement_stream.rs`, with mixed-version
   `-32601` fallback and local drain check), reporting `RepositoryIdentity` +
   project root + manual project picks/overrides back to Prism, surfacing
   `project_pick_required` in the existing start-error picker UI, and storing
   `decision_id` on created threads.
4. **`orchestrator_capabilities` split.** Return only placement profiles by
   default; move the full list of pinnable models to a separate explicit step.
5. **Agent & orchestrator instructions.** Multi-machine child rules and
   outbound email/Matrix consent guidance (Slice 1, after PR #142);
   `.t3/scratch/` and 10 MB / non-surviving background process rules (Slice 3).
6. **Per-command accounting & execution provenance.** Record
   `executedOnEnvironmentId` and move-in boundaries on activity items, capture
   per-command/per-run `wait4`/`getrusage` (and Linux cgroup `cpu.stat`) with
   `NULL` when unattributable + coverage metrics, and expose live thread
   process-group/worktree metadata for `/health`.

## Slices

Each slice ships and is verified on its own. Rocky and ClickHouse schema
changes are always staged before writers and before flipping UI defaults.

1. **`orchestrator_capabilities` split and multi-machine / send guidance.**
   - *Prerequisite:* Prism PR #142 (removing the outbound email/Matrix approval
     flow) lands before or with removing old approval-flow guidance; never drop
     old guidance while the old flow is still live.
   - *T3 fork:* split pinnable models out of `orchestrator_capabilities`; add
     instructions for multi-machine children and asking consent (T3 question)
     before outbound email/Matrix sends. (`.t3/scratch/` guidance waits for
     Slice 3.)
   - *Prism:* remove any remaining prompt guidance referencing the removed
     send-approval flow.
   - *Verification:* a fresh orchestrator turn receives only placement profiles
     from `orchestrator_capabilities`, can fetch pinnable models explicitly
     when asked, and asks a T3 question before sending a test email/Matrix
     message.
2. **Per-command accounting, host provenance, live per-thread `/health`, and
   owner activity.**
   - *Schema first:* stage ClickHouse column additions (coverage / provenance
     fields) before enabling writers.
   - *T3 fork:* stamp `executedOnEnvironmentId` on activity items, capture
     per-command/per-run `getrusage`/cgroup `cpu_seconds` (`NULL` when shared
     daemon/unavailable), report coverage, and expose live thread process-group
     + worktree path.
   - *Prism:* extend `worker/src/host_load.rs`, `rocky-prism/src/hosts.rs`, and
     `worker/src/workloads.rs` to report live per-thread `/health` estimates,
     harvest only locally executed items, record exact `cpu_seconds` + coverage;
     add the 15 s timestamped local feed from `macos/src/macosMain/kotlin/Presence.kt` to local
     `prism host` (45 s expiry → `"unknown"`), direct OS battery sampling, and
     non-idle-IDE foreground load measurement.
   - *Verification:* `cargo test` in a T3 thread produces exact `cpu_seconds`
     (with published coverage) while a shared-daemon build records `NULL`;
     unplugging `demo-mb` updates battery even with the Mac app closed; an
     idle foreground IDE does not trigger heavy foreground load; stopping the
     Mac app flips `owner_presence` to `"unknown"` after 45 s.
3. **Cross-environment thread move, `.t3/scratch/`, and manual "Move to…".**
   - *Schema first:* stage Rocky `thread_owners` and `thread_moves` tables
     before enabling move writers or UI actions.
   - *T3 fork:* full move protocol (preflight contract, quiescence, two-tree
     `T_index`/`T_worktree` snapshot + deletion-aware restore + verification,
     move-scoped bounded `git-upload-pack` over `target → source` link,
     clone-on-demand with credential-free origin, `CheckpointService` refs,
     Claude Code / Codex-with-`/goal` / Antigravity 1.5+ native adapters,
     `inert` → `active` fencing, `RemoteDelegation` redirects, shared-child
     handling, OS pin + permanent unpin override, `.t3/scratch/` + guidance,
     and move UI with progress + blocked reasons).
   - *Prism:* "Move to…" with progress and blocked reasons in Android and macOS
     apps; update `worker/src/threads.rs` route selection to prefer highest
     `owner_generation` and expose full hosted-thread inventory (incl.
     delegates).
   - *Verification (required gate before Slice 4):*
     - Native round-trip (`macOS → Linux → macOS`) **and** pre-move T3
       checkpoint restore for **all three** harnesses (Claude Code, Codex with
       active `/goal`, Antigravity 1.5+), plus zero imported-history
       double-harvesting in ClickHouse.
     - Staged vs unstaged edits, staged/unstaged deletions, tracked-but-ignored
       files, file modes, relative symlinks, and `.t3/scratch/` match
       identically with zero GitHub pushes.
     - Refusal checks: > 10 MB scratch, > 100 MB payload, rebase/merge in
       progress, dirty/unpushed submodule, embedded `.git`, unpushed LFS,
       absolute symlink, branch checked out on target, non-git / unborn `HEAD`.
     - **Lost-acknowledgment test:** drop the target's activation reply after
       target commits → source stays fenced (neither resumes locally nor
       deletes the accepted target) and reconciliation converges cleanly to the
       target; offline source reports `blocked (source offline)`.
     - Shared-checkout delegate quiesces/blocks safely; remote child
       wait/reply/cancel follows the redirect.
4. **Host drain ("turn off demo-mb") and safe downgrade.**
   - *Gate & schema first:* enabled only after Slice 3 verification passes;
     stage Rocky `host_drains` + generation-specific ack fields before exposing
     the app toggle or removing the CLI.
   - *Prism:* per-host drain toggle, evacuation progress (incl. delegates and
     pinned/blocked reasons), and generation-specific **"Safe to downgrade"**
     status in Android and macOS apps; leader honors `host_drains` regardless
     of host binary version; once all hosts run the new binary, update
     `docs/worker.md`'s downgrade procedure and remove `prism host drain` /
     `prism-host-drain.json`.
   - *T3 fork:* persist replicated `(draining, drain_generation)` locally and
     enforce drain at T3 admission (explicit launches, imports, local fallback).
   - *Verification:* draining `demo-mb` evacuates idle, mid-turn, and
     delegated threads while reporting pinned threads clearly; **downgrade
     test** waits for generation-matched "Safe to downgrade" (zero held
     recorded agent/fix claims), installs an older binary that ignores
     `host_drains`, and verifies the leader still routes zero launches/fixes or
     threads to it until toggled off; T3 rejects explicit launches, imports,
     and local fallback while draining.
5. **Auto placement at start (machine `"auto"` default).**
   - *Schema & rollout order:* stage ClickHouse decision-log columns
     (`decision_id`, capability hints, timing, tokens, fallback, outcome) and
     deploy `placement.resolveLaunch.v1` (leader-routed, with follower proxy
     and `-32601` mixed-version fallback) before switching T3's UI default to
     `"auto"`.
   - *Prism:* wire admission (hard constraints, stale `/health` handling,
     explicit capability hints via `decide.example.org`), then swap in the
     learned Thompson-sampling scheduler fit from like workloads in
     `observability.prism_workloads`.
   - *T3 fork:* call `placement.resolveLaunch.v1` with `-32601`/offline local
     fallback (honoring local drain), attach `decision_id` to threads/UI
     diagnostics, and default machine selector to `"auto"`.
   - *Verification:* mixed-version replica returning `-32601` falls back
     cleanly; Xcode vs Android prompts route to hosts advertising those
     capabilities; battery + active input avoids `demo-mb`; workload replay
     picks faster hosts on like workloads; every decision links via
     `decision_id` in ClickHouse and UI/logs.
6. **Auto project with repository descriptions via `decide.example.org`.**
   - *Schema & rollout order:* stage Rocky canonical project tables
     (`(repo_key, rel_project_root)` + `local:<uuid>`, freshness hash,
     examples, weighted corrections, host mapping expiry) and deploy the router
     before flipping T3's UI project default to `"auto"`.
   - *Prism:* use T3's `RepositoryIdentityResolver` keys (forks distinct via
     `origin.canonicalKey`), leader-assigned default-branch freshness scans +
     `AGENTS.md` `description:` override, 20-candidate / 24 KB local pre-filter,
     4.0 s total auto-route deadline, `project_pick_required` on unsure/timeout,
     and mapping expiry / 30-day archive.
   - *T3 fork:* default project selector to `"auto"`, show the existing "error
     while starting the thread" picker on `project_pick_required`, support
     clone-on-demand when the chosen host lacks the project, and report every
     manual pick and override back to Prism.
   - *Verification:* monorepo sub-projects, forks, and remote-less projects
     keep distinct identities; unsure/timed-out auto project shows the start
     error picker and learns from the manual pick; `AGENTS.md` `description:`
     updates on hash change without unrelated-commit churn; deleted project
     mappings expire after two scans.
7. **Automatic rebalancing.**
   - *Prism:* leader loop evaluates active threads between turns using
     3-sample sustained load/owner-activity/battery signals, confidence-aware
     bounds net of transfer + learned cold-rebuild cost (no Thompson
     exploration), persisted Rocky 1-hour cooldown, atomic `move_if_idle`, and
     ClickHouse `decision_id` logging.
   - *T3 fork:* none beyond Slice 3 (`move_if_idle`).
   - *Verification:* sustained load or active owner input on `demo-mb` moves a
     heavy thread between turns (net of cold-rebuild cost), leaves light
     threads put, backs off cleanly when `move_if_idle` races with a new turn,
     and preserves the 1-hour cooldown across a leader failover.

## Decided (2026-12-04)

- **Git transport:** move-scoped bounded `git-upload-pack` over T3's
  authenticated `PeerLinks` environment link, not SSH.
- **Sessions:** native moves for Claude Code, Codex and Antigravity 1.5+;
  others resume from T3's transcript-handoff summary.
- **Missing checkout:** clone on demand (credential-free remote locator first,
  bounded peer clone for remote-less repos) and create the T3 project.
- **Drain:** only a toggle in the Prism apps (with generation-specific "Safe to
  downgrade" acknowledgment); `prism host drain` is removed once rolled out;
  the drain lasts until turned off.
- **Auto project unsure or timed out:** T3 shows the existing "error while
  starting the thread" UI and asks the owner to pick the project there; every
  manual pick is recorded as a routing example so the router learns from it.
- **Prompt data and proxy logging:** opening prompts, past prompts, routing
  examples and corrections may all be sent to `decide.example.org`, and the
  NetBird-only proxy may keep logging full request bodies.
- **Overriding an OS pin:** "Unpin and move anyway" clears the thread's OS pin
  permanently (heuristic detection does not re-pin it), until the owner
  switches the thread's machine back to `"auto"`.

## Open questions

1. **Confidence threshold calibration for `decide.example.org` auto project.**
   Slice 6 starts with a 20-candidate / 24 KB payload budget and a 2.0 s call
   timeout; the exact low-confidence cutoff that triggers `project_pick_required`
   will be tuned against live Slice 6 telemetry and replay logs.
