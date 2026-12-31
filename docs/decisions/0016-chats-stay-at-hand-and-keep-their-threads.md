# ADR 0016: Chats stay at hand for a day and keep their threads

- **Status:** accepted
- **Date:** 2026-12-31
- **Changes:** what [ADR 0015](0015-the-overlay-follows-threads-across-chats.md) does with settled and dismissed threads

## Context

The overlay offers recent chats as chips above the composer. A chip went 15
minutes after the chat's last message, and the owner couldn't take one away
before that.

The times of the owner's own chats show what that did. They came back to a chat
after its chip had gone, though rarely, as it was hard to find by then. Many
chats are a single question. A day's window shows a handful of chips at a time,
three days' several times as many. A day is also the shortest window that covers
an evening and the next one.

A thread attached to a chat was gone from it once it was dismissed or settled
through Prism.

## Decision

**A chat keeps its chip for 24 hours after it was last in use:** something was
said in it, it was open, or the overlay first showed that a thread of it had
finished. While a thread of it works or needs the owner it stays, however long
that takes, unless they took that thread's card away. One question counts like a long chat: a rule that drops those
sooner would save few chips and be hard to foresee.

**The owner can hide a chip:** hold it, then "Hide chat". It stays away until
the chat is opened again, from the chats drawer or a notification. Nothing is deleted.

**Over the lock screen** a chip still goes after 15 minutes.

**A chat never loses a thread.** Its card stays until T3 has the thread settled
or archived, whoever did that. Then the thread moves to **Thread history**, a
folded list below the chat's cards. Snoozed threads are there until they wake,
and so is one whose card the owner took away with ×, which can be shown again.
A tap opens the thread in T3. This follows T3's own list of a thread's agents
(6 rows, then 12 more at a time).

ADR 0015 still says which cards of other chats a new chat shows.

## Alternatives

- **Settle threads in T3 from Prism.** T3 settles them itself, by inactivity
  and once their pull request merged. A second rule would work against it.
- **Tie a chip to its thread being settled.** T3 settles after days, so the
  strip would fill with finished work.

## Consequences

- When a chat was last open and which are hidden is only known to the phone.
- A thread Prism didn't start is only known from T3's scans, which don't tell
  that it was settled in T3. Its card stays until it is settled through Prism or
  taken away.
