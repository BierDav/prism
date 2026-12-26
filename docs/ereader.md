# Prism on the e-reader

The owner's e-reader, a jailbroken Kindle (`david-eb`), is a Prism device
like the phone and the Macs: it holds its own replica of Prism's Rocky
database and shows the owner's inbox on its e-ink screen, inside KOReader.

| Piece | Where | What |
| --- | --- | --- |
| `prism-ereader` | `ereader/src/` | The daemon: the replica, and the part of the Prism API the plugin uses, on `127.0.0.1:7413` |
| KOReader plugin | `ereader/koreader/prism.koplugin/` | The screen: Tools → Prism |
| Build | `ereader/default.nix`, `packages.<system>.prism-ereader` | The daemon cross-built for the Kindle (`armv7-unknown-linux-musleabihf`, static) and the plugin, in one directory |
| Enrollment | fleet, `hosts/david-eb` (`prism-eb-enroll` on david-mb) | Copies both over SSH, writes the invitation, installs the Upstart jobs |

## The daemon

```text
prism-ereader --config /var/local/prism/config.json
```

```json
{
  "device": "david-eb",
  "directory": "/var/local/prism/rocky",
  "provisioningFile": "/var/local/prism/provisioning",
  "peers": ["rocky://peer/…"],
  "prismUrl": "https://prism.quickme.at"
}
```

It opens the replica as the Mac does (`open_provisioned_replica` with the
invitation fleet minted, `traits/prism-host/invite.py --device david-eb`,
and the workers' contacts), dialling only, and answers each request with
`Replica.call` (rocky-prism-ffi), as device `david-eb`. Until the replica
opens (no network at boot, the first join) it answers `503` "Prism is
starting" and tries again every 30 s. `listen` (default `127.0.0.1:7413`)
must be a loopback address: whoever reaches the port acts as the owner.

Loopback alone would let the Kindle's own web browser in: a page could post
to 127.0.0.1, or rebind a name of its own to it. So every request must carry
the header `X-Prism-Client` (a page can't send it to another origin without
a CORS preflight, which the daemon never answers) and a `Host` that names
loopback; anything else answers `403`.

### What it serves

Only the owner's inbox (`ereader/src/routes.rs`); everything else answers
`404`:

| Route | |
| --- | --- |
| `GET /v1/health` | |
| `GET /v1/alerts`, `GET /v1/alerts/{id}`, `POST /v1/alerts/{id}/fix` | Alerts and their fix |
| `GET /v1/agents`, `POST /v1/agents`, `GET /v1/agents/{id}`, `GET …/activity`, `POST …/messages`, `POST …/stop` | Agents: list, start, follow, steer, stop |
| `GET /v1/agent-options`, `GET /v1/projects` | |
| `GET /v1/questions`, `POST /v1/questions/{id}/answer` | Agents' questions |
| `GET /v1/approvals` | Read only |
| `GET /v1/subscriptions` | Read only |
| `GET /v1/machines`, `GET /v1/machines/metrics` | |

Left out on purpose:

- **Answering approvals.** The workers check an approval's signature against
  the device's hardware key (`devices.<name>.key`), which the phone and the
  Macs keep behind a fingerprint or Touch ID. A Kindle has neither, so it has
  no key in the workers' config and shows approvals without acting on them.
- **The phone's settings** (`/v1/android/settings`, which carry its tokens),
  the assistant's conversations, calls and presence: the phone's own.
- **Writes** to subscriptions and the model settings.

The replica itself still holds the whole database, as every device's does
(docs/worker.md, "Enrollment from fleet"), unencrypted on the Kindle's
`/var/local`. Losing the Kindle means unlinking `david-eb`
(`POST /v1/rocky/unlink`) and removing its NetBird peer.

## The plugin

On armhf firmware with glibc 2.34 or newer, LuaJIT loads the Kotlin library
next to the plugin. It shares alert order and percentage formatting with
Android and macOS. Overdub keeps [verified updates](client-updates.md) under
`/var/local/prism`. If the library cannot load, KOReader uses its local
formatting and logs the loader error. Restart KOReader to activate a patch.

KOReader → Tools → **Prism**: counts of questions, alerts, agents and
approvals, and from there:

- **Questions**: each question of a request in turn (options as buttons,
  "Other…" for free text, multi-select as a checklist), then the answers.
- **Alerts**: open alerts by severity; **Fix** (investigate and fix) or
  **Instruct…** (an instruction).
- **Agents**: the last week's; an agent's latest steps from its T3, **Reply…**
  (a follow-up), **Stop**, and its question if it asks one.
- **New agent…**: on a reachable machine with T3, or wherever Prism picks
  (`target: "auto"`).
- **Approvals** (read only) and **Machines** (reachability, CPU, memory,
  disks).

Each action sends a fresh `requestId`; a `202` (no worker reachable) says the
request is queued. Every text from the API is shown as plain text. A refresh
is the first entry of each list: an e-reader has no push.

## The Kindle

The daemon is a static musl binary, so it needs nothing from the Kindle's
own glibc. Rust's prebuilt toolchain with the target's standard library
(`rocky-prism-ffi/default.nix`, `rustToolchainWith`) builds it; zig, through
cargo-zigbuild, compiles the C the crates carry (Rocky's bundled SQLite,
ring) and links. It is built where that toolchain runs: x86_64 Linux and the
Macs.

On the Kindle (fleet's enrollment): `/var/local/prism/` holds the daemon,
its config, the invitation (`provisioning`, mode 600), the replica and its
log; an Upstart job (`/etc/upstart/prism-ereader.conf`) starts it on
`framework_ready` and restarts it. While the Kindle sleeps its Wi-Fi is off:
the replica syncs when it wakes.
