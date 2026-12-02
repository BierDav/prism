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

**Pod 0 is the leader while it is broken.** Leader eligibility only probes
reads, so the broken pod 0 kept the lease. Since 2026-12-01 its leader
work has failed on every tick: alert numbering, hosts' pending pushes, and
release pushes. Webhook deliveries that land on pod 0 fail too, and
Alertmanager retries them. Host events written on pods 1 and 2 replicate,
but nobody numbers them, so `/v1/machines` doesn't list them. Two
consequences:
- No marker can be checked before pod 0 swaps (step 3).
- The swap ends the outage. On stop, pod 0 hands over the lease. Pod 1 or 2
  takes it and numbers the backlog, and so does the new pod 0 when it
  leads.

**What changed since the v72 rollout (`docs/rocky-v72-migration.md`):**
- **Rocky #87** (commit `44f175653`) and **#88** (`94c7a63c7`) were already
  in beta.21, which Prism runs now.
  - #87: a member renews at a certified node of its issuing identity.
    Rocky's tests cover unlinking the old owner device and dead members. So
    the dead nodes can go in step 6, after every kept device has synced
    through the new owner device.
  - #88: a registry stays owed while a peer lacks it or still imports it.
    `link-owner` keeps its `PRISM_LINK_PEOPLE` wait anyway, as a check that
    the roster arrived.
- **`prism host` services** (fleet's `prism-host` trait, on the Macs and the
  Linux dev hosts) have replicas of their own, and need their own new
  invitations (step 5).
- **The root key.** `link-owner` copies the owner's person key, not
  `prism-root.key`. That key stays in the replica that created the
  database. Admin promotion needs it, and the rejoined workers and hosts
  need promotion (steps 4 and 5).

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

  A marker is listed only once the leader numbers it. Use markers only
  after pod 0 has swapped (see "Pod 0 is the leader while it is broken"
  above).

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
- **The root key.** On pod 0's node, find the database's root key:
  `ls /var/lib/rancher/k3s/storage/*_monitoring_data-prism-worker-0/prism*/prism-root.key`.
  It may sit in an earlier `prism-old-*`. Copy it, root-only, to
  `/var/lib/prism-backup/prism-root.key`, unless the 24-word phrase is
  already kept somewhere safe. Steps 4 and 5 need it, and step 6 must
  never delete the last copy.
- **Hold the clients.** These can't open their v72 replicas once they run
  this release, and need new invitations from step 5:
  - the phone;
  - the Macs;
  - every `prism host` service (fleet's `prism-host` trait, on the Macs and
    the Linux dev hosts).

  So, until step 5:
  - stop the APK publisher on david-mm
    (`sudo launchctl bootout system/org.nixos.prism-android-publish`);
  - don't bump fleet's prism pin. It upgrades the Macs and every `prism host`.
- Write down the current members (`w 0 /v1/rocky/members`), so you can tell
  which nodes the migration replaces.

## 1. Merge

Before merging, save the digest the pods run now: `v72=$(template)`.

Merge this release. Wait until CI pins the beta.25 image and Argo CD has
applied it: `template` shows the new digest. Save it, `b25=$(template)`, and
check that all three pods still run `$v72`. Before every pod you delete
below, check that `template` still prints `$b25`.

From the merge on, any pod that restarts on its own (an eviction, a node
drain) comes back on beta.25. Run steps 2 and 3 right after the merge.

- **Pod 0 restarts before step 3.** It refuses to start without a linked
  replica; see the end of step 3.
- **Pod 1 or 2 restarts before pod 0 swapped.** It sets its v72 replica
  aside and tries to join through pod 0. Redeeming an invitation writes the
  registry, which the broken pod 0 can't do, so the pod crash-loops. That
  leaves one healthy writer.
  - Finish steps 2 and 3 at once.
  - Then, on its node, move the pod's data directory aside again
    (`mv …/prism …/prism-old-$(date +%s)` in the PV's directory), and delete
    the pod. It joins through the new owner device and takes the app
    releases back.
  - Writes it hadn't replicated before the eviction exist only in its first
    `prism-old-*`. Back that up as in step 4.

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

No marker before this step. Pod 0 is the leader and can't number one (see
the top).

No marker is needed either:
- Pod 0's own writes have been rejected since 2026-12-01, so its v72
  replica holds nothing that pods 1 and 2 lack. Writes it made before the
  incident on the forked line can't be recovered, and stay in the backup.
- Pods 1 and 2 keep their v72 replicas until step 4. The new pod 0 syncs
  everything they hold once it starts.

`kubectl -n monitoring delete pod prism-worker-0`. Pod 0 hands over the
lease, restarts on beta.25 and logs:

```
prism-worker: This device's replica is from an older Rocky version (…); set it aside in /data/prism-old-<unix> and opened the linked owner replica
```

Its node is now the linked device (`GET /v1/rocky/contact`). Then:
1. Wait for `blockers []` in pod 0's log and for `/ready`.
2. Check that pod 0 no longer logs `node author credential missing`.
3. Check that the leader numbers alerts again: no more
   `numbering alerts failed` in any pod's log.
4. Check writes both ways: `m=$(marker 0 1) && resolve "$m" 0`, then
   `m=$(marker 1 0) && resolve "$m" 1`.
5. Check that `w 0 /v1/rocky/members` lists every person in `$people`.
6. Back up pod 0's `prism-old-*`.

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

The marker proves pod 0 has everything pod 2 wrote up to the marker. A
write pod 2 commits between the marker and its stop is lost if pod 0 hasn't
received it yet:
- How it happens: a webhook or a host report through the Service, or pod
  2's own background work. On stop, the worker drains HTTP and hands over
  the lease, but doesn't wait for peers to have its last writes.
- How likely: the window is seconds, and Rocky syncs commits live. The v72
  rollout accepted the same window.
- Where it stays: such a write exists only in pod 2's `prism-old-*` and its
  backup. Keep those until step 6.

Delete the pod right after its marker returns, at a quiet moment, not while
Alertmanager is firing.

Once pods 2 and 1 have rejoined, promote them. They joined as new persons,
and their old persons are stale admins. Run the make-admins Job
(`deploy/jobs/rocky-make-admins.yaml`, the root key from "Before", the
`$b25` digest). It promotes the new persons and demotes the old ones.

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
  old replica and joins.
- **Every `prism host`:** in the fleet checkout, with a port-forward to the
  new pod 0, run `python3 -I traits/prism-host/invite.py --force <host>...`
  for every host with the `prism-host` trait, Macs and Linux dev hosts
  alike, and commit the `sops/prism-host/<host>.yaml` files. Its old
  invitation would reopen the v72 replica: the service would exit with
  "older Rocky version" and the host's requests would stop. A new
  invitation has another hash, so `prism host` clears the old replica on
  its first start and joins as a new node.
- **Then** bump fleet's prism pin and deploy. This updates the Macs' app
  provisioning, `rocky-peers.nix` and every `prism host` together.
- **Check** that each host's `prism-host-replica` check passes.
- **Promote** the new host nodes with the make-admins Job again.

## 6. Afterwards

- Remove the `updateStrategy` block from `deploy/worker.yaml` and merge.
  All pods run the template already, so nothing restarts.
- Check that every worker's `SealRebootstrap` blockers clear (pods 1
  and 2 on their own, pod 0 after it approved the checkpoints) and that
  `prism-worker-0` no longer logs `node author credential missing`.
- **Unlink dead nodes.** First check that every device you keep runs
  beta.25 and has synced through the new owner device (`blockers []`, its
  checks green): the three workers, every `prism host`, the phone and the
  Macs. Then unlink with `POST /v1/rocky/unlink {"nodes": […]}` on pod 0.
  Take the full IDs from `w 0 /v1/rocky/members`. The dead nodes are:
  - the v72 nodes of pods 0, 1 and 2;
  - the v72 `prism host` nodes;
  - the leftover v71 nodes (`71ab52f0…`, `a9eb0673…`, `263b59e3…`,
    `2738f3c5…`).
- Once everything has run for a few days, delete the `prism-old-*` and
  backup directories. Keep the root key: check that
  `/var/lib/prism-backup/prism-root.key`, or the phrase kept elsewhere,
  survives the cleanup.
