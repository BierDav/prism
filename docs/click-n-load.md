# Click'n'Load into Ferry

Link sites with a Click'n'Load button hand their links to JDownloader on the
computer the browser runs on, on `http://127.0.0.1:9666`. On the owner's Macs
(`macos/src/macosMain/kotlin/ferry/ClickNLoad.kt`) and phone (`android/src/at/quickme/prism/ClickNLoad.kt`,
its answers in `core/ClickNLoadHttp.kt`) Prism answers there instead and
gives the links to Ferry, the owner's downloader (https://ferry.example.org,
demo-cluster-1/ferry, README "Click'n'Load"), which adds them as a package
right away.

```
link site (browser) ── POST 127.0.0.1:9666/flash/addcrypted2 ──► Prism
                                                                  │ the form, unchanged
                                                                  ▼
             notification ◄── 201 {name, files, size, category} ── Ferry POST /api/cnl
```

## What Prism answers

Only on 127.0.0.1, so nothing on the network reaches it. Every answer carries
`Access-Control-Allow-Origin: *` and `Access-Control-Allow-Private-Network:
true`, because the sites call from their own origin, through Chrome's local
network access check. The preflight allows `Content-Type` and `X-Referer`,
which hide.cx sends on `/flash/add`. Only the form goes to Ferry.

| Request | Answer |
|---|---|
| `GET /jdcheck.js` | `jdownloader=true;`, which the sites use to tell that Click'n'Load is there |
| `GET /crossdomain.xml` | allows every domain (the old Flash buttons) |
| `GET /`, `/flash` | `JDownloader` |
| `POST /flash/add` (`urls`) and `/flash/addcrypted2` (`crypted`, `jk`, `passwords`, `package`, `source`) | `success` straight away, then the form (the body, or the query of a GET) goes to Ferry |
| `/flash/addcrypted` (DLC container) | `failed`, plus a notification: Ferry doesn't read DLC |
| `OPTIONS` | 204 |

Prism doesn't decrypt anything itself. Ferry reads the key out of `jk` without
running it, checks the links with Real-Debrid (folders expanded), and adds the
online ones as one package. It names the package after `package` or the
files, and puts it in Shows when a name has an episode or season marker,
else in Movies.

## The notification

- **Added:** "Ferry: \<name\>" with the number of files, the size, Shows or
  Movies, and how many links were offline.
- **Not added:** "Ferry: links not added" with Ferry's reason, for example
  that none of the links is online, the token is wrong, or Ferry is
  unreachable.

A click opens Ferry. On the phone the notifications are in their own
channel, "Ferry".

## On the phone

Prism for Android answers the same requests the same way, in a browser on
the phone (Chrome, also with its local network access check). It listens
as long as Prism's process runs, which PushService keeps alive (NetBird's
VPN service, or its foreground notification), on the phone only: not on
the watch or a TV.

It needs two settings (`Settings.kt`), published to the phone like the
others (`android-publish --settings-only`, or enrollment over USB):

| Setting | Value |
|---|---|
| `ferry_url` | Ferry's base URL, `https://ferry.example.org` |
| `ferry_token` | Ferry's `API_TOKEN`, the same value as the Macs' token file |

Without both, port 9666 stays closed; when they come or go, the listener
follows at once. Ferry's route admits only the owner's NetBird devices, so
the phone's requests have to reach Ferry through NetBird, as the Macs' do.

The phone doesn't solve Ferry's captchas or download for it: that stays on
the Macs.

Its log is in logcat, tag `PrismClickNLoad` (`adb logcat -s
PrismClickNLoad`). To try it from a computer, forward a free port to the
phone's 9666 (not 9666 itself, which the Mac's Prism may hold):

```sh
adb forward tcp:19666 tcp:9666
curl http://127.0.0.1:19666/jdcheck.js
curl -X POST http://127.0.0.1:19666/flash/add --data-urlencode 'urls=https://…'
```

## Captchas for Ferry's accounts

Ferry signs in to hoster accounts itself (Ferry's README, "Accounts"), and
some sign-in forms carry a captcha, such as ddownload's Cloudflare
Turnstile. As in JDownloader, a person solves it, here in Prism
(`macos/src/macosMain/kotlin/ferry/FerryCaptchas.kt`):

```
Ferry ── captchas table ◄── GET /api/captchas?wait=50&known=… (long poll) ── Prism
                                                                              │ window: the widget
                                                                              │ on the hoster's origin
Ferry ◄────────────── POST /api/captchas/<id> {token}  (closed: DELETE) ─────┘
  └─► the hoster's sign-in form with the token, from Ferry's own address
```

- Prism renders the widget in a page loaded with the hoster's page as its
  base URL, so the sitekey accepts the origin. If the widget reports an
  error, the window loads the hoster's real page instead, takes the token
  from its form and keeps the form from being sent.
- A captcha the owner asked for on Ferry's page (Accounts, "Sign in") opens
  its window at once. One that a download needs in the background comes as
  a notification ("Ferry needs a captcha"), and a click opens the window.
- A captcha solved on the other Mac, or withdrawn, closes its window.
  Closing a window tells Ferry to give up on that sign-in.

The same `ferry` configuration and token as Click'n'Load; the route skips
oauth2-proxy the same way.

## Downloads that need a browser

Some file servers ask for a browser check (Cloudflare's) and give the file only
to the browser that passed it. Ferry doesn't get around that: it queues the
file, and Prism downloads it (`macos/src/macosMain/kotlin/ferry/FerryDownloads.kt`; Ferry's README,
"Browser downloads"):

```
Ferry ◄── GET /api/browser-downloads?wait=50&known=… (long poll) ── Prism
                                                                     │ web view: the check, then
                                                                     │ the file, to a temporary copy
Ferry ◄── POST …/<id> {size}, PUT …/<id>?offset=… (8 MB pieces) ────┘  (closed: DELETE)
```

- Prism opens the address without showing it. The check usually passes by
  itself within seconds, or an earlier one still counts: the file comes and
  nobody notices.
- A check still there after 20 seconds needs the owner. For a package just
  added or resumed on Ferry's page the window then opens; later a notification
  ("Ferry needs a browser check") comes first. Prism never answers a check.
- The window closes when the download starts. The file goes to Ferry while it
  arrives, and the copy on the Mac is deleted at the end. It needs as much free
  space as the file, plus 2 GB, and keeps the Mac from idle sleep.
- Ferry says from which byte it wants the file. When Ferry restarts, Prism
  goes on there; when the download on the Mac breaks off, it starts over here
  but not in Ferry. A file paused, skipped or deleted in Ferry stops here too.
- With Prism on several Macs, the first one whose download starts sends it.
- The web view keeps its cookies in a data store of its own, on the Mac.
  They never go to Ferry.
- Only https addresses on the site's domains, as Ferry names them, load in the
  window or count as the file.

## Setup

fleet's `fleet.prism.clickNLoad` (traits/prism/services/prism.nix) adds this to
the app's configuration:

```json
"ferry": { "url": "https://ferry.example.org", "tokenFile": "/run/secrets/prism-ferry-token" }
```

The token file is sops-nix's copy of fleet's `sops/prism/ferry.yaml`, which
holds the same value as Ferry's `API_TOKEN` (selfhosted-platform's
`ferry-api` secret). `/api/cnl` skips Ferry's QuickMe sign-in, so the token
is the only lock. The route still admits only the owner's NetBird devices.
Without `ferry` in the configuration, port 9666 stays closed.

Every site may post to the port, as with JDownloader: a page the owner opens
can add downloads. Ferry downloads only links that are online and that one
of its accounts can download.

## Testing

`Prism click-n-load --config FILE` runs only the listener, in the foreground.
That works next to a running Prism that has none, for example a build in a
temporary directory with a configuration that has `ferry`. Then:

```sh
curl http://127.0.0.1:9666/jdcheck.js
curl -X POST http://127.0.0.1:9666/flash/add --data-urlencode 'urls=https://…'
```

`Prism ferry-captchas --config FILE` runs only the captcha solver, in the
foreground; it opens a window for each captcha Ferry queues.
`Prism ferry-downloads --config FILE` does the same for the browser downloads.

The log is on standard error (the app: `~/Library/Logs/Prism.log`, lines
`click'n'load: …`, `ferry captchas: …` and `ferry downloads: …`).
