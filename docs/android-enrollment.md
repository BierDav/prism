# Enrolling the phone

The owner's phone (`david-pixel`) runs Prism as its **Device Owner**: there is
no MDM and no second app. Prism uses the role only for itself (`android/src/…/Dpc.kt`).
It grants its own runtime permissions, makes its NetBird the always-on VPN
once (without lockdown), and installs its own updates without a tap. It sets
no policies or restrictions. It can't wipe, lock or locate the phone, and the
phone stays a normal personal phone.

Where things come from:

| What | First time | Later |
| --- | --- | --- |
| The APK (the phone's own, `android/variants.py`) | `prism-phone-enroll` over USB (david-mb) | The Prism workers (`GET /v1/android/release?package=at.quickme.prism.phone`), published by CI on every push to `main` (`.github/workflows/android.yaml`); only what changed is downloaded |
| Settings and secrets | `prism-phone-enroll` writes them through adb's stdin | The phone's replica (`android.settings.david-pixel`, which the workers keep from `PUT /v1/android/settings`), uploaded by fleet (`android-publish --settings-only`); `prism-phone-enroll --settings-only` still works |
| Prism's data | `rocky_provisioning` and `rocky_peers`, written with the settings | The phone's own Rocky replica, synced with the workers |
| NetBird setup key, `prism_url`, `rocky_provisioning`, `rocky_peers` | `prism-phone-enroll` only | — |

Prism's alerts, agents, questions and approvals are the phone's own replica of
Prism's Rocky database (docs/prism-api.md, "Identity and enrollment"):
`rocky_provisioning` is the phone's provisioning (`prism-worker provision
david-pixel`, a secret in sops) and `rocky_peers` the hosts' and/or workers'
contacts (one per line). The phone only dials; no worker or host needs a
contact for it (an old `127.0.0.1:9` entry in `PEERS` is skipped).

Every value comes from fleet (`hosts/prism-phone.nix` and sops). None is ever
on a command line, in logcat or in a file on the phone.
`docs/prism-api.md` ("The Android app") has the endpoints. For Prism MCP
(`https://prism.quickme.at/mcp`, docs/prism-mcp.md) and staging assistant
follow-up pictures on the workers, give the phone a per-device
`upload_token` minted with `prism token --device david-pixel` (never the
telemetry password). It reaches the phone through the replicated
`android.settings.david-pixel` row, so anyone who can read Rocky's `settings`
can read it, and the workers accept it only while `david-pixel` is in their
config's `devices`: removing the device revokes it once the workers and
`prism host`s restart or roll out with the new config (they read it once at
start). A worker or host with an empty `devices` refuses all device uploads. Screen capture exclusions for password managers and
banking apps default on the phone and can be edited in Phone › Screen privacy.

## Enrolling a phone

Android makes an app the Device Owner over adb only while no account is on
the phone. A phone with another Device Owner (an MDM's agent) needs a factory
reset first, because no other app can take the role over.

Before you start:

- fleet is deployed on david-mb (`prism-phone-enroll` exists), and CI has
  published the current version (the latest "Android APK" run on `main`
  passed its publish job).
- `sops/android-mdm/netbird-setup-key.yaml` (key `setup-key`) in fleet holds
  an **unused** one-time NetBird setup key that puts the peer in the
  **Developers** group (the "Devs to David Server Nodes" policy connects it to
  the cluster nodes). In the NetBird dashboard, delete the phone's old peer.
- The phone is on **Wi-Fi**. On mobile data, large packets can be dropped
  silently (seen on the owner's carrier: nothing above about 1,100 bytes), and
  NetBird's TLS login then times out.
- If the phone will be reset: a fresh Google One backup (Settings › System ›
  Backup › Back up now). Make sure authenticator apps and chats are exported
  or backed up by their own apps.

Steps:

1. *(Reset only)* Factory reset (Settings › System › Reset options › Erase all
   data). In the setup wizard, sign in to Google and restore from the backup.
2. Remove every account (Settings › Passwords, passkeys & accounts), Google
   included. Accounts are needed only for the restore.
3. Turn on Developer options and USB debugging. Plug the phone into david-mb
   and allow it.
4. On david-mb, run `prism-phone-enroll`. It checks that no other app is the
   Device Owner and that there are no accounts, and stops before changing
   anything if either check fails. It then:
   - installs Prism (signed with the release key);
   - runs `dpm set-device-owner at.quickme.prism/.DeviceAdmin`;
   - writes the settings and checks every value arrived (by hash);
   - prints Prism's status, with the phone's device key and NetBird.
5. Wait about a minute for NetBird to join, then run
   `prism-phone-enroll --settings-only` again. It prints the NetBird IP.
   "Connected, 0 peers" means the peer is in no group a policy covers: add it
   to Developers.
6. Server side (selfhosted-platform; an agent can do it):
   - the device key goes into `manifests/alerting/prism-config.json` as
     `devices.david-pixel.key` (the workers check approvals with it);
   - the NetBird IP replaces the old one in
     `manifests/cliproxy/admin-access.yaml` and in shizuku-bootstrap's
     config (the phone's address and its policies).
7. Open Prism. Its replica opens and syncs (the Phone tab shows "replica
   open"), and the main screen shows "Owner: Prism is the Device Owner". "Check for updates" says "up to date".
8. Shell access (`android/shizuku/README.md`), once; a reset phone no longer
   trusts the hosts' adb key, and until it is paired again
   `phone-adb status` says the phone has no transport:
   - Developer options › Wireless debugging: on, on the home Wi-Fi, and tick
     "Always allow on this network" (Prism turns it back on after every
     boot only on networks allowed this way).
   - Prism › Phone tab › Shell › "Pair with the dev hosts". Settings opens
     at Wireless debugging: tap it, then "Pair device with pairing code",
     and type the six-digit code into Prism's notification ("Enter code",
     from the heads-up or the shade) while the dialog stays open. Prism
     sends the code and the pairing port to the dev hosts, and one of them
     pairs the shared key (`android/shizuku/README.md`, "Pair"). No computer
     is needed; `phone-adb pair <NetBird IP>:<pairing port>` on a dev host
     remains the fallback.
   - Within a minute a host starts the shell server and connects to the
     phone over wireless debugging and on NetBird port 15555 (the shell
     server's own endpoint, the way in on cellular), and "Pair with the
     dev hosts" says "Paired". Phone tab › Shell › "Shell access" says
     "running as uid 2000"; "Test: run id" shows `uid=2000(shell)`. Nothing
     turns on adb over TCP 5555: if `getprop service.adb.tcp.port` says
     5555, reboot the phone.
   - That is the only key to approve: agents use fleet's `adb -s
     david-pixel` or `phone-adb` (`phone-adb shell`, `phone-adb logcat`,
     `phone-adb install x.apk`, `phone-adb status`), through `prism host`'s
     adb server on their host. Per-host `adb connect
     david-pixel.netbird.cloud:5555` is no longer the way; if the phone asks
     to allow another computer's key, deny it.
   After every reboot the owner only unlocks the phone once on an allowed
   Wi-Fi with NetBird up; the hosts do the rest. A phone that reboots on
   cellular has no adb until then. Prism keeps adb authorizations from
   expiring.
9. Add the accounts back. USB debugging can be turned off (Wireless
   debugging stays on).

## Rotating a setting

Change the secret in sops (or the value in `hosts/prism-phone.nix`) and push
fleet. Its settings upload (`android-publish --settings-only`) puts them on the
workers, which keep them in the replicated `settings` table; the phone reads
them from its replica when the leader pushes `app.settings` or the replica
syncs them. With the phone on USB, `prism-phone-enroll --settings-only` does
the same without the workers, and is the only way to change
`rocky_provisioning` or `rocky_peers` (which reopen the replica).

A TV (`--serial <ip>:5555`) gets no `rocky_provisioning`: every replica
holds all of Prism's data, and a TV only updates Prism.

## Enrolling the watch

The owner's watch (`david-watch`, a Pixel Watch on Wear OS) runs Prism's code
(`android/src/at/quickme/prism/watch/`) in an APK of its own, about 6 MB:
32-bit, without NetBird's and Rocky's libraries (`android/variants.py`). It can't have a Device Owner, because
its setup adds accounts. The phone is its hub: the watch gets no Rocky
replica, no relay connection of its own and no NetBird. It shows the
phone's approvals and questions, its button opens Prism's assistant, and it
sends its battery metrics to the phone.

1. On the watch, turn on Developer options and Wireless debugging (on Wi-Fi,
   with "Always allow on this network"), and pair this Mac's adb with it
   (`adb pair <ip>:<port>`, then `adb connect <ip>:<port>`).
2. Run `prism-phone-enroll --watch --serial <ip>:<port>` (enroll.py
   `--watch`), with no settings: the phone hands the watch its relay
   settings and its name over the Data Layer. This installs Prism as its own
   installer, so its updates need no tap. The watch updates only while it
   charges, from the workers' `at.quickme.prism.watch` channel (through the
   phone's Bluetooth when it has no Wi-Fi), and downloads only what changed
   since its installed version (`ApkDelta.kt`). It also grants what the Device Owner grants on the phone: DUMP,
   WRITE_SECURE_SETTINGS, the microphone and notifications. It also puts Prism
   on the battery allowlist and turns Gemini off for the owner
   (`pm disable-user com.google.android.wearable.assistant`, undone with
   `pm enable`), so the watch's button opens Prism's assistant. It prints
   the watch's key.
3. Put that key in selfhosted-platform's `prism-config.json` as
   `devices.david-watch.key`. The watch signs its approvals with it (a
   StrongBox key, usable only while the watch is unlocked, i.e. on the
   wrist), and the phone hands them to the workers as `david-watch`.
4. Pair the cluster's adb key: in Prism on the watch, "Pair with the
   cluster", then Wireless debugging › Pair new device, and leave the code
   on the watch's screen: Prism on the phone asks for it in a notification
   ("Type the watch's pairing code"). The cluster reaches the watch through the
   phone (`david-pixel` ports 5557-5558 on its NetBird address,
   `AdbBridge.kt`) over wireless debugging and starts the shell server there
   (battery stats per app). While that server runs, adb works without Wi-Fi
   too, through the server's own endpoint (`android/shizuku/README.md`, "The
   watch"). After a reboot or an update of Prism the watch turns Wi-Fi on for up to
   10 minutes (at the start, and while it charges) until the cluster has done
   that again. Agents reach it
   as `adb -s david-watch` (fleet's adb, through shizuku-bootstrap's container
   "watch").

## Giving the role up

The main screen's "Release device owner…" ends the role for good. After
that, Prism is an ordinary app: updates need a tap, and it can be
uninstalled. Only another enrollment brings the role back.
