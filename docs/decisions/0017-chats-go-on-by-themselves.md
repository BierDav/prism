# ADR 0017: A chat goes on by itself when what it watches comes

- **Status:** proposed
- **Date:** 2026-12-31
- **Extends:** [ADR 0004](0004-integrations-through-mcp-gateway.md) (new-mail waits are back, on the gateway's feed)

## Context

The assistant could watch T3 threads in two ways that didn't meet. `watch_thread` asked a thread to report on a condition, and the report waited in an inbox until the owner asked for it or Live announced it. `wait_for` continued a chat once a T3 agent finished or asked something, but only turns in the background and Live's tasks had it, not an ordinary chat. Nothing watched messages or email. The owner saw neither what was watched nor a way to stop it.

The owner asked for what T3 Code does with background tasks: the assistant watches threads mainly, but also messages, email and so on; the chat's chip shows a dot meanwhile; they can stop it; and when the chat comes back to them it writes its answer without speaking, unless they are in Live.

T3 Code ends the turn and keeps the tasks still running as the thread's pending background work. The thread shows as Waiting, with Details and Stop at the end of its timeline. A task's result starts a new turn in the same thread, which carries the notification as its message.

## Decision

- **One record, in the chat's phone.** A wait (`core/Waits.kt`) belongs to a chat and says what it watches and what to do then. `wait_for` and `watch_thread` both set one, in every tier and in Live.
- **What it comes from differs by source.** Prism watches threads (`live_watches`) and pushes `live.update`. A new mode, `observe`, sends the thread nothing. Subscriptions already push. The phone reads messages and mail from the owner's gateway, because Prism's hosts have no access to it by default.
- **It goes on once, unless every one is asked for.** A wait that is met starts one turn. One for every message, email or find stays open and remembers what it had, so nothing between two turns is lost. A thread's report that doesn't end its watch (blocked, a question, a turn without a report) starts a turn, and the watch goes on.
- **Written, or said in Live.** Without Live it is a background turn: never spoken, also where an overlay opened hands-free reads answers aloud, with a notification unless a screen shows the chat. With Live in the same chat it is a task of Live's, which says the answer when the floor is free. Live in another chat says it after the chat has it. Focus, Do Not Disturb, hold, a call and media mean written only.
- **What arrives can't pass for the owner.** The text and the names others chose stand in a frame whose tag is random each time.
- **Nothing runs twice.** If Prism's process ends during such a turn, the owner is told and the turn isn't repeated: it may have sent something already.

## Consequences

- `watch_thread` no longer takes `announce`: a chat goes on with the report, so Live has nothing to announce separately. Prism's API keeps it for older apps.
- Watching messages and mail costs reads only while such a wait is open. With the screen off it depends on the messaging or mail app notifying on the phone; without that, the next periodic look finds it, up to an hour later. No wakelock is held for the looks, so in deep sleep they may be late.
- A phone with a Prism host from before `observe` still waits for threads, by the agent's own pushes and the periodic look.
