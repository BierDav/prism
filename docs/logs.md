# Logs

| Where | Sentry project | Set up with |
| --- | --- | --- |
| Phone (`android/src/at/quickme/prism/Log.kt`) | `prism-android` | `sentry_dsn` in its settings ([android-enrollment.md](android-enrollment.md)) |
| Mac app (`macos/src/macosMain/kotlin/SentrySupport.kt`) | `prism-macos` | `SENTRY_DSN` in its environment |
| Hosts and cluster workers (`worker/src/log.rs`) | `prism-hosts` | `SENTRY_DSN` in their environment |

This repository is public: the DSNs are in Fleet and in the phone's settings, never
here. Without one nothing leaves the machine. The lines stay in logcat, the journal,
`kubectl logs` and the Mac app's log file either way.

- A line about a chat has the chat's ID as `chat.id` ([chats.md](chats.md)).
- The hosts' lines have the machine or pod as `server.address`.
- Every `eprintln!` in the worker crate goes to Sentry. The words of a line
  decide between "warn" and "info", as it has no level of its own.
- A line names what it is about, never what was said there. The queries of URLs
  are cut before a host's or the Mac's line is sent.
- The Mac's lines are all "info". What its updater says before Sentry starts is
  only in the log file.
- `RUST_LOG`'s events from Rocky go to stderr only: there are too many.

## From a chat to its model requests

The phone names the chat in each model request (`X-Conversation-Id`,
`CHAT_HEADER` in `assistant/LiveConversationProtocol.kt`), and the AI gateway's
record of the request has it as `session_id`. So one ID finds the chat, its
lines in Sentry and its requests:

```sql
SELECT received_at, endpoint, model, status_code
FROM ai_usage.proxy_requests
WHERE session_id = '…' ORDER BY received_at;
```

Dictation, wake words and spoken answers aren't part of a chat's request and
have no ID.
