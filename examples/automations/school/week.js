// The coming days from the timetable: buses around in-person classes (as
// calendar entries), when to get up, a message asking for an online class,
// and study to-dos before exams. It says everything that should be so as of
// now; Prism asks the owner once per key and withdraws what no longer fits.

const plan = tools.read(config.timetable.tool, config.timetable.arguments);
fresh(plan.generatedAt, { hours: config.timetable.maxAgeHours }, "The timetable");

const HOUR = 3600;
const today = time.local(now);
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

// --- Days somebody else drives ----------------------------------------------

/** The events in google__get_events' text: [{title, date}]. */
function events(text) {
  if (typeof text !== "string" || !/^(Successfully retrieved|No events found)/.test(text)) {
    throw new Error("The calendar's answer wasn't readable.");
  }
  if (text.includes("\nNext page token:")) throw new Error("The calendar has more matching events than fit.");
  return [...text.matchAll(/^- "(.*)" \(Starts: ([^,\s]+).*$/gm)]
    .filter((m) => !m[0].includes(") Status: cancelled"))
    .map((m) => ({ title: m[1], date: time.local(m[2]).date }));
}

const rides = new Set();
if (config.rides) {
  const found = events(tools.read(config.calendar.readTool, {
    calendar_id: config.calendar.id, query: config.rides.query, max_results: 100,
    time_min: time.local(today.date).iso, time_max: time.local(end).iso,
  }));
  const match = new RegExp(config.rides.title, "i");
  for (const e of found) if (match.test(e.title)) rides.add(e.date);
}

// --- Buses, calendar entries and alarms -------------------------------------

const clock = (t) => time.local(t).time;
const margin = config.transit.marginMinutes * 60;

function journeys(from, to, when) {
  const r = tools.read(config.transit.tool, { from, to, ...when });
  if (!Array.isArray(r.journeys)) throw new Error("The transit answer has no journeys.");
  return r.journeys.map((j) => ({ ...j, departure: time.at(j.departure), arrival: time.at(j.arrival) }));
}

state.entries ||= {};
const planned = new Set();

function entry(date, leg, bus, from, to) {
  const key = `bus:${date}:${leg}:${clock(bus.departure)}`;
  planned.add(key);
  const earlier = Object.keys(state.entries).filter((k) => k !== key && k.startsWith(`bus:${date}:${leg}:`) && action(k)?.state === "applied");
  propose({
    key,
    title: `${date} ${clock(bus.departure)}: ${bus.line} to ${to}`,
    detail: `Arrives ${clock(bus.arrival)}.` + (earlier.length ? " An earlier entry for this trip is still in the calendar." : ""),
    tool: config.calendar.writeTool,
    arguments: {
      action: "create", calendar_id: config.calendar.id, send_updates: "none",
      summary: `${bus.line}: ${from} → ${to}`, location: from,
      start_time: time.local(bus.departure).iso, end_time: time.local(bus.arrival).iso,
    },
    expires: bus.departure,
  });
  state.entries[key] = date;
}

for (const [date, classes] of Object.entries(days)) {
  if (rides.has(date)) {
    log(date, "no bus: riding along");
    continue;
  }
  const { home, school } = config.transit;
  const first = classes[0];
  const last = classes.reduce((a, b) => (b.end > a.end ? b : a));

  if (first.start > now) {
    const by = first.start - margin;
    const out = journeys(home, school, { arriveBy: time.local(by).iso })
      .filter((j) => j.arrival <= by)
      .sort((a, b) => b.departure - a.departure)[0];
    if (!out) {
      notify({ key: `nobus:${date}:out`, title: `No bus found for ${date}`, body: `${first.subject} starts at ${clock(first.start)}.` });
    } else if (out.departure > now) {
      entry(date, "out", out, home, school);
      propose({
        key: `alarm:${date}`, ring: true, at: out.departure - config.transit.getReadyMinutes * 60,
        title: `Get up: ${out.line} at ${clock(out.departure)}`,
        detail: `${first.subject} starts at ${clock(first.start)}.`,
      });
    }
  }

  const from = last.end + margin;
  const back = journeys(school, home, { departAfter: time.local(from).iso })
    .filter((j) => j.departure >= from)
    .sort((a, b) => a.departure - b.departure)[0];
  if (!back) {
    notify({ key: `nobus:${date}:back`, title: `No bus home found for ${date}`, body: `${last.subject} ends at ${clock(last.end)}.` });
  } else if (back.departure > now) {
    entry(date, "back", back, school, home);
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
    const at = time.before(`${date}T${ask.sendAt}`, { days: 1 });
    const text = ask.text.replaceAll("{subject}", classes[0].subject).replaceAll("{date}", date).replaceAll("{time}", clock(classes[0].start));
    propose({
      key: `online:${date}`, title: `Ask whether ${classes[0].subject} on ${date} can be online`, detail: text,
      tool: ask.tool, arguments: { ...ask.arguments, [ask.textArgument]: text },
      at, expires: at + ask.withinHours * HOUR,
    });
  }
}

// --- Study to-dos -----------------------------------------------------------

if (config.study) {
  const { study } = config;
  const exams = lessons.filter((l) => l.exam && l.start > now && now >= time.before(l.start, { days: study.daysBefore }));
  const tasks = exams.length ? tools.read(study.listTool, { list: study.list }).tasks : [];
  for (const l of exams) {
    const link = `exam ${l.id}`;
    if (tasks.some((t) => (t.notes || "").split("\n").includes(link))) continue;
    propose({
      key: `study:${l.id}`, title: `To-do: study for ${l.subject}`, detail: `The exam is on ${l.date}.`,
      tool: study.createTool, arguments: { list: study.list, title: `Study for ${l.subject}`, notes: link, due: l.date },
      expires: l.start,
    });
  }
}
