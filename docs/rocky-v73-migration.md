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
  the v72 pod 0 still runs, and keeps it in `/data/prism-next`. It then
  **catches up** (below). On its next start on beta.25, pod 0 sets its old
  replica aside as `/data/prism-old-<unix>` and swaps the linked one in.
  Without a linked replica, pod 0 refuses to start rather than create a new
  database. A swap that a stop cut short finishes on the next start.
- **Workers 1 and 2** do it themselves (`worker/src/provision.rs`, `open`).
  On `OldReplica` they set the old directory aside and auto-join pod 0, now
  the new owner device, as new nodes.
- **The phone, the Macs and every `prism host`** need new invitations, and
  new contacts, all in one fleet revision with the new prism pin (step 4).
- **App releases** (`/data/prism/android`) move back from the set-aside
  directory once the new replica opens.
- **Checkpoints**: Rocky reports a rejoined worker's checkpoints that the
  replica's list doesn't hold yet as `UnlistedCheckpoint`, and leaves the
  decision to the application. Pod 0 (the admin) approves those signed by
  a current member's device on every status tick (logged as
  `approved members' checkpoints […]`). An unknown signer stays blocked.

**Catching up, the check that pod 0 holds nothing the others lack.**
Pod 0's own writes have been rejected since 2026-12-01, but rows other
devices synced to it are another matter: a host that synced only to pod 0
and went offline left them on pod 0 alone. `link-owner` therefore runs Rocky
sync passes with pod 0's old device and with pods 1 and 2 (it speaks to all
three) and reads each pass's per-peer report (`PrismClient::sync_pass`):

1. an exchange with pod 0's old device that completed, synced every scope
   and **pulled nothing**: the new owner device holds everything the old one
   holds;
2. then, in a later pass, an exchange with pods 1 and 2 that completed,
   synced every scope they take, and **pushed nothing**: they hold
   everything the new device holds, so everything pod 0's old device held
   at its exchange.

Rows only accumulate, so the order makes the chain hold. A pass with pod
0's old device that pulls something starts the check over. What reaches pod
0's old device after its exchange isn't covered, so `link-owner --catch-up`
runs the same check again right before pod 0 stops (step 2).

The beta.25 workers serve the same per-peer report:
`GET /v1/rocky/sync` runs one pass and answers, per peer, `reconciled`,
`pulled`, `pushed`, `refusedScopes` and `unsyncedScopes`, and every known
peer's `lastExchange`. A completed exchange with node X that pulled nothing
and synced every scope means this worker holds everything X held then. The
runbook uses it before each retired replica stops (`settled`, below).

**Pod 0 is the leader while it is broken.** Leader eligibility only probes
reads, so the broken pod 0 kept the lease. Since 2026-12-01 its leader
work has failed on every tick: alert numbering, hosts' pending pushes, and
release pushes. Webhook deliveries that land on pod 0 fail too, and
Alertmanager retries them. Host events written on pods 1 and 2 replicate,
but nobody numbers them, so `/v1/machines` doesn't list them. Two
consequences:
- No marker can be checked before pod 0 swaps (step 2).
- The swap ends the outage. A graceful stop releases the lease
  (`worker/src/lease.rs`, `release`: it clears the holder and sets a
  one-second duration), so pod 1 or 2 takes it within a renew interval and
  numbers the backlog. If the release fails (an API error, or the pod is
  killed after its grace period), the 15-second lease expires and a ready
  worker takes it then. The new pod 0 leads again when it next wins the
  lease.

**What changed since the v72 rollout (`docs/rocky-v72-migration.md`):**
- **Rocky #87** (commit `44f175653`) and **#88** (`94c7a63c7`) were already
  in beta.21, which Prism runs now.
  - #87: a member renews at a certified node of its issuing identity.
    Rocky's tests cover unlinking the old owner device and dead members. So
    the dead nodes can go in step 5, after every kept device has synced
    through the new owner device.
  - #88: a registry stays owed while a peer lacks it or still imports it.
    `link-owner` keeps its `PRISM_LINK_PEOPLE` wait anyway, as a check that
    the roster arrived.
- **`prism host` services** (fleet's `prism-host` trait: david-mb,
  david-mm-linz, david-server, david-tp) have replicas of their own, and
  need their own new invitations (step 4).
- **The root key.** `link-owner` copies the owner's person key, not
  `prism-root.key`. That key stays in the replica that created the
  database. Admin promotion needs it (steps 3 and 4).
- **Admin cleanup.** A rejoined pod or host is a new person under its old
  label, and its old device stays linked until step 5 unlinks it. So
  `make-admins` doesn't see the old person as stale, and Rocky refuses to
  unlink an admin's device. `make-admins` now takes the old persons to
  demote (`demote`), demotes exactly those first (which ends their
  identities), and never promotes a person that a later member with the
  same label replaced.

## Order at a glance

| Step | When | What |
| --- | --- | --- |
| Before | any time | Hold fleet's prism bot and the APK publisher, record the inventory, back up the root key. |
| 1 | before the merge | Build the PR head's image; stage pod 0's new owner device with it; it catches up. |
| 2 | right after the merge | Catch up again, then delete pod 0 at once. Ends the incident. |
| 3 | after step 2 | Pods 2 and 1 rejoin, one at a time; demote their old persons. |
| 4 | right after step 3 | One fleet revision: new pin, invitations, contacts. Deploy, restart, enroll the phone; demote the hosts' old persons; release the holds. |
| 5 | once all devices run beta.25 | Remove `OnDelete`, unlink the old nodes, delete reconciled backups. |

Between step 3 and step 4 the phone, the Macs and the `prism host`s can't
sync: every worker has a new node, and their peer lists name the old ones.
Prepare step 4's fleet commit during step 3 so this gap is minutes.

## Before

All `kubectl` commands use the `fleet` context (`kubectl config
use-context fleet`); the prism workers run in `monitoring`, fleet's bots in
`bots`. `FLEET` is a fleet checkout with your sops key,
`W=~/prism-v73` a working directory for this rollout's notes.

### Tools

From a host with `kubectl` access:

```sh
FLEET=~/AgentWorkspaces/fleet W=~/prism-v73; mkdir -p "$W"
key=$(kubectl -n monitoring get secret prism-events \
  -o jsonpath='{.data.PRISM_EVENT_KEY}' | base64 -d)
tok="admin:$(printf prism-admin-v1 | openssl dgst -sha256 -hmac "$key" | sed 's/.* //')"
pf() { kubectl -n monitoring port-forward "pod/prism-worker-$1" "1808$1:8080" >/dev/null & }
for n in 0 1 2; do pf $n; done
w() { # w <ordinal> <endpoint> [curl args...]: that worker's HTTP API as admin
  local n=$1 endpoint=$2; shift 2
  curl -fsS -H "authorization: Bearer $tok" -H 'content-type: application/json' \
    "http://127.0.0.1:1808$n$endpoint" "$@"
}
contact() { w "$1" /v1/rocky/contact | python3 -c 'import json,sys;print(json.load(sys.stdin)["contact"])'; }
node() { # the node key in pod <ordinal>'s contact
  contact "$1" | python3 -c 'import base64,json,sys
c=sys.stdin.read().strip().rsplit("/",1)[-1]
print(json.loads(base64.urlsafe_b64decode(c+"="*(-len(c)%4)))["node"])'; }
template() { kubectl -n monitoring get sts prism-worker \
  -o jsonpath='{.spec.template.spec.containers[0].image}' | sed 's/.*@//'; }
running() { kubectl -n monitoring get pods -l app=prism-worker \
  -o jsonpath='{range .items[*]}{.metadata.name} {.status.containerStatuses[0].imageID}{"\n"}{end}'; }
```

Restart a port-forward (`pf <n>`) after its pod restarts.

A **marker** is a failing host check under a new machine name, written on
one pod; `marker` returns once another pod lists it. It proves the write
path from one pod to the other works now, and that the destination saw
that one row, not that it holds the whole replica. It is listed only once
the leader numbers it, so markers work only after pod 0 has swapped. Only
a failed report is stored, and it opens a host alert, which `resolve`
closes.

`settled <pod> <node>` asks a beta.25 worker for sync passes until one
shows a completed exchange with `<node>` that pulled nothing, refused
nothing and synced every scope: `<pod>` then holds everything `<node>`
held at that exchange. It fails after 5 minutes.

```sh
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
settled() { # settled <pod> <node>
  local i
  for i in $(seq 60); do
    w "$1" /v1/rocky/sync 2>/dev/null | python3 -c 'import json,sys
n=sys.argv[1].lower()
sys.exit(0 if any(p["node"].lower()==n and p["reconciled"] and p["pulled"]==0
  and p["refusedScopes"]==0 and p["unsyncedScopes"]==0
  for p in json.load(sys.stdin)["pass"]) else 1)' "$2" && return 0
    sleep 5
  done
  echo "pod $1 never pulled nothing from $2 in 5 minutes" >&2; return 1; }
```

### Hold fleet's prism bot

The `fleet-prism` CronJob (selfhosted-platform
`manifests/bots/fleet-bump.yaml`, namespace `bots`) pins fleet's `prism`
input to prism's latest main commit that changes what fleet builds, every
five minutes, and every host then deploys it: the Macs' app and every
`prism host` would open their v72 replicas with beta.25 before their
invitations exist. Worse, if an invitation reached a host before the new
pin, the v72 process would redeem it and save its hash, and beta.25 would
then find a v72 replica under the same hash and fail. So the pin, the
invitations and the contacts land in one fleet revision (step 4), and the
bot stays off until then.

1. Suspend it:

   ```sh
   kubectl --context fleet -n bots patch cronjob fleet-prism --type merge \
     -p '{"spec":{"suspend":true}}'
   kubectl --context fleet -n bots get cronjob fleet-prism -o jsonpath='{.spec.suspend}{"\n"}'
   ```

   It prints `true`. Argo CD's `bots` app (selfhosted-platform
   `apps/bots.yaml`: self-heal, server-side apply) doesn't own
   `spec.suspend`, since the manifest doesn't set it, so the patch stays.
   Check again a few minutes later. If it went back to `false`, add
   `suspend: true` to the `fleet-prism` CronJob in selfhosted-platform's
   manifest and push instead.
2. Wait until no run is in flight. A running one fetches prism's main again
   on each of its retries, so it could still pick up the merge:

   ```sh
   kubectl --context fleet -n bots get jobs -o json | python3 -c 'import json,sys
   a=[j["metadata"]["name"] for j in json.load(sys.stdin)["items"]
      if j["metadata"]["name"].startswith("fleet-prism") and j["status"].get("active")]
   print("in flight:", a) if a else print("none in flight")'
   ```

3. Record fleet's pin. It must be a prism commit from before this merge:

   ```sh
   fleet_pin() { git -C "$FLEET" fetch -q origin && git -C "$FLEET" show origin/main:flake.nix \
     | sed -n 's|.*github\.com/BierDav/prism/archive/\([0-9a-f]\{40\}\)\.tar\.gz.*|\1|p' | head -1; }
   pin_before=$(fleet_pin); echo "$pin_before"
   ```

   Check `[ "$(fleet_pin)" = "$pin_before" ]` again after the merge and at
   the start of step 4. Nobody bumps fleet's prism input by hand until then.

While the bot is suspended, `BotStale` fires for `fleet-prism` after an
hour. Expected until step 4 resumes it.

### Hold the APK publisher

The fleet pin doesn't hold the phone's app. `android-publish` (prism
`android/default.nix`) fetches the APK from the `android-latest` GitHub
release, which the Android workflow replaces on every main push that
touches the Rust crates, this merge included. Fleet runs it on david-mm at
each deploy that changes it and every six hours. On david-mm:

```sh
sudo launchctl disable system/org.nixos.prism-android-publish
sudo launchctl bootout system/org.nixos.prism-android-publish
sudo launchctl print system/org.nixos.prism-android-publish >/dev/null 2>&1 && echo "still loaded"
```

`disable` keeps it from loading again at a reboot. A deploy that changes
the job (a new prism pin, a rotated device secret) loads it again, and both
are held until step 4. Check that it is still out at the start of step 4.

### Record the inventory

Before step 1, so the new owner device isn't in it. Every device listed
now has a v72 (or older) replica, so every one of them is replaced in this
rollout:

```sh
cd "$W"
w 0 /v1/rocky/members > members-v72.json
n0_old=$(node 0) n1_old=$(node 1) n2_old=$(node 2)
printf '%s %s %s\n' "$n0_old" "$n1_old" "$n2_old" > worker-nodes-v72.txt
python3 - <<'PY'
import json
members = json.load(open("members-v72.json"))["members"]
label = lambda m: m.get("label") or ""
def persons(prefix, path):
    with open(path, "w") as f:
        for m in members:
            if not m["owner"] and label(m).startswith(prefix):
                f.write(f'{m["person"]}  # {label(m)} admin={m["admin"]}\n')
persons("prism-worker-", "demote-workers.txt")
persons("prism-host-", "demote-hosts.txt")
with open("old-nodes.txt", "w") as f:
    for m in members:
        for d in m["devices"]:
            f.write(f'{d["node"]}  # {label(m)} {d.get("label") or ""}\n')
PY
wc -l demote-workers.txt demote-hosts.txt old-nodes.txt
```

- `demote-workers.txt`, `demote-hosts.txt`: the persons of the pods and
  `prism host`s that rejoin (never the owner), for `make-admins` in steps 3
  and 4.
- `old-nodes.txt`: every node to unlink in step 5: the three workers', the
  hosts', the phone's, the Macs' and the leftover v71 nodes.
- Look at the files. Each pod and host should appear; the owner's person
  must not be in a `demote-*` file.

Also note each host's old node, for step 4's checks:
`grep prism-host- old-nodes.txt`.

### Backups and the root key

- **Backups.** Each worker moves its replica aside at its first beta.25
  start (`prism-old-<unix>`) and never deletes it. After each pod's step,
  copy its `prism-old-*` directory on the node (local-path:
  `/var/lib/rancher/k3s/storage/*_monitoring_data-prism-worker-N`) to
  `/var/lib/prism-backup/<date>-prism-worker-N-v72`. Check free disk space
  first. Step 5 says when a backup may go.
- **The root key.** On pod 0's node, find the database's root key:
  `ls /var/lib/rancher/k3s/storage/*_monitoring_data-prism-worker-0/prism*/prism-root.key`.
  It may sit in an earlier `prism-old-*`. Copy it, root-only, to
  `/var/lib/prism-backup/prism-root.key`, unless the 24-word phrase is
  already kept somewhere safe. Steps 3 and 4 need it, and step 5 must
  never delete the last copy.
- `deploy/worker.yaml` still has `updateStrategy: OnDelete`.

## 1. Stage pod 0's new owner device (before the merge)

The owner device is linked and caught up before beta.25 goes live, so that
after the merge only the catch-up and pod 0's delete remain: the window in
which a replaced pod 1 or 2 can't rejoin is a minute or two.

1. **Build the PR head's image.** CI's worker workflow builds a branch on
   request and pins only main's builds:

   ```sh
   gh workflow run worker.yaml --repo BierDav/prism --ref t3/bump-prism-beta25-fix-pod0
   # 15–45 minutes; then:
   run=$(gh run list --repo BierDav/prism --workflow worker.yaml \
     --branch t3/bump-prism-beta25-fix-pod0 --event workflow_dispatch --limit 1 \
     --json databaseId,headSha,conclusion --jq '.[0]')
   echo "$run"   # conclusion success, headSha the PR's head
   head=$(crane digest "ghcr.io/bierdav/prism-worker:$(jq -r '.headSha + "-" + (.databaseId|tostring)' <<<"$run")")
   echo "$head"  # sha256:…
   ```

   Its image isn't the one main will pin, but both carry beta.25 and this
   PR's `link-owner`; the replica it prepares is Rocky's v73 either way.
2. **The ConfigMap**, with pod 0's (the owner's) and pods 1's and 2's
   contacts and every person with a device:

   ```sh
   people=$(python3 -c 'import json;print(" ".join(m["person"] for m in json.load(open("'"$W"'/members-v72.json"))["members"] if m["devices"]))')
   kubectl -n monitoring create configmap prism-link-owner \
     --from-literal=owner="$(contact 0)" --from-literal=people="$people" \
     --from-literal=peer1="$(contact 1)" --from-literal=peer2="$(contact 2)"
   ```

3. **Start the Job** with `$head`:

   ```sh
   kubectl -n monitoring delete job prism-rocky-link-owner --ignore-not-found --wait
   sed "s/sha256:REPLACE_WITH_WORKER_DIGEST/$head/" deploy/jobs/rocky-link-owner.yaml \
     | kubectl apply -f -
   kubectl -n monitoring logs -f job/prism-rocky-link-owner
   ```

   It prints `new owner device <device>, code <code>`. Approve it within 5
   minutes (Rocky drops a link request after that, and the Job fails),
   after `w 0 /v1/rocky/link-requests` shows the same device and code:
   `w 0 /v1/rocky/approve-link -d '{"device": "<device>", "code": "<code>"}'`.
4. **Wait for it.** It logs `importing: …` once a minute, then
   `the new owner device holds all <n> members`, `linked as node <device>`,
   `catching up: …` once a minute, `caught up: …` and
   `linked: /data/prism-next holds the new owner device, caught up …`, and
   completes. Save the device: `n0_new=<device>`.
   - A Job that fails before the approval or the members: run it again
     (`link-owner` starts over).
   - A Job that fails the catch-up keeps the link. Its last `catching up:`
     line says, per worker, what the last pass did. Find out why (a worker
     not reachable, a scope that doesn't sync), then run only the catch-up
     again (the step 2 command, with `$head`). Don't merge until one passes.
5. Delete the Job; keep the ConfigMap for step 2.

From here until pod 0 has swapped, don't invite, link or unlink anything
on pod 0, so the staged device misses nothing in the registry.

Nothing changes yet if a pod restarts: the template is still v72, and the
v72 pod 0 opens its own replica and ignores `/data/prism-next`.

## 2. Merge, and pod 0 swaps

One sitting, start to end.

1. **Check the holds.** `fleet-prism` suspended and none in flight,
   `[ "$(fleet_pin)" = "$pin_before" ]`, the publisher not loaded. Save the
   digest the pods run now: `v72=$(template)`.
2. **Merge.** Wait until CI has pinned the beta.25 image and Argo CD has
   applied it: `template` prints a new digest. `b25=$(template)`. `running`
   still shows all three pods on `$v72`. Check
   `[ "$(fleet_pin)" = "$pin_before" ]`.
3. **Catch up and delete pod 0 at once:**

   ```sh
   kubectl -n monitoring delete job prism-rocky-catch-up --ignore-not-found --wait
   sed -e 's/^  name: prism-rocky-link-owner$/  name: prism-rocky-catch-up/' \
       -e 's/args: \[link-owner, /args: [link-owner, --catch-up, /' \
       -e "s/sha256:REPLACE_WITH_WORKER_DIGEST/$b25/" deploy/jobs/rocky-link-owner.yaml \
     | kubectl apply -f -
   kubectl -n monitoring wait --for=condition=complete --timeout=31m job/prism-rocky-catch-up \
     && [ "$(template)" = "$b25" ] \
     && kubectl -n monitoring delete pod prism-worker-0
   kubectl -n monitoring logs job/prism-rocky-catch-up | tail -3
   ```

   The catch-up takes seconds when nothing is missing. If it fails (30
   minutes), `kubectl wait` times out and pod 0 stays: read its last
   `catching up:` line, as in step 1.

   What is accepted: a row that reaches pod 0's old device after its last
   exchange in the catch-up and before it stops (a second or two) and that
   it doesn't relay before it stops stays only in its `prism-old-*`.
   Pod 0's own writes were all rejected, so such a row is another device's,
   which also holds it unless it was wiped since.
4. **Pod 0 restarts on beta.25** and logs

   ```
   prism-worker: This device's replica is from an older Rocky version (…); set it aside in /data/prism-old-<unix> and opened the linked owner replica
   ```

   On stop it releases the lease (or it expires 15 s later), and pod 1 or 2
   takes it (`kubectl -n monitoring get lease prism-worker-leader -o
   jsonpath='{.spec.holderIdentity}'`). Then (`pf 0` first):
   1. `[ "$(node 0)" = "$n0_new" ]`.
   2. `blockers []` in pod 0's log, and `/ready`.
   3. Pod 0 no longer logs `node author credential missing`.
   4. The leader numbers alerts again: no more `numbering alerts failed` in
      any pod's log.
   5. Writes both ways: `m=$(marker 0 1) && resolve "$m" 0`, then
      `m=$(marker 1 0) && resolve "$m" 1`.
   6. `w 0 /v1/rocky/members` lists every person in `$people`.
   7. Back up pod 0's `prism-old-*`.
5. Delete the catch-up Job and the ConfigMap `prism-link-owner`.

**If pod 0 refuses to start** ("…prepare its new replica in
/data/prism-next with `prism-worker link-owner`"), `/data/prism-next/prism-linked`
is missing. Pin `$v72` again in `deploy/kustomization.yaml` and merge (no
pod restarts under OnDelete). Once `template` prints `$v72`, delete pod 0
so that it comes back on v72, run step 1 again with `$b25`, then pin `$b25`
again and repeat this step.

### Pods replaced on their own during the rollout

- **What changes a pod's image.** Under `OnDelete`, only a pod Kubernetes
  creates anew (an eviction, a node drain, a delete) takes the
  StatefulSet's template. A container restart inside an existing pod (a
  crash, the OOM killer, a failed probe) keeps that pod's image.
- **Before the merge** (template `$v72`): a replaced pod comes back on v72.
  Nothing changes; the staged `/data/prism-next` waits.
- **Pod 0 replaced between the merge and its delete:** it starts on
  beta.25. If the catch-up Job has the staged replica open, pod 0 waits for
  it (both hold `/data/prism-next.lock`), then swaps it in. If the catch-up
  hadn't started, the swap happens without it: run step 2.4's checks, and
  keep pod 0's backup (step 5) until you know nothing is missing.
- **Pod 1 or 2 replaced between the merge and pod 0's swap:** it starts on
  beta.25, sets its v72 replica aside and asks the old pod 0 for an
  invitation. Redeeming it writes the registry, which the broken pod 0
  can't, so the join fails and the container restarts (same pod, beta.25).
  Each start sees the join unfinished and asks for a new invitation
  (`provision.rs`, `needs_auto_join`), so once pod 0 has swapped, the next
  start joins through the new owner device. Nothing to do by hand; don't
  move its data directory (a manual `mv` can race a join that is
  succeeding). Meanwhile:
  - It takes no writes. One healthy writer is left; with both 1 and 2
    replaced, none until pod 0 swaps.
  - The catch-up can't reach it. Run the catch-up without it: add
    `-e 's/, \$(PEER1)//'` (pod 1) or `-e 's/, \$(PEER2)//'` (pod 2) to the
    step 2 `sed`.
  - Its first `prism-old-*` holds what it hadn't replicated before it
    stopped. Back it up as in step 3 and keep it (step 5).
  - Its crash-loop backoff grows to 5 minutes; once pod 0 has swapped,
    `kubectl -n monitoring delete pod prism-worker-N` starts it at once.
- **Pod 1 or 2 replaced after pod 0 swapped:** it rejoins through the new
  pod 0 on its own, as in step 3, only without the checks before its stop.
  Back up and keep its `prism-old-*`.

## 3. Workers 2 and 1 rejoin

One at a time, pod 2 first. Pod 2 still takes writes on its v72 replica,
and pod 0 replicates them.

1. Right before deleting it, check that pod 0 holds everything pod 2 holds,
   and delete it only then:

   ```sh
   m2=$(marker 2 0) && settled 0 "$n2_old" && [ "$(template)" = "$b25" ] \
     && kubectl -n monitoring delete pod prism-worker-2
   ```

   It logs

   ```
   prism-worker: This device's replica is from an older Rocky version (…); set it aside in /data/prism-old-<unix> and joining again
   prism-worker: auto-joined http://prism-worker-0.…:8080 as node <new node>, 1 peer(s)
   ```

   and is ready once its import finishes (`/ready`; the startup probe allows
   an hour).
2. `pf 2`. Wait for `blockers []` in its log. `resolve "$m2" 0`.
   `n2_new=$(node 2)`, and check it differs from `$n2_old`.
3. Back up its `prism-old-*`.
4. The same for pod 1: `m1=$(marker 1 0) && settled 0 "$n1_old" && [ "$(template)" = "$b25" ] && kubectl -n monitoring delete pod prism-worker-1`,
   then `pf 1`, `resolve "$m1" 0`, `n1_new=$(node 1)`, back up.

What is accepted: `settled` proves pod 0 held everything pod N held at that
exchange; the marker proves the write path from pod N to pod 0 works. A row
pod N commits after that exchange and before it stops (a webhook or host
report through the Service, or its own background work) is lost if no peer
received it live. On stop the worker drains HTTP and hands over the lease,
but doesn't wait for peers to have its last writes. Rocky syncs commits
live, so the window is about a second. Such a row exists only in pod N's
`prism-old-*` and its backup. Delete the pod at a quiet moment, not while
Alertmanager is firing.

5. **Demote the old worker persons, promote the new ones.** Pods 1 and 2
   joined as new persons; their old persons (`demote-workers.txt`) are
   still admins with a linked device. The make-admins Job with that file
   demotes exactly them first, then promotes the new ones, and never the
   old ones:

   ```sh
   kubectl -n monitoring delete job prism-rocky-make-admins --ignore-not-found \
     --cascade=foreground --wait
   sed "s/sha256:REPLACE_WITH_WORKER_DIGEST/$b25/" deploy/jobs/rocky-make-admins.yaml \
     | kubectl apply -f -
   uid=$(kubectl -n monitoring get job prism-rocky-make-admins -o jsonpath='{.metadata.uid}')
   kubectl -n monitoring create secret generic prism-rocky-root \
     --from-file=root="$ROOT_KEY" --from-file=demote="$W/demote-workers.txt" \
     --dry-run=client -o json \
     | jq --arg uid "$uid" '.metadata.ownerReferences = [{"apiVersion": "batch/v1",
         "kind": "Job", "name": "prism-rocky-make-admins", "uid": $uid}]' \
     | kubectl apply -f -
   kubectl -n monitoring logs -f job/prism-rocky-make-admins
   ```

   `$ROOT_KEY` is a root-only copy of the root key where you run
   `kubectl` (from the node's `/var/lib/prism-backup/prism-root.key`, or
   the phrase kept elsewhere); delete that copy after step 4. The log lists each old person `demoted` (or
   `notAdmin`/`unknownPerson` for one already gone) and the two new ones
   `promoted`; the Job fails on any `refused`. A finished Job of the same
   name starts nothing when applied again: the `delete` above comes first
   every time. Then `w 0 /v1/rocky/members`: the new persons of pods 1 and
   2 are admins. Demoting ends an old person's identity, devices and all,
   once the revocation lands: within a minute the old persons drop out of
   the list.

## 4. Phone, Macs and `prism host`s: one fleet revision

All three workers have new nodes, so every contact changed. The new pin,
the invitations and the contacts go into **one** fleet commit, so no host
sees an invitation without beta.25 or beta.25 without its invitation.

1. **Check the holds:** `[ "$(fleet_pin)" = "$pin_before" ]`, `fleet-prism`
   still suspended, the publisher not loaded.
2. **Prepare the commit** in `$FLEET` (start during step 3; only the
   contacts wait for pods 1 and 2):
   - **The pin**, what `bump-prism.sh` does:

     ```sh
     merged=$(gh pr view 90 --repo BierDav/prism --json mergeCommit --jq .mergeCommit.oid)
     sed -i.bak "s|/prism/archive/$pin_before\.tar\.gz|/prism/archive/$merged.tar.gz|" flake.nix \
       && rm flake.nix.bak && nix flake update prism
     ```

   - **Invitations** from the new pod 0 (never from an old device), each
     valid 30 days:
     - each Mac with the app (david-mb, david-mm-linz):
       `w 0 /v1/rocky/invite -d '{"name": "<host>", "validForSeconds": 2592000}'`
       answers `{invitation, …}`; store `invitation` as `rocky-provisioning`
       in `sops/prism/<host>.yaml` (`sops edit`);
     - the phone: the same with `david-pixel`, stored in
       `sops/prism-rocky.yaml`;
     - every `prism host` (david-mb, david-mm-linz, david-server, david-tp):
       `python3 -I traits/prism-host/invite.py --force <host>...` (it talks
       to pod 0 itself), which writes `sops/prism-host/<host>.yaml`.
   - **Contacts** (after step 3): `traits/prism/rocky-peers.nix` gets
     `$(contact 0)`, `$(contact 1)`, `$(contact 2)`; the phone's
     `rocky_peers` reads the same file.
   - **`PEERS`** in the prism-worker Sealed Secret (selfhosted-platform
     `manifests/secrets`): the same three contacts. Workers read it only at
     start, so it can follow.
3. **Preserve each host's and Mac's replica, then stop it.** A forced
   invitation clears the replica directory before redeeming it
   (`rocky-prism` `open_with`): an invitation that fails then (expired,
   cancelled, pod 0 unreachable) would leave the host with neither replica.
   And a `prism host` that synced only to the old workers may hold rows no
   worker has. So, per `prism host`, as late as possible:
   1. `settled 0 <its old node>` (from `old-nodes.txt`). If it fails, the
      new pod 0 can't reach it, or it holds rows pod 0 lacks: carry on, but
      note the host as unreconciled.
   2. Stop it and copy its replica:
      - Linux (david-server, david-tp): `sudo systemctl stop prism-host && sudo cp -a /var/lib/prism-host/replica /var/lib/prism-host/replica-v72`
      - Mac (david-mb, david-mm-linz), as the owner:
        `launchctl bootout gui/$(id -u)/org.nix-community.home.prism-host && cp -a ~/Library/Application\ Support/prism-host/replica ~/Library/Application\ Support/prism-host/replica-v72`
   3. On each Mac, the app too:
      `launchctl bootout gui/$(id -u)/org.nix-community.home.prism && cp -a ~/Library/Application\ Support/Prism/rocky ~/Library/Application\ Support/Prism/rocky-v72`.
      The app dials out only, so `settled` can't reach it: it synced while
      it ran, and anything it wrote after the old workers stopped (step 3)
      is in the copy.
4. **Commit and push** the pin, the invitations and the contacts together.
   The hosts' deploys (`fleet-deploy`, or their timers) take it from there.
5. **david-mm first:** run `fleet-deploy` there, then start the publisher
   again (the deploy may skip loading a disabled job; `kickstart` runs it
   now). It publishes the beta.25 APK and the phone's new settings:

   ```sh
   sudo launchctl enable system/org.nixos.prism-android-publish
   sudo launchctl print system/org.nixos.prism-android-publish >/dev/null 2>&1 \
     || sudo launchctl bootstrap system /Library/LaunchDaemons/org.nixos.prism-android-publish.plist
   sudo launchctl kickstart system/org.nixos.prism-android-publish
   ```

6. **Each Mac:** run `fleet-deploy`. Fleet may start the app before the new
   provisioning lands (home-manager loads the agent before sops-nix
   installs the secrets: fleet `traits/prism/services/prism.nix`), and a
   replica that failed to open stays failed in that process. So, after the
   deploy has finished, restart it:
   `launchctl kickstart -k gui/$(id -u)/org.nix-community.home.prism`, and
   the same for `org.nix-community.home.prism-host`. The app's log
   (`~/Library/Logs/Prism.log`; `prism host`'s: `~/Library/Logs/prism-host.log`) shows it joining, not "older Rocky
   version".
7. **The phone:** once it runs the new APK, deploy david-mb (`fleet-deploy`)
   before running `prism-phone-enroll --settings-only` there: the wrapper
   is generated from fleet (`hosts/david-pixel/enroll.nix`) and carries the
   sops references of the deployed revision. The new `rocky_provisioning`
   clears the old replica and joins. Anything the phone wrote since step 3
   and hadn't synced is lost with it.
8. **Linux hosts:** `fleet-deploy` on david-server and david-tp (or wait
   for their timers).
9. **Check:** each host's `prism-host-replica` check passes; every device
   shows a new node in `w 0 /v1/rocky/members`: save the new nodes per
   device (`new-nodes.txt`) and check none of them is in `old-nodes.txt`.
10. **Demote the hosts' old persons, promote the new ones:** the make-admins
    Job as in step 3.5, with `--from-file=demote="$W/demote-hosts.txt"`.
11. **Release the holds:**
    `kubectl --context fleet -n bots patch cronjob fleet-prism --type merge -p '{"spec":{"suspend":false}}'`
    (or revert the manifest change, if you made one). `BotStale` clears
    after its next successful run.

## 5. Afterwards

- Remove the `updateStrategy` block from `deploy/worker.yaml` and merge.
  All pods run the template already, so nothing restarts.
- Check that every worker's `SealRebootstrap` blockers clear (pods 1
  and 2 on their own, pod 0 after it approved the checkpoints) and that
  `prism-worker-0` no longer logs `node author credential missing`.
- **Unlink the old nodes.** First check that every kept device runs beta.25
  and has synced through the new owner device: the three workers
  (`blockers []`), every `prism host` (its check green), the phone and the
  Macs (`lastExchange` of their new nodes in `w 0 /v1/rocky/sync` within
  the last minutes). Compare `new-nodes.txt` with `w 0 /v1/rocky/members`:
  every kept device's new node is there. Then unlink, on pod 0, the nodes in
  `old-nodes.txt` that a member still lists:

  ```sh
  w 0 /v1/rocky/members > "$W/members-after.json"
  nodes=$(python3 - "$W/old-nodes.txt" "$W/members-after.json" <<'PY'
  import json, sys
  old = [l.split("#")[0].strip().lower() for l in open(sys.argv[1]) if l.split("#")[0].strip()]
  listed = {d["node"].lower() for m in json.load(open(sys.argv[2]))["members"] for d in m["devices"]}
  print(json.dumps([n for n in old if n in listed]))
  PY
  )
  echo "$nodes"
  w 0 /v1/rocky/unlink -d "{\"nodes\": $nodes}"
  ```

  The old persons demoted in steps 3 and 4 are gone with their devices:
  ending an admin ends its identity, and Rocky refuses to unlink a former
  admin's device by itself, so they are not in the list. What is left: pod
  0's old owner device (the owner's own), the phone's and the Macs' old
  nodes, and the leftover v71 nodes. The answer lists them `unlinked` (or
  `unknown`). The route stops at the first refusal: a refusal for an
  admin's device means a `demote` step missed that person; demote it and
  run this again.
- **Backups go once reconciled, not after a set time.** A set-aside
  replica (`prism-old-*`, its copy in `/var/lib/prism-backup`, a host's
  `replica-v72`, a Mac's `rocky-v72`) may be deleted when its rows are
  known to be on the cluster:
  - pod 0's: its catch-up passed right before the delete (step 2.3);
  - pods 1's and 2's: `settled` passed right before the delete (step 3);
  - a host's: `settled` passed right before it stopped (step 4.3);
  - a Mac's: it ran and synced with the old workers until step 3, and the
    owner finds nothing missing in the new app.

  Keep any other one: a pod replaced on its own, a host whose `settled`
  failed. Only beta.21 can open them (the `$v72` image); they cost disk
  only. Keep the root key: check that
  `/var/lib/prism-backup/prism-root.key`, or the phrase kept elsewhere,
  survives the cleanup. `/data/prism-next.lock` on pod 0's volume can go.
