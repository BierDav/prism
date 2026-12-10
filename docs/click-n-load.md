# Click'n'Load into Ferry

Link sites with a Click'n'Load button hand their links to JDownloader on the
computer the browser runs on, on `http://127.0.0.1:9666`. On the owner's Macs
Prism answers there instead (`macos/ClickNLoad.swift`) and gives the links to
Ferry, the owner's downloader (https://ferry.quickme.at,
david-cluster-1/ferry, README "Click'n'Load"), which adds them as a package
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
network access check.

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

A click opens Ferry.

## Setup

fleet's `fleet.prism.clickNLoad` (traits/prism/services/prism.nix) adds this to
the app's configuration:

```json
"ferry": { "url": "https://ferry.quickme.at", "tokenFile": "/run/secrets/prism-ferry-token" }
```

The token file is sops-nix's copy of fleet's `sops/prism/ferry.yaml`, which
holds the same value as Ferry's `API_TOKEN` (selfhosted-platform's
`ferry-api` secret). `/api/cnl` skips Ferry's QuickMe sign-in, so the token
is the only lock. The route still admits only the owner's NetBird devices.
Without `ferry` in the configuration, port 9666 stays closed.

Every site may post to the port, as with JDownloader: a page the owner opens
can add downloads. Ferry downloads only links that Real-Debrid supports and
that are online.

## Testing

`Prism click-n-load --config FILE` runs only the listener, in the foreground.
That works next to a running Prism that has none, for example a build in a
temporary directory with a configuration that has `ferry`. Then:

```sh
curl http://127.0.0.1:9666/jdcheck.js
curl -X POST http://127.0.0.1:9666/flash/add --data-urlencode 'urls=https://…'
```

The log is on standard error (the app: `~/Library/Logs/Prism.log`, lines
`click'n'load: …`).
