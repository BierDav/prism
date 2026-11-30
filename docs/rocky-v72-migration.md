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
  w() { # w <ordinal> <path> [curl args...]: that worker's HTTP API as admin
    local n=$1 path=$2; shift 2
    curl -fsS -H "authorization: Bearer $tok" -H 'content-type: application/json' \
      "http://127.0.0.1:1808$n$path" "$@"
  }
  ```

  Restart a port-forward after its pod restarts.

- **Back up every replica.** On each worker's node, copy the PV's directory
  (local-path: `/var/lib/rancher/k3s/storage/*_monitoring_data-prism-worker-N`)
  to `/var/lib/prism-backup/<date>-prism-worker-N-before-v72`, for
  example with a privileged busybox pod that mounts the host's `/`. The
  set-aside `prism-old-*` directories are a second copy, but not a
  replacement for this one. Check the free disk space. Each node then holds
  the backup, the set-aside replica and the new one (pod 0 also has
  `prism-next` for a while).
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

1. Get the contacts: pod 0's (the owner) and the new ones of pods 1 and 2:

   ```sh
   contact() { w "$1" /v1/rocky/contact | python3 -c 'import json,sys;print(json.load(sys.stdin)["contact"])'; }
   kubectl -n monitoring create configmap prism-link-owner \
     --from-literal=owner="$(contact 0)" \
     --from-literal=peer1="$(contact 1)" --from-literal=peer2="$(contact 2)"
   ```

2. Start the Job with the beta.14 image (the StatefulSet's template already
   has it; pod 0 runs the old one):

   ```sh
   digest=$(kubectl -n monitoring get sts prism-worker \
     -o jsonpath='{.spec.template.spec.containers[0].image}' | sed 's/.*@//')
   sed "s/sha256:REPLACE_WITH_WORKER_DIGEST/$digest/" deploy/jobs/rocky-link-owner.yaml \
     | kubectl apply -f -
   kubectl -n monitoring logs -f job/prism-rocky-link-owner
   ```

   It prints `new owner device <device>, code <code>`.

3. Approve it on pod 0, after `w 0 /v1/rocky/link-requests` shows the same
   device and code:
   `w 0 /v1/rocky/approve-link -d '{"device": "<device>", "code": "<code>"}'`.
   The Job logs `linked as node <device>` and
   `linked: /data/prism-next holds the new owner device`, then completes.
   Delete the Job and the ConfigMap.

## 3. Pod 0 swaps

Remove the `updateStrategy` block from `deploy/worker.yaml` and merge. Pod 0
restarts on beta.14 and logs:

```
prism-worker: This device's replica is from an older Rocky version (…); set it aside in /data/prism-old-<unix> and opened the linked owner replica
```

Its node is now the linked device (`GET /v1/rocky/contact`). It imports from
pods 1 and 2: wait for `blockers []` and `/ready`. Then check that pod 0's
`/v1/machines` shows recent host events, and that a worker answers the apps.
Watch pod 0's log for `approved members' checkpoints` and for `UnlistedCheckpoint`
blockers that stay.

If pod 0 refuses to start ("…prepare its new replica in /data/prism-next
with `prism-worker link-owner`"), `/data/prism-next/prism-linked` is missing: put the
partition back, run step 2 again, then repeat this step.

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
- The phone: `prism-phone-enroll --settings-only` with the new
  `rocky_provisioning` and `rocky_peers`. The app needs no update: the new
  provisioning wipes the old replica and joins. The Macs: deploy fleet.

An invitation not redeemed within its validity has to be issued again.

## 5. Afterwards

- Unlink the dead worker nodes (`POST /v1/rocky/unlink {"nodes": […]}` on
  pod 0): those replaced before this migration (`a9eb0673…`,
  `d9bd7b5b…`) and the v71 nodes of pods 1 and 2. Never unlink the old
  owner node. A node that `GET /v1/rocky/members` no longer lists comes
  back as `unknown`, and that is fine.
- Once everything has run for a few days, delete the `prism-old-*` and
  backup directories.

## Open questions (Rocky)

- In the rehearsal, the new owner device's member list showed only the
  owner and the worker that joined after the swap. Both persons of pod 1
  that joined through the v71 pod 0 were missing, although data synced. If
  the members list misses a rejoined worker, `approve_member_checkpoints`
  won't approve that worker's checkpoints. Watch for `UnlistedCheckpoint`
  blockers that stay after step 3.
- Whether a dead, never-unlinked old owner node costs anything over time.
