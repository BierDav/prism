# Shell access: Prism's embedded shell server

Prism runs a shell server of its own as the adb shell user (uid 2000). It is
derived from [Shizuku](https://github.com/RikkaApps/Shizuku) v13.6.0
(`NOTICE`) and speaks **Shizuku's binder interface** (API v13), so apps built
on `rikka.shizuku:api` / `rikka.shizuku:provider` can use it as they would
use Shizuku. No Shizuku app is installed: Prism plays Shizuku's manager and
asks the owner when an app wants the shell.

| Part | Where | What |
|---|---|---|
| Starter | `starter/starter.c`, built by `default.nix` | native executable for arm64 and armv7 (the TV), packaged as `lib/arm64-v8a/` and `lib/armeabi-v7a/libprism_starter.so` (uncompressed, 16 KB aligned, linked with `-z max-page-size=16384`); started over adb, it starts the server |
| Server | `../src/at/quickme/prism/shell/Server.kt` | runs in `app_process` as uid 2000 from Prism's APK (process name `prism_shell`); hands its binder to Prism and to every app that declares Shizuku's permission |
| Protocol | `Protocol.kt` | Shizuku's transaction codes and keys (`moe.shizuku.server.IShizukuService`), plus a few for Prism only |
| User services | `UserServices.kt` | Shizuku's `bindUserService`: an app's own Binder class in a process of its own as uid 2000 |
| API for Prism | `Shell.kt` | `Shell.available()`, `statusText()`, `run(argv…)`, `run(timeoutMs, argv…)`, `property(name)`, `listen/unlisten`, `openSetup(context)`, `askCluster()`, `pairCluster(activity)` |
| Apps | `ShellApps.kt`, `PermissionActivity.kt` | the owner's decisions per package; the prompt |
| Signal | `Signal.kt` | tells the cluster on the relay when the server is down |
| Pairing | `Pairing.kt` | "Pair with the dev hosts": opens Wireless debugging, takes the pairing code in a notification, finds the pairing port and sends both to the dev hosts |
| Hand-over | `ShellProvider.kt` | provider `at.quickme.prism.shell`, reachable only with `INTERACT_ACROSS_USERS_FULL` and callable only by uid 2000 |
| Screen | `ShellActivity.kt` | "Shell access", from the Phone tab's Shell row |
| adb endpoint | `adb/` | adb's device side on NetBird port 15555 (on the watch: loopback, behind the phone's bridge), for the dev hosts' adb when wireless debugging is off (below) |

Android ends the server at every reboot, and Prism can't start it. The
owner's dev hosts start it over adb, through NetBird, whenever Prism reports
it down: `prism host` (`../../worker/src/shizuku.rs`, docs/worker.md, "adb
to the owner's devices") on each host fleet gives the devices' adb key. In
Prism's screens and in this file, "the cluster" means those hosts: they share
one adb key (fleet's `sops/prism-host/adb.yaml`, once the cluster's
shizuku-bootstrap key). Prism makes no adb connection of its own; for pairing
it only hands the hosts the pairing port and code (below), and a host pairs
the shared key.

## TV volume keys

While the TV's [remote button filter](../../docs/remote-buttons.md) is bound,
Android sends volume straight to audio before its repeat timer. The server
watches physical presses locally with `getevent` and sends extra steps after
400 ms. It discards unrelated input and stops on unbind or manager death.
Once the server is running this needs no adb connection.

## Contract with the cluster

### Start

A host runs exactly this command, and only this (plus the check below),
passed as a single argument to `adb -s <phone>:<port> shell` (from an argv
list, not through a local shell; `starter_command` in
`worker/src/shizuku.rs`):

```sh
sh -c 'l=/data/local/tmp/prism-start.lock; if ! mkdir "$l" 2>/dev/null; then if [ $(( $(date +%s) - $(stat -c %Y "$l" 2>/dev/null || echo 0) )) -lt 120 ]; then echo busy; exit 0; fi; rmdir "$l"; mkdir "$l" || exit 1; fi; if pidof prism_shell >/dev/null; then rmdir "$l"; echo running; exit 0; fi; p=$(pm path at.quickme.prism | sed -n "s/^package:\(.*\/base\.apk\)$/\1/p"); unzip -o -p "$p" lib/arm64-v8a/libprism_starter.so > /data/local/tmp/libprism_starter.so && chmod 700 /data/local/tmp/libprism_starter.so && /data/local/tmp/libprism_starter.so; r=$?; rmdir "$l"; exit $r'
```

- Several hosts may get the same `down` and start at once; the starter kills
  an older server, so the command takes the lock directory
  `/data/local/tmp/prism-start.lock` first (`mkdir` is atomic) and prints
  `busy` when another host holds it (a lock older than 2 minutes is stale),
  or `running` when the server runs already.

- The APK does not extract native libraries at install, so the cluster unzips
  `lib/arm64-v8a/libprism_starter.so` (or `armeabi-v7a` on 32-bit) from
  `base.apk` into `/data/local/tmp/` and runs it there. `pm path` names the
  current install dir, so the command survives updates, and the starter finds
  `base.apk` via `pm path` when run outside `<install dir>/lib/`.
- The starter must run as uid 2000. It kills an older `prism_shell`, starts
  `/system/bin/app_process -Djava.class.path=<base.apk> /system/bin
  --nice-name=prism_shell at.quickme.prism.shell.Server` in a new session (it
  outlives the adb session), waits until it has run for 2 s, prints
  `info: prism_shell pid is <pid>` and exits 0.
- Exit codes: 0 started, 3 CLASSPATH, 4 fork, 5 app_process can't start,
  6 not uid 2000, 7 Prism's APK not found, 8 the server exited at once,
  9 an old server can't be killed.
- Check: `pidof prism_shell` (exit 0 = running). A host counts the start
  as done when the starter prints `info: prism_shell pid is <pid>`.
- Each host keeps, on its own adb server (127.0.0.1:5037, so `agent-device`,
  T3's device panel and the agents see the phone as they see a USB device;
  fleet gives it the shared key), one transport, the best there is: wireless
  debugging (adbd over TLS) while the phone has it, else the server's own adb
  endpoint, `<NetBird IP>:15555` (below), which is the way in on cellular.
  Beside wireless debugging 15555 is only probed, so the phone is listed once.
  While the server runs the hosts find wireless debugging's port through it
  (adbd's listening sockets, uid 2000, in `/proc/net/tcp`), and connect only
  to a port that answers adb's CNXN with STLS. A USB connection is there as
  well when the phone is plugged in; fleet's `adb -s demo-pixel` prefers it. Nobody runs `adb tcpip 5555`: plain
  adb on every interface is how the phone caught THost9. If the phone asks to
  allow a computer's key, deny it: the hosts' key is paired, and neither
  wireless debugging nor 15555 asks.
- The server exits by itself when Prism is updated or removed (its APK is
  gone). After an update it leaves a shell behind that waits for its end and
  then runs the command above for the new version (`core/ShellStart.kt`), so an
  update needs no host, no adb and no Wi-Fi. A host that is faster wins the
  lock. A server that ran for less than 30 s leaves none (two that found each
  other outdated would take turns), and if the new one doesn't come up, Prism
  reports it down and a host starts it.

### Signal: relay topic `prism-shell`

On `https://ntfy.example.org`, written only by the phone (its existing relay
user, `relay_token`), read only by the user `shizuku-bootstrap`, whose token
the dev hosts hold (fleet's `sops/prism-host/adb.yaml`).
Body:

```json
{"v":1,"phone":"demo-pixel","state":"down","reason":"boot","wifi":true,"netbird":true,
 "adb_wifi":true,"adb_port":37123,"adb_tcp":null,"app_version":1794537146,"time":1794537999}
```

| Field | Meaning |
|---|---|
| `phone` | the device's name (`device_name`, default `phone`); a host acts only for the devices fleet lists for it |
| `state` | `down`: Prism has no server; `up`: the server handed Prism its binder; `pair`: pair the cluster's key (below) |
| `reason` | `boot`, `updated`, `no-server` (no server within 20 s of Prism's start), `died`, `wifi` (joined a Wi-Fi network), `netbird` (NetBird connected), `port` (found or new wireless-debugging port), `front` (Prism came to the front), `keepalive`, `request` (the owner tapped "Ask the cluster now"); `started` with `up` |
| `wifi` | the phone is on a Wi-Fi network (wireless debugging needs one) |
| `netbird` | an interface has a NetBird address (100.64.0.0/10); `null` if unknown |
| `adb_wifi` | `Settings.Global adb_wifi_enabled`; `null` if Prism may not read it |
| `adb_port` | with `down` and `pair`: wireless debugging's TLS port, from `service.adb.tls.port` if readable, else from mDNS (`_adb-tls-connect._tcp`, this phone's own addresses only, as Shizuku's manager finds it); on the watch from loopback instead (`AdbdPort.kt`: the port that answers adb's CNXN with STLS, looked for only while wireless debugging is on and at most as often as `core/PortSearch.kt` allows), since the Pixel Watch app runs a watch's mDNS on the phone, where Android 17 opens its device picker for it; `null` if unknown (the cluster then scans), and always with `up` |
| `adb_tcp` | `5555` when `service.adb.tcp.port` reads 5555 (through the server when it runs, else SystemProperties or getprop if an app may read it), else `null` |
| `app_version` | Prism's version code |
| `time` | Unix seconds |

- **When**: `down` when the server dies (at once), when no server reached
  Prism within 20 s of its process start, on joining Wi-Fi (after 10 s), when
  NetBird connects, when the port is found or changes, when Prism comes to
  the front (at most every 2 min), on the owner's request, and every 5 min
  while down and the phone has a network (an allow-while-idle alarm); a
  `down` that can't reach the relay is retried every minute. `up` once when
  the server attaches; nothing periodic while up.
- The newest message is the current state. While down, a new message comes
  at least every 5 min (the keepalive); a `down` much older than that means
  the phone is offline.
- **Wake** (for the cluster's nodes; the hosts open the tunnel themselves when
  they connect): just before every `down` (and its retries), Prism sends one UDP
  datagram (5 bytes, port 9) per NetBird address (100.64.0.0/10)
  resolved from `wake_hosts`. List DNS names or literal addresses one
  per line. No packets are sent with an empty list. NetBird's
  lazy connections wake an idle tunnel only from the sending side, so this
  brings the phone↔node tunnels up for the cluster's adb connection. Nothing
  is sent while `up`.
- The message is not signed: it can only make a host try the fixed start
  command against the phone's NetBird IP from fleet's config, on a port that
  answers as adbd's TLS server, or pair the hosts' key there with a code the
  phone shows.
- Nothing goes back to the phone; it learns the outcome from its own `up`.

### Pair: `state` `pair`

Once per phone, and after a reset: the owner taps "Pair with the dev hosts" on
the Shell access screen, as Shizuku's manager pairs on Android 11+
(`Pairing.kt`):

1. Prism turns Wireless debugging on (`WRITE_SECURE_SETTINGS`, on Wi-Fi),
   opens Developer options at Wireless debugging
   (`:settings:fragment_args_key` `toggle_adb_wireless`) and posts a
   notification (channel "Pairing with the dev hosts", high importance) with a
   reply field, "Enter code".
2. The owner taps "Pair device with pairing code". Prism finds the dialog's
   pairing service by mDNS (`_adb-tls-pairing._tcp`, this phone's own
   addresses only) and alerts again ("Type the pairing code"), so the
   notification shows up over the dialog. The owner types the six digits
   into it without leaving the dialog, which would end the code.
3. Prism checks the code (six ASCII digits; spaces and dashes dropped), waits
   up to 15 s for the port if it hasn't found it yet, wakes the relay's
   nodes (as for `down`) and sends

   ```json
   {"v":1,"phone":"demo-pixel","state":"pair","reason":"pair","wifi":true,"netbird":true,
    "adb_wifi":true,"adb_port":37123,"adb_tcp":null,"app_version":1794537146,
    "pair_port":40917,"pair_code":"123456","time":1794537999}
   ```

   with the header `Cache: no`: the relay passes it to the subscriber that is
   connected and keeps no copy, so it is never replayed. The code is never
   logged (Prism logs only `told the dev hosts: pair (pair)`) nor stored; it
   lives in the reply's Intent and in memory until it is sent.
4. Every host with the phone takes it only live and at most 2 minutes old,
   with `pair_port` 1024..65535 and six digits; after a random wait of up to
   2.5 s each runs `adb pair <NetBird IP>:<pair_port>` with the code on stdin.
   The first pairs the shared key and the pairing port closes for the rest.
   Then they connect and start the server as on `down`; the one that paired
   tells Prism through the transport it keeps, as adb's shell user:
   `am broadcast -a at.quickme.prism.shell.PAIRED -p at.quickme.prism`
   (Prism's receiver requires `WRITE_SECURE_SETTINGS`, which apps get only
   from adb). It keeps trying for 90 s.
5. Prism shows "Paired" (screen and notification) when that broadcast comes,
   or a server attaches, after the code went out; the server usually runs
   already, so the broadcast is what tells it. Otherwise "Pairing with the
   dev hosts didn't finish" with "Try again" after 90 s. Without a code for 10 minutes it gives up
   quietly; Cancel on the notification ends it.

For the watch it starts on the watch ("Pair with the cluster") and goes the
same way, but the phone shows the notifications and asks for the code
(`../src/at/quickme/prism/watch/PhonePairing.kt`), since typing it on the
watch would leave the dialog. What the owner types goes to the watch over the
Data Layer, in memory only, and the watch sends the `pair` message. Without the
phone connected, pairing on the watch says so and ends.

ntfy ACL (in selfhosted-platform's ntfy-auth Sealed Secret, maintained by the
owner): the phone's user `write` on `prism-shell`; the user
`shizuku-bootstrap` `read` on `prism-shell` (its token is the hosts').

### The adb endpoint on NetBird (port 15555)

The server also speaks adb's device side itself (`../src/at/quickme/prism/shell/adb/`),
so the hosts' adb servers can `adb connect <NetBird IP>:15555` and agents see an
ordinary device where wireless debugging is off (cellular), while adbd listens
only for wireless debugging and nothing listens on 5555. It is a network-facing shell with uid 2000's rights, so it is
as narrow as adbd's wireless debugging, or narrower:

- **Where**: TCP 15555 on the phone's NetBird address only, never on a wildcard
  address, and only while the address sits on a VPN's tun interface (checked
  every 10 s; a carrier's CGNAT also hands out 100.64.0.0/10). Prism hands the
  server its NetBird address whenever it changes; when NetBird is down the
  endpoint stops listening and ends its connections. Connections must come from
  100.64.0.0/10. The watch has no NetBird: there it listens on 127.0.0.1 only, for
  the phone's bridge ("The watch" below), and takes only loopback connections
  (`AdbAddress.kt` has both rules).
- **Who**: the setting `adb_keys` (fleet's `hosts/demo-pixel/default.nix`,
  pushed by the workers like the other settings): one or more `adbkey.pub` lines:
  the shared key and each dev host's own (the endpoint names no key it wants,
  so adb offers its server's own key).
  Without it the endpoint doesn't listen. A rotation is a settings change; a
  connection whose key is no longer listed ends.
- **How**: as wireless debugging does. The host's CNXN is answered with STLS, and
  nothing else is accepted before TLS (no `AUTH`, no `OPEN`). TLS 1.3, with the
  client certificate adb makes from its key; its public key must be one of
  `adb_keys`. Any other key fails the handshake, without a prompt. Every refusal
  is logged (`adb logcat -s PrismAdb`) with the peer and the key's adb fingerprint.
  The server's own certificate is a P-256 one made at each start (adb doesn't
  check it).
- **Limits**: 4 handshakes at a time, each within 10 s; 4 connections; 64 streams
  per connection; packets of at most 256 KiB (4 KiB before TLS); 16 reverse
  forwards per connection. A malformed packet ends the connection.
  `android/test/AdbWireTest.kt` fuzzes the handshake and the framing.

What it offers (its CNXN advertises `shell_v2,cmd,stat_v2,ls_v2,fixed_push_mkdir`):

| Service | As adbd |
|---|---|
| `shell:` (v1 and shell_v2) | PTY (`-t`, or no command) or raw, stdin, stdout and stderr apart, exit codes, window size; `logcat` and `bugreport` through it |
| `exec:` | raw, stdout and stderr together (`exec-out`, `exec-in`; `adb install` streams through `exec:cmd package install -S`) |
| `sync:` | push (with parent directories and symlinks), pull, `ls`, stat, and their v2 variants; no compression |
| forward | `tcp:<port>` on loopback, `localabstract:`, `localreserved:`, `localfilesystem:` |
| reverse | `reverse:forward` (`tcp:` on 127.0.0.1 only, not every interface as adbd; `localabstract:`), `killforward`, `killforward-all`, `list-forward` |

Not offered, refused at OPEN: jdwp and `track-app` (Android lets only adbd reach
the debugger socket), `root`/`unroot`, `remount`, `reboot`, `sideload`, `abb` and
`abb_exec`, incremental install, `tcpip`/`usb`, `dev:`, `framebuffer:`. Processes
run as uid 2000 in `u:r:shell:s0` with adbd's environment (`HOME=/`,
`TMPDIR=/data/local/tmp`, …), each in a session of its own (toybox `setsid`), which
is hung up (SIGHUP, then SIGKILL after 3 s) when the stream closes. The PTY comes
from `/dev/ptmx` without native code; `stty` sets its window size.

The endpoint runs only while the server does: after a reboot a
host starts the server over wireless debugging, and switches to 15555 when the
phone leaves Wi-Fi. A phone that reboots on cellular has neither until it is on
an allowed Wi-Fi once.

### Wireless debugging after a reboot

Android turns Wireless debugging off at every boot and whenever the phone
leaves the Wi-Fi network (the watch, on Android 17, leaves the setting on, but
adbd stops listening until the next allowed Wi-Fi, then on another port). As Shizuku's start-on-boot does, Prism turns it back
on (`adb_wifi_enabled` = 1) when the server is down and the phone is on Wi-Fi,
with `WRITE_SECURE_SETTINGS`, which enrollment grants (`android/enroll.py`,
`pm grant`). Android re-enables it only on networks allowed once with "Always
allow on this network". adb authorizations expire as Android sets them
(`adb_allowed_connection_time`, 7 days without a connection by default):
earlier versions of Prism set it to 0 ("Disable adb authorization timeout"),
and Prism puts the default back once if it still reads 0. Each connection
a host makes over Wireless debugging renews the key; after a week
without one, pair again.

### The watch

The owner's watch runs the same server (`phone: "demo-watch"` in its
messages; `../src/at/quickme/prism/watch/`). The hosts can't reach the
watch itself, so it connects to the phone's NetBird address, and phone
Prism forwards each connection to the watch over the link between the two
(`watch/AdbBridge.kt`):

| The phone's port | On the watch |
|---|---|
| 5557 | its wireless-debugging port while adbd listens there, else the shell server's adb endpoint (127.0.0.1:15555) |
| 5558 | its pairing port, while the owner pairs |

The phone listens on these ports on its NetBird address only (never on
every interface), follows that address when NetBird reconnects, and doesn't
listen while NetBird is down. There is no port for the watch's plain adbd on
5555: the hosts reach the watch over TLS only. So for the watch
(fleet's device entry `"adbd": 5557, "shizuku": null, "pair": 5558`), a host
connects on 5557 in place of the reported `adb_port` (serial
`<phone's NetBird IP>:5557`), pairs on 5558 in place of `pair_port`, and runs
the starter from `lib/armeabi-v7a/` (the watch's userspace is 32-bit). The
watch says "down" every 30 minutes, not every 5, and the phone tells the relay
for it while it is in range, after it woke the nodes' tunnels, which lead to
the phone (`watch/PhoneTasks.kt`, SIGNAL).

**Without Wi-Fi.** The watch keeps Wi-Fi off while the phone is near, and
adbd doesn't listen for wireless debugging without it. The shell server keeps running,
so 5557 then leads to its adb endpoint, over Bluetooth: a host's connection
breaks with Wi-Fi and its adb server connects again on the same port. To the
hosts it stays `adbd` on 5557 (`shizuku` stays `null`). The phone hands the watch
its `adb_keys` with the relay settings; without them the endpoint doesn't
listen. Only a reboot needs Wi-Fi, for a host to start the server: the watch
then asks for Wi-Fi (for wireless debugging) for up to 10 minutes, at its start
and while it charges, until the server runs. An update of Prism (which the watch
installs while it charges) starts the new server without it; if that fails, the
watch asks for Wi-Fi as well.

### The TV

The TV (demo-tv, Android 12 without wireless debugging in its settings)
runs the same server and the same endpoint on its own NetBird address. Its
only adbd is the TV's own network debugging on plain TCP 5555 (a setting of
the TV, not `adb tcpip`), so a host uses that to start the server (fleet's
device entry `"start": 5555`) and disconnects again once 15555 answers; while
15555 doesn't (no `adb_keys` yet), it keeps 5555 so adb keeps working. The TV
sends no signals (no relay token): the hosts check it every few minutes.
Prism never turns Wireless debugging on there: nothing uses it, and Android
would ask on the screen ("Allow wireless debugging on this network?") at
every keepalive while the server is down.

## Shizuku's API for other apps

The server implements `moe.shizuku.server.IShizukuService` as Shizuku v13.6.0
does (Shizuku-API's `aidl/` and `server-shared/`): reported as version 13,
patch 6.

| Call | Here |
|---|---|
| `getVersion`, `getUid`, `getSELinuxContext`, `checkPermission` | as in Shizuku (13, 2000, `u:r:shell:s0`, the shell's permissions) |
| `newProcess` (`IRemoteProcess`) | `Runtime.exec` as uid 2000; streams, `waitFor`, `waitForTimeout`, `exitValue`, `destroy`, `alive`; the process is destroyed when the app's process dies |
| `transactRemote` (code 1, `ShizukuBinderWrapper`) | forwards the transaction to the given binder (a system service) as uid 2000 |
| `getSystemProperty`, `setSystemProperty` | `android.os.SystemProperties` as uid 2000 |
| `attachApplication` (v13, and the pre-13 code 14) | the app's package is checked against its uid; `bindApplication` gets uid, version, SELinux context, patch and whether it is allowed |
| `requestPermission`, `checkSelfPermission`, `shouldShowRequestPermissionRationale` | Prism's prompt; the answer goes back through `dispatchRequestPermissionResult` |
| `addUserService`, `removeUserService` | user services, as Shizuku: keyed by package and tag (or class), version codes, daemon or not, `noCreate` peeks, `remove` false only drops the connection; the process is `app_process` from Prism's APK (`UserServiceStarter`) that loads the app's class from its APK (constructor with a `Context`, or none), named `<package>:<processNameSuffix>`; Shizuku's destroy transaction on removal; removed when the app is updated or uninstalled, or when the owner revokes it |
| `exit`, `attachUserService`, `dispatchPermissionConfirmationResult`, `getFlagsForUid`, `updateFlagsForUid`, `dispatchPackageChanged` | Prism only (the manager) |
| `isHidden` | always false |
| rish, 32-bit `app_process`, users other than 0 | not offered |

**Getting the binder.** As Shizuku does, the server calls each app's
`ShizukuProvider` (authority `<package>.shizuku`, method `sendBinder`, the
binder in a `moe.shizuku.api.BinderContainer` under
`moe.shizuku.privileged.api.intent.extra.BINDER`) for every app that declares
`moe.shizuku.manager.permission.API_V23`: when the server starts (after Prism
took its binder), whenever such an app's process starts (an `IUidObserver`,
as Shizuku's `BinderSender`), and when such an app is installed or updated
(`getChangedPackages`, every 30 s of uptime). Shizuku itself is not
installed, so the permission is only declared, never granted; it serves to
find the apps.

**Permission.** Calls other than the attach and permission ones need the
owner's yes. `requestPermission` from an app without a decision makes Prism
post a notification ("<app> asks for shell access", Deny on it) whose screen
(full screen while the phone is in use, never over the lock screen) has
Allow and Deny. The answer is remembered per package in Prism's preferences
and handed to the server each time it attaches. "Shell access" lists the
apps; Revoke stops the app (force-stop, as Shizuku does) and ends its user
services; Forget lets a denied app ask again.

## The owner's steps

Once, when fleet gives the dev hosts the shared adb key (`prism host`):

1. Settings › About phone › tap Build number seven times (Developer options).
2. Connect to the home Wi-Fi and NetBird. Settings › System › Developer
   options › Wireless debugging: on, and tick "Always allow on this network".
3. Pair the cluster, all on the phone: Prism › Phone tab › Shell › "Pair
   with the cluster". Settings opens at Wireless debugging: tap it, then
   "Pair device with pairing code", and type the six-digit code into Prism's
   notification (pull the shade down, or the heads-up; "Enter code"),
   leaving the dialog open. The fallback without Prism, on a dev host:
   `phone-adb pair <NetBird IP>:<pairing port>` (fleet), which pairs the
   shared key through a short-lived adb server of its own, as `prism host`
   does.
4. A host pairs, starts the server within a minute and connects to it over
   wireless debugging and on NetBird port 15555. "Pair with the dev hosts" says
   "Paired". Prism's "Shell access" screen then says "running as uid 2000";
   "Test: run id" shows `uid=2000(shell)`.
5. Nothing per host: the shared key is the only one to approve. Agents
   use fleet's `adb -s demo-pixel` or `phone-adb` (`shell`, `logcat`,
   `install x.apk`, `status`), which go through `prism host`'s adb server on
   their host (or the host the phone is plugged into by USB). If the phone
   asks to allow another computer's key, deny it.

After every reboot: nothing but unlocking the phone once on an allowed Wi-Fi
with NetBird up. Prism turns Wireless debugging on and reports down with the
port; a host starts the server and connects again. If it isn't
back after a few minutes: open "Shell access" and tap "Ask the dev hosts now";
if Wireless debugging is still off there, turn it on by hand.

On another Wi-Fi network: turn Wireless debugging on once there and tick
"Always allow on this network".

## Using it from Prism

```kotlin
// off the main thread
if (Shell.available()) {
    val r = Shell.run(30_000, "dumpsys", "batterystats", "--charged")
    if (r.ok()) parse(r.stdout)        // r.exitCode, r.stderr, r.timedOut, r.truncated
}
Shell.listen(runnable)    // on the main thread at every change; Shell.unlisten(runnable)
Shell.statusText()        // one line for the screens
Shell.openSetup(context)  // the "Shell access" screen
Shell.askCluster()        // tell the cluster now, while the server is down
Shell.pairCluster(activity) // "Pair with the dev hosts": Wireless debugging and the code's notification
```

`run` takes an argv (no shell; `"sh", "-c", "…"` for one), runs it in `/`
with empty stdin through Shizuku's `newProcess`, and destroys it at the
timeout (`timedOut`, `exitCode` -1). It throws `IOException` when the server
isn't running or dies meanwhile. Output is cut at 32 MiB per stream
(`truncated`). The server destroys Prism's commands when Prism's process
dies. The metrics don't need the shell: enrollment grants DUMP.
