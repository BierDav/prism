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

  Restart a port-forward after its pod restarts. Two more helpers: the
  image digest the StatefulSet's live template has, and a marker. A marker
  is a failing host check under a new machine name, written on one pod;
  `marker` returns once another pod lists it, so that pod has everything
  the first one had. It fails if the report fails or the other pod doesn't
  list it within 5 minutes: then don't delete the pod; find out why. Only a failed report is stored, and it opens a host
  alert, which `resolve` closes.

  ```sh
  template() { kubectl -n monitoring get sts prism-worker \
    -o jsonpath='{.spec.template.spec.containers[0].image}' | sed 's/.*@//'; }
  mtok() { echo "$1.$(printf "prism-machine:$1" | openssl dgst -sha256 -hmac "$key" | sed 's/.* //')"; }
  report() { curl -fsS -H "authorization: Bearer $(mtok "$1")" -H 'content-type: application/json' \
    -d "{\"check\":\"migration\",\"status\":\"$3\",\"summary\":\"Rocky v72 marker\"}" \
    "http://127.0.0.1:1808$2/v1/events" >/dev/null; }
  has() { w "$1" /v1/machines | python3 -c 'import json,sys
  sys.exit(0 if sys.argv[1] in [m["name"] for m in json.load(sys.stdin)["machines"]] else 1)' "$2"; }
  marker() { # marker <from> <to>: prints the marker's name once pod <to> has it
    local m="rocky-v72-$(openssl rand -hex 4)" i
    report "$m" "$1" failed || return 1
    for i in $(seq 150); do has "$2" "$m" && { echo "$m"; return 0; }; sleep 2; done
    echo "pod $2 doesn't list $m after 5 minutes" >&2; return 1; }
  resolve() { report "$1" "$2" ok; }   # resolve <marker> <pod>
  ```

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
  step 5. So, until step 5:
  - pause the APK publisher: CI publishes every push to `main`
    (`.github/workflows/android.yaml`), so set the repository variable
    `gh variable set ANDROID_PUBLISH_PAUSED --body true -R BierDav/prism`
    before merging. Runs still build (and update the `android-latest`
    release, which only enrollment installs from) but publish nothing;
  - don't bump fleet's prism pin for the Macs.
- Write down the current members (`w 0 /v1/rocky/members`), so you can tell
  which nodes the migration replaces.

## 1. Merge

Before merging, save the digest the pods run now: `v71=$(template)`.

Merge this release. It pins the beta.14 image, and the StatefulSet's
`updateStrategy: OnDelete` (`deploy/worker.yaml`) means no pod restarts:
each takes the new image only when you delete it. Wait until Argo CD has
applied it: `template` shows the new digest. Save it, `b14=$(template)`, and
check that all three pods still run `$v71`. Before every pod you delete
below, check that `template` still prints `$b14`.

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

2. Start the Job with the beta.14 image (`$b14`; pod 0 runs the old one):

   ```sh
   sed "s/sha256:REPLACE_WITH_WORKER_DIGEST/$b14/" deploy/jobs/rocky-link-owner.yaml \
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
them from it. Right before the swap, check that they keep up:
`m0=$(marker 0 1)`.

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
marker with `resolve "$m0" 1`. Wait for `blockers []` in pod 0's log and for
`/ready`, check that `w 0 /v1/rocky/members` lists every person in
`$people`, and back up pod 0's `prism-old-*`.

If pod 0 refuses to start ("…prepare its new replica in /data/prism-next
with `prism-worker link-owner`"), `/data/prism-next/prism-linked` is missing.
Pin `$v71` again in `deploy/kustomization.yaml` and merge (no pod restarts
under OnDelete). Once `template` prints `$v71`, delete pod 0 so that it
comes back on v71. Run step 2 again; the Job takes `$b14` from your saved
variable, not from the template. Then pin `$b14` again, wait until
`template` prints it, and repeat this step.

## 4. Workers 2 and 1 rejoin

One at a time. Pod 2 still takes writes on its v71 replica, and pod 0
replicates them. Right before deleting it, check that pod 0 keeps up:
`m2=$(marker 2 0)`. Then `kubectl -n monitoring delete pod prism-worker-2`.
It logs

```
prism-worker: This device's replica is from an older Rocky version (…); set it aside in /data/prism-old-<unix> and joining again
prism-worker: auto-joined http://prism-worker-0.…:8080 as node <new node>, 1 peer(s)
```

and is ready once its import finishes (`/ready`; the startup probe allows an
hour). Wait for `blockers []` in its log, `resolve "$m2" 0`, back up its
`prism-old-*`, then do the same with pod 1 (`m1=$(marker 1 0)`).

If pod 1 or 2 restarted on its own before pod 0 swapped (an eviction: its
log shows `joining again` while pod 0 was still v71), it joined through the
old owner node. After step 3, on its node, move its data directory aside
(`mv …/prism …/prism-old-$(date +%s)` in the PV's directory) and delete the
pod right away. It joins again through the new owner device and takes the
app releases back from that directory.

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
- The phone: resume the publisher
  (`gh variable delete ANDROID_PUBLISH_PAUSED -R BierDav/prism`), then run
  the "Android APK" workflow on `main` again
  (`gh workflow run android.yaml --ref main -R BierDav/prism`), which
  publishes the current version. Once the phone runs the new APK, run `prism-phone-enroll --settings-only` with the new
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
