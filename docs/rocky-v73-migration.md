# Rollout: Rocky beta.25 (replica format v73)

Rocky beta.25 writes replica files in format v73 and can't open a v72 file.
Opening one fails with `UnsupportedGeneration` ("unsupported encrypted
replica format") and leaves the file alone. The row (21) and checkpoint (22)
wire formats are unchanged, so a v72 device and a beta.25 device sync with
each other. Every Prism replica therefore joins again with a fresh file, one
device at a time, while the others keep serving.

This rollout also fixes the live incident on `prism-worker-0`, whose v72
replica lost its `node_author` credential on 2026-12-01 and has rejected
every local write (`replication data rejected: node author credential
missing`) since. Linking a brand-new owner device for pod 0 gives it a fresh
node key with a valid `node_author` on the followed tip.

**Why `link-owner` works against a pod 0 with `node_author = None`:**
In Rocky (`crates/rocky-sdk/src/node/linking.rs`, `self_enrollment.rs`),
`confirm_link` only flips an in-memory flag on the pending link request, and
`answer_link` / `answer_identity` signs the `IdentityAnswer` directly from
the vault's identity and node keys — neither performs a replicated write or
requires `node_author`. Because pod 0's local writes were rejected, it has
no unreplicated writes on a forked line; the new owner device imports the
cluster's followed tip and the admin-only member registry.

Pod 0 goes first. The others join through its new owner device:

- **Pod 0** holds the owner's person, the database's only admin. It can't
  join through an invitation without losing that. Instead
  `prism-worker link-owner` links a new device to the owner's person while
  the v72 pod 0 still runs, and keeps it in `/data/prism-next`. On its next
  start on beta.25, pod 0 sets its old replica aside as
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

**What changed since the v72 rollout (`docs/rocky-v72-migration.md`):**
- **Rocky #87 is fixed** (commit `44f175653`, included in beta.25): members
  now renew and fetch rotated reader keys at any live node of their issuing
  identity. Once all workers run beta.25, it is safe to unlink the dead v72
  nodes and the leftover v71 nodes (`71ab52f0…`, `a9eb0673…`, `263b59e3…`,
  `2738f3c5…`).
- **Rocky #88 is fixed** (commit `94c7a63c7`, included in beta.25): bootstrap
  no longer treats a non-admin's empty registry response as complete.
  `link-owner` still keeps its `PRISM_LINK_PEOPLE` wait as a verification
  check before retiring the old owner device.

## Before

- `deploy/worker.yaml` still has `updateStrategy: OnDelete`.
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
  list it within 5 minutes: then don't delete the pod; find out why. Only a
  failed report is stored, and it opens a host alert, which `resolve` closes.

  > Note: Before pod 0 swaps, pod 0 itself cannot accept writes (`node author
  > credential missing`). Do **not** run `marker 0 1` before pod 0 swaps —
  > pods 1 and 2 are the healthy writers; verify pod 0 is caught up with
  > `marker 1 0` instead (or check pod 0's `/v1/machines` against pod 1).

  ```sh
  template() { kubectl -n monitoring get sts prism-worker \
    -o jsonpath='{.spec.template.spec.containers[0].image}' | sed 's/.*@//'; }
  mtok() { echo "$1.$(printf "prism-machine:$1" | openssl dgst -sha256 -hmac "$key" | sed 's/.* //')"; }
  report() { curl -fsS -H "authorization: Bearer $(mtok "$1")" -H 'content-type: application/json' \
    -d "{\"check\":\"migration\",\"status\":\"$3\",\"summary\":\"Rocky v73 marker\"}" \
    "http://127.0.0.1:1808$2/v1/events" >/dev/null; }
  has() { w "$1" /v1/machines | python3 -c 'import json,sys
  sys.exit(0 if sys.argv[1] in [m["name"] for m in json.load(sys.stdin)["machines"]] else 1)' "$2"; }
  marker() { # marker <from> <to>: prints the marker's name once pod <to> has it
    local m="rocky-v73-$(openssl rand -hex 4)" i
    report "$m" "$1" failed || return 1
    for i in $(seq 150); do has "$2" "$m" && { echo "$m"; return 0; }; sleep 2; done
    echo "pod $2 doesn't list $m after 5 minutes" >&2; return 1; }
  resolve() { report "$1" "$2" ok; }   # resolve <marker> <pod>
  ```

- **Backups.** Each worker moves its replica aside while it is stopped, at
  its first beta.25 start (`prism-old-<unix>`), and never deletes it. After
  each pod's step, copy its `prism-old-*` directory on the node
  (local-path: `/var/lib/rancher/k3s/storage/*_monitoring_data-prism-worker-N`)
  to `/var/lib/prism-backup/<date>-prism-worker-N-v72`. Check free disk
  space first.
- **Hold the clients.** The phone and the Macs can't open their v72
  replicas once they run this release. They need the new invitations from
  step 5. So, until step 5:
  - stop the APK publisher on david-mm
    (`sudo launchctl bootout system/org.nixos.prism-android-publish`);
  - don't bump fleet's prism pin for the Macs.
- Write down the current members (`w 0 /v1/rocky/members`), so you can tell
  which nodes the migration replaces.

## 1. Merge

Before merging, save the digest the pods run now: `v72=$(template)`.

Merge this release. Wait until CI pins the beta.25 image and Argo CD has
applied it: `template` shows the new digest. Save it, `b25=$(template)`, and
check that all three pods still run `$v72`. Before every pod you delete
below, check that `template` still prints `$b25`.

## 2. Link pod 0's new owner device

From here until pod 0 has swapped (step 3), don't invite, link or unlink
anything on pod 0.

1. Get the contacts and the members: pod 0's contact (the owner), pods 1's
   and 2's, and every person with a device:

   ```sh
   contact() { w "$1" /v1/rocky/contact | python3 -c 'import json,sys;print(json.load(sys.stdin)["contact"])'; }
   people=$(w 0 /v1/rocky/members | python3 -c 'import json,sys;print(" ".join(m["person"] for m in json.load(sys.stdin)["members"] if m["devices"]))')
   kubectl -n monitoring create configmap prism-link-owner \
     --from-literal=owner="$(contact 0)" --from-literal=people="$people" \
     --from-literal=peer1="$(contact 1)" --from-literal=peer2="$(contact 2)"
   ```

2. Start the Job with the beta.25 image (`$b25`; pod 0 runs the old one):

   ```sh
   sed "s/sha256:REPLACE_WITH_WORKER_DIGEST/$b25/" deploy/jobs/rocky-link-owner.yaml \
     | kubectl apply -f -
   kubectl -n monitoring logs -f job/prism-rocky-link-owner
   ```

   It prints `new owner device <device>, code <code>`. Approve it within 5
   minutes: Rocky drops a link request after that, and the Job fails.

3. Approve it on pod 0, after `w 0 /v1/rocky/link-requests` shows the same
   device and code:
   `w 0 /v1/rocky/approve-link -d '{"device": "<device>", "code": "<code>"}'`.
   The Job logs `importing: …` once a minute, then
   `the new owner device holds all <n> members`, `linked as node <device>`
   and `linked: /data/prism-next holds the new owner device`, and
   completes. Delete the Job and the ConfigMap.

## 3. Pod 0 swaps

Pod 0's v72 replica is read-only due to the lost `node_author` incident, so
skip `marker 0 1` and verify pod 0 is caught up with `m0=$(marker 1 0)`.

Then `kubectl -n monitoring delete pod prism-worker-0`. Pod 0 restarts on
beta.25 and logs:

```
prism-worker: This device's replica is from an older Rocky version (…); set it aside in /data/prism-old-<unix> and opened the linked owner replica
```

Its node is now the linked device (`GET /v1/rocky/contact`). Resolve the
marker with `resolve "$m0" 1`. Wait for `blockers []` in pod 0's log and for
`/ready`, verify pod 0 now accepts writes (`m0w=$(marker 0 1)` then
`resolve "$m0w" 0`), check that `w 0 /v1/rocky/members` lists every person
in `$people`, and back up pod 0's `prism-old-*`.

If pod 0 refuses to start ("…prepare its new replica in /data/prism-next
with `prism-worker link-owner`"), `/data/prism-next/prism-linked` is missing.
Pin `$v72` again in `deploy/kustomization.yaml` and merge (no pod restarts
under OnDelete). Once `template` prints `$v72`, delete pod 0 so that it
comes back on v72, run step 2 again with `$b25`, then pin `$b25` again and
repeat this step.

## 4. Workers 2 and 1 rejoin

One at a time. Pod 2 still takes writes on its v72 replica, and pod 0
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

## 6. Afterwards

- Remove the `updateStrategy` block from `deploy/worker.yaml` and merge.
  All pods run the template already, so nothing restarts.
- Check that every worker's `SealRebootstrap` blockers clear (pods 1
  and 2 on their own, pod 0 after it approved the checkpoints) and that
  `prism-worker-0` no longer logs `node author credential missing`.
- **Unlink dead nodes** (safe now that Rocky #87 is in beta.25): once all
  three workers (and any active hosts/clients you want to keep) are running
  beta.25, unlink the dead v72 nodes of pods 0, 1, and 2, plus the leftover
  v71 nodes (`71ab52f0…`, `a9eb0673…`, `263b59e3…`, `2738f3c5…`; take the
  full IDs from `w 0 /v1/rocky/members`) with
  `POST /v1/rocky/unlink {"nodes": […]}` on pod 0.
- Once everything has run for a few days, delete the `prism-old-*` and
  backup directories.
