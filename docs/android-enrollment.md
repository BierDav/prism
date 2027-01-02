# Enrolling the phone

Use `android/enroll.py` to install and configure the app over USB.
The examples call a private wrapper `prism-phone-enroll`. Use the script
directly with your own signing and settings files. Run it with `--help`
to see the options. Device Owner mode grants broad administrative
permissions, including managing apps and the always-on VPN. Use
`--no-owner` for an installation without taking that role.

## Site settings

Supply plain strings with `--setting NAME=VALUE` and use
`--setting-file NAME=FILE` for secrets, multiline values and certificates.
For example, to update an installed phone from a trusted host:

```sh
python3 android/enroll.py --settings-only \
  --setting device_name=demo-pixel --setting watch_name=demo-watch \
  --setting-file prism_hosts=private/hosts.txt \
  --setting-file prism_ca=private/ca.crt
```

- `prism_hosts` lists private HTTPS origins, one per line, preferred host
  first, e.g. `https://demo-server.netbird.cloud:7414`. Missing or
  malformed lists disable private uploads and health queries. An optional
  `prism_url` overrides only the general API.
- `prism_ca` is the public PEM certificate of the CA for the mesh and T3
  WebView. Omit it for system trust. Never distribute the private key.
- `wake_hosts` lists DNS names and IP addresses, one per line. Only
  NetBird addresses receive shell wake packets.
- Set `assistant_url`, `assistant_api_key` and `assistant_model` together.
  The optional `decision_url` points to the System One proxy origin. On the
  same host as `assistant_url`, requests carry `assistant_api_key`.
  Without it, requests needing classification fall through to the next tier.
- Set `telemetry_url` and `telemetry_password` to send metrics. To enable
  Sentry at next startup, for crashes and the app's log, set `sentry_dsn`. The
  phone shares it with its watch.
- Device names default to `phone` and `watch`. Set them explicitly before
  enrollment. App restriction and exemption lists default to empty.

For an upgrade, deploy the host daemon first, publish signed settings bundles
for the existing device name, then update the app. Preserve the device name in
USB provisioning. Devices without `settings_key` / `settings_signer` need a
direct USB settings refresh.

## Enrollment sources

Where things come from:

| What | First time | Later |
| --- | --- | --- |
| The APK (the phone's own, `android/variants.py`) | `prism-phone-enroll` over USB (demo-mb) | [GitHub Releases](android-updates.md) with signed patches or full APKs on pushes to `main` and nightly APKs |
| Settings and secrets | `prism-phone-enroll` writes them through adb's stdin | Signed and encrypted settings bundles (`PUT /v1/android/settings` uploaded by fleet's `android-publish --settings-only` to every host, fetched by the phone over private HTTPS `GET /v1/android/settings`); `prism-phone-enroll --settings-only` still works |
| Prism's data | `prism_hosts`, `prism_ca` and `upload_token`, written with the settings | Authenticated HTTP (`POST /v1/device/api` and `/v1/threads/*`) against the Prism hosts |
| NetBird setup key, `prism_url`, `settings_key`, `settings_signer`, `remote_buttons` | `prism-phone-enroll` only | — |

Prism's alerts, agents, questions and approvals are served by the Prism hosts
over authenticated HTTP (`POST /v1/device/api`, `docs/prism-api.md`), with
`prism_hosts`, `prism_ca` and per-device `upload_token` (`prism token --device
demo-pixel`).

Prism stores provisioned settings in private app preferences. Keep the
configuration and secret files outside your public source tree.
`docs/prism-api.md` ("The Android app") has the endpoints. For Prism MCP
(`https://<host>.netbird.cloud:7414/mcp`, docs/prism-mcp.md), `POST /v1/device/api`,
`GET /v1/android/settings`, and staging assistant follow-up pictures, give the
phone a per-device `upload_token` minted with `prism token --device demo-pixel`
(never the telemetry password). Settings updates travel in AES-256-GCM bundles
signed with the publisher's P-256 key (`settings_signer`) and encrypted to the
phone's `settings_key`, so hosts store only ciphertext and cannot read device
secrets. Hosts accept `upload_token` only while `demo-pixel` is in their
config's `devices`: removing the device revokes it once the `prism host`s
restart with the new config (they read it once at start). A host with an empty
`devices` refuses all device requests. Screen capture exclusions for password
managers and banking apps default on the phone and can be edited in Phone ›
Screen privacy.

## Enrolling a phone

Android makes an app the Device Owner over adb only while no account is on
the phone. A phone with another Device Owner (an MDM's agent) needs a factory
reset first, because no other app can take the role over.

Before you start:

- fleet is deployed on demo-mb (`prism-phone-enroll` exists), and CI has
  published the current version (the latest "Android APK" run on `main`
  passed its publish job).
- `sops/android-mdm/netbird-setup-key.yaml` (key `setup-key`) in fleet holds
  an **unused** one-time NetBird setup key that puts the peer in the
  **Developers** group (the "Devs to Demo Server Nodes" policy connects it to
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
3. Turn on Developer options and USB debugging. Plug the phone into demo-mb
   and allow it.
4. On demo-mb, run `prism-phone-enroll`. It checks that no other app is the
   Device Owner and that there are no accounts, and stops before changing
   anything if either check fails. It then:
   - installs Prism (signed with the release key);
   - runs `dpm set-device-owner at.quickme.prism/.DeviceAdmin`;
   - writes the settings and checks every value arrived (by hash);
   - prints Prism's status, with NetBird.
5. Wait about a minute for NetBird to join, then run
   `prism-phone-enroll --settings-only` again. It prints the NetBird IP.
   "Connected, 0 peers" means the peer is in no group a policy covers: add it
   to Developers.
6. Server side (selfhosted-platform; an agent can do it):
   - `manifests/alerting/prism-config.json` names the phone under `devices`
     (`demo-pixel`);
   - the NetBird IP replaces the old one in
     `manifests/cliproxy/admin-access.yaml` and in shizuku-bootstrap's
     config (the phone's address and its policies).
7. Open Prism. Its host client connects to `prism_hosts` (the Phone tab shows
   the host client status), and under Device it shows "Owner: Prism is the
   Device Owner".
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
     demo-pixel` or `phone-adb` (`phone-adb shell`, `phone-adb logcat`,
     `phone-adb install x.apk`, `phone-adb status`), through `prism host`'s
     adb server on their host. Per-host `adb connect
     demo-pixel.netbird.cloud:5555` is no longer the way; if the phone asks
     to allow another computer's key, deny it.
   After every reboot the owner only unlocks the phone once on an allowed
   Wi-Fi with NetBird up; the hosts do the rest. A phone that reboots on
   cellular has no adb until then. Prism keeps adb authorizations from
   expiring.
9. Add the accounts back. USB debugging can be turned off (Wireless
   debugging stays on).

## Rotating a setting

Change the secret in sops (or the value in `hosts/david-pixel/default.nix`) and
push fleet. Its settings publisher (`android-publish --settings-only`) signs
and encrypts a new revision and uploads the exact same bundle to every host
(`PUT /v1/android/settings`); the phone fetches `GET /v1/android/settings` from
its configured hosts when `app.settings` wakes it or on refresh, verifies the
P-256 signature against `settings_signer`, decrypts with `settings_key`, and
applies the highest strictly newer revision. With the phone on USB,
`prism-phone-enroll --settings-only` does the same directly, and is the only
way to change enrollment-only keys (`settings_key`, `settings_signer`,
`prism_url`, `netbird_setup_key`, `netbird_management_url`, `remote_buttons`).

A TV (`--serial <ip>:5555`) only updates Prism and receives its plain settings
over adb.

## Enrolling the watch

The owner's watch (`demo-watch`, a Pixel Watch on Wear OS) runs Prism's code
(`android/src/at/quickme/prism/watch/`) in an APK of its own, about 6 MB:
32-bit, without NetBird's and `prism-client`'s libraries (`android/variants.py`).
It can't have a Device Owner, because its setup adds accounts. The phone is its
hub: the watch gets no direct host client, no relay connection of its own and
no NetBird. It shows the phone's approvals and questions, its button opens
Prism's assistant, and it sends its battery metrics to the phone.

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
   `pm enable`), so the watch's button opens Prism's assistant.
3. Pair the cluster's adb key: in Prism on the watch, "Pair with the
   cluster", then Wireless debugging › Pair new device, and leave the code
   on the watch's screen: Prism on the phone asks for it in a notification
   ("Type the watch's pairing code"). The cluster reaches the watch through the
   phone (`demo-pixel` ports 5557-5558 on its NetBird address,
   `AdbBridge.kt`) over wireless debugging and starts the shell server there
   (battery stats per app). While that server runs, adb works without Wi-Fi
   too, through the server's own endpoint (`android/shizuku/README.md`, "The
   watch"). After a reboot the watch turns Wi-Fi on for up to
   10 minutes (at the start, and while it charges) until the cluster has done
   that again. Agents reach it
   as `adb -s demo-watch` (fleet's adb, through shizuku-bootstrap's container
   "watch").

## Giving the role up

"Release…" under Phone tab › Owner ends the role for good. After
that, Prism is an ordinary app: updates need a tap, and it can be
uninstalled. Only another enrollment brings the role back.
