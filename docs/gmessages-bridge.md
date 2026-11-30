# Google Messages bridge: the phone side

The owner's SMS and RCS reach Matrix through **mautrix-gmessages**, forked as
[BierDav/mautrix-gmessages](https://github.com/BierDav/mautrix-gmessages)
(`patched`), which talks to the unmodified Google Messages on `david-pixel`
over the Messages-for-web protocol. Google Messages stays untouched so RCS
keeps working (a re-signed copy loses RCS; rooting fails Play Integrity).

Prism supports the bridge from the phone:

1. **Keeps Google Messages reachable**: Doze allowlist, standby bucket
   `active`, power-restriction exemptions, and Device Owner protection against
   force-stop and clearing (`BackgroundPolicy`).
2. **Reports the SIMs**: the active and known subscriptions (eSIM profiles
   switch in and out), so the bridge labels rooms by SIM, sends from the right
   one, and says so in the room when a room's SIM is gone.
3. **Reports SMS/MMS metadata** (never bodies) from the telephony provider,
   which records the subscription of every SMS/MMS: the bridge uses it as the
   ground truth for the SIM and to notice a message the web protocol missed.
   RCS is not in the provider; RCS comes only through the web protocol.
4. **Reacts to the bridge's state**: when the bridge reports the phone not
   responding, Prism re-applies the exemptions and wakes Messages; when it
   reports unpaired, Prism notifies the owner with an action that opens
   Messages' device pairing.

## Transport: ntfy topics

On `https://ntfy.quickme.at`, as `prism-shell` (`android/shizuku/README.md`):

| Topic | Written by | Read by |
|---|---|---|
| `prism-gmessages` | the phone (its relay user, `relay_token`) | the bridge's ntfy user |
| `gmessages-phone` | the bridge's ntfy user | the phone (in `PushService`'s stream) |

Messages are JSON, one event per ntfy message, with the envelope
`{"v":1,"phone":"david-pixel","type":"…","time":<unix seconds>, …}`. Unknown
`type`s and unknown fields are ignored by both sides; a breaking change bumps
`v`. Readers use ntfy's `since=` to catch up after a restart; the newest
`sims` and `health` are the current state.

Phone numbers of **contacts** never leave the phone in clear: they are sent
as `h(number)`, the first 16 hex digits of SHA-256 over the number in E.164
(`+4366…`); numbers that cannot be normalised (short codes, alphanumeric
senders) are hashed as given, lower-cased, without spaces. The bridge hashes
the participants it knows the same way to match. The owner's **own** SIM
numbers are sent in clear (the bridge needs them to match Google's SIM list).

## phone → bridge (`prism-gmessages`)

### `sims`: on start, on every subscription change, and daily

```json
{"v":1,"phone":"david-pixel","type":"sims","time":1795000000,
 "default_sms_sub":1,
 "sims":[{"sub":1,"key":"3f2a…","active":true,"slot":1,"port":0,
          "number":"+43660…","carrier":"spusu","name":"spusu","carrier_id":2600,
          "color":"#13…"}]}
```

| Field | Meaning |
|---|---|
| `sub` | Android subscription id (stable while the profile keeps its ICCID) |
| `key` | stable SIM key: HMAC-SHA-256 of the ICCID with a per-phone secret, first 16 hex digits; `null` if the ICCID is unreadable |
| `active` | the profile is enabled now (`simSlotIndex >= 0`) |
| `slot`, `port` | SIM slot and eUICC port when active, else `null` |
| `number` | the SIM's own number in E.164, `null` if unknown |
| `carrier`, `name`, `carrier_id`, `color` | carrier name, user-visible display name, carrier id, icon tint |

All subscriptions Android knows are listed, active or not, except
satellite-only ones.

### `sms`: one per new SMS/MMS row in `content://mms-sms`

```json
{"v":1,"phone":"david-pixel","type":"sms","time":1795000000,
 "kind":"sms","dir":"in","sub":7,"key":"9c1e…","at":1795000000123,
 "addrs":["a1b2c3d4e5f60718"],"status":"complete"}
```

| Field | Meaning |
|---|---|
| `kind` | `sms` or `mms` |
| `dir` | `in` or `out` |
| `sub`, `key` | the subscription the message went through (`sub` -1: unknown) |
| `at` | the provider's `date`, milliseconds |
| `addrs` | `h(number)` of the other participants (several for group MMS) |
| `status` | `complete`, `pending`, `failed` |

### `health`: on change and every 6 h

```json
{"v":1,"phone":"david-pixel","type":"health","time":1795000000,
 "messages":{"version_code":329729100,"sms_role":true,"doze_exempt":true,
             "bucket":10,"run_any_in_background":"allow","exempt":true,"running":true},
 "shell":true,"network":"wifi"}
```

`shell` says whether Prism's shell server is up (it sets the exemptions).
Fields that cannot be read are `null`.

### `pong`: answer to `ping`

`{"v":1,"phone":"david-pixel","type":"pong","time":…,"id":"<ping id>"}`

## bridge → phone (`gmessages-phone`)

### `state`: on every bridge state change

```json
{"v":1,"phone":"david-pixel","type":"state","time":1795000000,
 "state":"phone-not-responding","detail":"…"}
```

| `state` | Prism does |
|---|---|
| `connected` | clears its notification |
| `phone-not-responding` | re-applies the exemptions, wakes Messages (starts its process without UI), sends `health` |
| `unpaired` | urgent notification "Google Messages bridge unpaired" with an action opening Messages' device pairing |
| `other-browser` | notification; the bridge re-activates itself |
| `error` | notification with `detail` after 15 min in this state |

### `ping`

`{"v":1,"phone":"david-pixel","type":"ping","time":…,"id":"…"}`: Prism
answers with `pong` and a fresh `health`.

## The bridge's use of it

- SIM labels on rooms come from `sims` (display name, else carrier), matched
  to Google's SIM list by number, else by carrier.
- A room whose SIM is no longer `active` gets a notice, and sending falls back
  to the default SMS SIM with a notice instead of failing silently.
- An `sms` with no matching bridged message after 2 min makes the bridge
  resync that conversation (matched by `addrs` hashes and `sub`).
- `health` with `doze_exempt` false or `bucket` > 20 is logged as a warning
  and shown in the bridge's status.
