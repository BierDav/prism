# ADR 0015: The overlay follows T3 threads across chats

- **Status:** accepted
- **Date:** 2026-12-31
- **Changes:** where the status pager of [ADR 0007](0007-chat-stays-the-assistants.md) shows, and for how long

## Context

A thread's live status was attached to one chat, and only that chat showed it.
The overlay goes on with a chat for a minute after it was last open, and then
begins a new one. A new chat has no threads, so the cards above the composer
went with the old chat, a minute after the overlay closed, whatever the
threads were doing. The owner started two threads in the evening and found
neither in the morning, although one still worked.

Nothing was lost: the attachments were kept, on a chat the owner had left. No
timer and no status removed the cards.

## Decision

The overlay shows the threads attached to any chat, on whatever chat it opens.
A new chat shows them in a panel above the composer. A chat in the history
still shows only its own.

| The thread | How long its card stays |
| --- | --- |
| Works, or hasn't started yet | Until that changes |
| Asks something, or failed | Until that changes, or the owner puts it away |
| Finished, or was stopped | Until 12 hours after the overlay first showed that it finished |
| Can't be read now | As it last stood. A failed read changes nothing, and an answer from the replica alone doesn't undo a snooze or a settle |
| No T3 knows it any more | Says "Not found" until dismissed |
| Dismissed (×, or "hide its status") | Goes from every chat at once |
| Settled or archived in words, or archived in T3 | Goes. New work brings back one that is still read |
| Snoozed | Hidden until T3 wakes it |

- **Order:** those that need the owner, those at work, those that finished.
  Within each, the last attached first. The pager stays on the first page until
  the owner swipes.
- **12 hours** reach from the evening to the morning. They count from when the
  owner could see it, not from the end, so a thread that finished in the night
  or over a weekend is still there.
- **Settled in T3** alone removes nothing, as T3 also settles threads by
  itself. A failed thread that is settled counts as finished.
- **Threads Prism didn't start** are only known from T3's scans, which don't
  tell what is snoozed. Such a thread snoozed in words comes back when it asks
  something, or is woken or asked for in words, not when its time is up.
- How a thread last stood and when it was first seen finished are kept with the
  attachment in the app's preferences. They outlast restarts, and the card
  shows them until the first read.
- A chat holds 12 threads and the phone 200 chats. Finished threads make room
  first.
- After the update the threads of the last five chats are followed. Earlier
  versions never forgot a thread, so all of them would come back at once.
- On the lock screen a chat shows only its own threads.

## Alternatives

- **Go on with the old chat for longer.** The next question would land in an
  unrelated conversation.
- **Show every running thread.** The assistant decides which ones the owner
  wants to follow (ADR 0007). Most threads are nobody's to watch.

## Consequences

- Deleting a chat takes its threads out of the overlay, as before.
- Opening the overlay reads each followed thread once, and those at work every
  1.5 seconds while it shows.
