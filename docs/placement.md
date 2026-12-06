# Placement: owned by T3, not Prism

Placement profiles (an ordered list of models a T3 thread runs on and
moves between), delegate auto-restart, thread moves and cross-host
cooldowns live in the T3 fork (BierDav/t3code, PR #38, "run placement
profiles natively, without Prism"), as the 2026-12-05 lean v1 scope cut
decided (`docs/proposals/lobby-and-scheduler.md`):

- Each T3 server keeps its profiles and its placement policy in its own
  settings (Settings › Threads › Placement profiles; the **All
  environments** scope writes them to every connected machine) and ranks
  them locally.
- It restarts stalled delegates itself (`delegateRestart.ts`, the port of
  Prism's former `restart.rs`) and shares out-of-usage accounts with linked
  machines over `POST /api/peer-link/placement-cooldowns`.
- T3 no longer syncs with Prism: `POST /v1/placement/sync` and
  `GET /v1/placement/stream` are gone from the workers and `prism host`.

## What Prism still does with profiles

Prism only passes a profile through to T3. A launch whose model is
`{"instanceId": "placement", "model": "<profile>"}` (the apps' agent screen,
the Android assistant's `start_t3_agent` with a `profile`) reaches T3's
`t3_thread_launch` as `placementProfile: "<profile>"`; T3 takes a profile's
id or its label and refuses an unknown one with the profiles it has. A
launch without a model or profile, and every alert fix, gets T3's own
default for the work.

Prism has no profile list, model catalog or usage readings any more:
`GET /v1/agent-options` answers `models: []` and `profiles: []`, and
`GET /v1/settings/model` answers `models: []` with no reasoning level.

## Removed

- rocky-prism: the ranking (`rank.rs`), delegate restarts (`restart.rs`),
  weekly window activation (`weekly.rs`), the sync, view and edit calls,
  the usage snapshot and the `DelegateRestartGaveUp` alert.
- worker: `POST /v1/placement/sync`, `GET /v1/placement/stream`, the
  account-limit admin route and `prism account-limit`, the ClickHouse
  usage reader (`usage_url`), the decision log
  (`observability.placement_decisions`), the weekly-window prompts and the
  leader's profile-padding trim.
- The phone API (`/v1/placement`, `/v1/placement/*`) and its push
  `placement.changed`; the Android Placement screens and the Mac's Profiles
  tab.

## Tables left for the schema 15 cleanup

The schema (version 14) still declares these tables so that live pods and
replicas keep opening; nothing reads or writes them any more:

| Table | What it held |
| --- | --- |
| `profiles` | the profiles (`slug`, `label`, `position`) |
| `profile_entries` | their entries |
| `actions` | the alert-fix, text-generation and role profiles |
| `policy` | the placement policy, `account_limit:*` and `weekly_activation:*` rows |
| `hosts` | each T3 host's last placement report (`models_json`, `environment_id`) |
| `threads` | the hosts' reported profile threads |
| `instructions` | the moves and restarts Prism asked for |
| `move_acks` | T3's acknowledgements of them |
| `samples` | burn-rate samples |

The `settings` table stays; its `placement_usage` row (the apps' usage
snapshot) is no longer written or read and can be deleted with the rest.
