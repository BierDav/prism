# A school week

An example for [automations](../../../docs/automations.md), and the fixture of
their end-to-end tests. Nothing of it is part of Prism, and its data is made
up. The scripts name no school, line or person: whoever uses them keeps the
JSON files with their own settings outside this repository.

- **`week.js`** reads a timetable and proposes, through the end of next week:
  - the bus there and back around each day's in-person classes, as calendar
    entries, and an alarm before the first one. Days that are all online get
    none, and neither do days with a calendar event such as "Ride with Alex";
  - a message to a friend, the evening before, asking for a lift when the bus
    is there long before the class. After a clear yes there is no bus, and an
    alarm for the car; the bus's alarm stays until that one is approved;
  - a message, sent the day before, asking to join a class online, when that
    class is all the day has in person;
  - a to-do 14 days before each exam.
- **`coursework.js`** reads assignments and
  - proposes a to-do three days before a deadline, unless there is one or it is
    handed in;
  - ticks the to-do off once the assignment is handed in;
  - rings the phone four hours before the deadline when the platform says it is
    not handed in. When the platform doesn't say, it only notifies.

They are two subscriptions, so a stale timetable never keeps the phone from
ringing about an assignment.

`*.json` holds what `subscriptions_save` takes next to the script: title,
schedule, config and access. `fixtures/*.json` is what `subscriptions_test`
takes as `fixtures`. To preview, pass the script, its `config`, the fixtures
and `now` (1799597100, a Sunday evening, for `week`; 1799780400 for
`coursework`).

## What it needs

| Tool in the config | Exists on the owner's gateway? | What the script expects |
| --- | --- | --- |
| `hub__moodle_assignments` | Yes | As it answers today: `submission.status`. `assignments.unsubmitted` in the config names the ones that say for sure that it isn't handed in. Before cliproxyapi-plugins #34, `none` isn't one: it also means that Moodle refused to say. |
| `google__get_events`, `google__manage_event` | Yes | As they answer today (text). |
| `timetable__lessons` | No, use a calendar (below) | `{generatedAt, coversUntil, lessons: [{id, subject, start, end, mode: "in_person" \| "online", cancelled?, exam?}]}` |
| `oebb__search_connections` | With cliproxyapi-plugins #33 | As it answers: `status` and `connections`. The stops are IDs of `oebb__search_stops`. |
| `google__list_tasks`, `google__manage_task` | With cliproxyapi-plugins #33 | As they answer. The list is an ID of `google__list_task_lists`. |
| `matrix__send_text_message`, `matrix__read_recent_messages` | Yes, for every chat bridged to Matrix | As they answer today. Messages the gateway has no key for are left out. |

A message is either `text`, with `{subject}`, `{date}`, `{day}`, `{month}`,
`{year}` and `{time}` filled in, or written for the occasion from the chat:

```json
{"write": {"readTool": "matrix__read_recent_messages", "readArguments": {"room_id": "!…", "limit": 100},
           "me": "@me:example.org", "draftHours": 14, "instructions": "Ask whether … Answer SKIP when the chat has settled it."}}
```

It is written `draftHours` before it is due and stays as it is, unless the
other side writes again. `transit.pickUp` is such a message too:

```json
{"who": "Sam", "waitMinutes": 15, "askAt": "18:00", "withinHours": 4, "rideMinutes": 40,
 "tool": "matrix__send_text_message", "arguments": {"room_id": "!…"}, "textArgument": "body", "write": {}}
```

`transit.refreshHours` says how long a connection for a day after tomorrow is
kept before it is asked for again.

A timetable can also come from a calendar that holds the school's export, read
with `google__get_events`. `timetable` in the config is then

```json
{"calendar": "<calendar ID>", "days": 60, "maxAgeHours": 48, "updated": "Stand:",
 "ignore": "^Termintyp: Vortrag", "online": "^Raum: Online", "exam": "klausur|prüfung"}
```

`ignore`, `online` and `exam` are patterns for a line of an event's title or
description; what none of them matches is a class in person. `updated` stands
before the time of the export (`10.01.2027 07:17`), so an export that stopped
is noticed. `fixtures/calendar.json` is such a calendar.

Parts can be left out: without `todo` in its config `coursework.js` only
watches deadlines, without `ring` it only keeps the to-dos, and `week.js` runs
without `transit`, `rides`, `pickUp`, `askOnline` or `study`.

A run fails as a whole when a tool doesn't answer. To keep a to-do list that is
down from holding back the ring, save `coursework.js` twice: once without
`todo` and once without `ring`.
