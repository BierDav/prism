# Rollout: Rocky beta.43 (replica format v78), a fresh database

Rocky beta.43 fixes what stopped the v74 mesh on 24 December 2026:

- Devices disagreed about rows and seals when two admins sealed at the same
  time, so seals no longer became final (Rocky #187, #189, #206, #208).
- A long history kept a core busy all the time (Rocky #221, #225).

It can't open a v74 replica file, and its peer handshake (41 to 46), row (21
to 23) and checkpoint (23 to 24) formats differ, so a beta.43 device syncs
with no beta.42 device. As with [v74](rocky-v74-migration.md), Prism starts a
**new database** on david-server and every device joins it with a new
invitation.

## State before the rollout (27 December 2026)

| Device | Label | State on beta.42 |
| --- | --- | --- |
| david-server, host | none (owner) | Runs a trial build through a systemd drop-in |
| david-mm-linz, host | `prism-host-david-mm-linz` | Leads; no new final seals |
| david-tp, host | `prism-host-david-tp` | Stopped and masked since 24 December |
| david-mb, host | `prism-host-david-mb` | Stopped; off in Fleet and with `launchctl disable` |
| david-mm-linz, david-mb, app | the host name | Joined |
| Phone | `david-pixel` | Joined |

The TV and the e-reader hold no replica. The Kubernetes workers are at zero
replicas and stay there.

## What is carried over

| Data | How |
| --- | --- |
| Memories (3) | `GET /v1/memories` before, `PUT /v1/memories/{key}` after |
| The phone's conversations (44) | `scripts/export-conversations.py`, then `prism-worker host import-conversations` |
| The phone's and the TV's settings | Fleet publishes them again |
| T3 sessions, host registrations | The hosts write them again |
| Spaces, subscriptions, automations, saved tools | There are none |

Alerts, requests, questions and thread history stay only in the old replicas.
Count again right before step 3. A conversation that only the phone has is not
in the export: check that the phone has synced, or ask the owner.

## Order at a glance

| Step | What | Mesh |
| --- | --- | --- |
| Before | Hold `fleet-prism` and Android publishing; record the Fleet pin | v74 |
| 1 | Merge the bump; wait for CI's host programs | v74 |
| 2 | Export the data; stop and back up every replica | down |
| 3 | david-server: `prism host create`, import the conversations | down |
| 4 | Fleet PR A: pin, settings, phrases; deploy david-server | v78, david-server only |
| 5 | Fleet PR B: invitations and seed contact; deploy and promote the hosts | v78 |
| 6 | Phone: publish the APK, then its settings | v78 |
| 7 | Resume `fleet-prism`; verify | v78 |

## Before

As in [v74, "Before"](rocky-v74-migration.md#before): suspend `fleet-prism`,
save `pin_before`, and set `ANDROID_PUBLISH_PAUSED`.

## 2. Export and back up

Export while the hosts still run (the script only reads), from every replica
that is up:

```sh
umask 077
python3 -I scripts/export-conversations.py <rocky.sqlite>... > conversations.json
```

Then stop the host and the app on every device, and copy each data directory
as in [v74, step 2](rocky-v74-migration.md#2-backups-then-the-bump), to
`replica-v74` and `rocky-v74`. **Never start a copy with a network**: it has
the original's device identity.

david-mm-linz's `at.quickme.prism-leader-backup` keeps eight files. Copy the
newest one out of `~/prism-backup-6h` first, or the new database's backups
replace all of the old one's within two days.

## 3. Create the database on david-server

```sh
new=$(nix build --no-link --print-out-paths "github:BierDav/prism/$merged#prism-worker")
mv /var/lib/prism-host/replica /var/lib/prism-host/replica-v74-live
export PRISM_HOST_DATA=/var/lib/prism-host/replica
"$new/bin/prism-worker" host create
"$new/bin/prism-worker" host import-conversations conversations.json
```

Move the phrases as in
[v74, step 3](rocky-v74-migration.md#3-create-the-database-on-david-server),
to `prism-root-v78.key`. Keep the v74 phrases beside the old ones.

**Rollback** until step 4 deploys: move the new `replica` aside, move
`replica-v74-live` back, start `prism-host`.

## 4. Fleet PR A: david-server

Besides the pin and both phrases, this PR has:

- `prismHostRoutineSeals = false` in `hosts/david-server/env.nix`
  (`PRISM_HOST_ROUTINE_SEALS=off`): david-server leaves routine seals to the
  other hosts. Its `prismHostHistoryBytes` (1 GiB) stays.
- `ExitTimeOut` for the Macs' `prism-host` agent, which needs up to 60 s to
  close its database.
- No `hosts/david-mb/services/prism-host.nix`, which kept that host off.

On david-server, move the drop-in `50-routine-seals.conf` out of
`/etc/systemd/system.control/prism-host.service.d` and
`/run/systemd/system/prism-host.service.d` and run `systemctl daemon-reload`
before the deploy. Otherwise the old build starts on the new replica.

Verify as in v74, and that the log says
`leaves routine seals to the other admins` and `Rocky keeps up to 1073741824`.

## 5. Fleet PR B: everyone else

Invitations and seed contact as in
[v74, step 5](rocky-v74-migration.md#5-fleet-pr-b-everyone-else-joins),
without the e-reader. Turn the stopped hosts on before their deploy:

- david-tp: remove the link `/etc/systemd/system.control/prism-host.service`
  (to `/dev/null`), then `systemctl daemon-reload`.
- david-mb: `launchctl enable gui/501/org.nix-community.home.prism-host`.

Promote the hosts. Then write the memories back, without the two about the
beta.42 trial.

## 6 and 7. Phone, resume, verify

As in v74. The rollout is done when, on every device:

- a write from another device arrives, in both directions;
- `prism host check` is green, and no device names a blocker after a routine
  seal;
- the host and the app no longer use a whole core.

A device that reports `lost compaction` or `seal rebootstrap` hits a known
limit of beta.43, which a later beta fixes without a new format. Save its logs
and report it to Rocky; don't reset the device.

**Rollback** after step 4 and before step 6: as in v74, with the
`replica-v74` copies and Fleet's `$pin_before`.

## After a few weeks

Once the v78 database has run cleanly, ask the owner before deleting the
`replica-v74*` and `rocky-v74` directories and the v74 phrases. Then
`import-conversations` and its export script can go too.
