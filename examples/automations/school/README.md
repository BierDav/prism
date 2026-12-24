# A school week

An example for [automations](../../../docs/automations.md), and the fixture of
their end-to-end tests. Nothing of it is part of Prism, and its data is made
up. The scripts name no school, line or person: whoever uses them keeps the
JSON files with their own settings outside this repository.

- **`week.js`** reads a timetable and proposes, through the end of next week:
  - the bus there and back around each day's in-person classes, as calendar
    entries, and an alarm before the first one. Days that are all online get
    none, and neither do days with a calendar event such as "Ride with Alex";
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
| `hub__moodle_assignments` | Yes | As it answers today: `submission.status` is `new`, `draft`, `submitted`, `reopened` or `none`. `none` can also mean that Moodle refused to say, so it never rings. |
| `google__get_events`, `google__manage_event` | Yes | As they answer today (text). |
| `timetable__lessons` | No, use a calendar (below) | `{generatedAt, coversUntil, lessons: [{id, subject, start, end, mode: "in_person" \| "online", cancelled?, exam?}]}` |
| `transit__journeys` | No | `{from, to, arriveBy \| departAfter}` → `{journeys: [{line, departure, arrival}]}` |
| `tasks__list_tasks`, `tasks__create_task`, `tasks__complete_task` | No | `{list}` → `{tasks: [{id, title, notes, completed}]}`; create → `{id}` |
| `chat__send_message` | As `matrix__send_text_message`, for every chat bridged to Matrix | The `arguments` of the config plus the text in `textArgument` |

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
without `transit`, `rides`, `askOnline` or `study`.

A run fails as a whole when a tool doesn't answer. To keep a to-do list that is
down from holding back the ring, save `coursework.js` twice: once without
`todo` and once without `ring`.
