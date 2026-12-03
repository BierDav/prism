# Proposal: one entry, the dev hosts as one computer

Owner decisions of 2026-12-03. This extends user stories 6-8 and 14 and
decision 1 (lobby and claiming) and decision 3 (Spaces) of
[agent-platform.md](agent-platform.md).

The goal: the owner sends a prompt and doesn't choose a project or a host.
The same entry answers "weather tomorrow" and runs a multi-repository
orchestration. Prism decides where the work runs, and keeps learning which
machine is right for which work.

## Owner decisions

1. **No project and no host selection.** Every prompt from any Prism UI
   (phone overlay, the Assistant page, the Mac app, the watch) starts a
   **lobby thread**. The lobby thread answers small tasks itself. For project
   work it finds the project, asks Prism for the Spaces it needs and delegates
   into them, becoming an orchestrator when the task needs several.
2. **The Assistant page lists every running top-level T3 thread** on every
   host: the threads the owner or an agent started as threads of their own,
   never subagents or delegated tasks (`ListedThread::top_level`,
   `worker/src/threads.rs`). It also has the prompt box that starts a lobby
   thread.
3. **A smart scheduler that learns.** Prism places lobby threads and Spaces on
   the dev hosts and moves Spaces between them. It learns from measurements
   which host is fast for which work. The Macs are the strongest machines
   today, and the scheduler has to work that out from the measurements: no
   host names, OS rules or fixed weights in its code. Only hard constraints
   are rules: the host is online, has the disk, and offers what the work
   needs (for example Xcode only on macOS).
4. **Spaces move by Git bundle plus a patch.** The source pushes the Space's
   commits as a `git bundle`, its uncommitted changes as a binary patch and
   its untracked files (not the ignored ones) as an archive to the target. The
   target recreates `/work/<space>` and applies them, and the Space's
   micro-app route follows the Space's host. Moving to another OS works the
   same way; the devshell is rebuilt on the target.

## The lobby

- A prompt writes an `agent_requests` row with target `auto`. The scheduler
  picks the host. The thread runs under the Assistant placement profile in a
  lobby workspace without a repository.
- Its instructions (the Prism skill) tell it to answer directly when no
  project is involved, and otherwise to:
  1. find the project: the owner's repositories (T3 projects on every host),
     the Spaces in Rocky and the recent threads;
  2. claim a Space for it (`prism space claim <repo> [--branch B]`): an
     existing running Space of that repository and branch, otherwise a new
     one on the host the scheduler picks;
  3. delegate into the Space with T3's `delegate_task` on that host's
     environment and project (no new T3 fork feature, P3), and attach the
     child thread to the Space (`POST /v1/spaces/{id}/threads`, or
     `PrismClient::attach_thread_to_space` on the host; docs/spaces.md,
     "Threads") so Garden lists it under that Space;
  4. stay the conversation the owner sees, and report the result.
- The voice quick-question path (slice 3, 2.5 s target) stays separate. When
  it decides a task is bigger than a quick answer, it hands the prompt to a
  lobby thread.

## The scheduler

It decides three things: the host of a new lobby thread, the host of a new
Space, and when a Space moves.

**What it measures.** Every build, test and agent turn in a Space writes a
run record (ClickHouse, the run records of the platform primitives): host,
repository, a workload key (the command with its arguments normalized, for
example `cargo test -p prism-worker`), wall seconds, CPU seconds and the
host's load while it ran. Each `prism host` also reports its live load:
CPU, memory, running threads and running Spaces.

Built in slice 3 (docs/worker.md, "Workload records and host load"): each
host reads the commands and turns from its own T3's thread activity, so no
command is wrapped. That source has no command start times (the start is
the end of the item before it) and no CPU seconds (left NULL; the host's
CPU load over the run is recorded instead). The live load is in each
host's `/health` answer, and once a minute in ClickHouse.

**What it learns.** For each host a speed factor per workload key: how much
faster or slower the same workload ran there than across the fleet, fit
from repeated runs and decayed over time (an exponential moving average, so
an upgraded or degraded machine is picked up within days), with its
uncertainty. A workload key seen on only one host borrows that host's
average factor over all keys. A repository's cost is the time its usual
workloads take.

**How it decides.** For each candidate host it predicts the time to finish:
the repository's cost times the host's factor times a penalty for the host's
current load, learned the same way from the load in the run records.
It picks the shortest predicted time. To keep learning, it samples the
factors from their uncertainty (Thompson sampling) instead of always taking
the mean, so hosts with few measurements still get some work. Lobby threads
without a project cost almost nothing and go to the least loaded host.

**Where it runs.** On the mesh leader. It logs every decision with its
ranking and reason to ClickHouse, as the model placement does with
`placement_decisions`, and the Garden shows each Space's host and why it is
there.

**Cold start.** Every host starts with the fleet average and a wide
uncertainty. No benchmark is needed; the first days of ordinary work teach
it.

## Moving a Space

`prism space move <id> [--to <host>|auto]`, between turns only: no thread
attached to the Space may be running.

1. The row goes to `moving`. The source writes the bundle (the Space's
   branch relative to the remote's default branch), `git diff --binary HEAD`,
   the untracked files and the native harness sessions of the attached
   threads.
2. The target's `prism host` receives them over NetBird, recreates
   `/work/<space>` at the same path, applies them and warms the devshell.
3. The row's `host` becomes the target and the status `running`. The
   micro-app route follows the row. The attached threads resume on the target
   from their copied sessions.
4. The source removes its worktree only after the target confirmed.

If any step fails, the row goes back to the source host and `running`, and
the target's partial copy is removed.

The scheduler moves a Space by itself (rebalancing) only between turns, only
when the predicted gain is large (at least a third of the Space's predicted
time over the next day, so it doesn't flap), and at most once an hour per
Space.

## Slices

Each slice ships and is verified on its own.

1. **Assistant page.** Every running top-level thread on every host, live,
   on Android and macOS, with its host, project and status; tapping opens
   it; the prompt box starts a lobby thread. Verified: threads started on
   david-mb and david-tp both appear, delegates don't.
   *Built:* the scans replicate `running_threads` and the projects'
   favicons (`project_icons`), the replica answers `GET /v1/threads`
   (docs/prism-api.md, "Threads"), and the apps have an Assistant tab whose
   threads show their project's icon in T3. Until the lobby (slice 5) the
   prompt box starts a thread as the phone's assistant does (`target` and
   `projectId` `auto`).
2. **Moving Spaces.** `prism space move` with an explicit target. Verified:
   a Space with a commit, an uncommitted change and an untracked file moves
   from david-mb to david-tp and back, its micro-app URL keeps working, and
   an interrupted move leaves the Space on the source.
3. **Measuring.** Run records for builds, tests and turns in Spaces, and the
   hosts' live load. Verified: the same workload run on two hosts shows up
   with both hosts' times.
4. **Placement.** The learned factors and `auto` placement of new Spaces and
   lobby threads, with logged decisions. Verified: in a replay of the
   recorded runs the scheduler prefers the faster host for heavy workloads
   without any host rule in the code.
5. **The lobby.** The lobby thread, `prism space claim` and the
   instructions. Verified: "weather tomorrow" is answered without a Space;
   "fix the failing test in prism" claims a Space, delegates into it and
   reports a PR.
6. **Rebalancing.** Automatic moves. Verified: with one host loaded, a
   heavy Space moves between turns and no Space moves twice within an hour.
