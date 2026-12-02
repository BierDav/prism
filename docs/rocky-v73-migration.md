# Rollout: Rocky beta.25 (replica format v73)

Rocky beta.25 writes replica files in format v73 and can't open v72 files (`UnsupportedGeneration`). The row (21) and checkpoint (22) wire formats are unchanged, so v72 and beta.25 devices sync with each other. Every Prism replica rejoins with a fresh file, one device at a time.

This rollout also fixes `prism-worker-0`, whose v72 replica lost its `node_author` credential on 2026-12-01 and has rejected local writes since. Linking a new owner device gives pod 0 a fresh node key with a valid `node_author` on the followed tip (`confirm_link` and `answer_link` sign from the vault's identity/node keys and do not require `node_author`).

## Accepted loss windows and recovery posture

This rollout **does not aim for provable zero-loss**. The following seconds-wide windows are accepted:
- a write committed on a retiring pod between its last sync check and its stop;
- anything the phone, a Mac, or a `prism host` wrote that the wipe at re-enrollment drops;
- an incomplete sync that the best-effort catch-up check didn't notice.

To keep those recoverable, **this rollout keeps every old replica, every backup, and every old identity**:
- no backup deletion;
- no `Departed` revocation, no demotion of old persons, and no unlink of old nodes during this rollout.

Cleanup is a separate, later phase ([After a few weeks](#after-a-few-weeks)), not part of this rollout.

The catch-up checks (`link-owner`, `--catch-up`, `GET /v1/rocky/sync`, `settled`) are **best-effort gates**, not completeness proofs.

## Order at a glance

| Step | When | What |
| --- | --- | --- |
| Before | any time | Hold `fleet-prism` and `ANDROID_PUBLISH_PAUSED`, record inventory, back up root key. |
| 1 | before merge | Build PR head image (`$head`); stage pod 0's new owner device with it. |
| 2 | right after merge | Verify merged image, run catch-up with `$head`, delete pod 0. Ends the incident. |
| 3 | after step 2 | Pods 2 and 1 rejoin one at a time; promote new worker persons (no demotions). |
| 4 | right after step 3 | One fleet Gitea PR: new pin, invitations, contacts. Deploy, enroll phone, promote new host persons (no demotions), release holds. |
| 5 | once all run beta.25 | Remove `OnDelete` from `deploy/worker.yaml`. |
| Later | after a few weeks | Separate cleanup: demote old admins, unlink old nodes, delete backups. |

Between step 3 and step 4, the phone, Macs, and `prism host`s can't sync (all three workers have new nodes). Prepare step 4's fleet branch during step 3 so this gap is minutes.

## Before

All `kubectl` commands use the `fleet` context (`kubectl config use-context fleet`). `PRISM` is your reviewed Prism checkout, `FLEET` is a fleet checkout with your sops key, and `W=~/prism-v73` holds this rollout's notes.

### Tools

```sh
PRISM=/path/to/prism
FLEET=~/AgentWorkspaces/fleet
W=~/prism-v73; mkdir -p "$W"
key=$(kubectl -n monitoring get secret prism-events \
  -o jsonpath='{.data.PRISM_EVENT_KEY}' | base64 -d)
tok="admin:$(printf prism-admin-v1 | openssl dgst -sha256 -hmac "$key" | sed 's/.* //')"
pf() { kubectl -n monitoring port-forward "pod/prism-worker-$1" "1808$1:8080" >/dev/null & }
for n in 0 1 2; do pf $n; done
w() { # w <ordinal> <endpoint> [curl args...]
  local n=$1 endpoint=$2; shift 2
  curl -fsS -H "authorization: Bearer $tok" -H 'content-type: application/json' \
    "http://127.0.0.1:1808$n$endpoint" "$@"
}
contact() { w "$1" /v1/rocky/contact | python3 -c 'import json,sys;print(json.load(sys.stdin)["contact"])'; }
node() {
  contact "$1" | python3 -c 'import base64,json,sys
c=sys.stdin.read().strip().rsplit("/",1)[-1]
print(json.loads(base64.urlsafe_b64decode(c+"="*(-len(c)%4)))["node"])'; }
template() { kubectl -n monitoring get sts prism-worker \
  -o jsonpath='{.spec.template.spec.containers[0].image}' | sed 's/.*@//'; }
running() { kubectl -n monitoring get pods -l app=prism-worker \
  -o jsonpath='{range .items[*]}{.metadata.name} {.status.containerStatuses[0].imageID}{"\n"}{end}'; }
mtok() { echo "$1.$(printf "prism-machine:$1" | openssl dgst -sha256 -hmac "$key" | sed 's/.* //')"; }
report() { curl -fsS -H "authorization: Bearer $(mtok "$1")" -H 'content-type: application/json' \
  -d "{\"check\":\"migration\",\"status\":\"$3\",\"summary\":\"Rocky v73 marker\"}" \
  "http://127.0.0.1:1808$2/v1/events" >/dev/null; }
has() { w "$1" /v1/machines | python3 -c 'import json,sys
sys.exit(0 if sys.argv[1] in [m["name"] for m in json.load(sys.stdin)["machines"]] else 1)' "$2"; }
marker() { # marker <from> <to> (works only after pod 0 swaps and leader numbers alerts)
  local m="rocky-v73-$(openssl rand -hex 4)" i
  report "$m" "$1" failed || return 1
  for i in $(seq 150); do has "$2" "$m" && { echo "$m"; return 0; }; sleep 2; done
  echo "pod $2 doesn't list $m after 5 minutes" >&2; return 1; }
resolve() { report "$1" "$2" ok; }
settled() { # best-effort gate: settled <pod> <node>
  local i
  for i in $(seq 60); do
    w "$1" /v1/rocky/sync 2>/dev/null | python3 -c 'import json,sys
n=sys.argv[1].lower()
sys.exit(0 if any(
  p["node"].lower()==n and p["reconciled"] and not p.get("retryPending")
  and p["pulled"]==0 and p["refusedScopes"]==0 and p["unsyncedScopes"]==0
  for p in json.load(sys.stdin)["pass"]
) else 1)' "$2" && return 0
    sleep 5
  done
  echo "pod $1 never settled with $2 in 5 minutes" >&2; return 1; }
```

Restart `pf <n>` after its pod restarts.

### Hold fleet's prism bot and Android APK publishing

1. **Suspend `fleet-prism`** so hosts don't pick up beta.25 before their new invitations land:

   ```sh
   kubectl --context fleet -n bots patch cronjob fleet-prism --type merge -p '{"spec":{"suspend":true}}'
   kubectl --context fleet -n bots get cronjob fleet-prism -o jsonpath='{.spec.suspend}{"\n"}'
   ```

   Wait until every Job owned by `fleet-prism` has a terminal condition (`Complete` or `Failed`); a Job with no status yet counts as in flight:

   ```sh
   kubectl --context fleet -n bots get jobs -o json | python3 -c 'import json,sys
   def terminal(j):
       return any(c.get("type") in ("Complete","Failed") and c.get("status")=="True"
                  for c in j.get("status",{}).get("conditions",[]))
   def owned(j):
       return any(r.get("kind")=="CronJob" and r.get("name")=="fleet-prism"
                  for r in j["metadata"].get("ownerReferences",[]))
   live=[j["metadata"]["name"] for j in json.load(sys.stdin)["items"]
         if owned(j) and not terminal(j)]
   print("in flight:", live) if live else print("none in flight")'
   ```

   Record fleet's current prism pin (must be from before this merge):

   ```sh
   fleet_pin() { git -C "$FLEET" fetch -q origin && git -C "$FLEET" show origin/main:flake.nix \
     | sed -n 's|.*github\.com/BierDav/prism/archive/\([0-9a-f]\{40\}\)\.tar\.gz.*|\1|p' | head -1; }
   pin_before=$(fleet_pin); echo "$pin_before"
   ```

   (`BotStale` for `fleet-prism` is expected after an hour until step 4 resumes it.)

2. **Pause Android APK publishing** before merging PR #90:

   ```sh
   gh variable set ANDROID_PUBLISH_PAUSED --repo BierDav/prism --body true
   ```

### Record the inventory and check admin headroom

Before step 1 (so the new owner device isn't in it):

```sh
cd "$W"
w 0 /v1/rocky/members > members-v72.json
n0_old=$(node 0) n1_old=$(node 1) n2_old=$(node 2)
printf '%s %s %s\n' "$n0_old" "$n1_old" "$n2_old" > worker-nodes-v72.txt
python3 - <<'PY'
import json
members = json.load(open("members-v72.json"))["members"]
label = lambda m: m.get("label") or ""
admins = [m for m in members if m["admin"]]
print(f"current admins: {len(admins)} (Rocky limit is 32; adding 2 workers + 4 hosts = {len(admins)+6})")
assert len(admins) + 6 <= 32, "would exceed Rocky's 32-admin limit"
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
```

Keep `demote-workers.txt`, `demote-hosts.txt`, and `old-nodes.txt` for the later cleanup.

### Backups and the root key

- **Backups:** Each worker moves its old replica aside as `prism-old-<unix>` on first beta.25 start and never deletes it. After each pod's step, copy `/var/lib/rancher/k3s/storage/*_monitoring_data-prism-worker-N/prism-old-*` to `/var/lib/prism-backup/<date>-prism-worker-N-v72`. Keep all backups until the later cleanup.
- **Root key:** On pod 0's node, locate `prism-root.key` (`ls /var/lib/rancher/k3s/storage/*_monitoring_data-prism-worker-0/prism*/prism-root.key`) and copy it (root-only) to `/var/lib/prism-backup/prism-root.key`, plus a temporary local copy `$ROOT_KEY` where you run `kubectl` (delete `$ROOT_KEY` after step 4).
- Confirm `deploy/worker.yaml` has `updateStrategy: OnDelete`.

## 1. Stage pod 0's new owner device (before merge)

1. **Build the PR head's image** and verify its digest:

   ```sh
   gh workflow run worker.yaml --repo BierDav/prism --ref t3/bump-prism-beta25-fix-pod0
   # 15–45 minutes; then:
   run=$(gh run list --repo BierDav/prism --workflow worker.yaml \
     --branch t3/bump-prism-beta25-fix-pod0 --event workflow_dispatch --limit 1 \
     --json databaseId,headSha,conclusion --jq '.[0]')
   echo "$run"   # conclusion: success, headSha: PR head
   head_tag=$(jq -r '.headSha + "-" + (.databaseId|tostring)' <<<"$run")
   head=$(crane digest "ghcr.io/bierdav/prism-worker:$head_tag")
   echo "$head"  # sha256:…
   ```

2. **Create the ConfigMap** with pod 0's, pod 1's, and pod 2's contacts and every person with a device:

   ```sh
   people=$(python3 -c 'import json;print(" ".join(m["person"] for m in json.load(open("'"$W"'/members-v72.json"))["members"] if m["devices"]))')
   kubectl -n monitoring create configmap prism-link-owner \
     --from-literal=owner="$(contact 0)" --from-literal=people="$people" \
     --from-literal=peer1="$(contact 1)" --from-literal=peer2="$(contact 2)"
   ```

3. **Run `link-owner`** with `$head`:

   ```sh
   kubectl -n monitoring delete job prism-rocky-link-owner --ignore-not-found --wait
   sed "s/sha256:REPLACE_WITH_WORKER_DIGEST/$head/" "$PRISM/deploy/jobs/rocky-link-owner.yaml" \
     | kubectl apply -f -
   kubectl -n monitoring logs -f job/prism-rocky-link-owner
   ```

   Approve within 5 minutes once `w 0 /v1/rocky/link-requests` shows the same device and code:
   `w 0 /v1/rocky/approve-link -d '{"device": "<device>", "code": "<code>"}'`.
4. Wait until it logs `linked: /data/prism-next holds the new owner device…` and completes. Save `n0_new=<device>`.
   - If it fails before approval/members, re-run (`link-owner` starts over; once `prism-linked` is written, `link-owner` refuses to clear `/data/prism-next`).
   - If it fails the best-effort catch-up, the link stands; inspect the last `catching up:` line and re-run only `--catch-up` (step 2.3) with `$head`.
5. Delete the Job; keep the ConfigMap for step 2. Do not invite, link, or unlink anything on pod 0 until after step 2.

## 2. Merge, and pod 0 swaps

One sitting, start to end.

1. **Check holds:** `fleet-prism` suspended and none in flight, `[ "$(fleet_pin)" = "$pin_before" ]`, `ANDROID_PUBLISH_PAUSED` is `true`. Save `v72=$(template)`.
2. **Merge PR #90.** Wait until CI pins the beta.25 image and Argo CD applies it. Verify the pinned digest was built from the merge commit:

   ```sh
   merged=$(gh pr view 90 --repo BierDav/prism --json mergeCommit --jq .mergeCommit.oid)
   b25=$(template)
   rev=$(crane config "ghcr.io/bierdav/prism-worker@$b25" | jq -r '.config.Labels["org.opencontainers.image.revision"]')
   [ "$rev" = "$merged" ] || { echo "digest $b25 revision ($rev) != merge commit ($merged)" >&2; exit 1; }
   running  # all three pods still on $v72
   [ "$(fleet_pin)" = "$pin_before" ]
   ```

3. **Best-effort catch-up (using `$head`, never a beta.21 image) and delete pod 0:**

   ```sh
   kubectl -n monitoring delete job prism-rocky-catch-up --ignore-not-found --wait
   sed -e 's/^  name: prism-rocky-link-owner$/  name: prism-rocky-catch-up/' \
       -e 's/args: \[link-owner, /args: [link-owner, --catch-up, /' \
       -e "s/sha256:REPLACE_WITH_WORKER_DIGEST/$head/" "$PRISM/deploy/jobs/rocky-link-owner.yaml" \
     | kubectl apply -f -
   kubectl -n monitoring wait --for=condition=complete --timeout=6m job/prism-rocky-catch-up \
     && [ "$(template)" = "$b25" ] \
     && kubectl -n monitoring delete pod prism-worker-0
   kubectl -n monitoring logs job/prism-rocky-catch-up | tail -3
   ```

   `catch-up` is bounded to 5 minutes so it exits non-zero and releases `/data/prism-next.lock` if old pod 0 disappears mid-catch-up.
4. **Verify pod 0 on beta.25** (`pf 0` first):
   - Logs `set it aside in /data/prism-old-<unix> and opened the linked owner replica`.
   - `[ "$(node 0)" = "$n0_new" ]`, `blockers []`, `/ready`, no `node author credential missing`, no `numbering alerts failed`.
   - `m=$(marker 0 1) && resolve "$m" 0` and `m=$(marker 1 0) && resolve "$m" 1`.
   - `w 0 /v1/rocky/members` lists every person in `$people`.
   - Back up pod 0's `prism-old-*`.
5. Delete `job/prism-rocky-catch-up` and `configmap/prism-link-owner`.

**If pod 0 refuses to start** (`prism-linked` missing): pin `$v72` again in `deploy/kustomization.yaml`, merge, delete pod 0 so it returns on v72, re-run step 1 with `$b25`, then re-pin `$b25`.

### If a pod is replaced on its own during the rollout

- **Pod 0 replaced mid-catch-up:** replacement pod 0 waits on `/data/prism-next.lock`. Delete the catch-up Job (`kubectl -n monitoring delete job prism-rocky-catch-up`) and pod 0 starts immediately (or wait for the 5-minute deadline).
- **Pod 1 or 2 replaced before pod 0 swaps:** it starts on beta.25, sets its v72 replica aside, and crash-loops until pod 0 swaps. Omit it from `--catch-up` (`-e 's/, \$(PEER1)//'` or `-e 's/, \$(PEER2)//'`; if both 1 and 2 were replaced, omit both — `--catch-up` works with no peer arguments, or skip catch-up and delete pod 0). After pod 0 swaps, delete the crash-looping pod to start it immediately. Back up its first `prism-old-*`.

## 3. Workers 2 and 1 rejoin

One at a time, pod 2 first:

```sh
m2=$(marker 2 0) && settled 0 "$n2_old" && [ "$(template)" = "$b25" ] \
  && kubectl -n monitoring delete pod prism-worker-2
```

Then `pf 2`, wait for `/ready` and `blockers []`, `resolve "$m2" 0`, `n2_new=$(node 2)` (differs from `$n2_old`), back up pod 2's `prism-old-*`.

Repeat for pod 1:

```sh
m1=$(marker 1 0) && settled 0 "$n1_old" && [ "$(template)" = "$b25" ] \
  && kubectl -n monitoring delete pod prism-worker-1
```

Then `pf 1`, wait for `/ready` and `blockers []`, `resolve "$m1" 0`, `n1_new=$(node 1)`, back up pod 1's `prism-old-*`.

**Promote the new worker persons (no demotions):** use a distinct Job and Secret name (`prism-rocky-make-admins-workers` / `prism-rocky-root-workers`) and an empty `demote` file so old persons stay untouched:

```sh
kubectl -n monitoring delete job prism-rocky-make-admins-workers --ignore-not-found \
  --cascade=foreground --wait
sed -e 's/prism-rocky-make-admins/prism-rocky-make-admins-workers/g' \
    -e 's/prism-rocky-root/prism-rocky-root-workers/g' \
    -e "s/sha256:REPLACE_WITH_WORKER_DIGEST/$b25/" "$PRISM/deploy/jobs/rocky-make-admins.yaml" \
  | kubectl apply -f -
uid=$(kubectl -n monitoring get job prism-rocky-make-admins-workers -o jsonpath='{.metadata.uid}')
kubectl -n monitoring create secret generic prism-rocky-root-workers \
  --from-file=root="$ROOT_KEY" --from-literal=demote="" \
  --dry-run=client -o json \
  | jq --arg uid "$uid" '.metadata.ownerReferences = [{"apiVersion": "batch/v1",
      "kind": "Job", "name": "prism-rocky-make-admins-workers", "uid": $uid}]' \
  | kubectl apply -f -
kubectl -n monitoring logs -f job/prism-rocky-make-admins-workers
```

Verify both new worker persons are `promoted` and `demotions` is `[]`.

## 4. Phone, Macs, and `prism host`s: one fleet PR

1. **Check holds:** `[ "$(fleet_pin)" = "$pin_before" ]`, `fleet-prism` suspended, `ANDROID_PUBLISH_PAUSED` is `true`.
2. **Start from a fresh `origin/main` branch in `$FLEET`** (per fleet's Gitea PR workflow in `fleet/AGENTS.md`):

   ```sh
   cd "$FLEET"
   git fetch origin && git checkout -b bump-prism-beta25 origin/main
   ```

3. **Update the pin** and fail loudly if `flake.nix` didn't change or `flake.lock` doesn't match `$merged`:

   ```sh
   cp flake.nix flake.nix.bak
   sed -i '' "s|/prism/archive/$pin_before\.tar\.gz|/prism/archive/$merged.tar.gz|" flake.nix
   ! cmp -s flake.nix flake.nix.bak || { echo "flake.nix pin substitution matched nothing" >&2; exit 1; }
   rm flake.nix.bak
   nix flake update prism
   grep -q "/prism/archive/$merged\.tar\.gz" flake.nix || { echo "flake.nix URL mismatch" >&2; exit 1; }
   jq -e --arg m "$merged" '.nodes.prism.locked.url | contains($m)' flake.lock >/dev/null \
     || { echo "flake.lock does not resolve to $merged" >&2; exit 1; }
   ```

4. **Invitations (from new pod 0, 30-day validity) and contacts:**
   - Macs (`david-mb`, `david-mm-linz`): `w 0 /v1/rocky/invite -d '{"name": "<host>", "validForSeconds": 2592000}'` → `rocky-provisioning` in `sops/prism/<host>.yaml`.
   - Phone (`david-pixel`): same → `sops/prism-rocky.yaml`.
   - `prism host`s (`david-mb`, `david-mm-linz`, `david-server`, `david-tp`): `python3 -I traits/prism-host/invite.py --force david-mb david-mm-linz david-server david-tp`.
   - Contacts (after step 3): update `traits/prism/rocky-peers.nix` with `$(contact 0)`, `$(contact 1)`, `$(contact 2)`, and update `PEERS` in selfhosted-platform's `prism-worker` Sealed Secret.
5. **Preserve each host's and Mac's replica, then stop it** (best-effort `settled 0 <old node>` per `prism host` first):
   - Linux (`david-server`, `david-tp`): `sudo systemctl stop prism-host && sudo cp -a /var/lib/prism-host/replica /var/lib/prism-host/replica-v72`
   - Mac (`david-mb`, `david-mm-linz`):
     - `launchctl bootout gui/$(id -u)/org.nix-community.home.prism-host && cp -a ~/Library/Application\ Support/prism-host/replica ~/Library/Application\ Support/prism-host/replica-v72`
     - `launchctl bootout gui/$(id -u)/org.nix-community.home.prism && cp -a ~/Library/Application\ Support/Prism/rocky ~/Library/Application\ Support/Prism/rocky-v72`
6. **Land the fleet PR:** commit (`git add -A`), push `bump-prism-beta25`, open the Gitea PR, run `fleet-check` (on Mac and a Linux dev host), and squash-merge.
   - Merging to fleet `main` triggers fleet's Gitea `android-settings` workflow, which publishes the phone's new settings.
7. **Deploy hosts and Macs:**
   - Macs (`david-mb`, `david-mm-linz`): run `fleet-deploy`, then restart both agents so they pick up sops secrets:
     `launchctl kickstart -k gui/$(id -u)/org.nix-community.home.prism` and `launchctl kickstart -k gui/$(id -u)/org.nix-community.home.prism-host`.
   - Linux (`david-server`, `david-tp`): run `fleet-deploy` (or wait for their timers).
8. **Release Android APK publishing and enroll the phone:**
   - Unset the pause variable so Prism's GitHub workflow publishes the beta.25 APK (trigger it if needed):
     ```sh
     gh variable delete ANDROID_PUBLISH_PAUSED --repo BierDav/prism
     ```
   - Once the phone has the beta.25 APK and `android-settings` has published, run `prism-phone-enroll --settings-only` on `david-mb` (after `david-mb` has deployed).
9. **Check:** every `prism-host-replica` check is green; `w 0 /v1/rocky/members` shows new nodes for every device.
10. **Promote the new host persons (no demotions):** use a distinct Job and Secret name (`prism-rocky-make-admins-hosts` / `prism-rocky-root-hosts`):

    ```sh
    kubectl -n monitoring delete job prism-rocky-make-admins-hosts --ignore-not-found \
      --cascade=foreground --wait
    sed -e 's/prism-rocky-make-admins/prism-rocky-make-admins-hosts/g' \
        -e 's/prism-rocky-root/prism-rocky-root-hosts/g' \
        -e "s/sha256:REPLACE_WITH_WORKER_DIGEST/$b25/" "$PRISM/deploy/jobs/rocky-make-admins.yaml" \
      | kubectl apply -f -
    uid=$(kubectl -n monitoring get job prism-rocky-make-admins-hosts -o jsonpath='{.metadata.uid}')
    kubectl -n monitoring create secret generic prism-rocky-root-hosts \
      --from-file=root="$ROOT_KEY" --from-literal=demote="" \
      --dry-run=client -o json \
      | jq --arg uid "$uid" '.metadata.ownerReferences = [{"apiVersion": "batch/v1",
          "kind": "Job", "name": "prism-rocky-make-admins-hosts", "uid": $uid}]' \
      | kubectl apply -f -
    kubectl -n monitoring logs -f job/prism-rocky-make-admins-hosts
    ```

    Delete the temporary local `$ROOT_KEY` copy.
11. **Resume `fleet-prism`:**
    `kubectl --context fleet -n bots patch cronjob fleet-prism --type merge -p '{"spec":{"suspend":false}}'`.

## 5. Finish the rollout

- Remove the `updateStrategy` block from `deploy/worker.yaml` and merge (all pods already run `$b25`, so nothing restarts).
- Confirm every worker has `blockers []` and `prism-worker-0` no longer logs `node author credential missing`.

---

## After a few weeks (not part of this rollout)

Once the beta.25 cluster has run cleanly for a few weeks and you are certain nothing needs to be recovered from the v72 replicas:

> **Warning:** Demoting an admin (`Departed` revocation) cuts from the revoking replica's known history (Rocky beta.25 `crates/rocky-sdk/src/node.rs` ~L1088-1139). Only run this cleanup once every kept device has synced through the new cluster and you no longer need any old identity's history.

1. **Demote old worker and host admins** using `deploy/jobs/rocky-make-admins.yaml` with `--from-file=demote="$W/demote-workers.txt"` and then `--from-file=demote="$W/demote-hosts.txt"` (distinct Job/Secret names).
2. **Unlink remaining old nodes** (pod 0's old owner device, phone, Macs, leftover v71 nodes):

   ```sh
   w 0 /v1/rocky/members > "$W/members-after.json"
   nodes=$(python3 - "$W/old-nodes.txt" "$W/members-after.json" <<'PY'
   import json, sys
   old = [l.split("#")[0].strip().lower() for l in open(sys.argv[1]) if l.split("#")[0].strip()]
   listed = {d["node"].lower() for m in json.load(open(sys.argv[2]))["members"] for d in m["devices"]}
   print(json.dumps([n for n in old if n in listed]))
   PY
   )
   w 0 /v1/rocky/unlink -d "{\"nodes\": $nodes}"
   ```

3. **Delete old backups** (`prism-old-*`, `/var/lib/prism-backup/*-v72`, hosts' `replica-v72`, Macs' `rocky-v72`, and `/data/prism-next.lock`). **Keep `/var/lib/prism-backup/prism-root.key`.**
