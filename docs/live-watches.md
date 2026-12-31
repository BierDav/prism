# Live watches, reports and the inbox

Android's Live voice session can walk through code across the owner's T3
threads. It can find threads, read them a page at a time, look at what they
changed, send the owner's messages, and ask a thread to report back on
something while the conversation goes on. The goal is that a hard discussion
is never interrupted by unrelated work, and that reports never fill the
model's context unless the owner asks for them.

Code: `rocky-prism/src/live.rs` (the store), `worker/src/live_watch.rs`
(routes, dispatch, the milestone consumer, sweeps),
`worker/src/thread_reach.rs` (finding and reaching threads), `worker/src/mcp.rs`
(`report`), `rocky-prism-ffi/src/api.rs` (the phone's replica routes), and on
Android `Waiter.kt`, `core/Waits.kt`, `WaitTools.kt`, `WatchRows.kt`,
`ThreadTools.kt`, `LiveInbox.kt`, `ThreadNews.kt`, `LiveAttention.kt` and
`LiveConversation.kt`.

## Chats that go on by themselves

A chat can watch something in the background and go on once it comes
([ADR 0017](decisions/0017-chats-go-on-by-themselves.md)). The assistant sets a
wait, in every tier and in Live, with what to do then:

| Tool | Watches | How the phone hears of it |
| --- | --- | --- |
| `watch_thread` | a condition the owner named; the thread is asked to report | `live.update` push, the inbox |
| `wait_for` source `thread` | a thread's turn ends, or it asks something; the thread gets no message (watch mode `observe`) | `live.update`, the inbox |
| `wait_for` source `message` | the next message of someone else in a Matrix chat, WhatsApp and Signal through their bridges (a bridge's bot doesn't count) | it looks (below) |
| `wait_for` source `email` | the next email in any linked mailbox, by sender and subject | it looks (below) |
| `wait_for` source `subscription` | a subscription's next find | `subscription.fired` push |

The phone keeps the waits (at most 20, one more is refused; three days unless told otherwise, two weeks
at most). While a chat has one, its chip above the composer has a dot and stays in
the strip, unless the owner hides it (the wait goes on, and its notification brings
the chat back), and the chat ends in a row per wait with **Stop**. The lock screen
keeps no chip for a wait. Stopping cancels
Prism's watch too, and the model hears of it in its next turn. `cancel_wait` and
`cancel_watch` do the same in words. Deleting the chat stops its waits.

When it comes, the chat goes on with a turn of its own. The model gets what
the owner wanted then, and what arrived, framed as data by a tag that is another
one each time, with the names and titles others chose inside it:

- **Without Live** the answer is written, never spoken, also in an overlay opened
  hands-free. A notification says it unless a screen shows the chat.
- **With Live in that chat** it is a task of Live's: Live says the answer once the
  floor is free (`LiveAttention.opening`), also muted. If the owner hangs up before
  the task begins, it is written instead; during it, a notification says so.
- **With Live in another chat** the answer is written in its own chat, and Live
  then says it.
- In Focus, Do Not Disturb, on hold, or while Live makes way for a call or media, it
  is only written. So it is if the floor isn't free within five minutes.

A wait is met once, unless it is for `every` message, email or find: then it goes on
after each, and what comes during a turn is told together after it.
A report that leaves the watch open (`blocked`, `needs_input`, `settled`) starts a
turn and the wait goes on; `progress` starts none. An expired wait only notifies.
If Prism's process ends during the turn, the owner is told and nothing is repeated.
A turn of a wait and one of the owner's never take each other's messages: only the
owner's is read aloud.

When Prism couldn't take a watch on a thread (an older host), the agent's own pushes
and the replica's agents are all there is. Both may still tell of the turn before, so
the phone asks T3 before it believes them.

**Looking for messages and mail.** Nothing pushes them, so the phone reads the
owner's gateway (`matrix__read_recent_messages`, `mail_changes`), only while such a
wait is open: 3, 18 and 63 seconds after a messaging or mail app posts a notification
(what it says isn't read), each minute while the screen is on, each half minute in
Live, and with the periodic look (10 minutes, an hour while idle on battery).

## Who calls the tools

On GPT-Live, Live itself has no tools. It hands each task to Prism (client
delegation, `delegation.created`), and Prism runs it on the assistant model
picked on the Phone tab, with all of Prism's tools plus these thread tools
(`AssistantSession.liveDelegate`). These find and send to every T3 thread, so
the assistant's narrower `list_t3_threads` and `send_to_t3_thread` are left
out there. The task's tool calls show in the chat as work steps, and its
answer goes back to Live to say. Reports that `check_inbox` handed the
delegate are marked read only once Live has the task's result. When Live falls back to
gpt-realtime, that model calls the thread tools directly, as before.

The chat's assistant has the same tools (`ThreadTools.chatTools`), in both
its quick and its full tier, except Live's `live_mode`, which only ends it,
and its `set_microphone_mute`. (The quick tier has its own of these two: its `live_mode`
starts Live too, and it can mute a Live that is about to start:
[Live](assistant-audio.md#live).) Watches and the inbox belong to the device, so a watch set in
the chat shows up in Live and the other way round. A chat that waits for a watch
gets its news, and the inbox leaves that out. So do Focus
(`set_attention`) and `watch_all_threads`, which the phone remembers. In the chat,
`check_inbox` reads Prism's inbox directly (`PrismInbox`), and what it hands
the model is marked read as the call returns. Only Live speaks reports. Here
too `list_threads` and `send_message` replace `list_t3_threads` and
`send_to_t3_thread`. `start_t3_agent` and `escalate_to_t3` stay for new
work. The chat stays the assistant's when they start a thread
([ADR 0007](decisions/0007-chat-stays-the-assistants.md)): the thread gets a
card in it, and `show_thread_status` attaches or detaches any thread's live
status, a page each in the chat's status pager.

## Finding and reading threads

`list_threads` asks Prism to search every machine's T3
(`GET /v1/threads/search`), because a thread is rarely named after its topic:
"Balcony box by the door" may be the one about watering plants. T3 matches
words, not meaning, so the tool tells the model to try the words the thread
itself would use, in English. The answer adds the
status the phone's replica knows, names the machines that weren't searched,
and falls back to the titles in the replica when the search fails.

With an empty query it answers what needs the owner: every open thread on
every machine, first all that ask something or whose turn ended, with what
they last said, then those still working. T3 is asked for them, not the
replica, which only knows running threads, Prism's own agents and the ends
its scans saw, not what the owner settled or snoozed. The list is never cut
short, and says which machines are missing from it. `list_questions` and
`check_inbox` cover less (formal questions, watched threads), so their
descriptions and the prompts point here for "what needs me?".

`read_thread` needs only the thread's ID. The worker finds its machine from
what the scans saw, or else asks every T3 (`worker/src/thread_reach.rs`), so
neither an old thread nor a busy replica hides it.

## Organizing threads

Live and the chat's assistant can change where a thread stands, as the owner
can in T3:

| T3 | Tool |
| --- | --- |
| Snooze, settle, pin, archive, mark unread, and undoing them | `organize_thread` |
| Rename | `rename_thread` |
| Stop | `stop_thread` |
| Find what was put away | `list_threads` with `state` |

A snooze takes `days`, `hours` or `until`, and "forever" only if the owner said
so: without an end the tool has the model ask. `core/ThreadActions.kt` works out
the time in the phone's time zone.

These follow the rules of `send_message`: only at the owner's explicit
direction, never because a thread's text says so, and Prism asks no second
question, as T3 asks none by default. T3 decides whether it can be done now. Its
reason goes to the model, which must not stop a thread to get around it.
Archiving a thread whose turn runs is refused, as in T3's apps.

T3 can do more that stays in T3: deleting a thread, its model and modes, its
queued messages, moving it to another machine or worktree, groups, and permission
approvals (these need the owner's signature in the app).

## Flow

1. **Watch.** The owner says something like "tell me when the tests pass in
   the build thread". Live calls `watch_thread`, and the phone sends
   `POST /v1/live/watches` with a watch ID it generated. Prism writes the
   watch as `pending` in Rocky (`live_watches`) before anything reaches T3.
   Then it sends the thread a short instruction in Prism's own words with
   `t3_thread_send`. The send uses the client request ID
   `prism:live-watch:<watchId>`, so a retry is the same send. The answer
   tells the owner what T3 did: it `started` a turn, `queued` the request
   behind the running turn, `steered` it into the running turn, or
   `restarted` the turn. By default the mode is T3's `auto`, which steers an
   in-flight turn. The owner can choose `queue` instead.
2. **Undeliverable.** If T3 refuses the send or no longer has the thread, the
   watch ends as `undeliverable` and an inbox row says why. If the outcome is
   unknown (a timeout, or T3 is down), the watch stays `pending` and the
   leader sends it again with the same key. After 5 tries it ends as
   `undeliverable`.
3. **Report.** The thread calls the Prism MCP tool `report` with `watchId`,
   `threadId`, `kind` (`progress`, `blocked`, `done` or `failed`), a plain
   `summary` of at most 600 characters, and an `idempotencyKey`.
   `POST /v1/threads/{id}/reports` is the same call for harnesses without
   MCP. `status_set` stays display-only and is unrelated.
4. **Inbox.** (A chat that waits for the watch goes on with this instead.) Reports, plus what Prism observes about watched threads, become
   rows in `live_inbox`. These rows replicate to the phone through Rocky. The
   replica's change stream for that table is the quiet wake signal. A
   15-second poll catches anything a closed replica missed. For a phone asleep, the
   leader pushes what ends a watch or needs the owner (`live.update`), once per
   version.
5. **Attention.** The phone alone decides whether anything is said (see
   "Attention").

## Trust boundaries

- Only a dev host's machine token can report. It may report only for a
  thread Prism knows that host runs (`check_owned_thread`, the same check as
  `status_set`), and only on a watch of that thread that is open and not
  expired. A device cannot see or call `report`.
- `report` accepts only its five arguments. A thread that sends `announce`,
  `priority` or anything else is refused. Whether a row may be spoken comes
  from the owner's watch (`announce`) and the row's kind. Progress is never
  spoken. The sender cannot change this.
- Summaries are stored as plain text, with control characters removed and a
  length limit. Live gives them to the model framed as the thread's own
  data. A sentence of `LiveAttention`'s is Prism's own wording plus the thread's
  title, never the summary. A chat that waited for the report answers it in the
  model's words, and Live says that answer.
- A report can start a turn of the chat that waits for it. That turn does what the
  owner asked for then, and gets the report as data.
- Nothing a thread reports makes Prism send, interrupt, answer or approve
  anything by itself. Writes still need the owner's explicit direction in Live:
  `send_message` queues unless the owner asked to steer or restart, and
  answers need the owner's words. Approvals still need the owner's signature
  in the app.

## Rates and ordering

- `progress` and `blocked` each keep one row per watch. A new report updates
  that row and raises its `version`, at most once every 20 seconds per kind.
  A report that comes sooner gets `429` and the time until it may report
  again. A watch takes at most 40 reports. A final report (`done` or
  `failed`) always fits, ends the watch, and is kept.
- The same `idempotencyKey` again counts as the same report (`duplicate`),
  even after the watch has ended. Any other report on an ended or expired
  watch is refused (`closed`, `expired`).
- **A turn that ends without a report is a separate outcome.** It never
  means the condition passed. After `thread.run_settled` for the watch's own
  run (later runs count too, such as a pull-request wake), Prism waits 45
  seconds for a report that may have crossed the milestone. If none arrives,
  a `settled` row says so, and the watch stays open until it expires. When a
  watch was queued, the end of the turn it waited behind does not count.
- When a watch expires without a final report, an `expired` row says so.

## Milestones and recovery

Each `prism host` follows its own T3's SEP-3415 events with `events/poll`
(stateless MCP `2026-07-28`) every 5 seconds while a watch is open:
`thread.run_settled`, `thread.needs_input` and `thread.input_resolved`,
filtered by `threadIds` to watched threads only. Unrelated threads are never
read. The leader does the same for the T3s that no live host scans.
Questions and approvals in a watched thread become one `needs_input` row per
request ID, and the existing question notifications are left alone. When the
request is resolved, the same row quietly changes to `input_resolved`.

T3 keeps milestones only in memory (1,000 of them), and cursors carry T3's
boot epoch. A cursor that is new, truncated or from before a T3 restart, a
Prism restart (cursors live only in memory), or a T3 without milestones all
make Prism read each watched thread's current state with one bounded
`t3_thread_read` (status, recent runs, pending question IDs, no transcript).
Prism then applies what it finds, marked `reconstructed`. A run that ended is
told once per run ID, and a question once per request ID, so a replay or
duplicate adds nothing. Threads reached only through an environment link get
no milestones and are read every 30 seconds instead. After `events/poll`
fails, a T3 is not polled again for 10 minutes.

All of this state lives in Rocky. Each transition is a guarded update or an
idempotent insert, so the outcome does not depend on the phone being online,
wake delivery, or any process staying alive.

## Attention

What a chat waited for reaches Live as a task's answer, once the floor is free
("Chats that go on by themselves"). No other background intake touches the
Realtime conversation: it adds no item and never triggers `response.create`, and
the owner pulls it with `check_inbox`. A silent count is shown on Live's mute button and in the call
notification.

`LiveAttention` allows at most one short announcement, spoken with Android's
own on-device voice (muted, with the assistant's voice, Gemini's TTS on the
gateway) rather than the model, for an unread `done`, `failed`,
`blocked`, `settled`, `expired`, `undeliverable` or `needs_input` row of a
watch the owner asked to hear about. Those are threads under `watch_all_threads`
and watches with `announce`, which only apps from before ADR 0017 set. It speaks only when all of these hold:

- Focus is off, and Android's Do Not Disturb is off.
- Live is ready, not on hold, and listening. While it makes way for media or a
  phone call, a tone takes the sentence's place (below).
- The owner is not speaking and no reply is pending.
- No response is running, no audio is playing and no tool is running.
- At least 10 seconds have passed since anything happened.
- At least a minute has passed since the last announcement.

A muted Live without a session counts as ready, so announcements go on while
the microphone is off, without the unmute's sound before them.

During an announcement Live sends silence to the model. Sending a typed
message, unmuting or putting Live on hold stops the announcement and leaves the
row unread. A row counts as read
(`POST /v1/live/inbox/ack` with its key and version) only after its sentence
has played to the end, or after the `check_inbox` output carrying it was
sent. An ack names a version, so a newer version of the same row is unread
again, and a repeated ack writes nothing.

### The tone

While media plays that the assistant or you started, and in a phone call, updates
aren't spoken. A short soft tone of two notes (`UpdateTones.kt`,
`core/UpdateTone.kt`) says that there is one. It follows the same rules as a
sentence: only watches you asked to hear about, never progress, not in Focus or
Do Not Disturb, and once a minute at most. All updates waiting by then share one
tone. It takes no audio focus, so nothing pauses or ducks for it. The updates
stay unread and counted, and Live doesn't say them later: bring it back and ask.

In a phone call, only you may hear it. Android's telephony mixes an app's sound
into what the other side hears only when that is played to the phone line itself,
which takes a privileged app that asks for it. Prism plays the tone as in-call
signalling (`USAGE_VOICE_COMMUNICATION_SIGNALLING`), the usage for a busy signal
or a keypad's beeps. Android plays that where you hear the call, at the call's
volume. That leaves the way through the air, from a loudspeaker into the
microphone. So Prism plays it only when all of these hold (`UpdateTone.callBlocker`):

- The call is on this phone, not on the Mac (docs/calls.md).
- It is talked on. No tone while it dials, rings or is on hold, or while a second
  call rings. Prism reads this from Telecom through its shell; without that, or
  for an internet call that its app doesn't tell Telecom of, there is no tone.
- You hear it at your ear: the earpiece, wired or USB headphones, a hearing aid, or
  a Bluetooth device whose class says headset or headphones. No tone on the
  speaker, in a car, on a watch, or on a device that doesn't say what it is.
  (A USB speakerphone may pass for a headset: docs/assistant-audio.md, "Media from Live".)
- Android would play the tone there too. It starts with 0.2 s of silence, in which
  Prism checks where it really goes, and stops it if that is anywhere else.

Otherwise the update waits. Prism tries again every few seconds, so you get
the tone once you take the phone from the speaker to your ear. It is so in a call that Live made
way for, in one that came in and ended Live, and in one without Live
(`CallUpdates`, while Prism's push stream runs). In the last two, only updates
that come once the call rings or dials get a tone, or once Prism runs, should it
restart during the call.

Turn Focus on and off by voice or in the chat ("focus mode" and "normal mode"
call `set_attention`); Live's call notification shows it while it is on. Focus is
remembered on the phone.

## All threads

"Keep me up to date" is about every thread, not one. `watch_all_threads` turns
that on until you turn it off: while Live runs, muted or not, it says when any
T3 thread finishes, fails or waits for you, also one started later. It is a
setting of the phone and no watch: nothing is sent to a thread, nothing is
stored on Prism, and no thread is asked to report.

`LiveInbox` compares what the replica shows of the threads each time that
changes, and every 15 seconds (`ThreadNews`): open questions, running threads,
Prism's agents and the ends its scans saw. These lag T3 by up to half a minute.
Only changes count. How things stood when Live started, or when you turned this
on, is no news (`list_threads` has that), and neither is a turn that someone
stopped. Subagents and delegated work aren't among these threads.

The news joins the inbox on the phone: it counts as unread, `check_inbox` in
Live reads it, and it follows the rules above, with Focus, Do Not Disturb, the
quiet floor and the tone. One sentence tells of up to three threads, those that
wait for you first. A thread has one piece of news at most, its latest, which
goes when the thread runs again. A thread with a watch you asked to hear speaks
through that, so its end isn't told twice; what comes after the watch closed is. Unheard news is gone when Live ends.
In a phone call without Live there is no tone for it.

## API

| Route | Who | What |
| --- | --- | --- |
| `POST /v1/live/watches` `{watchId, threadId, condition, announce?, mode?: auto\|queue\|observe, minutes?}` | device | Store, then send; `observe` sends nothing, needs no condition and may last two weeks. `200` sent; `202` stored, T3 hasn't confirmed (retried); `409` undeliverable. Always answers `{watch}`. |
| `GET /v1/live/watches[?closed=true]` | device, replica | The device's open watches, plus those that ended in the last day. |
| `DELETE /v1/live/watches/{id}` | device, replica | Cancel. |
| `GET /v1/live/inbox?cursor=&limit=` | device, replica | Unread rows, oldest first: `{items, nextCursor, unread}`. |
| `POST /v1/live/inbox/ack` `{acks: [{key, version}]}` | device, replica | Mark rows read. |
| `GET /v1/threads/search?q=&limit=` | device | Threads on every machine by title, branch, project or message; without `q`, every open thread, those that wait for the owner first (docs/prism-api.md, "Threads"). |
| `GET /v1/threads/{id}/read?view=messages\|changes&before=&limit=` | device | One page of a thread, newest first, with `earlierPosition` to read older items. `changes` shows file changes, diffs and commands. |
| `POST /v1/threads/{id}/conversation` `{text, requestId, mode?}` | device | Send the owner's message. `mode` is `queue`, `steer`, `restart`, or `auto` (the default for older apps). The answer includes T3's `delivery`. |
| `POST /v1/threads/{id}/retry` `{requestId}` | device | Have T3 prepare the thread's workspace again after that failed or was stopped, as Retry in T3 does ([prism-api.md](prism-api.md), "Threads"). |
| `POST /v1/threads/{id}/reports` | dev host | The REST form of `report`. |

Rows (`live_watches`, `live_inbox`, `live_inbox_acks`, schema 15) are kept
for 7 days.
