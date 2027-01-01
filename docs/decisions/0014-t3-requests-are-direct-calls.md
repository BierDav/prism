# ADR 0014 — T3 requests are direct calls, and Rocky keeps the results

- **Status** direct calls accepted, storage superseded by [ADR 0020](0020-independent-prism-hosts.md)
- **Date** 2026-12-31

## Context

The apps started a T3 thread by writing a row into Rocky. It synced to a host,
the host claimed it with a second write, recorded the launch with a third, and
only then called T3. The outcome synced back. Messages, stops and answers took
the same way. Whenever a replica was stuck, T3 stopped working for the owner
although T3 itself was fine. On demo-server the replica's check failed 211
times in ten days.

These are calls: somebody asks T3 for something and T3 says what came of it.
Nothing about them needs to be on every device before it can happen.

## Decision

- A device calls a Prism host over HTTP on NetBird, and the host calls T3.
  The host's answer is T3's answer (`worker/src/device_api.rs`).
- The host writes the result to Rocky afterwards. A replica that refuses
  writes delays that, never the request.
- The hosts say what T3 runs now, live (`worker/src/live_threads.rs`). The
  devices show the replica's rows only for what no host answers.
- A request that no host can take waits in a file on the device
  (`rocky-prism-ffi/src/link.rs`).
- A launch is written to a file on its host before T3 gets it, with its exact
  arguments. A repeat looks for the thread first and then sends the same
  launch under the same `clientRequestId`. T3 keeps that ID for as long as the
  host's token lasts, also across restarts of either.

## Alternatives

- **iroh** connects devices by key and through NATs. NetBird already does
  that for every device here, and the hosts already had an API with device
  tokens. A second network would be one more thing to run. It becomes
  interesting if NetBird goes.
- **Devices call T3 themselves.** Each would need a session with every T3,
  and pick machines and projects itself. The hosts have both.

## Consequences

- A device needs its token and the hosts' addresses besides its Rocky
  invitation.
- A host that may have acted on a request without saying so is the only one
  asked again. While it is off, that request waits.
- Alert fixes stay requests in Rocky. They also start without a device, and
  the leader picks who runs them.
