# Architecture Decision Records (ADRs)

Durable decisions that shape Prism's primitives. When adding or superseding an ADR, update this index and [docs/architecture/primitives.yaml](../architecture/primitives.yaml) in the same PR.

| ADR | Title | Status | Date |
| --- | --- | --- | --- |
| [0001](0001-vendor-agnostic-platform.md) | Vendor-agnostic platform core | accepted | 2026-12-03 |
| [0002](0002-inbox-and-garden.md) | Unified Inbox and Garden | accepted | 2026-12-03 |
| [0003](0003-koog-prism-sdk.md) | Koog agents use a batched Prism SDK surface | accepted (`mail.*`, `moodle.*` superseded by 0004; `@prism/sdk` retired by 0005) | 2026-12-04 |
| [0004](0004-integrations-through-mcp-gateway.md) | The owner's accounts go through the CLIProxy MCP gateway | accepted (`prism.messages.send` retired by 0005; Google Home's confirmation card superseded by 0006) | 2026-12-06 |
| [0005](0005-prism-mcp-replaces-sdk.md) | Prism MCP replaces `@prism/sdk` | accepted | 2026-12-13 |
| [0006](0006-home-changes-without-confirmation.md) | Smart-home changes run at once and leave a card to adjust or undo them | accepted | 2026-12-15 |
| [0007](0007-chat-stays-the-assistants.md) | The chat stays the assistant's; T3 threads get a card and an optional status | accepted (where and how long the status shows changed by 0015) | 2026-12-21 |
| [0008](0008-app-actions.md) | Other apps' actions through AppFunctions, allowed app by app | proposed | 2026-12-24 |
| [0009](0009-health-data-through-health-connect.md) | Health data comes from Health Connect into a ClickHouse database of its own | accepted | 2026-12-24 |
| [0010](0010-automations-propose-and-the-owner-approves.md) | Automations are subscriptions that propose, and the owner approves | proposed | 2026-12-24 |
| [0011](0011-the-phone-does-the-watchs-costly-work.md) | The phone does the watch's costly work | accepted | 2026-12-24 |
| [0012](0012-the-mac-app-is-kotlin-and-compose.md) | The Mac app is Kotlin and Compose | accepted | 2026-12-28 |
| [0013](0013-voice-archive.md) | Keep voice recordings in the owner's object storage | proposed | 2026-12-28 |
| [0014](0014-t3-requests-are-direct-calls.md) | T3 requests are direct calls, and Rocky keeps the results | storage superseded by 0020 | 2026-12-31 |
| [0015](0015-the-overlay-follows-threads-across-chats.md) | The overlay follows T3 threads across chats | accepted (settled and dismissed threads changed by 0016) | 2026-12-31 |
| [0016](0016-chats-stay-at-hand-and-keep-their-threads.md) | Chats stay at hand for a day and keep their threads | accepted | 2026-12-31 |
| [0017](0017-chats-go-on-by-themselves.md) | A chat goes on by itself when what it watches comes | proposed | 2026-12-31 |
| [0018](0018-live-hears-only-the-owner.md) | Live hears only the owner, through a network trained on their voice | proposed | 2026-12-31 |
| [0019](0019-chats-live-on-the-phone.md) | Chats live on the phone, with a private copy in ClickHouse | accepted | 2026-12-31 |
| [0020](0020-independent-prism-hosts.md) | Independent Prism hosts | accepted | 2027-01-01 |
