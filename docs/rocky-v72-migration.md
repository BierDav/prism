# Rollout: Rocky beta.14 (replica format v72)

Rocky beta.14 writes replica files in format v72 and can't open a v71 file:
opening one fails with `UnsupportedGeneration` ("unsupported encrypted
replica format") and leaves the file alone. The wire protocol is unchanged,
so a v71 device and a beta.14 device sync with each other. Every Prism
replica therefore joins again with a fresh file, one device at a time,
while the others keep serving:

- **Workers 1 and 2** do it themselves (`worker/src/provision.rs`, `open`).
  On `OldReplica` they set the old directory aside as
  `/data/prism-old-<unix>` and auto-join pod 0 again as new nodes.
- **Pod 0** holds the owner's person, the database's only admin. It can't
  join through an invitation without losing that. Instead
  `prism-worker link-owner` links a new device to the owner's person while
  the v71 pod 0 still runs, and keeps it in `/data/prism-next`. On its next
  start on beta.14, pod 0 sets its old replica aside and swaps the linked
  one in. Without a linked replica, pod 0 refuses to start rather than
  create a new database.
- **The phone and the Macs** show "This device's replica is from an older
  Rocky version …" until they get a new invitation. A new
  `rocky_provisioning` wipes the old directory and joins.
- **Checkpoints**: after the migration, a rejoined worker's checkpoints are
  not yet in the list a replica follows. Rocky reports them as
  `UnlistedCheckpoint` and leaves the decision to the application. Pod 0
  (the admin) approves those signed by a current member's device on every
  status tick (`approve_member_checkpoints`, logged as
  `approved members' checkpoints […]`). An unknown signer stays blocked.

The old owner node (pod 0's v71 device) is never unlinked: after a new owner
device unlinks the old owner node, Rocky beta.14 makes non-admin workers
reject data (a Rocky bug, being fixed). It stays a dead device of the
owner's person.

Rehearsed locally with real v71 and beta.14 workers, in the order below.
Pod 1 rejoined, `link-owner` was approved on the v71 pod 0, pod 0 swapped
(Importing blockers cleared within a minute, the Android files kept), and a
fresh pod 2 joined. Host events written on any worker reached the other two.

## Before

- Rocky's beta.14 chaos run passed.
- The image with the members, unlink, link-requests and approve-link routes
  (the release before this one) runs on all three workers. Pod 0 needs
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
- Write down the current nodes (`GET /v1/rocky/members` on pod 0), so you
  can tell which ones the migration replaces.

## 1. Workers 2 and 1 rejoin

Merge this release. It pins the beta.14 image, and the StatefulSet's
`partition: 1` (`deploy/worker.yaml`) keeps pod 0 on its current image.
The rolling update replaces pod 2, waits until it is ready, then pod 1.
Each one logs:

```
prism-worker: This device's replica is from an older Rocky version (…); set it aside in /data/prism-old-<unix> and joining again
prism-worker: auto-joined http://prism-worker-0.…:8080 as node <new node>, 1 peer(s)
```

It is ready once its import finishes (`/ready`, the startup probe allows an
hour). Check `rocky status: … blockers []` in its log before you continue.

## 2. Link pod 0's new owner device

From here until pod 0 has swapped (step 3), don't invite, link or unlink
anything on pod 0. Only its v71 replica would hold that change, and the
member list the Job waits for is taken now.

1. Get the contacts: pod 0's (the owner) and the new ones of pods 1 and 2:

   ```sh
   contact() { w "$1" /v1/rocky/contact | python3 -c 'import json,sys;print(json.load(sys.stdin)["contact"])'; }
   people=$(w 0 /v1/rocky/members | python3 -c 'import json,sys;print(" ".join(m["person"] for m in json.load(sys.stdin)["members"]))')
   kubectl -n monitoring create configmap prism-link-owner \
     --from-literal=owner="$(contact 0)" --from-literal=people="$people" \
     --from-literal=peer1="$(contact 1)" --from-literal=peer2="$(contact 2)"
   ```

   `people` matters. Rocky keeps the members in a registry only admins
   read, and each member's row exists only on the admin that answered its
   invitation. For the workers that rejoined in step 1, that is pod 0's
   v71 replica, which the swap retires. So the Job keeps the new device
   until it lists every one of these persons and has no blockers. Only then
   does it add the other workers: they can't read the registry, and Rocky
   beta.14 takes their empty answer for a complete one. Without this wait,
   the rehearsal's new owner device listed no members at all.

2. Start the Job with the beta.14 image (the StatefulSet's template already
   has it; pod 0 runs the old one):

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

Then remove the `updateStrategy` block from `deploy/worker.yaml` and merge. Pod 0
restarts on beta.14 and logs:

```
prism-worker: This device's replica is from an older Rocky version (…); set it aside in /data/prism-old-<unix> and opened the linked owner replica
```

Its node is now the linked device (`GET /v1/rocky/contact`). Resolve the
marker with `mark 1 ok`. Pod 0 imports from pods 1 and 2: wait for `blockers []` and `/ready`. Then check that pod 0's
`/v1/machines` shows recent host events, and that a worker answers the apps.
Watch pod 0's log for `approved members' checkpoints` and for `UnlistedCheckpoint`
blockers that stay.

If pod 0 refuses to start ("…prepare its new replica in /data/prism-next
with `prism-worker link-owner`"), `/data/prism-next/prism-linked` is missing.
Put the partition back and merge. Then delete pod 0
(`kubectl -n monitoring delete pod prism-worker-0`), so that it comes back on
the old image; the crash-looping pod would otherwise stay. Check its image,
run step 2 again, then repeat this step.

## 4. Phone and Macs

All three workers have new nodes, so every contact changed:

- `PEERS` in the prism-worker Sealed Secret (selfhosted-platform
  `manifests/secrets`): the three new worker contacts.
- fleet's `traits/prism/rocky-peers.nix` (Macs) and the phone's
  `rocky_peers`: the same contacts.
- A new invitation per device from pod 0:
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

## 5. Afterwards

- Check that every worker's `SealRebootstrap` blockers clear (pods 1
  and 2 on their own, pod 0 after it approved the checkpoints), and how
  much CPU the `rocky-sdk` thread uses afterwards. Rocky asked for both.
- Unlink the dead worker nodes (`POST /v1/rocky/unlink {"nodes": […]}` on
  pod 0): those replaced before this migration (`a9eb0673…`,
  `d9bd7b5b…`) and the v71 nodes of pods 1 and 2 (as of 2026-11-30:
  `263b59e3…`, `2738f3c5…`; take the full IDs from the list you wrote down).
  Never unlink the old owner node (`71ab52f0…`) until Rocky's owner-unlink
  fix ships. Until then it is a dead device of the owner that still holds
  every key on its volume: the set-aside `prism-old-*` directory on pod 0's
  node and the backup. Keep those to root.
- Once everything has run for a few days, delete the `prism-old-*` and
  backup directories.

## Rocky's notes

- A dead, never-unlinked old owner node is harmless for retention, seals
  and checkpoint offers. It counts toward the owner's 32 devices, and any
  invitation still pending on it is lost: issue it again from pod 0.
- Bootstrap taking a non-admin's "no checkpoint" for a complete registry
  is a Rocky bug being fixed. The `people` wait in step 2 works around it.
