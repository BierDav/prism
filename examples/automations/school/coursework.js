// Assignments from the learning platform: a to-do some days before each
// deadline, its completion once the platform says it is handed in, and the
// phone rings hours before a deadline when it says that it is not.

const { assignments } = tools.read(config.assignments.tool, config.assignments.arguments);
if (!Array.isArray(assignments)) throw new Error("The answer has no assignments.");

const optional = (config.assignments.optional || []).map((p) => new RegExp(p, "i"));
const open = [];
for (const a of assignments) {
  if (!a.due_at) continue;
  if (!a.submission) throw new Error(`${a.name} has no submission status.`);
  open.push({
    ...a,
    due: time.at(a.due_at),
    submitted: a.submission.status === "submitted",
    // "none" isn't among them: Moodle also says so when it refuses to tell.
    unsubmitted: !a.submission.graded && ["new", "draft", "reopened"].includes(a.submission.status),
    required: !optional.some((p) => p.test(a.name)),
  });
}

// --- To-dos -----------------------------------------------------------------

if (config.todo) {
  const { todo } = config;
  const { tasks } = tools.read(todo.listTool, { list: todo.list });
  if (!Array.isArray(tasks)) throw new Error("The answer has no tasks.");
  for (const a of open) {
    const created = action(`todo:${a.assignment_id}`);
    // Linked: Prism made it, or its notes name the assignment.
    const linked = tasks.find((t) => t.id === created?.result?.id || (a.url && (t.notes || "").split(/\s+/).includes(a.url)));
    const tracked = linked || tasks.some((t) => t.title.toLowerCase().includes(a.name.toLowerCase()));
    if (a.submitted) {
      if (linked && !linked.completed) {
        propose({
          key: `done:${a.assignment_id}`, title: `Tick off "${linked.title}"`, detail: "It is handed in.",
          tool: todo.completeTool, arguments: { list: todo.list, id: linked.id },
        });
      }
    } else if (!tracked && now >= time.before(a.due, { days: todo.daysBefore }) && now < a.due) {
      propose({
        key: `todo:${a.assignment_id}`, title: `To-do: ${a.name}`,
        detail: `${a.course_name}, due ${time.local(a.due).date} at ${time.local(a.due).time}.`,
        tool: todo.createTool,
        arguments: { list: todo.list, title: `${a.course_name}: ${a.name}`, notes: a.url, due: time.local(a.due).date },
        expires: a.due,
      });
    }
  }
}

// --- The last call ----------------------------------------------------------

for (const a of config.ring ? open : []) {
  if (!a.required || a.submitted || now >= a.due || now < time.before(a.due, { hours: config.ring.hoursBefore })) continue;
  const at = time.local(a.due).time;
  if (a.unsubmitted) {
    notify({ key: `late:${a.assignment_id}:${a.due}`, urgency: "ring", title: `Not handed in: ${a.name}`, body: `${a.course_name}, due at ${at}.`, url: a.url });
  } else {
    notify({ key: `unsure:${a.assignment_id}:${a.due}`, title: `Is ${a.name} handed in?`, body: `Due at ${at}. The platform doesn't say whether it is.`, url: a.url });
  }
}
