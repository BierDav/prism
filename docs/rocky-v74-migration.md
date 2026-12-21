# Rollout: Rocky beta.42 (replica format v74), a fresh database

Rocky beta.42 fixes two failures of the live mesh:

- Seals fail on every replica with `invalid seal frontier` once a scope has
  more than 256 historical authors (Rocky #185). Prism's database reached 271
  through replica churn.
- A host that lost its replica can rejoin safely (Rocky #184).

Unlike the [v72](rocky-v72-migration.md) and [v73](rocky-v73-migration.md)
rollouts, **no device can rejoin one at a time**. beta.42 can't open a v73
replica file (`rocky.encrypted-replica.v74`). Its peer handshake (41), peer
RPC (15), seal (6) and checkpoint (23) formats also differ, so a beta.42 peer
syncs with no beta.41 peer. Nothing can pull the old history into a beta.42
replica.

So this rollout **starts a new Prism database** on david-server's
`prism host`, which owns it, and every other device joins it with a new
invitation. Owner decision of 2026-12-21: the v73 history (alerts, machines,
requests, approvals, conversations, host registrations) stays only in the
backups. On 2026-12-21 the owner's replica held no memories, Spaces or
subscriptions, so no owner-authored data needs carrying over. Check again
before step 3 (`GET /v1/memories`, `GET /v1/spaces` with a machine token;
`subscriptions_list` over Prism MCP) and re-create what you find after step 5.

The Kubernetes workers don't move to the new database. They go to zero replicas
first ([Prism #236](https://github.com/BierDav/prism/pull/236)), as slice 2b
step 12 of [the platform proposal](proposals/agent-platform.md) plans anyway.

## Order at a glance

| Step | What | Mesh |
| --- | --- | --- |
| Before | Hold `fleet-prism` and Android publishing; record the Fleet pin | v73 |
| 1 | Workers to zero (Prism #236) | v73, hosts only |
| 2 | Back up every replica; merge the beta.42 bump | v73, hosts only |
| 3 | david-server: `prism host create` | down |
| 4 | Fleet PR A: pin, root and owner phrases; deploy david-server | v74, david-server only |
| 5 | Fleet PR B: invitations and seed contacts; deploy the hosts and Macs; promote the hosts | v74 |
| 6 | Phone: publish the APK, then its settings | v74 |
| 7 | Resume `fleet-prism`; verify | v74 |

From step 3 until step 5 Prism is down for every device but david-server.
Prepare Fleet PR B's branch during step 4.

## Before

```sh
PRISM=/path/to/prism            # this checkout
FLEET=~/AgentWorkspaces/fleet   # with your sops key
kubectl --context fleet -n bots patch cronjob fleet-prism --type merge -p '{"spec":{"suspend":true}}'
# Wait until no Job owned by fleet-prism lacks a Complete or Failed condition
# (the snippet in rocky-v73-migration.md, "Hold fleet's prism bot").
fleet_pin() { git -C "$FLEET" fetch -q origin && git -C "$FLEET" show origin/main:flake.nix \
  | sed -n 's|.*github\.com/BierDav/prism/archive/\([0-9a-f]\{40\}\)\.tar\.gz.*|\1|p' | head -1; }
pin_before=$(fleet_pin)
gh variable set ANDROID_PUBLISH_PAUSED --repo BierDav/prism --body true
```

The Fleet bot would otherwise pin the bump onto every host, and the beta.42
APK would reach the phone before its invitation exists.

## 1. Workers to zero

Merge Prism #236 (`replicas: 0`). Wait until Argo CD has synced `prism` and
`kubectl -n monitoring get pods -l app=prism-worker` lists nothing. The
StatefulSet keeps the volumes (`persistentVolumeClaimRetentionPolicy: Retain`).
Public routes, Alertmanager and the phone already reach the hosts.

## 2. Backups, then the bump

Each host stops for its copy, because a copy of a live SQLite file and WAL
isn't consistent:

- Linux (`david-server`, `david-tp`):
  `sudo systemctl stop prism-host && sudo cp -a /var/lib/prism-host/replica /var/lib/prism-host/replica-v73 && sudo systemctl start prism-host`
- Mac (`david-mb`, `david-mm-linz`), the host and the app:
  `launchctl bootout gui/$(id -u)/org.nix-community.home.prism-host && cp -a ~/Library/Application\ Support/prism-host/replica ~/Library/Application\ Support/prism-host/replica-v73`
  and
  `launchctl bootout gui/$(id -u)/org.nix-community.home.prism && cp -a ~/Library/Application\ Support/Prism/rocky ~/Library/Application\ Support/Prism/rocky-v73`,
  then `launchctl kickstart` both again.
- The worker volumes stay as they are until `retire.sh`; copy
  `data-prism-worker-2` to `/var/lib/prism-backup/` first. It alone holds some
  of `prism-worker-2`'s frames.

Merge the bump PR and save `merged` (its merge commit). The worker image it
pins never runs at zero replicas.

## 3. Create the database on david-server

```sh
ssh david-server
new=$(nix build --no-link --print-out-paths "github:BierDav/prism/$merged#prism-worker")
sudo systemctl stop prism-host
sudo mv /var/lib/prism-host/replica /var/lib/prism-host/replica-v73-live
sudo -u david-bieregger env PRISM_HOST_DATA=/var/lib/prism-host/replica "$new/bin/prism-worker" host create
```

The host's service still runs the old binary, which can't open a v74 replica,
so it stays stopped until step 4 deploys the new one. `prism host create`
refuses a directory that holds anything.

Take both phrases out of the new replica:

- `prism-root.key` (the root phrase) goes to Fleet's `sops/prism-rocky.yaml`
  as `root-phrase`, and root-only to `/var/lib/prism-backup/prism-root-v74.key`.
  Then delete it from the replica directory. The root key stays out of
  replicas (proposal, duty 17).
- `prism-identity.key` (the owner's person phrase) goes to
  `sops/prism/owner.yaml` as `person-phrase`. The replica keeps its copy,
  which it opens with.

Keep the v73 `root-phrase` and `person-phrase` in the backup directory
beside the old replicas.

**Rollback** until step 4 deploys: `sudo rm -r /var/lib/prism-host/replica`
(only the new, empty database), move `replica-v73-live` back, start
`prism-host`.

## 4. Fleet PR A: david-server on beta.42

On a fresh branch from Fleet's `origin/main` (Fleet's `AGENTS.md` PR
workflow): pin `$merged` in `flake.nix` (`nix flake update prism`, and check
that `flake.lock` resolves to `$merged`), and write both phrases from step 3.
Run `fleet-check` on a Mac and a Linux host, squash-merge, and
`fleet-deploy` david-server.

The host opens the created replica in place, even though its v73
invitation is still configured (it records no invitation digest). Verify on
david-server:

- `journalctl -u prism-host` shows `david-server leads the mesh`, and
  `GET http://127.0.0.1:7412/v1/rocky/admins` (admin token) answers
  `self.owner: true`.
- Both public `/health` routes answer 200.
- Save `contact=$(GET /v1/rocky/contact)`.

Another host whose timer deploys this pin stops with
`unsupported encrypted replica format` and leaves its v73 replica alone
until step 5.

## 5. Fleet PR B: everyone else joins

All invitations come from david-server, which issues them over SSH. Each
lasts 30 days, and david-server must be online when a device redeems one.

- Hosts:
  `python3 -I traits/prism-host/invite.py --force david-tp david-mb david-mm-linz`.
  Keep david-server's invitation file. It no longer matters, and a new one
  would make it join the database it owns.
- E-reader: `python3 -I traits/prism-host/invite.py --force --device david-eb`.
- Mac apps and phone: `POST /v1/rocky/invite {"name": "<label>", "validForSeconds": 2592000}`
  on david-server's loopback, labels `david-mb`, `david-mm-linz` and
  `david-pixel`. Write them to `rocky-provisioning` in
  `sops/prism/<host>.yaml` and to `david-pixel` in `sops/prism-rocky.yaml`.
- `traits/prism/rocky-peers.nix`: only david-server's `$contact`. The apps
  and hosts learn the other hosts from the replica (`HostPeerSync`).

Merge, then deploy: `fleet-deploy` on the Macs (then
`launchctl kickstart -k` both Prism agents) and on david-tp. A host with a
new invitation joins in a staged directory and moves its v73 replica to
`replica-invite-backup`.

Promote the hosts on david-server:
`PRISM_ROOT_FILE=<root phrase file> PRISM_EVENT_KEY_FILE=/run/secrets/prism-mesh-event-key prism-worker make-admins http://127.0.0.1:7412`,
and check that every `prism-host-*` person is `promoted`.

## 6. Phone

`gh variable delete ANDROID_PUBLISH_PAUSED --repo BierDav/prism` and run
the Android workflow on `main` if no run is pending. Once the phone has the
beta.42 APK and Fleet's `android-settings` has published, run
`prism-phone-enroll --settings-only` on david-mb. **This ends the rollback
window**: the phone can't go back to the beta.41 APK without reinstalling it.

## 7. Resume and verify

`kubectl --context fleet -n bots patch cronjob fleet-prism --type merge -p '{"spec":{"suspend":false}}'`.
Then verify:

- Every `prism-host-replica` check is green. `rocky status` lists no
  `SealSkipped` and no `FinalizationWaiting` once a routine seal has run.
- The leader holds steady: count `stopped leading` in david-server's
  `journalctl -u prism-host` over an hour.
- A test alert in Alertmanager is pushed firing and resolved.
- The phone sends a request and approves an approval through the hosts.
- `GET /v1/rocky/members` on david-server lists every device above.

**Rollback** after step 4 and before step 6: revert Fleet's pin to
`$pin_before` and the phrases, then on each host move the v73 replica
(`replica-v73-live` on david-server, `replica-invite-backup` elsewhere) back
to `replica`. Restore the old `rocky-peers.nix` and invitations from Fleet's
history, deploy, and scale the workers back up if needed.

## After a few weeks

Once the v74 database has run cleanly: `retire.sh` for the workers (slice 2b
step 12), then delete the `replica-v73*` and `*-invite-backup` directories,
the Macs' `rocky-v73`, and the v73 phrases. Keep
`/var/lib/prism-backup/prism-root-v74.key`.
