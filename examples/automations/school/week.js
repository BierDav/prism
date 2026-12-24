// The coming days from the timetable: buses around in-person classes (as
// calendar entries), when to get up, a message asking for an online class,
// and study to-dos before exams. It says everything that should be so as of
// now; Prism asks the owner once per key and withdraws what no longer fits.

const HOUR = 3600;
const today = time.local(now);

/** The events in google__get_events' text, without the cancelled ones: [{title, start, end, description}]. */
function events(text) {
  const count = typeof text === "string" && text.match(/^(?:Successfully retrieved (\d+) events|(No events found))/);
  if (!count) throw new Error("The calendar's answer wasn't readable.");
  if (/^Next page token:/m.test(text)) throw new Error("The calendar has more matching events than fit.");
  const all = text.split(/^(?=- ".*" \(Starts: \d)/m).slice(1).map((block) => {
    const [, title, start, end] = block.match(/^- "(.*)" \(Starts: ([^,\s]+).*?, Ends: ([^,\s)]+)/) || [];
    return {
      title, start, end,
      description: block.match(/^  Description: ([\s\S]*?)\n  Location: /m)?.[1] || "",
      cancelled: /^  Status: cancelled$|\) Status: cancelled\b/m.test(block),
    };
  });
  if (all.length !== Number(count[1] || 0) || all.some((e) => !e.end)) throw new Error("The calendar's answer wasn't readable.");
  return all.filter((e) => !e.cancelled);
}

/**
 * The timetable from a calendar the school's export is in. `ignore`, `online`
 * and `exam` are patterns for a line of the title or description; what none
 * of them matches is a class in person. An export has the whole term, so a
 * week without events is a free one. `updated` stands before the time of the
 * export (day.month.year hour:minute).
 */
function fromCalendar({ calendar, days, updated, ignore, online, exam }) {
  const until = time.after(today.date, { days });
  const found = events(tools.read(config.calendar.readTool, {
    calendar_id: calendar, detailed: true, max_results: 250,
    time_min: time.local(today.date).iso, time_max: time.local(until).iso,
  }));
  const stamp = new RegExp(`${updated}\\s*(\\d\\d)\\.(\\d\\d)\\.(\\d{4}) (\\d\\d:\\d\\d)`);
  const ages = [];
  const lessons = [];
  for (const e of found) {
    const at = e.description.match(stamp);
    if (at) ages.push(time.at(`${at[3]}-${at[2]}-${at[1]}T${at[4]}`));
    const says = (pattern) => !!pattern && new RegExp(pattern, "im").test(`${e.title}\n${e.description}`);
    // A whole day isn't a class.
    if (!e.start.includes("T") || says(ignore)) continue;
    // The description starts with the title again, then the course's name.
    const [first, name] = e.description.split("\n").map((l) => l.trim());
    const subject = (first === e.title.trim() && name) || e.title;
    lessons.push({
      id: `${subject} ${time.local(e.start).date}`, subject, start: e.start, end: e.end,
      mode: says(online) ? "online" : "in_person", exam: says(exam),
    });
  }
  return { generatedAt: ages.length ? Math.max(...ages) : null, coversUntil: until, lessons };
}

const plan = config.timetable.calendar ? fromCalendar(config.timetable) : tools.read(config.timetable.tool, config.timetable.arguments);
fresh(plan.generatedAt, { hours: config.timetable.maxAgeHours }, "The timetable");

// Through the end of next week: this week's approved alarms stay proposed.
const end = time.after(today.date, { days: 15 - today.weekday });
if (!plan.coversUntil || time.at(plan.coversUntil) < end) {
  throw new Error("The timetable doesn't cover next week yet.");
}

const lessons = plan.lessons
  .filter((l) => !l.cancelled)
  .map((l) => {
    if (l.mode !== "in_person" && l.mode !== "online") {
      throw new Error(`${l.subject} (${l.start}) doesn't say whether it is in person.`);
    }
    return { ...l, start: time.at(l.start), end: time.at(l.end), date: time.local(l.start).date };
  })
  .sort((a, b) => a.start - b.start);

const days = {};
for (const l of lessons) {
  if (l.mode === "in_person" && l.end > now && l.start < end) (days[l.date] ||= []).push(l);
}

// --- Messages ---------------------------------------------------------------

const over = (key) => ["applied", "dismissed", "failed", "unknown"].includes(action(key)?.state);
const fill = (text, facts) => text.replace(/\{(\w+)\}/g, (all, name) => facts[name] ?? all);

/** The messages in matrix__read_recent_messages' answer, oldest first: [{id, at, mine, text}]. */
function chat({ readTool, readArguments, me }) {
  const { events } = tools.read(readTool, readArguments);
  if (!Array.isArray(events)) throw new Error("The chat's answer wasn't readable.");
  return events
    .filter(({ event }) => event?.type === "m.room.message" && event.content?.msgtype === "m.text" && event.content.body)
    .map((e) => ({ id: e.event_id, at: Math.floor(e.origin_server_ts / 1000), mine: e.sender === me, text: e.event.content.body }))
    .sort((a, b) => a.at - b.at);
}

const transcript = (messages) => messages.slice(-15)
  .map((m) => `${time.local(m.at).date} ${time.local(m.at).time} ${m.mine ? "Me" : "They"}: ${m.text.slice(0, 500)}`).join("\n");

const written = state.drafts || {};
state.drafts = {};

/** What the model writes about a chat; kept until they write again, so that what the owner approved stays. */
function draft(key, instructions, messages) {
  const after = messages.findLast((m) => !m.mine)?.id || "";
  state.drafts[key] = written[key]?.after === after ? written[key]
    : { after, text: write({ instructions, about: `The chat so far:\n${transcript(messages) || "(nothing readable)"}` }) };
  return state.drafts[key].text;
}

/**
 * Proposes `ask`'s message for `at`: its `text`, or one written for the
 * occasion (`write`) from `draftHours` before. The model answers SKIP when
 * the chat has settled it already.
 */
function send(key, title, ask, at, facts) {
  const expires = at + ask.withinHours * HOUR;
  if (over(key) || now >= expires) return;
  let text = fill(ask.text || "", facts);
  if (ask.write) {
    if (now < at - ask.write.draftHours * HOUR) return;
    text = draft(key, fill(ask.write.instructions, facts), chat(ask.write));
    if (/^\W*SKIP\b/.test(text)) return;
  }
  propose({ key, title, detail: text, tool: ask.tool, arguments: { ...ask.arguments, [ask.textArgument]: text }, at, expires });
}

// --- Days somebody else drives ----------------------------------------------

const rides = new Set();
if (config.transit && config.rides) {
  const found = events(tools.read(config.calendar.readTool, {
    calendar_id: config.calendar.id, query: config.rides.query, max_results: 100,
    time_min: time.local(today.date).iso, time_max: time.local(end).iso,
  }));
  const match = new RegExp(config.rides.title, "i");
  for (const e of found) if (match.test(e.title)) rides.add(time.local(e.start).date);
}

// --- Buses, calendar entries and alarms -------------------------------------

const clock = (t) => time.local(t).time;
const margin = config.transit ? config.transit.marginMinutes * 60 : 0;

// What was found, to ask less often about days that are still far off.
const known = state.trips || {};
state.trips = {};

/**
 * The last trip that arrives by (`arrive_by`), or the first that departs
 * after (`depart_after`), the time `t` on `date`: {line, from, to, departure,
 * arrival}, "none", or "unknown" when the timetable doesn't cover that day.
 */
function trip(date, from, to, side, t) {
  const { transit } = config;
  const key = [date, from, to, side, t].join(" ");
  const last = known[key];
  const far = date > time.local(time.after(today.date, { days: 1 })).date;
  if (last && far && now < last.at + (transit.refreshHours || 0) * HOUR) {
    state.trips[key] = last;
    return last.found;
  }
  const r = tools.read(transit.tool, { from, to, [side]: time.local(t).iso, max_results: 6 });
  let found = "unknown";
  if (r.status !== "outside_timetable") {
    if (!Array.isArray(r.connections)) throw new Error("The answer has no connections.");
    const fit = r.connections
      .filter((c) => !c.cancelled && !c.legs.some((l) => l.missed))
      // Planned times: with live ones every minute of delay would be a new plan.
      .map((c) => ({
        line: c.legs.filter((l) => l.line).map((l) => l.line).join(" + ") || "Walk",
        from: c.legs[0].from.name, to: c.legs.at(-1).to.name,
        departure: time.at(c.departure.planned), arrival: time.at(c.arrival.planned),
      }))
      // When nothing suitable runs, the answer goes on to the day before or after.
      .filter((c) => time.local(c.departure).date === date && (side === "arrive_by" ? c.arrival <= t : c.departure >= t))
      .sort((a, b) => a.departure - b.departure);
    found = (side === "arrive_by" ? fit.at(-1) : fit[0]) || "none";
  }
  state.trips[key] = { at: now, found };
  return found;
}

const missing = (found) => (found === "unknown" ? "The bus timetable doesn't cover that day yet." : "Nothing suitable runs.");

/**
 * Asks for a lift the evening before, when the bus is there long before the
 * class. True once they said yes; anything unclear is a no.
 */
function lift(date, first, out) {
  const { pickUp } = config.transit;
  if (!pickUp || (out.departure && first.start - out.arrival <= pickUp.waitMinutes * 60)) return false;
  const key = `lift:${date}`;
  const asked = action(key);
  if (asked?.state === "applied") {
    const messages = chat(pickUp.write).filter((m) => m.at >= asked.updatedAt);
    return messages.some((m) => !m.mine)
      && /^\W*yes\W*$/i.test(draft(`${key}:answer`, "I asked them for a lift to a class. Did they agree to it? Answer with exactly one word: yes, no or unclear.", messages));
  }
  send(key, `Ask ${pickUp.who} for a lift on ${date}`, pickUp, time.before(`${date}T${pickUp.askAt}`, { days: 1 }),
    { date, time: clock(first.start), subject: first.subject });
  return false;
}

state.entries ||= {};
const planned = new Set();

function entry(date, leg, bus) {
  const key = `bus:${date}:${leg}:${clock(bus.departure)}`;
  planned.add(key);
  const earlier = Object.keys(state.entries).filter((k) => k !== key && k.startsWith(`bus:${date}:${leg}:`) && action(k)?.state === "applied");
  propose({
    key,
    title: `${date} ${clock(bus.departure)}: ${bus.line} to ${bus.to}`,
    detail: `Arrives ${clock(bus.arrival)}.` + (earlier.length ? " An earlier entry for this trip is still in the calendar." : ""),
    tool: config.calendar.writeTool,
    arguments: {
      action: "create", calendar_id: config.calendar.id, send_updates: "none",
      summary: `${bus.line}: ${bus.from} → ${bus.to}`, location: bus.from,
      start_time: time.local(bus.departure).iso, end_time: time.local(bus.arrival).iso,
    },
    expires: bus.departure,
  });
  state.entries[key] = date;
}

for (const [date, classes] of config.transit ? Object.entries(days) : []) {
  if (rides.has(date)) {
    log(date, "no bus: riding along");
    continue;
  }
  const { home, school } = config.transit;
  const first = classes[0];
  const last = classes.reduce((a, b) => (b.end > a.end ? b : a));

  if (first.start > now) {
    const out = trip(date, home, school, "arrive_by", first.start - margin);
    const riding = lift(date, first, out);
    const byCar = riding && propose({
      key: `alarm:${date}:lift`, ring: true,
      at: first.start - (config.transit.pickUp.rideMinutes + config.transit.getReadyMinutes) * 60,
      title: `Get up: ${config.transit.pickUp.who} picks you up`,
      detail: `${first.subject} starts at ${clock(first.start)}. The alarm for the bus stays until you approve this one.`,
    });
    if (riding) {
      log(date, "no bus there: riding along");
    } else if (!out.departure) {
      notify({ key: `nobus:${date}:out`, title: `No bus found for ${date}`, body: `${missing(out)} ${first.subject} starts at ${clock(first.start)}.` });
    } else if (out.departure > now) {
      entry(date, "out", out);
    }
    // Nobody oversleeps because an approval is missing.
    if (out.departure > now && !["approved", "applied"].includes(byCar?.state)) {
      propose({
        key: `alarm:${date}`, ring: true, at: out.departure - config.transit.getReadyMinutes * 60,
        title: `Get up: ${out.line} at ${clock(out.departure)}`,
        detail: `${first.subject} starts at ${clock(first.start)}.`,
      });
    }
  }

  const back = trip(date, school, home, "depart_after", last.end + margin);
  if (!back.departure) {
    notify({ key: `nobus:${date}:back`, title: `No bus home found for ${date}`, body: `${missing(back)} ${last.subject} ends at ${clock(last.end)}.` });
  } else if (back.departure > now) {
    entry(date, "back", back);
  }
}

// An entry already in the calendar for a trip that is off: say so once.
for (const [key, date] of Object.entries(state.entries)) {
  if (date < today.date) delete state.entries[key];
  else if (date > today.date && !planned.has(key) && action(key)?.state === "applied") {
    notify({ key: `gone:${key}`, title: `The bus entry on ${date} no longer fits`, body: "Classes or buses changed. Prism leaves the calendar entry as it is." });
  }
}

// --- Asking for an online class ---------------------------------------------

if (config.askOnline) {
  const ask = config.askOnline;
  const match = new RegExp(ask.subject, "i");
  for (const [date, classes] of Object.entries(days)) {
    // Only when it is all that day has in person; other days don't matter.
    if (!classes.every((l) => match.test(l.subject)) || classes[0].start <= now) continue;
    const [year, month, day] = date.split("-");
    send(`online:${date}`, `Ask whether ${classes[0].subject} on ${date} can be online`, ask, time.before(`${date}T${ask.sendAt}`, { days: 1 }),
      { subject: classes[0].subject, date, year, month, day, time: clock(classes[0].start) });
  }
}

// --- Study to-dos -----------------------------------------------------------

/** Every to-do of a list, also what was completed long ago. */
function allTasks(tool, list) {
  const r = tools.read(tool, { task_list_id: list, show_hidden: true, max_results: 10000 });
  if (!Array.isArray(r.tasks)) throw new Error("The answer has no tasks.");
  if (r.next_page_token) throw new Error("The to-do list has more tasks than fit.");
  return r.tasks;
}

if (config.study) {
  const { study } = config;
  const exams = lessons
    .filter((l) => l.exam && l.start > now && now >= time.before(l.start, { days: study.daysBefore }))
    .filter((l, i, all) => all.findIndex((o) => o.id === l.id) === i);
  const tasks = exams.length ? allTasks(study.listTool, study.list) : [];
  for (const l of exams) {
    const link = `exam ${l.id}`;
    if (tasks.some((t) => (t.notes || "").split("\n").includes(link))) continue;
    propose({
      key: `study:${l.id}`, title: `To-do: study for ${l.subject}`, detail: `The exam is on ${l.date}.`,
      tool: study.writeTool, arguments: { action: "create", task_list_id: study.list, title: `Study for ${l.subject}`, notes: link, due: l.date },
      expires: l.start,
    });
  }
}
