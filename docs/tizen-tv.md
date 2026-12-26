# Prism on the Samsung TV

Natalie's Samsung TV in Nussbach (GQ50Q64DAUXZG, Tizen 9.0, 32-bit ARM) is
a Prism device for two things: it is a NetBird peer of the fleet
(`natalie-tv`, fleet `hosts/natalie-tv`), and it offers its sdb (Tizen's adb) to the fleet over
NetBird, so any dev host can `sdb connect` to it wherever it is. Like the
Android TV in Linz (fleet `hosts/flaty-linz`), it holds no replica.

| Piece | Where | What |
| --- | --- | --- |
| App | `tizen/src/` | A .NET 6 app for the TV's own runtime: installs and supervises NetBird, shows the status |
| NetBird | `tizen/default.nix` | NetBird's static Linux client for 32-bit ARM, the build NetBird publishes, at the fleet's version (the e-reader runs the same file) |
| Package | `tizen/tizen-manifest.xml`, `tizen/package.py`, `packages.<system>.prism-tizen` | The unsigned `Prism.tpk`: the app (`at.quickme.prism`), its NetBird service (`at.quickme.prism.netbird`) and NetBird |
| Install | `tizen/enroll.py` | Signs with the owner's Samsung certificates, installs over sdb, hands over the setup key once |

## What the TV allows

Found on the TV itself (a throwaway probe package), not assumed:

- **Code.** A Partner-signed package installs and its .NET 6 app runs (uid
  5001, SMACK label `User::Pkg::at.quickme.prism`, no capabilities). A
  native executable in the package doesn't start as an app, and the
  installer drops the executable bit, but a static ELF the app copies into
  its data directory and `chmod`s runs there (the exec protection, UEP,
  doesn't stop it on this firmware). The app runs NetBird that way.
- **VPN.** `vpnsvc_init` (`libcapi-vpnsvc.so.1`) returns
  `TIZEN_ERROR_NOT_SUPPORTED`: the TV has no VPN service at runtime,
  whatever the certificate's level. `/dev/net/tun` opens, but without
  `CAP_NET_ADMIN` no interface can be made. So NetBird runs in userspace
  (netstack), as on the e-reader: WireGuard and the network stack in the
  process, and the connections the fleet's policies let in go to
  `127.0.0.1` on the same port (`NB_ENABLE_NETSTACK_LOCAL_FORWARDING`). The
  TV's own apps don't use the tunnel; nothing needs them to.
- **sdbd** accepts a connection only from the Developer Mode host IP, and
  only one at a time (a second is reset). It is a plain TCP protocol, so a
  relay is transparent. Loopback and the TV's own LAN address are refused
  while the host IP is another machine.
- **Processes** the app starts in a session of their own outlive it and an
  update of the package, but each launch of the app sees only its own
  processes: pids from an earlier launch can't be read or signalled.

## sdb over NetBird

The TV's Developer Mode host IP is **127.0.0.1** (TV: Apps, 1-2-3-4-5,
Developer mode, Host PC IP). A dev host's `sdb connect <TV's NetBird IP>`
reaches NetBird on the TV, which hands it to `127.0.0.1:26101`, where sdbd
takes it as coming from its host. No relay of Prism's own.

```sh
sdb connect natalie-tv               # the fleet's sdb (its adb hosts) knows the name
sdb connect 100.123.228.233:26101    # any sdb: it wants an IPv4 address, not a DNS name
sdb devices                          # 100.123.228.233:26101  device  GQ50Q64DAUXZG
```

- NetBird's policy **Developers to TV sdb** lets the Developers group (the
  dev hosts) in on TCP 26101 (sdb) and 7415 (the app's status), to the group
  TV.
- One connection at a time, fleet-wide: sdbd resets a second. `sdb
  disconnect 100.123.228.233:26101` when done, or the next host can't.
- The LAN address (`192.168.6.191:26101`) no longer answers sdb, from any
  machine: the host IP is loopback.
- What that opens: any process on the TV that connects to
  `127.0.0.1:26101` is the host too. Store apps are sandboxed but can open
  sockets; the owner accepted that for sdb from anywhere (the alternative,
  the always-on david-server as host and relay, keeps sdb off the TV's
  loopback but needs a relay on it).

## The app

`at.quickme.prism` (Apps: **Prism**) and `at.quickme.prism.netbird` (a
service, `on-boot` and `auto-restart`) are one assembly; each ticks every
30 s, one at a time (an flock on `tick.lock`):

1. **Supervisor.** Unless one beats, write `run.sh` and start it with the
   TV's `/bin/sh` in a session of its own (`posix_spawn` with
   `POSIX_SPAWN_SETSID`, descriptors closed). It keeps `netbird service run`
   going (restarts it 10 s after it ends; log at most 1 MiB, one old one)
   and rewrites `supervisor.alive` every 5 s. Since a later launch can't
   signal it, it watches `supervisor.token`: a new package writes another
   token (a hash of NetBird and the script), and the old supervisor ends its
   NetBird and itself within 5 s; the app then installs the new client and
   starts a new supervisor. Same token: NetBird keeps running through an
   update of the app.
2. **Enrollment.** If `/home/owner/share/tmp/sdk_tools/prism-tv.json`
   (`{"hostname": …, "setupKey": …}`, the one directory `sdb push` may
   write) exists, keep the name in `config.json`, `netbird up
   --setup-key-file … --hostname … --disable-dns` once, and delete both the
   file and the key.
3. **Up.** A peer that is enrolled but not connected to management gets
   `netbird up` again.
4. **Status** in `status.txt`, served with the tails of `prism-tv.log` and
   `netbird.log` on `127.0.0.1:7415` (whichever app binds it):
   `nc 100.123.228.233 7415` from a dev host.

NetBird's environment (`tizen/src/Netbird.cs`): its state in the app's data
directory (`NB_STATE_DIR`, `HOME`), netstack with local forwarding, no
SOCKS5 proxy (netstack mode would offer the fleet to every app on the TV on
`127.0.0.1:1080`), DNS off.

Everything lives in the app's data directory,
`/opt/usr/home/owner/apps_rw/at.quickme.prism/data`; uninstalling the
package removes it, and with it the peer's key (remove the peer in NetBird
too).

## Install

Needs the owner's Samsung certificates: an author certificate (keep the same
one for every build, or the TV refuses the update) and a **Partner**
distributor certificate bound to the TV's DUID, as a Tizen CLI security
profile (on david-mb: profile `quay-partner`,
`~/.config/quay-tizen-cert/`). And a one-off NetBird setup key, auto-group
TV (the fleet's API token may not create setup keys).

```sh
nix build .#prism-tizen
python3 -I tizen/enroll.py --tpk result/Prism.tpk --profile quay-partner \
  --tizen ~/.config/quay-tizen-cert/bin/tizen \
  --sdb ~/.config/quay-tizen-cert/tizen-sdk/tools/sdb \
  --target 100.123.228.233:26101 \
  --hostname natalie-tv --setup-key-file <file with the key>   # first install only
```

An update is the same without `--hostname` and `--setup-key-file`;
`--hostname` alone renames the peer in the app's config (rename it in
NetBird too, where the name is kept). The first
install goes to the TV's LAN address while the Developer Mode host IP is
still the installing machine; set it to 127.0.0.1 once the TV is on
NetBird. The fleet's netbird-groups (on david-server) puts the peer into the
groups `hosts/natalie-tv` names, TV and homeNussbach; the policies open sdb
and the status port to the Developers through TV.

## Limits

- **After the TV starts.** NetBird comes back by itself: after a full
  restart (off the power) the TV started the service (`on-boot`) about a
  minute after boot, and the peer was on NetBird again within seconds of
  the first launch.
- **The restart can reset the host IP.** After that restart sdbd refused
  every connection, over NetBird and the LAN, until the Developer Mode host
  IP was set to 127.0.0.1 again. If `sdb connect` fails while
  `nc 100.123.228.233 7415` answers, check the host IP on the TV first.
- **Standby.** NetBird runs as long as the TV keeps its processes; a TV in
  deep standby is off the fleet, as it is off the LAN.
- **Updates.** The TV runs the .NET 6 launcher and loads the Kotlin library
  from the TPK. Quay's Tizen NativeAOT build supplies the 32-bit ARM
  soft-float runtime. The service and foreground app keep separate launch
  histories for [Overdub updates](client-updates.md). A new launcher, NetBird
  client or native library still needs a signed TPK through `enroll.py`.
