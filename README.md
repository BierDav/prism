<p align="center"><img src="docs/prism-logo.svg" width="128" alt="Prism logo"></p>

# Prism

Prism is the owner's companion for david-cluster-1: a macOS menu-bar app and
an Android app that show the cluster's and the machines' alerts, start T3
coding agents to fix them, and answer what agents ask, plus the
workers behind them and the `prism` CLI machines report with.

| Path | What |
|---|---|
| `cli/` | The `prism` CLI (Rust): `prism run`/`report`/`ping` on every fleet host, `prism host [check]` on the dev hosts (the host's replica of Prism's database, which runs the requests addressed to it through its own T3, with or without the cluster; `docs/worker.md`, "prism host"), `register-t3*` on every T3 host, `prism pair`/`machines` on a dev host or in a worker pod (`docs/worker.md`); `packages.<system>.prism` |
| `worker/` | The prism worker (Rust): Prism's server, a StatefulSet in the cluster serving `prism.quickme.at`, each pod a replica of Prism's Rocky database (`docs/worker.md`). `worker/Dockerfile` builds the image `ghcr.io/bierdav/prism-worker`, which also carries `prism` |
| `rocky-prism/`, `rocky-prism-ffi/`, `uniffi-bindgen/` | Prism's Rocky schema and client API, shared by the worker and the apps, and the apps' bindings to it |
| `deploy/` | The Kubernetes manifests Argo CD deploys (`apps/prism.yaml` in selfhosted-platform); CI pins the image here |
| `docs/prism-api.md` | The contract between the workers and the apps |
| `docs/placement.md` | Placement profiles moved to T3: what Prism still passes through, and the tables left for the schema 15 cleanup |
| `docs/gmessages-bridge.md` | The contract between the phone and the Google Messages bridge (the owner's fork of mautrix-gmessages): the SIMs, SMS/MMS metadata and Messages' health on the relay, and what Prism does when the bridge loses the phone |
| `ereader/` | **Prism for the e-reader** (a jailbroken Kindle): `prism-ereader`, the device's Rocky replica serving the owner's inbox on loopback, and the KOReader plugin that shows it (Tools → Prism); `packages.<system>.prism-ereader`, which fleet's `prism-eb-enroll` copies over SSH; `docs/ereader.md` |
| `tizen/` | **Prism for the Samsung TV** (Tizen 9): a .NET app that runs NetBird's static client in userspace, so the TV is a fleet peer and its sdb answers the dev hosts over NetBird; `packages.<system>.prism-tizen` (the unsigned package) and `tizen/enroll.py`, which signs it with the owner's Samsung certificates and installs it over sdb; `docs/tizen-tv.md` |
| `macos/` | **Prism for macOS**: a menu-bar popout with the server's alerts and agents, the hosts' performance and the subscriptions, the approval dialog, Touch ID and the Secure Enclave key; `install.sh` builds it |
| `shared/` | The code both apps share: Kotlin Multiplatform, a Kotlin Toolchain module the Android app depends on, linked into the Mac app as `PrismShared.framework` (Kotlin/Native, built by Nix); `shared/README.md` |
| `android/` | **Prism for Android**: the same, a StrongBox key behind a fingerprint; Kotlin and Jetpack Compose (Material 3 Expressive), built with the Kotlin Toolchain (`android/module.yaml`) |
| `project.yaml`, `kotlin`, `libs.versions.toml`, `build-plugins/` | The Kotlin Toolchain's project (`./kotlin`, its wrapper; no Gradle): the apps' modules, their libraries, and the plugins that build the Rust code the apps need with cargo as part of their builds (`uniffi`: rocky-prism-ffi's bindings and host library for shared/; `android-natives`: the Android libraries) |
| `android/shizuku/` | Shell access (uid 2000) on Android: Prism's own shell server, started by the dev hosts' prism host over adb, which also serves apps built on Shizuku's API (v13) as Shizuku would, with Prism asking the owner per app; the native starter and the contract with the cluster; derived from Shizuku (Apache-2.0) and Shizuku-API (MIT), notices in `android/shizuku/NOTICE`; `android/shizuku/README.md` |
| `android/netbird/` | NetBird's client library (github.com/netbirdio/netbird v0.83.1, `client/android`, BSD-3-Clause; notice in `android/netbird/NOTICE`, also in the APK), built with gobind and the NDK; the app joins the owner's NetBird network itself (`netbird/NetbirdVpn.kt`, a VpnService), enrolled once by the setting `netbird_setup_key`, which only enrollment over USB writes; it routes the NetBird peers, the resources (networks and domains) switched on on the Phone tab's "Resources" page (none by default), and everything through an exit node if one is picked there (`Client.networks()` / `selectRoute` / `deselectRoute`, kept in the app's preferences and applied again on every connect and route change) |
| `android/publish.py` | Signs the APKs and uploads them to the Prism workers, where the phone updates itself from (CI, on every push to `main`: `.github/workflows/android.yaml`), and uploads the phone's settings (`--settings-only`, fleet); builds the release APK first (`android/build.py`) unless given one |
| `android/enroll.py` | Enrolls the phone over USB: installs Prism, makes it the Device Owner, writes its settings (fleet's `prism-phone-enroll` on david-mb; `docs/android-enrollment.md`) |
| `flake.nix` | `packages.<system>.prism` (the CLI, also `default`), `prism-worker`, `android-prebuilts` and `netbird-android` (the app's prebuilt native code), `prism-shared-framework` and `prism-macos-app` (Apple Silicon); `lib.macosApp`; checks. The CLI, `prism-worker` and the framework are downloaded where CI has built these sources (`host-programs.json`), else compiled |

Both apps have a generic **approval** queue (`shared/`, `Approvals.kt`):
something asks the owner to approve, the app shows what is asked, and Approve
signs it with the device key (Touch ID or a fingerprint; SSHSIG, namespace
`approval@prism.quickme.at`). T3 approvals appear here when Prism has a scoped client session on that host.

When a device can't reach the workers, it sends its fixes, agents,
follow-ups, stops and answers to T3 itself, over NetBird, with T3 sessions
each fleet T3 host registers for it; nobody pairs by hand
(`docs/direct-fix.md`).

The dev hosts form a mesh (`prism host`; `docs/worker.md`, "prism host"), a
decentralized version of xAI's Grok Bot: each dev host's T3 with its agents
is one bot, on the owner's own machines rather than in one vendor's cloud,
and the host you address from any device answers in place. Prism's
replicated threads and requests carry the messages, so the hosts keep
working while the cluster is down, with no central service in between.

[fleet](https://gitea.quickme.at/david-cluster-1/fleet) deploys the CLI
(trait `prism-client`) and the Mac app (trait `prism`) from this repository,
pinned by commit (`prism` in its `flake.nix`). It also uploads the phone's
settings to the Prism workers (`android-publish --settings-only`) and enrolls
the phone (`phone-enroll`). The Android app itself doesn't go through fleet:
CI builds, signs and publishes it on every push to `main`
(`.github/workflows/android.yaml`).
When `main` changes `cli/`, `macos/`, `shared/`, `android/`, the cargo
workspace or `flake.*`, the
`fleet-prism` CronJob in `selfhosted-platform` bumps that pin automatically
within five minutes, and every host then deploys `main` on its own. For a
change to the cargo workspace or `shared/` it first waits until CI has tested
and built it, as the hosts download that build (`host-programs.json`,
`scripts/host-programs.py`).

## The apps

### Prism for macOS

The menu-bar popout's tabs:

- **Alerts**: the server's open alerts and machine events, grouped by
  category (most severe groups first) with their severity; per alert the agents
  it started (Open in T3) and the quick actions fix and a free-text instruction.
  The model and reasoning level for new agents are picked below them. The
  menu-bar glyph shows the number of open critical alerts, and new alerts and
  agents' questions come as notifications.
- **Machines**: every fleet host's and cluster node's CPU, memory, disk,
  network, load, uptime and battery, with the last two hours of CPU and
  memory (`GET /v1/machines/metrics`); click a host for its filesystems.
- **Subscriptions**: the small scripts the phone's assistant writes ("Notify
  me when …"), which the leading worker runs on a cron schedule: each one's
  schedule in words, urgency, last and next run and last error, and the
  notifications they sent; click one for its description, time zone, last
  log and script, to change its urgency, pause or resume it, run it now or
  delete it. Their notifications come by urgency: `silent` without sound,
  `normal` with, `urgent` time-sensitive with sound, `ring` repeating its
  sound until the notification is clicked or the popout opens (at most five
  minutes); a click opens the notification's link, else this tab.
  (Time-sensitive needs an entitlement `install.sh` doesn't sign with; without
  it they come as regular notifications.)
- **Wi-Fi** (the Wi-Fi icon): the reliable networks the Mac leaves the
  phone's hotspot for, and the phone's hotspot it joins after asking the
  phone; add the current, a nearby, a known or a typed network, or remove one
  (docs/hotspot.md).

**Click'n'Load** (`macos/ClickNLoad.swift`, docs/click-n-load.md): on
127.0.0.1:9666 Prism answers link sites' Click'n'Load buttons the way
JDownloader does. It hands the links to Ferry, the owner's downloader, which
adds them as a package right away, and a notification says what Ferry made
of them. With it, Prism solves the captchas Ferry meets when it signs in to
a hoster (`macos/FerryCaptcha.swift`), as JDownloader's browser solver does,
and downloads for Ferry what a file server gives only to a browser that
passed its check (`macos/FerryDownload.swift`).
It is on where fleet sets `fleet.prism.clickNLoad`. Prism for Android does
the same Click'n'Load on the phone (`ClickNLoad.kt`), with the settings
`ferry_url` and `ferry_token`; the captchas and browser downloads stay on the
Mac.

Approvals are generic (`shared/`: `Approvals.kt`): something asks, with a
title, its source, a summary, details and optionally the T3 thread that asks,
and the dialog shows it until it expires; the menu-bar glyph is filled while
one waits. This Mac's public key is in the popout's ⋯ menu (Copy Public Key)
and `prism pubkey`. Approve takes one touch of Touch ID
and signs the approval with the Secure Enclave key (SSHSIG, namespace
`approval@prism.quickme.at`); Deny is Esc. T3 approvals offer one-time or session approval where the provider supports it.

The Mac's Prism data is its own replica of Prism's Rocky database
(`~/Library/Application Support/Prism/rocky`), enrolled from the
provisioning fleet writes for it (`rocky.provisioningFile` and `rocky.peers`
in the app's config) and synced with the workers on its own; there is no
token and no sign-in. Push is the relay's `prism-events` topic. The key and
the approvals' history live in `~/Library/Application Support/Prism`.

The Mac uses its replica as the phone does, through `shared/`:
`PrismReplica.client` answers every API call from the replica,
`RelayStream` reads the push, and the views show shared/'s objects
(`Api.kt`) as they come. The Swift code (`macos/Alerts.swift`) keeps only
what is the Mac's own: the popout, the notifications and the Secure Enclave
key.

**Trackpad media gestures** (`macos/Trackpad.swift`,
`macos/TrackpadGestures.swift`): tap with four fingers to play or pause
the current Now Playing session, or open Metrolist when there is no session.
Swipe up or down with four fingers for the volume, and right or left for
the next or previous track. A track skip has a
commit point 16 mm out, with the haptics of Android's expressive
notification swipe: short of it a low tick every 60 ms, also while the
fingers rest, swelling from nothing as they near the point; crossing it an
approving da-dum that releases like a spring (one softer bounce), and after
that nothing more. Going back under it with the fingers down plays it
backwards (DUM-da), cancels, and the ticks resume. The direction is the one
the swipe started in: turning back fades the ticks out, and past the start
there are none and no skip the other way. The skip happens when the fingers
lift (or after a quick flick). Each volume step is 1/32 every 3 mm of slow
travel, with a haptic tick on each that follows the volume, faint near 0 %
and stronger towards 100 %, and the commit's spring once as it arrives at
either end. Faster swipes are accelerated like the pointer, up to 8×, so a
quick 25 mm flick sweeps the whole range. The volume is set through
CoreAudio, finer than the volume keys' 1/16, without a HUD: the haptics say
it. Once a gesture has started it goes on until the last finger lifts, and
the page doesn't scroll meanwhile.

The contacts come raw from MultitouchSupport. Motion is the median of the
per-finger deltas, so a finger landing or lifting moves nothing. Thumbs and
palms (ellipses over 13.5 mm; fingertips are about 8) never count as
fingers, and any fifth contact rejects the gesture. A small
logistic-regression model decides from the motion's shape whether it was a
deliberate swipe and not a pinch, a rotation, or three fingers beside a
resting thumb. Volume steps go through a detent quantizer with hysteresis.
The scroll stops as soon as three fingertips touch, before the fourth lands,
so two fingers landing first can't start a page swipe, and holds 250 ms
after the lift, as the scroll runs behind the frames and still sends the
gesture's late fling. Scroll capture and the media keys need Accessibility.
4-finger swipes must be off in System Settings (Spaces on three fingers).

`~/Library/Application Support/Prism/trackpad.json` overrides the tuning
(`GestureTuning`: `stepMM`, `volumeStep`, `accelMax`, `trackMM`,
`crumbleInterval`, `leftIsNext`, `enabled`, `logEvents` for diagnostics, …)
and is read again live. The model's weights are hand-set until
`trackpad-train` fits them to recordings of the owner's hands: record with
`trackpad-record swipe-1.jsonl` (deliberate swipes) and `trackpad-record
other-1.jsonl` (scrolling, pinches, resting hands), check with
`trackpad-replay`, then train with `trackpad-train swipe-*.jsonl
other-*.jsonl`. These and `trackpad-status` and `trackpad-haptic` are
subcommands of `/Applications/Prism.app/Contents/MacOS/Prism`.

On a Mac, `prism pubkey | self-test | sign -n NAMESPACE FILE | preview` run
the app (the CLI hands these subcommands to
`/Applications/Prism.app/Contents/MacOS/Prism`).

### Prism for Android

The same alerts and actions, the Machines tab with the hosts' performance,
approvals signed with a StrongBox key behind a fingerprint, T3's questions
answered on the phone (approvals and questions each wait as a sticky
notification until they are decided or answered, here, in T3 or elsewhere;
it opens them full screen: `ApproveActivity`, `Questions.kt`; the device
key to copy is on the Phone tab), the Subscriptions tab (what the
assistant's subscriptions watch, each with its schedule, urgency and last
run, and the notifications they sent; one opens with its log, error and
script, to pause, run now, delete or make louder or quieter;
`SubscriptionsTab.kt`) and their notifications by urgency, where `ring`
rings like an alarm, full screen over the lock screen and through Do Not
Disturb, until dismissed, at most five minutes (`RingActivity.kt`), the
phone's metrics, NetBird (with an exit node to pick on the Phone tab, for
all of the phone's traffic) and the shell: a server running as the adb
shell user, which the dev hosts' `prism host` starts over wireless debugging
after each reboot, and whose own adb endpoint on NetBird keeps agents'
`adb -s david-pixel` working on cellular (never adb over TCP 5555), and
which apps built on Shizuku's API use
in place of Shizuku once the owner allowed them (Phone tab › Shell;
`android/shizuku/README.md`). Set as the phone's digital assistant
app, a long press on the power button (also on the lock screen) brings up
Prism's composer over the live app: on a Pixel the screen squeezes in under
the press and springs back (SystemUI's invocation effect, which Prism asks
for as the Google app does), Gemini's edge glow plays once round the
display (`EdgeGlow.kt`, its shader unchanged), and a swipe up on the
overlay or Back takes it away. It opens without listening; the power button
held again over it starts the voice input, as its mic does. A touch and hold on Pixel Buds brings it up
too, in place of Gemini (`BudsAssistant.kt`, `docs/pixel-buds.md`), and so
does saying "Sarah" with the wake word on (Phone tab › Wake word,
`wake/`, `docs/wake-word.md`). The mic
opening and closing and a request going out sound as in Gemini, on the phone
and on headphones (not on a Bluetooth speaker or in the car, which get the
phone's): Gemini's own sounds, played from the Google app (`Earcons.kt`).
While it listens the overlay holds audio focus as Gemini does, so music
pauses and comes back after the turn; during a call (cellular, a VoIP app's,
on the Mac or on the watch) it doesn't listen by itself, and placing a call
or starting playback waits for the owner's tap on a confirmation
(`docs/assistant-audio.md`). The composer and its chips look like
Gemini's input card (Gemini's own colours, its halo round the card); it
spreads over two rows while typing and spans the screen while the keyboard
is up or an answer shows. Agents start on the machine and project Prism picks
from the request, placed by T3's own default profile (or the T3 profile the
owner names to the assistant). Type, or tap the
mic: Google's recognizer (Speech Services by
Google, through Android's SpeechRecognizer; `Voice.kt`) listens while
Gemini's voice bars move, and what it hears is sent (tap the bars to edit it
first). Send starts the agent directly, after unlocking if needed
(`AssistActivity.kt`; while the leading worker hasn't run the start yet, the
overlay asks again with the same request ID until the agent exists), and the
overlay stays: it follows the agent live,
its words and steps, from its T3 thread (`AssistConversation.kt`,
`GET /v1/agents/{id}/activity`), and what you send next goes to the same
thread (`POST /v1/agents/{id}/messages`); + starts a new request. The
assistant's conversations are kept in Prism's replica (`assistant_*`
tables, so on every device and across reinstalls). Above the panel (or
the card) a strip shows every chat of the last 15 minutes as one Material
Symbols icon and one word, the newest at the right, where the right thumb
is (`assistant/RecentChats.kt`): the assistant's model picks the
label once the owner said what a chat is about, from every icon name there
is and the labels already in the strip (`assistant/ChatLabeler.kt`,
`assistant/core/ChatLabels.kt`; kept on the phone by conversation). A tap
opens a chat, also while it or another still answers: each runs on in its
own session, and its chip shimmers meanwhile. With the overlay closed or the
screen off it runs on too (the phone stays awake for it), and a notification
brings its answer; opened again while it runs, the overlay is on that chat. The chat shown has a squarer
chip; tapped again it closes, and the field starts a new chat. A chat
opening rises out of the composer and closing sinks back into it; from one
chat to another the panel takes the next one's size as they cross-fade. A
chat waits for its label as a skeleton, which a soft edge then wipes into
the label. The icons are drawn
from Material Symbols Rounded (Apache-2.0, notice in
`android/assets/licenses/NOTICE.MaterialSymbols`), one static instance in
`android/res/font/`. Asked to be told, alerted or rung when something
happens ("ring my phone when the ticket sale opens"), the assistant
finds out what is meant (a web search, for instance), writes a
subscription's script, tries it on the leader (`test_subscription`) and
saves it with the phone's time zone (`create_subscription`;
`assistant/SubscriptionTools.kt`). The answer panel above the card is Gemini's (its controls
above it, its bubbles and fading edges). Dragging the card up grows it with
the finger and, past a threshold, into the conversation full screen in the
same window (a shared transition; Back shrinks it into the card again), and
from there the Chats screen (`assistant/AssistHistory.kt`) lists the
conversations newest first, opens one, continues it and deletes it. Full
screen, the keyboard pushes the chat up as it comes, and a drag down over the
chat takes it down with the finger; let go, it is gone
(`assistant/KeyboardPull.kt`). What is sent shows in the chat at once; while
a turn is at work it waits at the end, marked, until the turn reads it. Every
card in a conversation is an A2UI surface (a2ui.org, v1.0), drawn by Google's
Compose renderer (androidx.a2ui) with Prism's catalog
(`https://prism.quickme.at/a2ui/catalog/v1`: A2UI's basic components and the
cards, `assistant/a2ui/`, `assistant/core/PrismCatalog.kt`): a tool's card is
a surface with its component at the root, and the model composes its own with
`show_ui` (a picker, a small form), checked against the catalog. Only the
buttons of a card a tool made act on the phone (call back, a switch, open the
alarms in Clock, …), and the model hears of it in its next turn; anything on
a surface the model composed is only ever the next turn, and `show_ui` can't
change a tool's card. The surfaces are what a conversation stores (old typed cards
open as surfaces).
`show_map` puts places on a map in the chat, with pins, lines and circles
(`assistant/a2ui/MapUi.kt`, Google's Maps SDK for Android, which is free),
drawn on a quiet map (`assistant/a2ui/MapInk.kt`). As on Google Maps, places to
choose from look different from a way to go (`core/MapLayout.kt`). A line can be a
route along the streets, on foot or by car, which the phone gets from the
gateway's `maps__compute_route` (`assistant/MapRoutes.kt`).
Its key comes from the `PRISM_MAPS_API_KEY` secret of the APK build; a build
without it lists the places instead. The places themselves come from the
gateway's `maps__search_places`.
Android launches the overlay in its assistant layer so it doesn't appear in
the app switcher. If Android sends another assistant invocation from a
diagonal corner swipe while Prism is in focus, that swipe closes the overlay.
The overlay requests a hidden navigation bar that Android can reveal with a
swipe. Swipe up from just inside the overlay or use Back if Android takes
the edge gesture. Tap the composer to bring up the keyboard; its window
covers the bottom edge while typing. On upgrade Prism switches an
existing Prism assistant selection to the new service if it has secure
settings access. If needed, choose **None**, then **Prism** under
**Settings → Apps → Default apps → Digital assistant app** to switch manually.

**On the watch.** The owner's watch (`david-watch`, a Pixel Watch on Wear
OS) runs the same code (`android/src/at/quickme/prism/watch/`, `Watch.kt`) in
an APK of its own (about 6 MB, `android/variants.py`), and the phone is its hub over Play services' Data Layer, which only apps with
one package and signature share. On a watch none of the phone's services
run (no replica, no relay connection, no NetBird). Its own screens are Wear
Compose: the inbox and the agents, one approval, one question, one agent,
the assistant.
- **The phone first:** costly work (update checks, the shell server's signal)
  runs on the phone while it is in Bluetooth's range, on the watch only when
  it isn't (`PhoneTasks.kt`, `core/PhoneFirst.kt`, ADR 0011).
- **Approvals and questions:** the phone writes its pending approvals and
  open questions to the watch whenever they change (`PhoneHub.kt`), and the
  watch shows each as its own notification and screen (the phone's are
  ongoing, which Wear OS never mirrors). An approval approved on the watch is
  signed with the watch's own StrongBox key, which signs only while the watch
  is unlocked, i.e. on the wrist. The phone hands it to the workers as
  `david-watch` (`watch_name`), and they check it against
  `devices.david-watch.key`. An answer to a question goes the same way.
- **Agents:** the phone writes the server's agents to the watch (the
  active ones, then those that ended in the last 7 days; at most 12), but only
  when one starts, ends or begins to wait, so the watch doesn't wake for every
  step (`WatchAgents.kt`). One agent's screen (`WatchAgentScreen.kt`) asks the
  phone for its latest steps, every few seconds while it works and the screen
  is on. From there the owner replies into its thread (spoken and written
  down by the phone's dictation, as for the assistant, or typed), answers its
  question or stops it. The phone does each as its own agent screen does.
- **Assistant:** the watch's button (VOICE_ASSIST, with Gemini off for the
  owner) opens Prism's assistant (`WatchAssist.kt`). It listens on the watch
  while Gemini's watch animation plays (`WatchGlow.kt`) and streams the mic
  to the phone, which writes it down as it does its own speech (Claude's
  dictation in `dictation_language`, German by default; `WatchVoice.kt`).
  The phone's assistant does the turn with all its tools, and the watch
  shows the answer as it comes.
- **Battery:** the watch's battery readings and batterystats (through its
  own shell server), taken as the phone's Metrics takes them, go to the
  phone, which pushes them (`instance="david-watch"`).
- **adb:** the cluster reaches the watch through the phone: the phone's
  NetBird ports 5557-5558 go over a Data Layer channel to the watch's
  loopback (`AdbBridge.kt`): to adbd while it listens (wireless debugging, on Wi-Fi), else to the
  shell server's own adb endpoint. So the watch needs no NetBird, and Wi-Fi only
  until the shell server runs (after a reboot). Nothing
  runs while nothing is connected.

Enrolling it: `docs/android-enrollment.md`, "Enrolling the watch".

**The Google Messages bridge.** The owner's SMS and RCS reach Matrix through
mautrix-gmessages, which talks to the unmodified Google Messages on the
phone. Prism keeps Messages reachable in the background (Doze allowlist,
power-restriction exemption and no force stop; `BackgroundPolicy.kt`,
setting `background_exempt`), reports the SIMs, the metadata of every new
SMS/MMS (never bodies, other parties' numbers only hashed) and Messages'
health to the bridge on the relay, and reacts to the bridge's state: it
wakes Messages when the bridge says the phone doesn't answer and asks the
owner to pair again when it was unpaired (`Gmessages.kt`,
`docs/gmessages-bridge.md`).

**App actions.** The assistant finds and runs what other apps offer through
Android's AppFunctions (search a media app and play a film on the TV), app by
app as the owner allows them on the Phone tab. Android doesn't let Prism use
them itself; the way through Prism's shell is off until the owner switches it
on (`docs/app-actions.md`).

**Google Home.** The assistant lists the owner's Google Home devices and switches their lights, plugs and switches (home_devices, home_control) through the CLIProxy MCP gateway's `googlehome` server, so Google Home is connected there, not on the phone (ADR 0004, `assistant/core/GatewayHome.kt`). A plain request ("Turn LED off and main light on", "alle Lichter an") runs on the phone without a model (`assistant/core/HomeRequest.kt`), and every answer says device by device what Google Home confirms, never "on" for a light that didn't change. A change runs without asking (ADR 0006) and leaves a compact card in the conversation: a quick-settings tile for each device it touched with its state (a tap switches it, a swipe across dims it, both at once without waiting for Google), and Undo, which puts everything back as it was before (`assistant/core/HomeCard.kt`).

The calls, their objects and the push stream are `shared/`'s
(`PrismReplica.client`, `PrismClient`, `Api.kt`, `RelayStream`), as on the
Mac: every call is answered by the phone's own Rocky replica, enrolled from
the settings `rocky_provisioning` and `rocky_peers`. The app keeps what is
Android's: opening the replica (`PrismApi.kt`), the notifications
(`PrismPush.kt`, run by `PushService.kt`, which also reloads the screens
when the replica syncs) and the screens.

Kotlin with Jetpack Compose and Material 3 Expressive, built with the Kotlin
Toolchain (`android/module.yaml`; it drives Android's build tools itself, R8
for a release). The build also builds rocky-prism-ffi for arm64-v8a and
armeabi-v7a with cargo and the NDK, and unpacks NetBird's library and the
shell starter, which Nix builds (`nix build .#android-prebuilts`) and the
build downloads by hash (`build-plugins/android-natives`). The phone runs it
as its Device Owner and updates it from the Prism workers and its settings
from its replica (`docs/android-enrollment.md`). A debug build
(`./kotlin build -m android`) is the same package, debuggable, with sample
data; it is signed with a debug key, so it can't replace the enrolled
phone's release app.

What a build needs on the machine: the Kotlin Toolchain's wrapper fetches
its own JDK and Android SDK; cargo (rustup, which adds the Android targets'
standard libraries itself) for the Rust code; the NDK comes from the SDK.

The `@Preview` composables in `android/previews/` show the screens with the
debug build's sample data (`Sample.kt`: shared/'s objects, which sample mode
also serves as the server's JSON through a `PrismTransport`). Nothing compiles
or renders them now: the move to the Kotlin Toolchain dropped the Nix build
that drew them headless as PNGs (`android/previews/render/Render.kt`,
`android/deps/previews-lock.json`).

### Tests

```sh
./kotlin test -m shared --platform jvm   # shared/'s checks on a JVM, with a Rocky replica
./kotlin test -m android           # the Android core tests (android/test/)
./kotlin build -m android          # the debug APK, with sample data
python3 -I android/build.py        # the release APK (unsigned), with the commit's version
nix flake check                    # the CLI and the worker
prism self-test                    # SSHSIG approvals and enrollment messages against ssh-keygen -Y verify, and shared/
prism preview --dark --expand 40   # the Mac's popout with sample alerts, in a window for screencapture
prism preview --machines --snapshot m.png   # the Machines tab with sample hosts, drawn into a PNG
prism preview --subscriptions --snapshot s.png  # the Subscriptions tab with sample subscriptions and notifications
prism preview --approval --snapshot d.png   # the approval dialog with a sample approval
```

## The server

The prism workers (`worker/`, [`docs/worker.md`](docs/worker.md)) receive
Alertmanager webhooks and failure reports from machines, keep them with an ID
each (`#12`), push a wake-up to the apps, and start T3 coding agents when the
owner acts on them in an app: on the cluster's GitOps repository or on the
machine itself. The apps open the agent's T3 thread themselves.

Prism's state is one Rocky database: every worker, the phone and the Macs
hold a full replica and sync it peer to peer over
`wss://prism.quickme.at/rocky/<pod>`. The apps read their replica and ask for
anything with a side effect by writing a request row, which the leading
worker runs. The paths and objects the apps use are
[`docs/prism-api.md`](docs/prism-api.md); pushes go to the ntfy topic
`prism-events` on the relay (`ntfy.quickme.at`).

For example, the nightly Homebrew update fails on david-mb. `prism run`
reports the failure with the output's tail, and the phone shows it. You tap
Fix, or write "update Xcode's command line tools first", and an agent works on
david-mb; the app opens its thread in T3. The next successful run clears the
event.

In the cluster, three workers run as a StatefulSet on different nodes; any
of them can fail without losing an alert. One holds the
`prism-worker-leader` Lease and does the once-only work.

### What the owner can do

All from the apps:

| Action | What happens |
| --- | --- |
| Fix an alert | Starts an agent that investigates the alert and fixes it where appropriate, on the alert's machine if it has one. |
| Fix an alert with an instruction | Starts an agent with the instruction and the alert. |
| `fix`, `do`, `alert`, `deploy`, `retire` with a request | Starts an agent for the task, on the cluster or a named machine (`alert`, `deploy`, `retire`: cluster only). |
| Model and reasoning | Selects the model and reasoning level for future agents. |
| Machines | Lists the machines, how Prism reaches them and their open events. |
| Machine metrics | Shows each host's CPU, memory, disk, network, load and uptime, read from the cluster's metrics store. |

Categories and descriptions for alerts come from the catalog in
[`rocky-prism/src/alerts.rs`](rocky-prism/src/alerts.rs) (`CATALOG`): alert
names for rules and CronJob reports, check names for machine checks. Add an
entry there with every new alert. An alert it does not know is in "Other".

#### Agent prompts

How to work for Prism lives in the `prism` skill in fleet
(`agents/skills/prism/SKILL.md`), which fleet installs for Claude, Codex and
OpenCode on every host. It covers the cluster and machine targets (where the
thread runs: on the machine, or on an SSH runner), `ssh <user>@<host>`
between hosts, how alerts end, and one section per task (`fix`, `do`,
`investigate`, `instruction`, `alert`, `deploy`, `retire`). Prism's prompt only
names the task and target, tells the agent to read the skill file
(`~/.agents/skills/prism/SKILL.md`; the skill loads only when invoked by
name), and adds this run's facts: the owner's request, the machine's
description and the alert with its ID, marked as untrusted data. Change agent
behaviour in the skill, not here.

#### Agents

Prism records every agent it starts with its T3 thread (environment ID,
thread ID and the machine that runs it), and watches it: every 10 seconds
while it runs, every 5 minutes after, for three idle days. It records the
final message of each turn and pushes `agent.finished`.

Any other top-level T3 thread that finishes a turn reaches the phone as
`thread.finished` ("Finished threads" channel), but only while the owner is
away from their Macs: each Mac reports whether the owner is at it
(`macos/Presence.swift`: asleep, screen locked, lid closed outside clamshell
mode, displays asleep, or a minute without keyboard or mouse input means
away). A turn that ends while they are at a Mac is held; input after it
drops it, and the idle minute running out without input sends it then
(docs/worker.md, "Finished threads"). The notification goes again by itself
(`thread.cleared`) once the thread runs again, or once the owner settles,
snoozes or archives it in T3, or reads it there on a T3 that reports
`lastVisitedAt`.

#### Questions

The question scanner is the one source of agent questions: about every 30
seconds it lists the waiting and running threads on every T3 Prism reaches
(the machines it calls and their T3 links), records each pending question,
pushes `agent.question` once and `question.closed` when it is no longer
pending. For Prism's own agents it also records that they wait for an answer.
The owner answers in the app or in T3, and follows up in T3.

#### Subscriptions

Ask the phone's assistant to keep watch ("notify me when Theo updates his
t3skills repo", "ring my phone when the ticket sale opens"). It works out
what you mean (it looks the repository or the shop up, and asks when it
isn't sure), writes
a small JavaScript script for it, tests it on the workers, and saves it as a
subscription with a cron schedule and an urgency: `silent`, `normal`,
`urgent`, or `ring` (the phone rings like an alarm, through Do Not Disturb,
until you dismiss it). The leading worker runs each script on its schedule in
a sandbox (QuickJS, with only `fetch` to the public internet, a `state`
kept between runs, and `notify`), and the apps
notify you when it finds what you wait for. The Subscriptions tab on the Mac
and the phone lists them with their last run, their errors and what they
sent, and pauses, runs or deletes them. A script that fails three runs in a
row raises a warning alert (`SubscriptionFailing`, in the Alerts tab's
"Subscriptions" group, with the error), which its next good run ends
(docs/prism-api.md, "Subscriptions";
docs/worker.md, "Subscriptions").

A subscription can also do things for you: its script reads with the tools of
your gateway (calendar, Moodle, …) and proposes what to do, such as a calendar
entry, a message or an alarm. The phone's Inbox shows each one exactly as it
would be done, to approve or dismiss, and a subscription's sheet has a switch
for each kind of thing it may do without asking (docs/automations.md, with a
school week as the example in `examples/automations/school/`).

### Machines

Prism is a T3 client of every machine it has a session with, all on the same
level: it calls each machine's own T3 MCP endpoint with its own session. The
cluster machine (`cluster_machine`, david-server) also hosts the cluster's
selfhosted-platform project, where agents for the cluster run. An agent for a
machine is reached in one of three ways, and its prompt says which:

- **Directly.** Prism has a session with the machine (its configured
  `t3_url` and `t3_token` secret, or a session `pair` stored). The thread runs
  on that machine.
- **Through a link.** Prism has no session with the machine, but a machine it
  has one with links it in T3 (the machine's `via`, otherwise any of them).
  Prism calls that machine's T3 with the link's `environmentId`; the thread
  still runs on the target machine itself.
- **Over SSH.** The machine has no T3 (`"t3": false`). The thread runs on the
  first `ssh_runners` machine that answers (directly or through a link) and
  works on the target with `ssh <ssh_user>@<machine>`. The prompt tells the
  agent explicitly that it does not run on the target.

A target of `via/machine` picks the linking machine, or the SSH runner. Configure the
machines in `machines` (`prism-config` in selfhosted-platform): `aliases`, a
`workspace` (the T3 project root there; each agent gets a new T3 worktree of
it from the remote's default branch, or the checkout itself when the project
has no git remote; without one the agent gets a scratch folder; SSH agents use
the runner's), a `description`, `environment` (the T3
label when it differs from the name), `t3_url` (the origin Prism reaches the
T3 at, without `/mcp`), `t3_token` (the secret holding a configured session),
`via` and `t3`. `machine_instructions` is added to every machine agent's
prompt. A machine some session's T3 links but the config does not name works
under its link label.

Prism checks the route before it launches anything: a machine that is asleep
or offline, or has no route, gets an answer (HTTP 503) instead of an agent.
Prism gives up on a machine whose T3 does not accept a connection within 10
seconds. It pushes a daily notice while a paired session, or its credential
for the cluster's T3, expires soon. The watcher asks the T3 the agent was
started on.

Machines in Prism's config with a T3 of their own pair themselves: fleet's
hourly `prism-t3-client-session` job runs `prism register-t3-mcp
http://<host>.netbird.cloud:3773` on every T3 host. It asks the workers
whether they want a session from that machine and when theirs expires
(`GET /v1/t3/mcp-session`); when it is missing or expires within 15 days, the
host mints a 30-day MCP session with its own T3 (as `register-t3-devices`
does for the devices) and registers it (`PUT /v1/t3/mcp-session`), with the
access the session had (default `full-access`). So a new database or an
expiring session needs nobody. Today that is david-mb and the cluster
machine, david-server; david-mm-linz is reached through david-mb's T3
(`via`). The cluster machine's configured credential (`T3_ACCESS_TOKEN`,
selfhosted-platform's `scripts/setup-alerting-t3.py`) is only the fallback
until it has registered a session and after its session expired; its expiry
notice stays quiet while the session is current.

To pair Prism by hand with any other machine's T3, or to choose its access,
create a fresh pairing link in that machine's T3 access settings, then pass
it on stdin in the pod (it never appears in arguments or logs):

```sh
kubectl -n monitoring exec -i prism-worker-0 -- /prism pair david-mb < link.txt
kubectl -n monitoring exec -i prism-worker-0 -- /prism pair david-mb read-only < link.txt
echo "https://t3.example.com <code>" | kubectl -n monitoring exec -i prism-worker-0 -- /prism pair new-machine
```

Prism pairs like any MCP client: it registers as the OAuth client "Prism",
approves itself with the pairing code (PKCE), and stores the access token in
its database (`t3_sessions`). It sends the code to the machine's
`t3_url`; without one, it replaces a LAN address in the link (an IP address,
`localhost`, a `.local` or single-label name) with
`<machine>.<netbird_domain>`. It checks the T3's label against the machine
name (or `environment`) before it uses the code. Access defaults to
`full-access`; `read-only`, `approval-required`, `auto-accept-edits` and
`auto` are also supported, and the code must permit it. A new code renews the
session. The cluster machine, machines with a configured `t3_token` and
machines without T3 need no pairing. An exchange is not retried
automatically after an error because a code can only be used once.

A machine that should only report events needs just a token.

#### Events from machines

Machines report check results to the workers at
`https://prism-events.quickme.at/v1/` (the same workers as
`prism.quickme.at`):

```sh
prism run brew-update -- /path/to/brew-update   # what scheduled jobs use
prism report --output - brew-update failed < log
prism ping                                      # check the token
prism notify "Backup done" "412 GB in 3 h"      # notify the owner's phone and Macs
prism ring "Deploy failed" "nixos-cluster-deploy exited 1"   # ring the phone
```

`prism notify [--urgency silent|normal|urgent|ring] [--url URL] <title>
[body|-]` notifies the owner from this machine, and `prism ring` is
`--urgency ring`: the phone rings like an alarm until dismissed. Any agent on
a fleet host can use it ("ring me when the build is done"); a retry sends
nothing twice, and a machine may send 30 an hour. The notification names the
machine and shows on the Subscriptions tab's recent notifications.

- `prism run` passes the command's output through and exits with its code.
  A failure reports `failed` with the last 4,000 characters of output, the
  command and the exit code. A success reports `ok`. A report that can't be
  delivered (after three tries) is a warning on stderr. It never changes the
  job's result.
- A failure opens an alert in Prism itself, `HostCheckFailed` labelled
  `machine`, `check`, `severity` (default `warning`) and `source=prism`, with
  the output and command, an ID per episode and an `alert.firing` push.
  Failures of the same check keep the episode open and update it. Only an
  `ok` report ends it, with an `alert.ended` push; the next failure is a new
  episode. A check that is retired ends its event with one last
  `prism report <check> ok` on that machine. Machine events do not go through
  Alertmanager, so its routing, silences and inhibition do not apply to them.
- A minute's tidy-up repeats what a report could not finish and forgets
  events resolved a week ago. At most 50 checks per machine can fail at once.
- Each machine has its own token, `<machine>.<HMAC-SHA256 of the name>`,
  keyed with `PRISM_EVENT_KEY` (the `prism-events` Sealed Secret in
  selfhosted-platform). Prism takes the machine name from the verified
  token, never from the report. `prism token <machine>` derives a token
  when the key is in `PRISM_EVENT_KEY(_FILE)`. Rotating the key invalidates
  every token at once.
- The client reads `/etc/prism/client.json`. Dev hosts use their local Prism
  API, for example `{"urls":["http://127.0.0.1:7412"],"token_file":"/run/secrets/prism-token"}`.
  Other fleet machines list the dev hosts' NetBird URLs in preferred order,
  using `http://<NetBird IP>:7412` for each one. The client advances on a
  connection failure. HTTP errors stay with the answering server, including
  retries for 429 and 5xx. The old single `url` still works. `PRISM_URL`
  selects one endpoint. `PRISM_CLIENT_CONFIG`, `PRISM_TOKEN` and
  `PRISM_TOKEN_FILE` override the file path or its credentials.
- `prism pair` and `machines` use the loopback
  address on a dev host with the new config. Worker pods retain their
  existing admin defaults. Fleet installs the CLI, configuration and machine
  token through the `prism-client` trait.

### Alert lifecycle

- A firing alert gets an ID (`#12`) per episode, counting up and never reused,
  and one `alert.firing` push. Repeats and webhook retries change nothing:
  the push outbox is keyed by the episode.
- An alert shows a problem that is still there, so only its condition ends
  it: the rule recovers, the CronJob reports it resolved, the machine's check
  passes, or Alertmanager no longer has it. The owner can't dismiss or
  resolve one. Every source has to report a condition it checks again, never
  a one-off event; selfhosted-platform's `scripts/check-alert-rules.py`
  enforces that for the rules.
- On recovery the alert ends (`resolved`, or `gone` below) with an
  `alert.ended` push. Episodes dismissed before this keep `dismissed`. The API keeps ended alerts and lists them as recent for
  a week.
- A recovery whose start time differs from the stored episode still clears the
  alert, as long as the alert ended after that episode began. Only a recovery
  from an earlier episode that arrives late is ignored.
- **Reconciliation:** every minute Prism compares its open cluster alerts
  with Alertmanager's `/api/v2/alerts`. An alert missing for 3 minutes ends
  as `gone`, but only once Alertmanager has been up for 30 minutes.
  Alertmanager keeps alerts in memory, and CronJob-reported alerts need one
  schedule to come back after a restart. This catches any recovery the
  webhook path missed. Machine events are Prism's own and left alone.

### Push

The leader posts each push once to `push.url` / `push.topic` (default
`https://ntfy.quickme.at`, `prism-events`) with ntfy's JSON publishing and
the token `PRISM_PUSH_TOKEN(_FILE)` (the `prism-push` Sealed Secret; ntfy user
`prism-server`, write-only on that topic). It is only a wake-up: the apps
sync their replica and show what it holds. A push over an hour old, or
without a token, is recorded unposted. The message format is in
[`docs/prism-api.md`](docs/prism-api.md).

### Running and state

[`docs/worker.md`](docs/worker.md) has the data model, the environment, the
leader, enrollment and the HTTP routes. In short:

- `PRISM_CONFIG` is the config file (default `/config/config.json`, the
  `prism-config` ConfigMap in selfhosted-platform's `manifests/alerting`).
- Each worker keeps its replica on a volume (`PRISM_WORKER_DATA`) and enrolls
  from its provisioning (the `prism-worker` Sealed Secret, minted in fleet
  from the root in `sops/prism-rocky.yaml`).
- Host metrics come from ClickHouse's PromQL API (`metrics_url`) as
  `metrics_user` (default `telemetry_reader`) with the password
  `PRISM_METRICS_PASSWORD(_FILE)`.
- The phone's metrics (`POST /v1/telemetry/write`) go on to
  `telemetry_url`, ClickHouse's remote write handler, as `telemetry_user`
  (default `prism_phone`) with the password `PRISM_TELEMETRY_PASSWORD(_FILE)`
  (the `prism-telemetry` Sealed Secret), which the phone sends as well.
- Alertmanager's `POST /alerts/cluster` carries the bearer token
  `PRISM_ALERTS_TOKEN(_FILE)` (the `prism-alerts` Sealed Secret), because
  the path is public.
- The owner's admin commands run in a worker pod over the admin routes:
  `kubectl -n monitoring exec prism-worker-0 -- /prism machines`, `pair`.
  There are no device tokens: the apps read from their own replica.
- Devices that sign approvals are `devices` in the config, each with its
  public key (`key`: the Mac's Secure Enclave key, the phone's StrongBox
  key) and `kind`.
- Tokens are read from files on every use (`T3_ACCESS_TOKEN_FILE`,
  `PRISM_EVENT_KEY_FILE`, `PRISM_PUSH_TOKEN_FILE`, ...), so a renewed Sealed
  Secret takes effect without a restart.

### Build and deploy

[`.github/workflows/worker.yaml`](.github/workflows/worker.yaml) runs on every
push to `main` that changes the cargo workspace (or the workflow):

1. Natively on an x64 and an arm64 runner, it runs the workspace's tests
   (cargo-nextest, split across runners) and, side by side, builds
   `prism-worker` and `prism` and pushes them in a distroless image
   (`worker/Dockerfile`, target `prebuilt`).
2. Once the arm64 tests and both builds pass, the workflow merges the images
   into one manifest list, `ghcr.io/bierdav/prism-worker:<sha>-<run>` (public).
   The slower x64 tests don't hold this back; if they fail, the run fails
   after the pin.
3. It commits that name and digest into [`deploy/kustomization.yaml`](deploy/kustomization.yaml),
   about two minutes after the push when the build cache is warm.
   The pin commit is pushed with the workflow's own token, so it builds nothing.

Argo CD deploys `deploy/` into `monitoring` through `apps/prism.yaml` in
selfhosted-platform. That repository also owns the `prism-config`
ConfigMap, the `prism-worker`, `prism-events` (event key), `prism-alerts`,
`alerting-t3` and `prism-push` Sealed Secrets,
Alertmanager's webhook, the relay's ACL (`manifests/secrets/sudo-relay.yaml`)
and the T3 credential renewal script (`scripts/setup-alerting-t3.py`).

Every five minutes, the `fleet-prism` CronJob in selfhosted-platform
(`manifests/bots/fleet-bump.yaml`) checks `main` for changes to what fleet
builds (the CLI, the apps, `shared/`, the cargo workspace, `flake.*`;
skipping `deploy/`-only image-pin commits), waits until CI has published the
hosts' programs of that commit (`lib.hostProgramsReady`), which it does once the
arm64 and x64 tests pass, runs `fleet`'s Nix checks and host evaluations, and
pushes the updated `prism` input to `fleet`'s `main`.
Every managed host then pulls and deploys `fleet` on its own schedule
(`nixos-cluster-deploy` on NixOS, `fleet-deploy` on Macs).

### Development

```sh
cargo fmt --all --check
cargo clippy --workspace --all-targets -- -D warnings
cargo test --workspace     # the worker, the schema crate, the CLI and the bindings
nix build .#prism          # the CLI package fleet installs
nix build .#prism-worker   # the worker, as in the image
```

## License

Prism is free software: you can redistribute it and/or modify it under the
terms of the GNU Affero General Public License as published by the Free
Software Foundation, either version 3 of the License, or (at your option)
any later version. See [`LICENSE`](LICENSE).

The AGPL's copyleft covers network use too: if you run a modified Prism
worker (or anything else from this repository) as a service others use, you
must offer them its source under the same license.

Third-party code keeps its own license: `android/shizuku/` is derived from
Shizuku (Apache-2.0) and Shizuku-API (MIT), and the NetBird client library
built by `android/netbird/` is BSD-3-Clause; see the `NOTICE` files there.
