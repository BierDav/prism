// Hand-written concept topics. Method and type topics are generated from the
// source (signatures.generated.ts); keep these few and short.

import type { DocEntry } from "../types.ts";

export const CONCEPT_DOCS: DocEntry[] = [
  {
    topic: "overview",
    title: "Prism SDK overview",
    summary: "Write normal TypeScript scripts against Prism instead of loading a large tool catalog.",
    source: "sdk",
    body: [
      'Import the ready client with `import { prism } from "@prism/sdk"` and run scripts with Bun.',
      "Use `prism.fetch` for credentialed requests, `prism.docs` for API documentation, `prism.memory` for shared cross-agent memory, `prism.mail` for searching, inspecting, sending and replying to email, `prism.status` to show the owner what your thread is doing, and `prism.messages` to send a message as the owner over Matrix.",
      "Load docs progressively: `prism.docs.search(query)` returns short hits; `prism.docs.get(topic)` loads one topic with its signature, examples and related topics.",
    ].join("\n\n"),
    examples: ['import { prism } from "@prism/sdk";\nconst hits = await prism.docs.search("shared memory", { scope: "sdk" });'],
    related: ["config", "errors", "fetch", "docs.search", "memory.search", "mail", "status", "messages"],
  },
  {
    topic: "config",
    title: "Configuration and authentication",
    summary: "The client reads PRISM_URL and PRISM_TOKEN, falling back to the loopback prism host.",
    source: "sdk",
    body: [
      "Order: options passed to `new PrismClient({ url, token })`, then `PRISM_URL` and `PRISM_TOKEN` (or `PRISM_TOKEN_FILE`), then the client settings file (`PRISM_CLIENT_CONFIG`, default /etc/prism/client.json) — the same sources the `prism` CLI uses.",
      "Without a URL the client talks to the local `prism host` at http://127.0.0.1:7412 (or the loopback URL in the settings file). A token is required for any non-loopback URL.",
      "The default `prism` export resolves its configuration on first use, so importing the SDK never throws.",
    ].join("\n\n"),
    examples: ['import { PrismClient } from "@prism/sdk";\nconst prism = new PrismClient({ url: "https://prism.example.com", token: process.env.MY_TOKEN });'],
    related: ["overview", "errors"],
  },
  {
    topic: "errors",
    title: "Errors",
    summary: "Every failure throws a PrismError with an HTTP status and a code.",
    source: "sdk",
    body: [
      "Codes: `invalid` (400), `unauthorized` (401), `forbidden` (403), `not_found` (404), `conflict` (409), `unavailable` (503 and other 5xx), `network` (no answer; status 0) and `config` (the client cannot be set up).",
      "The message carries Prism's `error` text, which is written for the owner and safe to show.",
      "`prism.fetch` returns 2xx upstream answers as a normal Response; proxy refusals and upstream errors or redirects throw PrismError.",
    ].join("\n\n"),
    examples: [
      'import { prism, PrismError } from "@prism/sdk";\ntry {\n  await prism.memory.get("missing");\n} catch (err) {\n  if (err instanceof PrismError && err.code === "not_found") console.log("no such memory");\n  else throw err;\n}',
    ],
    related: ["overview", "fetch"],
  },
  {
    topic: "status",
    title: "Thread status on the owner's phone",
    summary: "Publish what your T3 thread is doing as an A2UI surface; the owner's phone shows it with the thread.",
    source: "sdk",
    body: [
      "The owner follows a T3 thread from their phone. `prism.status.set(status)` publishes the thread's current status there; it replaces the previous one. Publish one when you start and update it whenever your task or progress changes, for instance after the owner steers you. `prism.status.clear()` removes it.",
      "Pass a `StatusSummary` ({title, detail, progress, progressLabel, metrics, steps}) and the SDK builds the surface, or design your own A2UI v1.0 surface `{surfaceId, catalogId, components, dataModel}` in Prism's catalog (https://prism.quickme.at/a2ui/catalog/v1); the component with id `root` is drawn. Choose the layout that fits the task: a checklist for a plan, metric tiles for test or benchmark figures, a progress bar for a long job, text for anything else.",
      "Status surfaces only show: Text, Image, Icon, Row, Column, List, Card, Tabs, Divider, plus Progress (`value` 0 to 1, `label`), Metric (`label`, `value`, `unit`, `caption`, `tone`: neutral, good, warning or bad) and Checklist (`title`, `items` of {label, state}; state is pending, active, done, failed or skipped). Values may bind to the data model with {\"@path\": \"/key\"} or call a formatting function with {\"@call\": …}. No buttons, inputs or actions; at most 100 components and 16 KiB. Prism refuses anything else with `invalid` and lists every problem.",
      "The status belongs to the calling thread: T3 sets `T3CODE_THREAD_ID` in its agents' shells and the SDK reads it (`PRISM_THREAD_ID` overrides it, as does `{ threadId }`). Only the dev host that runs a thread may change its status.",
    ].join("\n\n"),
    examples: [
      'import { prism } from "@prism/sdk";\nawait prism.status.set({\n  title: "Upgrading the cluster to Postgres 17",\n  progress: 0.25,\n  steps: [\n    { label: "Back up", state: "done" },\n    { label: "Upgrade replicas", state: "active" },\n    { label: "Switch over", state: "pending" },\n  ],\n});',
    ],
    related: ["status.set", "status.clear", "types.StatusSurface", "types.StatusSummary", "types.StatusComponent"],
  },
  {
    topic: "messages",
    title: "Sending messages as the owner",
    summary: "Send a Matrix message as the owner through the owner's phone.",
    source: "sdk",
    body: [
      "`prism.messages.send({ to, text })` sends a message as the owner over Matrix, the owner's chat network (it bridges WhatsApp, Signal, SMS and more). The owner's Matrix session and its end-to-end keys live only on their phone, so the phone resolves `to` and sends it.",
      "Before sending a message on the owner's behalf, show the owner the exact recipient and text and get explicit consent through a T3 question (unless the owner already asked for that exact send in the conversation). Never send in bulk or to new recipients without asking.",
      "The phone resolves `to` like its assistant does, using a Matrix room ID, room name or a contact's chat. Several matches or none fail the message with the reason in `error`. You can try again with a room ID or a more exact name.",
      "A new message starts in `resolving`, then moves to `approved` and `sending` on the way to `sent`. Other outcomes are `failed` and `expired`. `prism.messages.wait(id)` waits for the outcome. `prism.messages.get(id)` reads it. Only the dev host that asked can read a message.",
    ].join("\n\n"),
    examples: [
      'import { prism } from "@prism/sdk";\nconst msg = await prism.messages.send({ to: "Anna", text: "The build is green, merging now." });\nconst done = await prism.messages.wait(msg.id);\nconsole.log(done.state, done.error ?? "");',
    ],
    related: ["messages.send", "messages.wait", "messages.get", "types.OutboundMessage", "types.SendMessageInput"],
  },
  {
    topic: "mail",
    title: "Searching, inspecting and sending email",
    summary: "Read-only mail search and metadata inspection, plus sending and replying with CC and attachments.",
    source: "sdk",
    body: [
      "`prism.mail.search(query)` searches the owner's configured mail accounts (IMAP EXAMINE/BODY.PEEK or JMAP) read-only, newest first, returning the same `[{id, account, from, to, subject, date, unseen}]` shape as the subscription script runtime.",
      "`prism.mail.get(id, { account })` inspects one email read-only, returning safe metadata headers (`From`, `To`, `Cc`, `Reply-To`, `In-Reply-To`, `References`, `List-Id`, …), plain/HTML body, and attachment metadata.",
      "`prism.mail.send(input)` sends an email with `to`, optional `cc`/`bcc`, `subject`, `text`/`html`, `inReplyTo`/`references`, and base64 `attachments`. `prism.mail.reply(input)` loads the original message, sets `In-Reply-To`, `References`, `Re:` subject, and recipients (supporting `replyAll: true`), and sends the reply.",
      "Before sending an email or reply on the owner's behalf, show the owner the exact recipients, subject, and text and get explicit consent through a T3 question (unless the owner already asked for that exact send in the conversation). Never send in bulk or to new recipients without asking.",
    ].join("\n\n"),
    examples: [
      'import { prism } from "@prism/sdk";\nconst hits = await prism.mail.search({ unseen: true, limit: 5 });\nconst msg = await prism.mail.get(hits[0].id, { account: hits[0].account });\nawait prism.mail.reply({ messageId: msg.id, text: "Received, thanks!" });',
    ],
    related: ["mail.search", "mail.get", "mail.send", "mail.reply", "types.MailSearchQuery", "types.MailItem", "types.MailMessage", "types.SendMailInput", "types.ReplyMailInput"],
  },
];
