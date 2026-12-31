# ADR 0019: Chats live on the phone, with a private copy in ClickHouse

- **Status:** accepted
- **Date:** 2026-12-31
- **Changes:** where [ADR 0016](0016-chats-stay-at-hand-and-keep-their-threads.md)'s chats are stored. They left Rocky.

## Context

The assistant's chats were rows in Rocky, so every phone, Mac, e-reader and
host kept all of them. Only the phone writes or shows them. A phone whose
replica was busy or stuck couldn't list its own chats, although it had each of
them in a file.

The owner decided (2026-12-31): "Store the chats only locally on my phone and
in clickhouse […] automatically link the chats and request through sentry. So
we don't need rocky here."

## Decision

- **The phone's files are the chats.** The list, opening and saving use nothing
  else, so they work without a network, a host or a replica.
- **ClickHouse has a copy of each chat,** in a database of its own, `chats`.
  Users that read `observability` must not read this. The phone sends a changed
  chat whole to a Prism host, which holds the password. A row replaces the one
  before it.
- **A newly installed phone gets its chats back** from there, once.
- **A chat's ID is its link to Sentry.** Every log line about a chat carries it
  as `chat.id`, and `chats.chats` has it as `chat_id`. Sentry never gets a
  chat's text.

## Alternatives

- **Rows per message, appended.** Smaller writes, but a chat's rows change
  after they are written (an answer grows, the history loses its start), and a
  chat is under 100 KiB.
- **ClickHouse as the source, the phone as a cache.** Then a chat would need a
  network to open.

## Consequences

- Two devices that go on with the same chat aren't reconciled: the version made
  last counts. Only the phone has chats today.
- Deleting a chat empties its row at once. The versions before it are gone once
  ClickHouse merges them, within hours.
- ClickHouse isn't in the off-site backup. The copy and the phone would have to
  be lost together.
