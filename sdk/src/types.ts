// Wire types of the SDK's HTTP contract (docs/prism-sdk.md).
// `scripts/gen-docs.ts` copies every exported interface here into the docs
// registry, so keep each one documented and self-contained.

/** A compact docs search hit; load the full entry with `prism.docs.get(topic)`. */
export interface DocHit {
  topic: string;
  title: string;
  summary: string;
  /** TypeScript signature, when the topic is a callable or a type. */
  signature?: string;
  /** Where the topic is documented: the SDK itself or the Prism host. */
  source: "sdk" | "host";
}

/** A full docs entry. */
export interface DocEntry extends DocHit {
  body: string;
  examples: string[];
  /** Topics worth loading next (e.g. the types a method takes). */
  related: string[];
}

/** One shared, cross-agent memory. */
export interface MemoryEntry {
  key: string;
  content: string;
  tags: string[];
  /** Monotonic version incremented on every write; pass as `expectedVersion` when updating. */
  version: number;
  /** Unix seconds of the last time someone verified it still holds. */
  verifiedAt: number;
  /** Unix seconds of the last write. */
  updatedAt: number;
  /** Machine and optional agent that wrote this version (e.g. `david-mm/claude:t1`). */
  sourceAgent: string;
}

/** Input of `prism.memory.save`; pass `expectedVersion` when updating an existing memory. */
export interface SaveMemoryInput {
  /** Unique memory key (e.g. `host.david-mm` or `prefs.editor`). */
  key: string;
  content: string;
  tags?: string[];
  /** Version the caller read and verified; omit when creating a new memory. */
  expectedVersion?: number;
  /** Optional agent identifier appended to the machine name in `sourceAgent`. */
  sourceAgent?: string;
}

/** Options of `prism.memory.delete`. */
export interface DeleteMemoryOptions {
  /** Version the caller read and verified; a mismatch returns `409 conflict`. */
  expectedVersion?: number;
}

/** Options of the search calls. */
export interface SearchOptions {
  /** At most this many hits (the host may cap it). */
  limit?: number;
}

/**
 * One component of a status surface (A2UI v1.0, Prism's catalog). `component`
 * is one of the display-only components: `Text`, `Image`, `Icon`, `Row`,
 * `Column`, `List`, `Card`, `Tabs`, `Divider`, and the status components
 * `Progress` (`value` 0 to 1, `label`), `Metric` (`label`, `value`, `unit`,
 * `caption`, `tone`: neutral, good, warning or bad) and `Checklist` (`title`,
 * `items`: `{label, state}` with state pending, active, done, failed or
 * skipped). Values may bind to the data model with `{"@path": "/key"}`.
 * Nothing in a status acts: no buttons, inputs or actions.
 */
export interface StatusComponent {
  id: string;
  component: string;
  [property: string]: unknown;
}

/**
 * A thread's status as an A2UI v1.0 surface, the shape of `createSurface`.
 * The component with id `root` is the one drawn. At most 100 components and
 * 16 KiB of JSON.
 */
export interface StatusSurface {
  surfaceId: string;
  /** Prism's catalog, `https://prism.quickme.at/a2ui/catalog/v1`, the default. */
  catalogId?: string;
  components: StatusComponent[];
  dataModel?: Record<string, unknown>;
}

/** A status in a few fields, which `prism.status.set` turns into a surface. */
export interface StatusSummary {
  /** What the thread works on now, in a line. */
  title: string;
  /** A sentence or two more. */
  detail?: string;
  /** How far along, from 0 to 1. */
  progress?: number;
  /** Shown under the progress bar, e.g. "3 of 5 steps". */
  progressLabel?: string;
  /** Figures shown as tiles. */
  metrics?: { label: string; value: string | number; unit?: string; caption?: string; tone?: "neutral" | "good" | "warning" | "bad" }[];
  /** The plan, with where each step stands. */
  steps?: { label: string; state: "pending" | "active" | "done" | "failed" | "skipped" }[];
}

/** A thread's published status, as Prism stored it. */
export interface AgentStatus {
  threadId: string;
  /** The dev host that published it. */
  machine: string;
  surface: StatusSurface;
  /** Unix seconds. */
  updatedAt: number;
}

/** Which thread a status call is about. */
export interface StatusOptions {
  /** Defaults to this thread: `PRISM_THREAD_ID`, then `T3CODE_THREAD_ID`. */
  threadId?: string;
}

/** Input of `prism.messages.send`. */
export interface SendMessageInput {
  /** Whom to send it to, as the owner would say it: a contact's or room's name, or a Matrix room ID. */
  to: string;
  /** The message, up to 4,000 characters. */
  text: string;
  /** Only `matrix` for now. */
  network?: "matrix";
  /** The asking thread, shown to the owner; defaults to this thread. */
  threadId?: string;
  /** Makes a retry the same message; the SDK picks a random one by default. */
  requestId?: string;
}

/** A message an agent asked to send as the owner. */
export interface OutboundMessage {
  id: string;
  network: string;
  to: string;
  text: string;
  state: "resolving" | "awaiting_approval" | "approved" | "declined" | "expired" | "sending" | "sent" | "failed";
  threadId: string;
  machine: string;
  /** Unix seconds. */
  createdAt: number;
  updatedAt: number;
  /** The owner's approval is no longer taken after this. */
  expiresAt: number;
  /** The device whose answer decided it. */
  decidedBy?: string;
  /** The resolved Matrix room ID. */
  roomId?: string;
  /** The name of the resolved room. */
  room?: string;
  /** The Matrix account that will send it. */
  account?: string;
  /** The sent Matrix event. */
  eventId?: string;
  /** Why it failed. */
  error?: string;
}

/** Options of `prism.messages.wait`. */
export interface WaitOptions {
  /** Give up after this long and return the message as it is (default 10 minutes). */
  timeoutMs?: number;
  /** How often to look (default 5 seconds). */
  intervalMs?: number;
}

/** Query parameters of `prism.mail.search`. */
export interface MailSearchQuery {
  from?: string;
  to?: string;
  subject?: string;
  /** ASCII text search over IMAP; full text over JMAP. */
  text?: string;
  /** Unix seconds, a `Date`, or an ISO-8601 date string (default: last 3 days). */
  since?: number | string | Date;
  unseen?: boolean;
  /** Account label, email address, or ID (default: all enabled accounts). */
  account?: string;
  /** Maximum results, at most 50 (default 20). */
  limit?: number;
}

/** One email hit returned by `prism.mail.search`. */
export interface MailItem {
  /** Stable Message-ID (or `<account>:<uid>` when a message has none). */
  id: string;
  account: string;
  from: string;
  to: string;
  subject: string;
  /** ISO-8601 UTC timestamp. */
  date: string;
  unseen: boolean;
}

/** Metadata of one attachment on an inspected email. */
export interface MailAttachmentMeta {
  filename: string;
  contentType: string;
  size: number;
}

/** Full email metadata, body, and attachment list returned by `prism.mail.get`. */
export interface MailMessage extends MailItem {
  cc: string[];
  replyTo?: string;
  inReplyTo?: string;
  references: string[];
  /** Safe RFC 5322 metadata headers (From, To, Cc, Subject, Date, Message-ID, In-Reply-To, References, List-Id, …). */
  headers: Record<string, string>;
  text: string;
  html?: string;
  attachments: MailAttachmentMeta[];
}

/** Options of `prism.mail.get`. */
export interface MailGetOptions {
  /** Account label, email address, or ID to look in (default: search all enabled accounts). */
  account?: string;
}

/** One attachment to send with `prism.mail.send` or `prism.mail.reply`. */
export interface MailAttachmentInput {
  filename: string;
  contentType?: string;
  /** Base64-encoded file bytes. */
  contentBase64: string;
}

/** Input of `prism.mail.send`. */
export interface SendMailInput {
  to: string | string[];
  cc?: string | string[];
  bcc?: string | string[];
  subject: string;
  /** Plain-text body (at least one of `text` or `html` is required). */
  text?: string;
  /** HTML body. */
  html?: string;
  /** Account label, email address, or ID (optional if only one is configured). */
  account?: string;
  /** Message-ID being replied to. */
  inReplyTo?: string;
  /** Thread References header chain. */
  references?: string[];
  attachments?: MailAttachmentInput[];
  /** Existing approved `mail:<id>` approval ID; omit to request owner approval automatically. */
  approvalId?: string;
  /** How long to wait for the owner's approval in milliseconds (default 15 minutes). */
  approvalTimeoutMs?: number;
  /** How often to poll for approval in milliseconds (default 2 seconds). */
  approvalIntervalMs?: number;
}

/** Input of `prism.mail.reply`. */
export interface ReplyMailInput {
  /** The `id` (Message-ID) of the email to reply to. */
  messageId: string;
  /** Account label, email address, or ID (optional; inferred from the original message). */
  account?: string;
  /** Override recipients (defaults to the original message's `replyTo` or `from`). */
  to?: string | string[];
  /** Include original `to` and `cc` recipients (excluding the sending account) in `cc`. */
  replyAll?: boolean;
  cc?: string | string[];
  bcc?: string | string[];
  /** Override subject (defaults to `Re: <original subject>`). */
  subject?: string;
  text?: string;
  html?: string;
  attachments?: MailAttachmentInput[];
  /** Existing approved `mail:<id>` approval ID; omit to request owner approval automatically. */
  approvalId?: string;
  /** How long to wait for the owner's approval in milliseconds (default 15 minutes). */
  approvalTimeoutMs?: number;
  /** How often to poll for approval in milliseconds (default 2 seconds). */
  approvalIntervalMs?: number;
}

/** Result of `prism.mail.send` and `prism.mail.reply`. */
export interface SentMail {
  messageId: string;
  account: string;
  to: string[];
  cc: string[];
  subject: string;
  inReplyTo?: string;
}
