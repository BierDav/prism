# Rollout: Rocky beta.14 (replica format v72)

Rocky beta.14 writes replica files in format v72 and can't open a v71 file.
Opening one fails with `UnsupportedGeneration` ("unsupported encrypted
replica format") and leaves the file alone. The wire protocol is unchanged,
so a v71 device and a beta.14 device sync with each other. So every Prism
replica joins again with a fresh file, one device at a time, while the
others keep serving.

Pod 0 goes first. The others join through its new owner device: a member
renews its credential, and fetches new reader keys, only at the node that
issued it. A worker that joined through the old owner node (`71ab52f0…`)
would stop renewing once that node is gone. It would also block on every
key rotation, and an unlink rotates the keys (Rocky, until its fix #87
ships in a beta).

- **Pod 0** holds the owner's person, the database's only admin. It can't
  join through an invitation without losing that. Instead
  `prism-worker link-owner` links a new device to the owner's person while
  the v71 pod 0 still runs, and keeps it in `/data/prism-next`. On its next
  start on beta.14, pod 0 sets its old replica aside as
  `/data/prism-old-<unix>` and swaps the linked one in. Without a linked
  replica, pod 0 refuses to start rather than create a new database. A
  swap that a stop cut short finishes on the next start.
- **Workers 1 and 2** do it themselves (`worker/src/provision.rs`, `open`).
  On `OldReplica` they set the old directory aside and auto-join pod 0, now
  the new owner device, as new nodes.
- **The phone and the Macs** show "This device's replica is from an older
  Rocky version …" until they get a new invitation. A new
  `rocky_provisioning` wipes the old directory and joins.
- **App releases** (`/data/prism/android`) move back from the set-aside
  directory once the new replica opens.
- **Checkpoints**: Rocky reports a rejoined worker's checkpoints that the
  replica's list doesn't hold yet as `UnlistedCheckpoint`, and leaves the
  decision to the application. Pod 0 (the admin) approves those signed by
  a current member's device on every status tick (logged as
  `approved members' checkpoints […]`). An unknown signer stays blocked.

Until Rocky #87 ships in a beta, nothing is unlinked: not the old owner
node, not the dead workers. An unlink from the new owner device rotates the
reader keys, and members whose issuer is gone can't fetch them.

Rehearsed locally with real v71 and beta.14 workers in this order. Three v71
workers ran first. `link-owner` was approved on the v71 pod 0, and the
marker reached pod 1. Pod 0 swapped and kept its app releases. Then pods 2
and 1 rejoined through the new owner device. Every member was kept, no
replica had blockers, and host events written on each worker reached the
other two.

## Before

- Rocky's beta.14 chaos run passed.
- The release before this one (#51, with the link-requests and
  approve-link routes) runs on all three workers. Pod 0 needs
  `POST /v1/rocky/approve-link` while it is still on v71.
- Tools for the steps below. From a host with `kubectl` access:

  ```sh
  key=$(kubectl -n monitoring get secret prism-events \
    -o jsonpath='{.data.PRISM_EVENT_KEY}' | base64 -d)
  tok="admin:$(printf prism-admin-v1 | openssl dgst -sha256 -hmac "$key" | sed 's/.* //')"
  for n in 0 1 2; do
    kubectl -n monitoring port-forward pod/prism-worker-$n 1808$n:8080 >/dev/null &
  done
  w() { # w <ordinal> <endpoint> [curl args...]: that worker's HTTP API as admin
    local n=$1 endpoint=$2; shift 2
    curl -fsS -H "authorization: Bearer $tok" -H 'content-type: application/json' \
      "http://127.0.0.1:1808$n$endpoint" "$@"
  }
  ```

  Restart a port-forward after its pod restarts.

- **Backups.** A copy of a running worker's PV can catch the SQLite file
  and its WAL at different moments. The consistent copies are the
  `prism-old-<unix>` directories: each worker moves its replica aside while
  it is stopped, at its first beta.14 start, and never deletes it. After
  each pod's step, copy its `prism-old-*` directory on the node
  (local-path: `/var/lib/rancher/k3s/storage/*_monitoring_data-prism-worker-N`)
  to `/var/lib/prism-backup/<date>-prism-worker-N-v71`, for example with a
  privileged busybox pod that mounts the host's `/`. Check the free disk
  space first. Each node holds the backup, the set-aside replica and the
  new one (pod 0 also has `prism-next` for a while).
- **Hold the clients.** The phone and the Macs can't open their v71
  replicas once they run this release. They need the new invitations from
  step 4. So, until step 4:
  - stop the APK publisher on david-mm
    (`sudo launchctl bootout system/org.nixos.prism-android-publish`; it
    runs every 6 hours and would publish this release's APK);
  - don't bump fleet's prism pin for the Macs.
- Write down the current members (`w 0 /v1/rocky/members`), so you can tell
  which nodes the migration replaces.

## 1. Merge

Merge this release. It pins the beta.14 image, and the StatefulSet's
`updateStrategy: OnDelete` (`deploy/worker.yaml`) means no pod restarts:
each takes the new image only when you delete it. Check that the template
has the new image and that all three pods still run the old one.

## 2. Link pod 0's new owner device

From here until pod 0 has swapped (step 3), don't invite, link or unlink
anything on pod 0. Only its v71 replica would hold that change, and the
member list the Job waits for is taken now.

1. Get the contacts and the members: pod 0's contact (the owner), pods 1's
   and 2's, and every person with a device:

   ```sh
   contact() { w "$1" /v1/rocky/contact | python3 -c 'import json,sys;print(json.load(sys.stdin)["contact"])'; }
   people=$(w 0 /v1/rocky/members | python3 -c 'import json,sys;print(" ".join(m["person"] for m in json.load(sys.stdin)["members"] if m["devices"]))')
   kubectl -n monitoring create configmap prism-link-owner \
     --from-literal=owner="$(contact 0)" --from-literal=people="$people" \
     --from-literal=peer1="$(contact 1)" --from-literal=peer2="$(contact 2)"
   ```

   `people` matters. Rocky keeps the members in a registry that only admins
   read, and each member's row exists only on the admin that answered its
   invitation, here pod 0's v71 replica, which the swap retires. So the Job
   keeps the new device until it lists every one of these persons and has
   no blockers. Only then does it add the other workers: they can't read
   the registry, and Rocky beta.14 takes their empty answer for a complete
   one. Without this wait, the rehearsal's new owner device listed no
   members at all.

2. Start the Job with the beta.14 image (the StatefulSet's template has it;
   pod 0 runs the old one):

   ```sh
   digest=$(kubectl -n monitoring get sts prism-worker \
     -o jsonpath='{.spec.template.spec.containers[0].image}' | sed 's/.*@//')
   sed "s/sha256:REPLACE_WITH_WORKER_DIGEST/$digest/" deploy/jobs/rocky-link-owner.yaml \
     | kubectl apply -f -
   kubectl -n monitoring logs -f job/prism-rocky-link-owner
   ```

   It prints `new owner device <device>, code <code>`. Approve it within 5
   minutes: Rocky drops a link request after that, and the Job fails. In
   that case delete the Job and apply it again. Every run starts over with
   a new device: one prepared earlier could miss members who joined since.

3. Approve it on pod 0, after `w 0 /v1/rocky/link-requests` shows the same
   device and code:
   `w 0 /v1/rocky/approve-link -d '{"device": "<device>", "code": "<code>"}'`.
   The Job logs `importing: …` once a minute, then
   `the new owner device holds all <n> members`, `linked as node <device>`
   and `linked: /data/prism-next holds the new owner device`, and
   completes. If it fails instead, pod 0 keeps its old replica: read the
   log, then start over (delete the Job, apply it again; the earlier device
   stays a dead device of the owner). Delete the Job and the ConfigMap.

## 3. Pod 0 swaps

Pod 0's v71 replica takes writes until it stops, and pods 1 and 2 replicate
them from it. Right before the swap, check that they keep up: report a
failing marker check on pod 0 and wait until pod 1 lists it. Only a failed
report is stored (an `ok` one for an unknown check is dropped). It opens a
host alert, which you resolve after the swap.

```sh
mtok="rocky-v72.$(printf 'prism-machine:rocky-v72' | openssl dgst -sha256 -hmac "$key" | sed 's/.* //')"
mark() { curl -fsS -H "authorization: Bearer $mtok" -H 'content-type: application/json' \
  -d "{\"check\":\"swap\",\"status\":\"$2\",\"summary\":\"Rocky v72 swap marker\"}" "http://127.0.0.1:1808$1/v1/events"; }
mark 0 failed
w 1 /v1/machines | grep -c rocky-v72   # 1 once pod 1 has it
```

When stopping, pod 0 first finishes its HTTP requests and hands over the
leader lease, then closes its replica. So writes after the marker can only
come from pod 0's last moments. Rocky syncs them live, and anything it
missed stays in the backup of pod 0's set-aside replica.

Then `kubectl -n monitoring delete pod prism-worker-0`. Pod 0 restarts on
beta.14 and logs:

```
prism-worker: This device's replica is from an older Rocky version (…); set it aside in /data/prism-old-<unix> and opened the linked owner replica
```

Its node is now the linked device (`GET /v1/rocky/contact`). Resolve the
marker with `mark 1 ok`. Wait for `blockers []` in pod 0's log and for
`/ready`, check that `w 0 /v1/rocky/members` lists everyone from your list,
and back up pod 0's `prism-old-*`.

If pod 0 refuses to start ("…prepare its new replica in /data/prism-next
with `prism-worker link-owner`"), `/data/prism-next/prism-linked` is missing.
Pin the previous image again in `deploy/kustomization.yaml` and merge (no
pod restarts under OnDelete). Then delete pod 0 so it comes back on v71, run
step 2 again, pin the beta.14 image again, and repeat this step.

## 4. Workers 2 and 1 rejoin

One at a time: `kubectl -n monitoring delete pod prism-worker-2`. It logs

```
prism-worker: This device's replica is from an older Rocky version (…); set it aside in /data/prism-old-<unix> and joining again
prism-worker: auto-joined http://prism-worker-0.…:8080 as node <new node>, 1 peer(s)
```

and is ready once its import finishes (`/ready`; the startup probe allows an
hour). Wait for `blockers []` in its log, back up its `prism-old-*`, then do
the same with pod 1.

## 5. Phone and Macs

All three workers have new nodes, so every contact changed:

- `PEERS` in the prism-worker Sealed Secret (selfhosted-platform
  `manifests/secrets`): the three new worker contacts.
- fleet's `traits/prism/rocky-peers.nix` (Macs) and the phone's
  `rocky_peers`: the same contacts.
- A new invitation per device from pod 0 (the new owner device; never from
  the old one):
  `POST /v1/rocky/invite {"name": "<device>", "validForSeconds": 2592000}`.
  Store it in place of the device's provisioning in sops
  (`sops/prism-rocky.yaml` for the phone, `sops/prism/<host>.yaml`
  `rocky-provisioning` for each Mac).
- The phone: start the publisher again
  (`sudo launchctl kickstart system/org.nixos.prism-android-publish` after
  deploying fleet on david-mm, which loads it). Once the phone runs the new
  APK, run `prism-phone-enroll --settings-only` with the new
  `rocky_provisioning` and `rocky_peers`: the new provisioning wipes the
  old replica and joins. The Macs: bump fleet's prism pin and deploy.

An invitation not redeemed within its validity has to be issued again.

## 6. Afterwards

- Remove the `updateStrategy` block from `deploy/worker.yaml` and merge.
  All pods run the template already, so nothing restarts.
- Check that every worker's `SealRebootstrap` blockers clear (pods 1
  and 2 on their own, pod 0 after it approved the checkpoints), and how
  much CPU the `rocky-sdk` thread uses afterwards. Rocky asked for both.
- Once Rocky #87 is in a beta and Prism runs it, unlink the dead nodes
  (`POST /v1/rocky/unlink {"nodes": […]}` on pod 0): the old owner node
  (`71ab52f0…`), `a9eb0673…` and the v71 nodes of pods 1 and 2 (as of
  2026-11-30: `263b59e3…`, `2738f3c5…`; take the full IDs from your list).
  Not before: see the top of this page. Until then the old owner node is a
  dead device that still holds every key on its volume: the set-aside
  `prism-old-*` directory on pod 0's node and the backup. Keep those to
  root.
- Once everything has run for a few days, delete the `prism-old-*` and
  backup directories.

## Rocky's notes

- A dead, never-unlinked old owner node is harmless for retention, seals
  and checkpoint offers. It counts toward the owner's 32 devices, and any
  invitation still pending on it is lost: issue it again from pod 0.
- Bootstrap taking a non-admin's "no checkpoint" for a complete registry
  is a Rocky bug being fixed. The `people` wait in step 2 works around it.
