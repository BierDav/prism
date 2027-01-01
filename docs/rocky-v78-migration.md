# Rollout: Rocky beta.43 (replica format v78), a fresh database

Rocky beta.43 fixes what stopped the v74 mesh on 24 December 2026:

- Devices disagreed about rows and seals when two admins sealed at the same
  time, so seals no longer became final (Rocky #187, #189, #206, #208).
- A long history kept a core busy all the time (Rocky #221, #225).

It can't open a v74 replica file, and its peer handshake (41 to 46), row (21
to 23) and checkpoint (23 to 24) formats differ, so a beta.43 device syncs
with no beta.42 device. As with [v74](rocky-v74-migration.md), Prism starts a
**new database** on demo-server and every device joins it with a new
invitation.

## State before the rollout (27 December 2026)

| Device | Label | State on beta.42 |
| --- | --- | --- |
| demo-server, host | none (owner) | Runs a trial build through a systemd drop-in |
| demo-mm-east, host | `prism-host-demo-mm-east` | Leads; no new final seals |
| demo-tp, host | `prism-host-demo-tp` | Stopped and masked since 24 December |
| demo-mb, host | `prism-host-demo-mb` | Stopped; off in Fleet and with `launchctl disable` |
| demo-mm-east, demo-mb, app | the host name | Joined |
| Phone | `demo-pixel` | Joined |

The TV and the e-reader hold no replica. The Kubernetes workers are at zero
replicas and stay there.

## What is carried over

Fleet publishes the phone's and the TV's settings again, and the hosts write
their registrations and T3 sessions again. The shared memories that still
apply are written back by hand (`GET /v1/memories` before,
`PUT /v1/memories/{key}` after). There are no Spaces, subscriptions,
automations or saved tools.

Everything else, the phone's conversations included, stays only in the old
replicas (owner decision of 2026-12-27).

## Order at a glance

| Step | What | Mesh |
| --- | --- | --- |
| Before | Hold `fleet-prism` and Android publishing; record the Fleet pin | v74 |
| 1 | Merge the bump; wait for CI's host programs | v74 |
| 2 | Save the memories; stop and back up every replica | down |
| 3 | demo-server: `prism host create` | down |
| 4 | Fleet PR A: pin, settings, phrases; deploy demo-server | v78, demo-server only |
| 5 | Fleet PR B: invitations and seed contact; deploy and promote the hosts | v78 |
| 6 | Phone: publish the APK, then its settings | v78 |
| 7 | Resume `fleet-prism`; verify | v78 |

## Before

As in [v74, "Before"](rocky-v74-migration.md#before): suspend `fleet-prism`,
save `pin_before`, and set `ANDROID_PUBLISH_PAUSED`.

## 1. Merge

After the merge, `worker.yaml` and `mac-programs.yaml` each push a commit
"Pin host programs" to `main`. Save the commit that has both as `pin`: with an
older one, every host compiles Prism itself.

## 2. Back up

Save the memories. Then, on every device:

1. Stop the host (`systemctl stop prism-host`; on a Mac `launchctl bootout`
   for `prism-host` and for the app, `prism`). Some are stopped already.
2. Check that no `prism-worker host` and no Prism app runs any more.
3. Copy the host's `replica` to `replica-v74`, and on a Mac the app's `rocky`
   to `rocky-v74`.
4. Leave it stopped until its deploy in step 4 or 5.

**Never start a copy with a network**: it has the original's device identity.

demo-mm-east's `at.quickme.prism-leader-backup` keeps eight files. Copy the
newest one out of `~/prism-backup-6h` first, or the new database's backups
replace all of the old one's within two days.

## 3. Create the database on demo-server

```sh
new=$(nix build --no-link --print-out-paths "github:BierDav/prism/$pin#prism-worker")
mv /var/lib/prism-host/replica /var/lib/prism-host/replica-v74-live
export PRISM_HOST_DATA=/var/lib/prism-host/replica
"$new/bin/prism-worker" host create
```

Move the phrases as in
[v74, step 3](rocky-v74-migration.md#3-create-the-database-on-demo-server),
to `prism-root-v78.key`. Keep the v74 phrases beside the old ones.

**Rollback** until step 4 deploys: move the new `replica` aside, move
`replica-v74-live` back, and start `prism-host`. Start the hosts and Mac apps
that ran before step 2 too, and check that demo-mm-east leads again: the v74
database names it as the leader.

## 4. Fleet PR A: demo-server

Besides the pin and both phrases, this PR has:

- `prismHostRoutineSeals = false` in `hosts/demo-server/env.nix`
  (`PRISM_HOST_ROUTINE_SEALS=off`): demo-server leaves routine seals to the
  other hosts. Its `prismHostHistoryBytes` (1 GiB) stays.
- `ExitTimeOut` for the Macs' `prism-host` agent, which needs up to 60 s to
  close its database.
- No `hosts/demo-mb/services/prism-host.nix`, which kept that host off.
- An empty list in `traits/prism/rocky-peers.nix`. A contact of the v74
  database is refused as another database's, and the host doesn't start.

On demo-server, move the drop-in `50-routine-seals.conf` out of
`/etc/systemd/system.control/prism-host.service.d` and
`/run/systemd/system/prism-host.service.d` and run `systemctl daemon-reload`
before the deploy. Otherwise the old build starts on the new replica.

A new database waits for the Kubernetes Lease to name its leader, and there
are no workers to take it. Name demo-server, with the admin token on its
loopback:

```text
PUT http://127.0.0.1:7412/v1/rocky/mesh-leader {"leader": "demo-server", "force": true}
```

Verify as in v74, and that the log says
`leaves routine seals to the other admins` and `Rocky keeps up to 1073741824`.

## 5. Fleet PR B: everyone else

Invitations and seed contact as in
[v74, step 5](rocky-v74-migration.md#5-fleet-pr-b-everyone-else-joins),
without the e-reader. Turn the stopped hosts on before their deploy:

- demo-tp: remove the link `/etc/systemd/system.control/prism-host.service`
  (to `/dev/null`), then `systemctl daemon-reload`.
- demo-mb: `launchctl enable gui/501/org.nix-community.home.prism-host`.

Promote the hosts. demo-mm-east led before, so hand the lead to it (the same
route, without `force`) once it is an admin and has synced. Then write the
memories back, without the two about the beta.42 trial.

## 6 and 7. Phone, resume, verify

As in v74. The rollout is done when, on every device:

- a write from another device arrives, in both directions;
- `prism host check` is green, and no device names a blocker after a routine
  seal;
- the host and the app no longer use a whole core.

A device that reports `lost compaction` or `seal rebootstrap` hits a known
limit of beta.43. Upgrade both the device and its peers to beta.44, which
repairs missing bases without changing the database or peer protocol. Let
the device sync and verify a write in each direction. If it stays blocked,
save the logs for Rocky and preserve the replica.

**Rollback** after step 4 and before step 6: stop the host and the app on every
device, and move their v78 directories aside. Copy `replica-v74` back to
`replica` everywhere, and `rocky-v74` to `rocky` on the Macs (the old
invitations are spent, so an app can't join again). Then restore Fleet's
`$pin_before`, phrases, invitations and `rocky-peers.nix`, and deploy.

## After a few weeks

Once the v78 database has run cleanly, ask the owner before deleting the
`replica-v74*` and `rocky-v74` directories and the v74 phrases.
