# Google Messages bridge: the phone side

The owner's SMS and RCS reach Matrix through **mautrix-gmessages**, forked as
[BierDav/mautrix-gmessages](https://github.com/BierDav/mautrix-gmessages)
(`patched`), which talks to the unmodified Google Messages on `demo-pixel`
over the Messages-for-web protocol. Google Messages stays untouched so RCS
keeps working (a re-signed copy loses RCS; rooting fails Play Integrity).

Set `background_exempt=com.google.android.apps.messaging` to keep Messages
reachable. The exemption list is empty by default.

1. **Keeps Google Messages reachable**: Doze allowlist, standby bucket
   `active`, power-restriction exemptions, and Device Owner protection against
   force-stop and clearing (`BackgroundPolicy`, setting `background_exempt`).
   That protection greys out Settings' **Force stop** and **Clear storage**
   for Messages; `background_exempt=""` (set, but empty) gives them back.
   Prism adds its packages to the Device Owner's user-control list and takes
   back only what it added; entries put there otherwise stay. Entries of
   `background_exempt` that aren't package names are ignored (they would
   reach a shell), and only installed packages are exempted.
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
   Messages (its device pairing screen can't be opened from outside).

The phone's side is `android/src/at/quickme/prism/Gmessages.kt` (the pure
part, tested on the JVM: `core/Gmessages.kt`, `android/test/GmessagesTest.kt`).

## Transport: ntfy topics

On `https://ntfy.example.org`, as `prism-shell` (`android/shizuku/README.md`):

| Topic | Written by | Read by |
|---|---|---|
| `prism-gmessages` | the phone (its relay user, `relay_token`) | the bridge's ntfy user |
| `gmessages-phone` | the bridge's ntfy user | the phone (in `PushService`'s stream) |

The phone reads `gmessages-phone` in the same subscription as
`prism-events` (`prism-events,gmessages-phone/json`, one connection, one
`since`). The phone's relay user therefore needs `read` on
`gmessages-phone` and `write` on `prism-gmessages`, and the bridge's user
`read` on `prism-gmessages` and `write` on `gmessages-phone` (ntfy-auth in
selfhosted-platform). Without the phone's read permission the relay refuses
the whole subscription (403); Prism then reads `prism-events` alone and
tries the bridge's topic again every 15 minutes, reconnecting for it even
while `prism-events` alone is connected, so a missing ACL entry costs the
bridge's messages, never Prism's push. Each reconnect resumes with `since=`
the id of the last message read on either topic (ntfy looks the id up
across topics), so `prism-events` loses nothing and the bridge's messages
of the time in between still arrive, as far as ntfy's cache keeps them.

Messages are JSON, one event per ntfy message, with the envelope
`{"v":1,"phone":"demo-pixel","type":"…","time":<unix seconds>, …}`. Unknown
`type`s and unknown fields are ignored by both sides; a breaking change bumps
`v`. Readers use ntfy's `since=` to catch up after a restart; the newest
`sims` and `health` are the current state.

Phone numbers of **contacts** never leave the phone in clear: they are sent
as `h(number)`, the first 16 hex digits of SHA-256 over the number in E.164
(`+4366…`); numbers that cannot be normalised (short codes, alphanumeric
senders) are hashed as given, lower-cased, without spaces. The bridge hashes
the participants it knows the same way to match. The owner's **own** SIM
numbers are sent in clear (the bridge needs them to match Google's SIM list).

`h(number)` is **pseudonymous, not anonymous**: it is unsalted, so whoever
reads the topic can recover a number by hashing every candidate (the
numbers of one country are few enough), and the same number has the same
hash everywhere. That is acceptable here because both topics are on the
owner's own ntfy, readable only by the phone's and the bridge's users (ACL);
the hash keeps numbers out of logs and casual view, and lets the bridge
match without a shared secret.

Normalising, exactly (`GmNumbers.e164`):

1. A number with anything but ASCII digits `0-9`, spaces, no-break spaces
   and `+ - ( ) . /` is not normalisable (alphanumeric senders; digits of
   other scripts).
2. `+` or `00` followed by 8 to 15 digits, not starting with 0: `+` and the
   digits. A `(0)` in it (`+43 (0)664 …`, the trunk prefix written along)
   is dropped first. Otherwise (fewer, more, a leading 0) not normalisable.
3. 6 digits or fewer: a short code, not normalisable.
4. Else a national number, in the country of the SIM the message went
   through (its `countryIso`, else the default SMS SIM's): Android's
   formatter (`PhoneNumberUtils.formatNumberToE164`, libphonenumber); if it
   gives nothing, a leading trunk 0 is replaced by the country code for
   AT, DE, CH, SI, HR, SK, GB, FR, NL, BE, the countries whose trunk prefix
   is a single 0 that E.164 drops. Others (Italy, which keeps its 0;
   Hungary, 06; Liechtenstein and Czechia, none) only through Android's
   formatter. Otherwise not normalisable.

Vectors (`GmessagesTest.kt`): `h("0664 1234567")` in Austria =
`h("+436641234567")` = `h("+43 (0)664 1234567")` = `18394f4611267280`;
`h("Spusu Info")` = SHA-256 of `spusuinfo` = `53bc54a568ccbd8f`.

## phone → bridge (`prism-gmessages`)

### `sims`: on start, on every subscription change, and daily

```json
{"v":1,"phone":"demo-pixel","type":"sims","time":1795000000,
 "default_sms_sub":1,
 "sims":[{"sub":1,"key":"3f2a…","active":true,"slot":1,"port":0,
          "number":"+43660…","carrier":"spusu","name":"spusu","carrier_id":2600,
          "color":"#13…"}]}
```

| Field | Meaning |
|---|---|
| `sub` | Android subscription id (stable while the profile keeps its ICCID) |
| `key` | stable SIM key: HMAC-SHA-256 of the ICCID (trimmed, upper-case) with a per-phone secret, first 16 hex digits; `null` if the ICCID is unreadable. The secret is 32 random bytes made once in Prism's private storage (never backed up): clearing Prism's data or a new phone changes every key. Vector: secret `00 01 … 1f`, ICCID `8943174000000000000F` → `2391b49f6ab4dd54` |
| `active` | the profile is enabled now (`simSlotIndex >= 0`) |
| `slot`, `port` | SIM slot and eUICC port when active, else `null` |
| `number` | the SIM's own number in E.164, `null` if unknown |
| `carrier`, `name`, `carrier_id`, `color` | carrier name, user-visible display name, carrier id (`null` if Android has none), icon tint as `#rrggbb` |

All subscriptions Android knows are listed, active or not, except
satellite-only ones (`isOnlyNonTerrestrialNetwork`), sorted by `sub`.
`default_sms_sub` is `null` when there is no default SMS SIM.

The ICCIDs come from `SubscriptionInfo.getIccId()`, which Android fills for
the Device Owner holding READ_PHONE_STATE (TelephonyPermissions'
device-identifier access). If it gives none for a subscription Prism has
no key for yet, Prism allows itself the app op READ_DEVICE_IDENTIFIERS
through the shell server (the other way TelephonyPermissions accepts),
reads again, and sets the op back to `default` at once (unless it was
`allow` before); `dumpsys isub` masks them, so the shell can't simply print
them. Prism keeps each subscription's `key` (not the ICCID) in its private
storage, since a subscription id keeps its ICCID, so the op is needed once
per new SIM profile, not at every `sims`. The number comes from
`SubscriptionManager.getPhoneNumber` (READ_PHONE_NUMBERS), normalised as
above.

"On every subscription change" is `addOnSubscriptionsChangedListener`, which
also fires for changes that don't show here: Prism sends only when the
message (without `time`) differs from the last it sent. "Daily" rides on
Prism's 15-minute metrics job (hourly while the phone idles unplugged), so
it comes 24 h or a little more after the last.

### `sms`: one per new SMS/MMS row in `content://mms-sms`

```json
{"v":1,"phone":"demo-pixel","type":"sms","time":1795000000,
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

Which rows, and when (`GmMessageWatch`):

- A content observer on `content://mms-sms/` (2 s debounce) reads the SMS
  and MMS rows above the last `_id` seen of each (kept across restarts),
  200 of each kind at most per scan; if there are more, the next scan
  follows a second later. The first run only notes where the provider is:
  history is never sent. Drafts are skipped.
- `dir`/`status` from the SMS `type`: inbox `in`/`complete`; sent
  `out`/`complete`; outbox and queued `out`/`pending`; failed
  `out`/`failed`. From the MMS `msg_box`: inbox `in`, `pending` while it is
  only a notification (m_type 130, not downloaded), else `complete`; sent,
  outbox, failed as for SMS.
- A pending row is held up to 60 s and sent once with its final status, or
  as `pending` if it hasn't settled by then; a held row that disappears
  (an MMS notification replaced by the downloaded message, which is a new
  row) is dropped. The held rows are kept across restarts with the last
  `_id`s.
- **One MMS, two `sms`**: an MMS notification that isn't downloaded within
  the 60 s (auto-download off, roaming, no mobile data) goes out as
  `kind` `mms`, `dir` `in`, `status` `pending`; when it is downloaded later,
  the downloaded message is a new row and goes out again, as a second
  `sms` with `status` `complete` (its `at` may differ: the notification's
  date and the message's need not match). The bridge keys rows by
  (`kind`, `at`, `addrs`) and handles both; a `pending` MMS with no
  `complete` after it is one that hasn't been downloaded.
- `at` is milliseconds for both (the provider stores MMS dates in seconds;
  Prism multiplies). `addrs`: for an SMS its `address` (sender or
  recipient); for an MMS from its `addr` rows, coming in the sender and the
  other recipients, going out the recipients, never the SIMs' own numbers.
- Messages Prism can't read don't produce an `sms`: Android 17's telephony
  provider hides rows it marks restricted (`read_restriction` bit 0x10000,
  the views `sms_restricted`/`pdu_restricted`) from apps without the app op
  READ_RESTRICTED_MESSAGES, which Prism doesn't have (its mode is `ignore`;
  Google Messages has it). These look like messages withheld from apps for
  a while, such as one-time codes; Prism doesn't grant itself the op: the
  bridge needs no message withheld from apps. A restricted row that becomes readable later has an `_id`
  below the last seen and is not sent. So the `sms` stream is not complete:
  the bridge must not treat a missing `sms` as a lost message.
- If the relay can't be reached, messages wait (500 at most, the oldest
  dropped first) and go out in order, retried every minute. While the relay
  refuses Prism (401/403: a missing ACL entry, a wrong token), the wait
  doubles each time up to an hour. Waiting messages are kept in Prism's
  private storage (no backup), so a restart of Prism loses none; one sent
  just before a crash may come twice, which the bridge's keys absorb. An
  `sms` event is queued, and saved, before its row counts as seen.

### `health`: on change and every 6 h

```json
{"v":1,"phone":"demo-pixel","type":"health","time":1795000000,
 "messages":{"version_code":329729100,"sms_role":true,"doze_exempt":true,
             "bucket":10,"run_any_in_background":"allow","exempt":true,"running":true},
 "shell":true,"network":"wifi"}
```

`shell` says whether Prism's shell server is up (it sets the exemptions).
Fields that cannot be read are `null`.

| Field | From |
|---|---|
| `version_code` | Messages' package |
| `sms_role` | `Telephony.Sms.getDefaultSmsPackage` is Messages |
| `doze_exempt` | `PowerManager.isIgnoringBatteryOptimizations(Messages)` (the Doze allowlist) |
| `bucket` | `am get-standby-bucket` through the shell (`null` without it): 5 exempted, 10 active, 20 working set, 30 frequent, 40 rare, 45 restricted |
| `run_any_in_background` | the app op's mode through the shell (`allow`, `ignore`, …) |
| `exempt` | the app op SYSTEM_EXEMPT_FROM_POWER_RESTRICTIONS is `allow`, through the shell |
| `running` | `pidof` through the shell |
| `network` | the active network: `wifi`, `cellular`, `ethernet`, `other`, `none` |

"On change" is checked at Prism's start, at every metrics job run (15
minutes, hourly while idle; the job waits up to 30 s for it, so it runs
with the job's wakelock and network), after a `ping` (at most every 5
minutes) and after waking Messages; the message goes out when it differs
from the last (without `time`) or 6 h after it.

With the exemptions in place the bucket is 5 (EXEMPTED): on the owner's
Pixel (Android 17), tried on 2026-11-30, both the Doze allowlist and the
SYSTEM_EXEMPT_FROM_POWER_RESTRICTIONS op put Messages into bucket 5, and a
bucket forced to `rare` (`am set-standby-bucket`) stayed 5 while either
held; without them a forced bucket holds against prediction. Prism sets the
bucket to `active` as well, for the case that both are taken away.

### `pong`: answer to `ping`

`{"v":1,"phone":"demo-pixel","type":"pong","time":…,"id":"<ping id>"}`

## bridge → phone (`gmessages-phone`)

### `state`: on every bridge state change

```json
{"v":1,"phone":"demo-pixel","type":"state","time":1795000000,
 "state":"phone-not-responding","detail":"…"}
```

| `state` | Prism does |
|---|---|
| `connected` | clears its notification |
| `phone-not-responding` | clears its notification, re-applies the exemptions, wakes Messages (starts its process without UI), sends `health` (5 s later) |
| `unpaired` | urgent notification "Google Messages bridge unpaired" with an action opening Messages |
| `other-browser` | notification; the bridge re-activates itself |
| `error` | notification with `detail` after 15 min in this state |

- One notification for the bridge (tag `gmessages`), replaced by each
  state's; channels "Google Messages bridge" (default) and "Google Messages
  bridge: unpaired" (high). States Prism doesn't know change nothing.
- A `state` older than 10 minutes when it arrives (catch-up after a
  restart) still sets the notification, but doesn't re-apply or wake.
- `error`'s 15 minutes count from the `time` of the first `error` in a
  row; Prism keeps the state, its start and whether the notification went
  out across restarts, and checks at start, so an error that came due
  while Prism wasn't running is notified then, once.
- **Waking Messages**: Prism calls `getType()` on Messages' exported
  `SharedStorageProvider`
  (`content://com.google.android.apps.messaging.shared.datamodel.provider.sharedstorage.SharedStorageProvider/prism`).
  Binding the provider starts Messages' process if it isn't running;
  Messages answers "getType not supported", and nothing is read or
  changed. If Messages still doesn't run (`pidof`), the shell server does
  the same with `content gettype`. Messages' services aren't exported, and
  each of its exported receivers does work of its own, so this is the
  quietest way in; whether the web connection then comes back is up to
  Messages (the bridge's next request reaches it by FCM, which the
  exemptions let through).
- **Pairing**: Messages' Device pairing screen
  (`com.google.android.apps.messaging.ui.ditto.DittoActivity`) is not
  exported, and the shell user can't start it either (no
  START_ANY_ACTIVITY). The notification and its action "Open Messages"
  open Messages' main screen, and the text says where to go: your
  profile picture › Device pairing › QR code scanner.

### `ping`

`{"v":1,"phone":"demo-pixel","type":"ping","time":…,"id":"…"}`: Prism
answers with `pong`, always, and with a fresh `health` at most once every 5
minutes (it costs a shell command). A `ping` more than 5 minutes old when it
arrives (catch-up) gets no answer.

Messages for another `phone`, or with `v` other than 1, are ignored.

## The bridge's use of it

- SIM labels on rooms come from `sims` (display name, else carrier), matched
  to Google's SIM list by number, else by carrier.
- A room whose SIM is no longer `active` gets a notice, and sending falls back
  to the default SMS SIM with a notice instead of failing silently.
- An `sms` with no matching bridged message after 2 min makes the bridge
  resync that conversation (matched by `addrs` hashes and `sub`).
- `health` with `doze_exempt` false or `bucket` > 20 is logged as a warning
  and shown in the bridge's status.
