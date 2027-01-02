# ADR 0020 — Independent Prism hosts

- **Status** accepted
- **Date** 2027-01-01
- **Supersedes** the shared storage and recovery assumptions in [ADR 0014](0014-t3-requests-are-direct-calls.md)

## Decision

Each installation keeps its own SQLite database. Fleet supplies host addresses and trust material. A reachable Prism host can serve direct T3 requests without coordinating with a database leader. T3 owns each thread and its execution history.

The device saves a request ID and destination before dispatch. The accepting host journals the arguments and outcome. After an ambiguous result, the device retries only the same host with the same ID. A different host may take a request after definite refusal. Preserve both journals during upgrades.

Fleet sets PRISM_JOB_OWNER to david-server for shared state and scheduled work. Other hosts forward shared device API requests using the authenticated caller. The owner keeps approval decisions, delivery receipts and launch history together. When it is unreachable, shared operations can be unavailable. Direct T3 calls, local chats and uploads to S3 can continue. Moving ownership requires stopping the former writer, restoring its state and reconciling uncertain effects before enabling the replacement.

Fleet publishes signed, encrypted Android settings to multiple hosts. The phone commits a verified revision with its values and retains the last accepted configuration offline. Recording uploads finish when the audio and its JSON description are both in S3.

## Consequences

A local database failure affects the work that installation owns. Shared jobs pause during owner downtime. Backups and explicit recovery are required. The [migration procedure](../prism-state-migration.md) covers cutover and rollback. The [design proposal](../proposals/prism-without-rocky.md) also describes future improvements to offline views and ownership distribution.
