# ADR 0010: Automations are subscriptions that propose, and the owner approves

- **Status:** proposed
- **Date:** 2026-12-24

## Context

The owner wants recurring work done for them that writes to their accounts:
calendar entries, to-dos, messages, alarms. Subscriptions already run scripts
on a schedule with state, dry runs, a failure alert and Ring, but they can only
notify, and they can't read the owner's accounts.

[ADR 0005](0005-prism-mcp-replaces-sdk.md) removed two things that sound
similar: a second automation runner (Bun), which nobody used, and an approval
queue for outgoing Matrix messages, which duplicated the gateway's tools for
agents that already had them. A script on a schedule is different from an agent
in a conversation: nobody is there to ask, and it acts again and again.

## Decision

- **An automation is a subscription.** It gets a config, `tools.read` and
  `propose`. No second scheduler, store, sandbox or notification path.
- **A run says what should be done as of now, keyed.** Prism compares that with
  what it knows. Asking once, doing once and withdrawing what no longer fits
  are Prism's job, not each script's.
- **An approval is for one exact call**, by a digest of the tool, arguments and
  time. Other content is asked again.
- **What goes without asking is a scope the owner allows on a device**: a tool
  with fixed arguments, for one digest of script, config and access. Neither
  the MCP server nor the phone's assistant can approve or allow.
- **A write whose outcome isn't known is never repeated by itself.**
- **Tools are the gateway's** ([ADR 0004](0004-integrations-through-mcp-gateway.md)),
  named in the owner's config. Prism lists which of them only read.

## Consequences

- A new integration on the gateway is usable without a change to Prism. One
  that is missing there has to be added there, not here.
- Two replicated tables (`subscription_options`, `subscription_actions`,
  schema version 16) and the script API are contracts now.
- The leader needs a key for the gateway, which it had no use for before.
- Planned alarms depend on the leader and the push. Setting them on the phone
  itself would need an alarm of Prism's own there.
- "Once" holds as long as there is one leader. One that is cut off, or dies
  before its claim reaches the others, can lead to a second call.
