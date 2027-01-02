# Prism without Rocky

The ownership and persistence decision is recorded in [ADR 0020](../decisions/0020-independent-prism-hosts.md). This proposal includes longer-term goals and exit tests.

## What survives a failure

If the server goes offline, the phone should still be able to start a thread on
the Mac, use Live, upload a recording and see the last status of the server's
threads with a timestamp. An answer to a question on the server waits for that
server. Starting a second copy elsewhere could run the same command twice.

Give each installation a stable identity independent of its address. Fleet
provisions the trusted host list, routes and per-device access. Keep the
existing HTTPS connections over NetBird. No machine has to introduce two
devices that already know each other. Adding a host or rotating a key may need
Fleet. Ordinary requests use the last valid configuration.

## Who owns each fact

| Data | Authority | How other devices use it |
|---|---|---|
| Workspace, thread, running turn, question | The T3 environment running it | Address by environment and object ID. Call its Prism host. Cache the last answer. |
| Pending request | The originating device, then the accepting host | Keep the request ID, target, receipt and outcome across restarts. |
| Chat, Live state and watch dictation | The phone | Keep local files and the existing chat backup. The watch uses the phone. |
| Recording | The phone until both objects are stored, then S3 | Audio first, JSON last. The JSON is the completion marker. Rebuild the index from it. |
| Managed settings and secrets | Fleet | Distribute a signed, versioned bundle encrypted for one device through multiple hosts. |
| Alerts | The alerts API for current state, the host handling a fix for its progress | Use source IDs and a start time. Refresh after reconnect. Treat push as a hint. |
| Subscription, automation, approvals | One designated host per subscription | Route edits to its owner. Persist runs and approval consumption there. |
| Memories, dismissals and preferences | One declared writer per item | Keep personal preferences local. Share read-only copies where useful. Route shared edits to the writer. |

Use local SQLite for Prism's request journal, pending work, cached views and
per-host progress. Leave T3's execution history in T3. Keep the API paths and
JSON that screens already use. Replace the implementation behind each call
as its owner moves. A host should serve its own work immediately after opening
its local database, even if every peer is down.

## How the client combines hosts

1. Load cached results immediately. Refresh reachable hosts concurrently, with
   independent timeouts. One failed request marks only that host stale.
2. Keep a cursor per host. Ask for changes since that cursor while a screen is
   active. Refresh just that host's snapshot after a gap or restore. Offline
   is different from an authoritative empty list. Only the owner can remove
   an item from its view.
3. Keep background use cheap. An available host may collect changes from
   others for a phone, as today's live threads endpoint does. Include origin
   and revision with each result. The phone can change hosts at any time.
   Push carries a hint to refresh. Recover missed pushes on the next visit.
4. An explicit target stays fixed. For automatic placement the client picks
   a capable host from recent availability and persists its choice before
   dispatch. It may retry elsewhere only after definite non-acceptance.
   After an ambiguous timeout, query or retry the same host with the same ID.

## Two changes to make first

**Recordings.** Keep the existing object names, private permissions and
unmetered job. Check that the local file matches its description, PUT the
audio and then the description, and record success locally before cleanup.
An interrupted job retries the same keys. A separate reader with limited
archive access can index descriptions by device and recording ID. An index
outage never causes the phone to upload again. Drain pending files through
this path and account for old rows and incomplete pairs before retiring the
[old index](../recordings.md).

**Settings.** Have Fleet build one bundle per device and distribute identical
copies to several hosts. Pin the verification key at enrollment. Verify the
recipient, signature and increasing revision on the device and apply the bundle
atomically. Persist the last accepted revision. A rollback is a newly signed
revision. A stale host cannot restore yesterday's addresses. Once a device
opts in, stop applying Rocky settings on it. Keep working from the last good
bundle while all hosts are offline. Provision a replacement publisher through
Fleet so losing the usual publishing machine does not prevent rotation.

## Where coordination really matters

Start with fixed ownership for scheduled work and explicit handoff. Carry the
schedule, run history, pending approvals and delivery receipts with the job.
Stop the former owner before activating the next. If a host disappears, other
jobs keep operating. Its jobs pause until recovery or confirmed retirement.

If an unattended job must survive a host failure automatically, give that
small set of jobs a three-host quorum using a maintained consensus library.
Two hosts must agree on who may act and durably record each claim. Persist a
stable occurrence ID and pass it to the destination for deduplication. A
partitioned former owner must be unable to issue a fresh effect. Require
destination support for fencing or idempotency before enabling automatic
retry. If a send might already have succeeded and the receiver cannot say,
show an unknown outcome and require reconciliation. A lease alone cannot
guarantee exactly-once delivery.

Back up irreplaceable owner state to a second failure domain. Restoring a host
requires retiring the old writer and reconciling outstanding effects. A backup
alone does not keep a running process available.

## Migration and exit tests

1. Move recordings and settings independently. Block Rocky reads and writes
   in tests. Verify both still work and stale settings cannot overwrite a
   newer bundle.
2. Extend [direct T3 requests](../decisions/0014-t3-requests-are-direct-calls.md)
   to boot without Rocky. Keep host sessions, request receipts and the
   device outbox. Test a lost reply after T3 accepted a launch, a host
   restart and two environments with the same local ID.
3. Move each remaining table to a named owner. Export and compare IDs,
   revisions, acknowledgements, pending requests and grants. Preserve
   [approval scope](../decisions/0010-automations-propose-and-the-owner-approves.md).
   Compare both read paths before switching. Keep exactly one executor
   throughout. Record how to recover writes made after each switch.
4. Disconnect the usual server, then the cluster, then partition two hosts.
   Test the unaffected flows, offline queue, stale indicators, handoff and
   restoration from a backup. Require zero duplicate launches and sends.
5. After every supported client has switched and pending work is accounted
   for, retire replica enrollment, the global leader loop, port 7411 and
   Rocky dependencies. Keep a restorable export until recovery is proven.
