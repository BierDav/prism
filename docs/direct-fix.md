# Alert fixes and direct T3 requests

The phone and Mac send an alert fix to a configured Prism host through `POST /v1/device/api`. The host authenticates the caller and forwards the request to the configured job owner when necessary. The owner records the request ID, claims the work and persists its launch history in local SQLite.

A pending fix returns `202`. A retry with the same request ID retrieves the same work. When the owner cannot be reached, a linked client reports unavailability and leaves its local store unchanged. A cached host registration cannot claim a new fix.

The owner checks the launch record before retrying. A known thread is reused. An uncertain launch stays with its recorded T3 environment until the outcome is established or the owner decides whether to launch again. Other hosts continue serving [direct T3 operations](prism-api.md#direct-requests) independently.

See [ADR 0020](decisions/0020-independent-prism-hosts.md) and the [migration procedure](prism-state-migration.md) for ownership and recovery.

### A new thread from the assistant: the phone picks its project

A host picks an `auto` project with a model call (`pick_project` in
`worker/src/magic.rs`). The Android assistant picks a new thread's project
itself before it asks a host
(`android/src/at/quickme/prism/assistant/core/ProjectPick.kt`): the
same prompt over the project catalog returned by its host and the same reading of
the answer, through its own assistant gateway with the phone's text model
(else dictation's, a fast one), for at most 2 seconds. The host then asks T3
where Auto starts the thread ([worker.md](worker.md), "The machine of an
`auto` agent"). The picked project is kept on the thread's card in the
chat, so a retried start sends the same request.

While the request runs, the chat already shows the thread's card as
starting and binds it to the thread once the start answers (Open in T3 then
opens it). The chat stays the assistant's
([ADR 0007](decisions/0007-chat-stays-the-assistants.md)).

## Recovering older requests

An imported request with a device claim may already have launched a thread. The owner records an uncertain outcome and asks for confirmation before launching again. Preserve that decision and the original request ID during recovery.

New alerts reach the configured owner through the alerts API. Notifications through ntfy prompt devices to refresh their views.
