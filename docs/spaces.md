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

## HTTP API (`worker/src/http.rs`)

All endpoints require a valid machine bearer token checked by `authorize()`:

- `GET /v1/spaces` — list non-deleted Spaces
- `POST /v1/spaces` — create a Space (`creating` status)
- `GET /v1/spaces/{id}` — get a Space by ID
- `DELETE /v1/spaces/{id}` — delete a Space (`deleted` tombstone)
- `POST /v1/spaces/{id}/suspend` — transition a Space to `suspended`
- `POST /v1/spaces/{id}/wake` — transition a Space to `running`
