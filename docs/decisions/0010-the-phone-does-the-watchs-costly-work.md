# ADR 0010: The phone does the watch's costly work

- **Status:** accepted
- **Date:** 2026-12-24

## Context

The watch's battery is a tenth of the phone's. The watch did some work itself although the phone was next to it: it looked for updates and told the relay about its shell server, each time over its own radio. What it had the phone do (answers to approvals and questions, an agent's steps, metrics) had its own pair of messages per kind and its own table of waiting replies. Four places opened Play services' channels and closed them again.

The owner asked (2026-12-23) that "if the phone is available we always try to do as much of the power hungry tasks through the phone", with an architecture that reuses code. They also asked for the two to sync through a Rocky database of their own. That waits for a Rocky release: the owner decided on 2026-12-24 to merge what doesn't need it first.

## Decision

- **One place decides where a task runs.** `core/PhoneFirst.kt` runs it on the phone while the phone can have it, and `watch/PhoneTasks.kt` lists the tasks. A task is one function both devices have, so there is no copy of it for the watch, and its callers don't ask which device they are on. The watch does a task itself only when no phone answers, and only if it can. Work that would run on the watch goes there from now on.
- **One link.** `watch/Link.kt` alone knows that phone and watch talk over Play services' Data Layer. Everything else sees documents, messages and pipes. The link can be replaced without touching what runs over it.
- **Bluetooth only, for what the watch can do itself.** Out of Bluetooth's range the two talk through Google's servers, over the watch's own Wi-Fi. Then a task costs the watch no less than doing it, so it does. What only the phone can do still goes that way.
- **Documents stay as they were.** The phone writes the inbox, the agents and the watch's settings when they change (`watch/PairSync.kt`), and Play services brings them to the watch. The Rocky database will replace what is behind that file.

## Consequences

- The phone's NetBird tunnels are woken when the watch reports that its shell server is down. The cluster reaches the watch through the phone, and the watch has no tunnels to wake.
- A task may run twice: when the phone did it but its answer didn't arrive in time, the watch does it again. Only tasks that bear that may be marked as possible on both.
- Phone and watch must both have this version for the watch to answer approvals and questions, show an agent's steps or push its metrics. Between the phone's update and the watch's (which waits for its charger), the watch shows what waits, but the phone doesn't take its answers.
- An APK still comes to the watch directly, while it charges. Only the check for one moved.
- `phone_prism_tasks_by_phone_total` and `phone_prism_tasks_by_watch_total` count where the work ran. What this saves in battery hasn't been measured.
