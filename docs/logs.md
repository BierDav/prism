# Logs

| Where | Sentry project | Set up with |
| --- | --- | --- |
| Phone (`android/src/at/quickme/prism/Log.kt`) | `prism-android` | `sentry_dsn` in its settings ([android-enrollment.md](android-enrollment.md)) |
| Hosts and cluster workers (`worker/src/log.rs`) | `prism-hosts` | `SENTRY_DSN` in their environment |

Without a DSN nothing leaves the machine. The lines stay in logcat, the journal
and `kubectl logs` either way.

- A line about a chat has the chat's ID as `chat.id` ([chats.md](chats.md)).
- The hosts' lines have the machine or pod as `server.address`.
- Every `eprintln!` in the worker crate goes to Sentry. The words of a line
  decide between "warn" and "info", as it has no level of its own.
- A line names what it is about, never what was said there. The queries of URLs
  are cut before a host's line is sent.
- `RUST_LOG`'s events from Rocky go to stderr only: there are too many.
