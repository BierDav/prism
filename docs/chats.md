# Chats

The assistant's chats are files on the phone, and ClickHouse has a private copy
of each ([ADR 0019](decisions/0019-chats-live-on-the-phone.md)).

```
Prism for Android → PUT /v1/chats/{id} (worker/src/chats.rs) on a Prism host
                  → ClickHouse chats.chats, as the user chats
```

## The phone

`ConversationStore.kt` keeps each chat as a file (`core/ChatFiles.kt`). The
list, opening and saving use only these. A chat that changed is sent whole about
10 seconds later. While no host takes it, it is sent again after 15 seconds and
then less and less often, up to every 15 minutes, and also when Prism starts or
the list opens. Until then the list says "Only on this phone".

A new installation fetches the chats it doesn't have, once. A chat that was
deleted never comes back.

## The routes

Each needs the upload token of a device named in `chats.devices`. They are
served on the hosts' private HTTPS only.

- `PUT /v1/chats/{id}` stores the chat whole: `{"id", "version", "title",
  "createdAt", "updatedAt", "entries": [{"id", "body"}], "history": ["…"]}`.
  Times are Unix seconds. `version` is when this version was made, in Unix ms:
  the highest one counts, so a request can be sent again and arrive in any
  order. `entries` is what the chat shows and `history` what the model
  continues from, each the app's own JSON as a string, never an image or a file.
- `DELETE /v1/chats/{id}?version=N` keeps only that there was a chat.
- `GET /v1/chats` returns `{"chats": [{"id", "version"}]}`, the latest first.
- `GET /v1/chats/{id}` returns the chat as it was stored, or 404.

Errors are the API's (`{"error", "code"}`). 400 means that sending it again
won't help, 503 that chats aren't set up on this host, and 502 that ClickHouse
didn't take it. None quotes a chat.

## Setting it up

1. **ClickHouse:** add `deploy/clickhouse/chats.sql` to the cluster's schema and
   the user of `deploy/clickhouse/chats-users.xml` to its users, with a new
   random password.
2. **Private hosts:** set `PRISM_CHATS_PASSWORD(_FILE)` on each, and in the
   configuration:

   ```json
   "chats": { "clickhouse_url": "https://clickhouse.example/", "devices": ["<phone>"] }
   ```

## From a chat to its logs

Each line in Sentry about a chat has its ID as `chat.id`, the phone's and the
hosts' ([logs.md](logs.md)). In ClickHouse, as its
admin:

```sql
SELECT title, updated_at, arrayJoin(entry) FROM chats.chats FINAL WHERE chat_id = '…';
```

## Tests

Every test uses made-up chats. `worker/src/chats/phone-chat.json` ties the two
sides together: the phone's test must produce it and the worker's test stores
it.

```sh
./gradlew :android:testAndroidHostTest --tests '*ChatFilesTest'
cargo test -p prism-worker chats
# With a throwaway ClickHouse, its schema and its user:
python3 scripts/health_clickhouse.py -- cargo test -p prism-worker chats
```
