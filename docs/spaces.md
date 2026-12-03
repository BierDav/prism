# Spaces

Spaces are isolated agent and build workspaces in Prism (Slice 4, P8; see
[docs/proposals/agent-platform.md](proposals/agent-platform.md), Decision 3).

A Space is a replicated Rocky row (`spaces` table, introduced in schema version 10) paired with
a worktree at `/work/<space>` on its host and an optional pinned Nix devshell
(`nix develop <flake_ref>`).

## Schema (`rocky-prism/src/spaces.rs`)

| Column | Type | Notes |
| --- | --- | --- |
| `id` | `TEXT` | Unique Space identifier (`[A-Za-z0-9_-]`, max 128 bytes) |
| `name` | `TEXT` | Lowercase Space name (`[a-z0-9_-]`, max 64 bytes) |
| `repo_url` | `TEXT` | Git repository URL or local path |
| `branch` | `TEXT` | Checked-out branch |
| `host` | `TEXT` | Dev host owning the Space |
| `work_path` | `TEXT` | Canonical worktree path (`/work/<space>`) |
| `status` | `TEXT` | `creating \| running \| suspended \| moving \| deleted` |
| `flake_ref` | `TEXT` | Optional pinned Nix flake reference |
| `created_at` | `INTEGER` | Unix timestamp (seconds) |
| `updated_at` | `INTEGER` | Unix timestamp (seconds) |

Concurrent updates across replicas merge deterministically: `deleted` always
wins (so a racing update cannot resurrect a deleted Space); otherwise the newer
`updated_at` wins.

## P8 Isolation: Strict Credential & Filesystem Denylist (`worker/src/spaces.rs`)

`SpacePolicy::is_path_denied(path, space_root)` canonicalizes paths via
`realpath` / symlink resolution (resolving the deepest existing ancestor when
the leaf does not yet exist) and unconditionally denies:

- `~/.ssh`, `~/.gnupg`, `~/.aws`, `~/.config/sops` (under `$HOME`, `/root`,
  `/home/<user>`, `/Users/<user>`)
- `prism-root.key` anywhere in the path
- `/etc/prism` (and `/private/etc/prism` on macOS)
- Any sibling Space outside `space_root` (e.g. `/work/<other>` or `/work`)

Symlink escapes and `..` traversals into denied paths are rejected even when
the final leaf file does not exist yet.

## Lifecycle & Pinned Nix Devshell

`SpaceLifecycle` manages `/work/<space>` worktrees:

- **`create`**: validates `work_path` against `SpacePolicy`, creates the
  worktree (via `git worktree add` for local repos or directory creation).
- **`suspend`**: marks the Space suspended (`.prism-space-suspended`).
- **`wake`**: ensures the worktree exists, clears the suspend marker, and
  prepares `nix develop <flake_ref>` when `flake_ref` is configured.
- **`delete`**: removes the worktree directory and marks the Rocky row
  `deleted`.
- **`moving`**: a move is under way ([below](#moving-a-space-workersrcspace_movers));
  wakes, suspends and deletes wait for it.

## HTTP API (`worker/src/http.rs`)

All endpoints require a valid machine bearer token checked by `authorize()`:

- `GET /v1/spaces` — list non-deleted Spaces
- `POST /v1/spaces` — create a Space (`creating` status)
- `GET /v1/spaces/{id}` — get a Space by ID
- `DELETE /v1/spaces/{id}` — delete a Space (`deleted` tombstone); refused
  while it is `moving`
- `POST /v1/spaces/{id}/suspend` — transition a Space to `suspended`;
  refused while it is `moving`
- `POST /v1/spaces/{id}/wake` — transition a Space to `running`

Moves (dev hosts only, the machines in `publish.machines`; only a
`prism host` answers them):

- `POST /v1/spaces/{id}/move` `{"to": "<host>"}` — move the Space. A host
  that doesn't hold the Space passes the request on once to the host that
  does, with the caller's token.
- `POST /v1/spaces/{id}/receive` — the target's side: the source host (the
  caller, which the replica must show holding the Space `moving`) streams
  the package (`application/x-tar`, at most 8 GiB).
- `POST /v1/spaces/{id}/receive/abort` — the source gave the move up; the
  target removes its copy unless the move was committed.

## Moving a Space (`worker/src/space_move.rs`)

`prism space move <id> --to <host>` asks the local `prism host`
(`http://127.0.0.1:7412`), which runs the move on the Space's host (slice 2
of [the scheduler proposal](proposals/lobby-and-scheduler.md); `--to auto`
comes with the scheduler and is refused for now).

1. **Between turns only.** The source asks its T3 for the projects whose
   `workspaceRoot` is in the Space and refuses the move while any thread of
   those projects (subagents and delegated work included) is preparing,
   queued, starting, running or waiting. If T3 doesn't answer, the move is
   refused too.
2. **Package.** The row goes to `moving`
   (`PrismClient::begin_space_move`; only from `running` or `suspended`) and
   the source writes one tar (`worker/src/space_move/package.rs`):
   - `branch.bundle`: `git bundle` of the branch (`refs/heads/<branch>`, or
     `HEAD` when detached) relative to `origin`'s default branch
     (`refs/remotes/origin/HEAD`, else `origin/main` or `origin/master`);
     the whole branch history when there is no `origin` or no default
     branch; no bundle when HEAD has no commit of its own;
   - `changes.patch`: `git diff --binary HEAD` (staged and unstaged changes
     of tracked files);
   - `untracked.tar`: `git ls-files --others --exclude-standard`, so ignored
     files stay; a Space that isn't a Git worktree sends all its files here;
   - `sessions/<n>`: the Claude Code session files of the Space's working
     directory (below).
3. **Target.** The source streams the package to the target's
   `prism host` over NetBird at the address fleet's config names for it
   (`machines.<host>.prism_url`, else `publish.machines.<host>` on port
   7412), never one read from the replica, with its own machine token. The
   target waits up to 30 s for its replica to show the Space `moving` from
   the caller, then recreates the worktree at the row's `work_path` (which
   must not exist there yet): `git clone --no-checkout` of `origin` (or
   `git init` without a base), `git fetch` of the bundle, `git checkout -B
   <branch> <head>` (upstream set when `origin/<branch>` exists),
   `git apply --binary` of the patch, then the untracked archive and the
   sessions. With a `flake_ref` it warms the devshell
   (`nix develop <flake_ref> --command true`); a failure there fails the
   move.
4. **Commit.** Once the target confirmed, one Rocky write
   (`PrismClient::commit_space_move`) sets the row's `host` to the target
   and its status to `running`, and makes the target the registering
   machine of every micro-app the source registered for this Space, so the
   edge route, the suspend state and the wakes follow the row
   ([micro-apps](micro-apps.md)). Only then does the source remove its
   worktree (and prune it from its main repository when it was a
   `git worktree`).

**Failure.** Any failure puts the row back on the source with its old
status (`running`, or `suspended` when it was;
`PrismClient::restore_space_after_move`) and asks the target to remove its
copy. The target also removes a partial copy itself when applying fails,
and keeps a marker per received copy (`<data dir>/space-moves/in-<id>.json`)
until the row settles: a copy whose move didn't land (the row is back on
another host, or gone) is removed by the target's next sweep, so a lost
abort leaves nothing behind. A source that stopped mid-move puts its
`moving` rows back to `running` once it runs again.

**What the target checks.** The request names the host it is meant for
(`x-prism-space-move-to`), and any other host refuses it, so a wrong
address in the config can't commit the Space to a host that lacks it.
Nothing in the package is trusted: member
names are fixed and staged under names the target picks; the HEAD must be a
commit id, the branch a valid branch name, `origin` a network URL or an
absolute path (a local path passes the P8 denylist, so a package can't
clone a sibling Space); every tracked path (before checkout), every path
the patch touches and every untracked entry must be a plain relative path
outside `.git`, pass `SpacePolicy::is_path_denied`, and resolve inside the
Space (no write through a symlink that leads out). Untracked entries must
be regular files, directories or symlinks that stay inside the Space
(absolute targets and `..` past the root are refused); hard links and
devices are refused. Git runs without hooks and without the `ext::`
transport. Any violation fails the move.

**What moves and what doesn't.**

| Carried | Not carried |
| --- | --- |
| Commits of the branch (bundle), staged and unstaged changes (applied unstaged), untracked files that aren't ignored, symlinks that stay in the Space | Ignored files (build output, `node_modules`), nested Git repositories, symlinks out of the Space (e.g. Nix `result` links; the source lists them as left behind), other branches and stashes, the index state |
| Claude Code sessions: `<harness home>/projects/<work_path with every non-alphanumeric character as '-'>/*.jsonl` for each home in `PRISM_HOST_HARNESS_HOMES` (comma-separated, relative to the `prism host`'s `$HOME`; default `.claude,.config/claude-t3`); a session the target already has is kept | Codex sessions (stored by date in `~/.codex/sessions`, not by directory), subagent sidecar directories of Claude Code sessions, and T3's own thread records: the threads stay listed on the source's T3, and resuming one on the target (`claude --resume <id>` in the Space) is by hand until T3 can adopt a session |

The sessions are found and written under the `prism host`'s own `$HOME`,
so they reach the harness only when T3 runs as the same user. The micro-app
processes are not started by the move: the target's project runner starts
them, as after a wake.
