# Automations

A [subscription](prism-api.md#subscriptions) can do more than notify. Its
script can read with the owner's own tools and propose actions: calls of a
tool, or ringing the phone at a time. The owner sees exactly what would be
done and approves or dismisses it, or lets that subscription do a scope of it
without asking. There is no second scheduler, sandbox or notification path:
an automation is a subscription, with its schedule, dry runs, state, failure
alert and Ring.

Prism's code knows no service (ADR 0001). Which tools exist is the owner's
tool gateway's business (ADR 0004), and which ones a script uses is in the
subscription's config. Why it is built this way:
[ADR 0010](decisions/0010-automations-propose-and-the-owner-approves.md).

Code: `rocky-prism/src/subscription_actions.rs` (the store and its rules),
`worker/src/subscriptions/` (`runtime.rs` the script API, `gateway.rs` the
tool gateway, `actions.rs` applying and previews), `worker/src/mcp.rs`,
`rocky-prism-ffi/src/api.rs`, and on Android `ActionsSection.kt`.

## The script

On top of what every subscription's script has:

| Name | What |
| --- | --- |
| `config` | The subscription's config, a JSON object. Everything that differs between owners belongs here, not in the script. |
| `tools.read(tool, args)` | Calls a tool of the gateway that only reads. At most 40 a run. Returns its structured result, or its text. Throws when it fails. |
| `write({instructions, about})` | Has Prism's text model (`text_generation`) write a text, and returns it. `instructions` say what and how, `about` is what it goes by, such as the last messages of a chat. At most 5 a run. Throws when there is none. It writes something else each time: keep the text in `state`, or every run proposes a new one. |
| `propose({key, title, detail, tool, arguments, at, expires})` | Proposes a tool call. At most 50 proposals a run. |
| `propose({key, title, detail, ring: true, at})` | Proposes ringing the phone at `at`. |
| `action(key)` | What became of an earlier proposal: `{state, result, arguments, at, error, updatedAt}`, or `null`. `propose` returns the same. |
| `notify({…, key})` | With a `key`, the owner is notified about it once, however often the script says so. |
| `time.at(text)` | Unix seconds of a date and time. Without an offset it is in the subscription's time zone. |
| `time.local(t)` | `{date, time, weekday, iso}` there; `weekday` 1 is Monday. |
| `time.before(t, {days, hours, minutes})`, `time.after(…)` | A relative deadline. Days are calendar days (the same time of day across a clock change), hours are real hours. |
| `fresh(t, {hours: 36}, "The timetable")` | Throws when `t` is missing, older than that, or in the future. |

Where times are taken (`at`, `expires`, `time.*`, `fresh`), a number is unix
seconds and a string is read by `time.at`.

**Say what should be done as of now, on every run.** The key names the thing
to do, and Prism compares:

- A new key waits for the owner (`pending`), who gets one notification for
  all new ones of a run.
- The same key again changes nothing. With other content it is asked again,
  also when it was approved: an approval is for one exact call and its `at`.
  Only `expires` may move, as long as the script proposes it.
- A key that is over stays over: `applied`, `dismissed`, `failed`, `unknown`.
- One that waits, or was approved and isn't done yet, is withdrawn when a
  successful run no longer proposes it. A cancelled class takes its alarm
  with it.

So a script needs no bookkeeping, and a run that is repeated or missed does no
harm. Put into the key what makes it another thing (`bus:2027-01-11:out:07:04`)
and leave out what may be corrected (`alarm:2027-01-11`). A key is forgotten
60 days after the last run that named it.

**Throw when data is missing or old.** A failed run changes nothing: no
proposal is made or withdrawn, nothing is sent, and the state stays. Three in
a row raise the `SubscriptionFailing` alert. While the last run failed,
nothing the owner didn't look at goes out either; an approved alarm still
rings. One script per source keeps one stale source from stopping the rest.

## Applying

The leader looks every second. An approved action goes when `at` has come and
`expires` hasn't. Without `expires`, a ring still rings 15 minutes late (the
leader was away), a tool call with an `at` still goes an hour late, and
anything else waits for as long as it is proposed. Pausing the subscription
holds everything back.

| Outcome | State | Then |
| --- | --- | --- |
| The tool answered | `applied` | The answer (up to 8 KB) is `action(key).result`. |
| It never reached the gateway | stays `approved` | Tried again every minute. |
| The gateway or the tool said no | `failed` | The owner is notified, and may have it done again or dismiss it. |
| No usable answer, or the leader stopped meanwhile | `unknown` | The owner is notified. It may have been done, so only they may have it done again. |
| Approved, and its time went by | `expired` | The owner is notified why; for a ring urgently. Not while the subscription is paused. |

A ring is recorded with its action in one write and delivered as `notify` with
urgency `ring` is. Tool calls go four at a time and hold back no ring. Tool calls are run records of kind `subscription_action`.

## Access

A subscription names what it wants to do without asking (`access`):

| Scope | Lets it |
| --- | --- |
| `{"kind": "read", "tool": T}` | read with `T` while it runs. Without it, `tools.read` fails. |
| `{"kind": "apply", "tool": T, "arguments": {…}}` | have its proposed calls of `T` done that include these arguments, exactly. |
| `{"kind": "ring"}` | ring at the times it proposes. |

All of it is off until the owner switches it on, on the subscription in Prism
on their phone. Agents write scripts and ask for access through Prism's MCP
server, which has no tool to approve or allow anything, and neither has the
phone's assistant. An opt-in holds for one digest of script, config and
access: when an agent changes any of them, everything is off again, and what
the opt-in had approved waits for the owner, who is notified at once.

Reading needs the opt-in because a script can also `fetch` from the public
internet. A tool must be listed in `read_tools` as well, so nobody can pass a
tool that writes off as one that reads.

Fix the arguments that bound the damage, such as the calendar, the list or the
recipient. An `apply` scope without arguments covers every call of the tool;
the phone says so.

`notify` with urgency `ring` needs no opt-in, as before: it rings now, while a
proposed ring is planned ahead.

## Configuration

In `PRISM_CONFIG` of whatever leads:

```json
{
  "tool_gateway": {
    "url": "https://gateway.example/mcp",
    "secret": "PRISM_TOOL_GATEWAY_KEY",
    "read_tools": ["hub__moodle_assignments", "google__get_events"]
  }
}
```

The secret comes through `secret_files`, `PRISM_TOOL_GATEWAY_KEY_FILE` or the
variable itself. Without `tool_gateway`, scripts can't read with tools, and an
approved call waits, saying so. The config the leader publishes to the devices
leaves all of it out.

## Previewing

`subscriptions_test` (Prism's MCP server) runs a script once and does nothing
it proposes. Its answer lists the `actions`, each with the `outcome` a real run
would have now: `asks`, `automatic`, or the state it is in. Give it

- `script` with `config`, `timezone`, `now` and `fixtures` to try one out.
  With fixtures it reaches neither the internet nor any tool;
- or the `id` of a saved subscription, to preview that as it stands. It reads
  with the tools the owner allowed.

```json
{"tools": {"list__items": [{"arguments": {"list": "home"}, "result": {"items": [1, 2]}}, {"error": "no such list"}]},
 "fetch": {"https://example.org/x.json": {"status": 200, "body": {"open": true}}},
 "write": [{"contains": "birthday", "text": "Happy birthday!"}]}
```

For a tool, the first case whose `arguments` the call includes answers. For
`write`, it is the first whose `contains` is in the instructions or in what
they go by.

What waits on the phone is the other preview: nothing is done before it is
approved.

## Example

[`examples/automations/school/`](../examples/automations/school/README.md)
plans a school week with buses, alarms and calendar entries, asks for online
classes and for a lift, and keeps to-dos for assignments. Its fixtures are the end-to-end
tests (`worker/src/subscriptions/automation_tests.rs`).

## Limits

- `write` sends what the script gives it to the model behind
  `text_generation`. What it writes is only as trustworthy as what it goes by:
  a chat partner's message can sway it. So leave messages it writes waiting for
  approval, and don't let its answer alone cancel an alarm.
- An alarm rings through Prism's push: the leader has to be up and the phone
  online at that moment. The clock app takes no date, only a time within the
  next day, so alarms for next week can't be handed to it ahead.
- One call goes out once as long as there is one leader. A leader cut off from
  the others, or one that dies before its claim reaches them, can call a tool
  that the next leader then calls again (docs/worker.md says the same of
  launches).
- The Mac app shows the notification that something waits, but only the phone
  can approve.
- The phone's own dry run (`POST /v1/subscriptions/test`) takes neither config
  nor fixtures. Its assistant can call `subscriptions_test` instead.
