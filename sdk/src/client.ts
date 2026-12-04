// The Prism SDK client. Every public method carries a `@topic` JSDoc tag:
// `scripts/gen-docs.ts` turns these comments and signatures into the docs
// registry behind `prism.docs`, and `bun test` fails when it is stale.

import { resolveConfig, type ConfigSources } from "./config.ts";
import { PrismError, errorFromResponse } from "./errors.ts";
import { getLocalDoc, searchLocalDocs } from "./docs/registry.ts";
import type {
  AgentStatus,
  DeleteMemoryOptions,
  DocEntry,
  DocHit,
  MailGetOptions,
  MailItem,
  MailMessage,
  MailSearchQuery,
  MemoryEntry,
  OutboundMessage,
  ReplyMailInput,
  SaveMemoryInput,
  SearchOptions,
  SendMailInput,
  SendMessageInput,
  SentMail,
  StatusOptions,
  StatusSummary,
  StatusSurface,
  WaitOptions,
} from "./types.ts";

export interface PrismClientOptions {
  /** Prism's base URL; defaults to `PRISM_URL`, then the loopback `prism host`. */
  url?: string;
  /** Bearer token; defaults to `PRISM_TOKEN`, then `PRISM_TOKEN_FILE`. */
  token?: string;
  /** Per-request timeout in milliseconds (default 30 000). */
  timeoutMs?: number;
  /** The T3 thread this script runs for; defaults to `PRISM_THREAD_ID`, then `T3CODE_THREAD_ID`. */
  threadId?: string;
  /** The fetch implementation (tests pass their own). */
  fetch?: typeof fetch;
  /** Where configuration comes from (tests pass their own). */
  sources?: ConfigSources;
}

const seg = (value: string) => encodeURIComponent(value);
/** The longest `retryAfter` (seconds) `status.set` waits out before trying once more. */
const STATUS_RETRY_MAX_SECS = 10;

function requireText(value: unknown, what: string): string {
  if (typeof value !== "string" || !value.trim()) {
    throw new PrismError(`${what} must be a non-empty string`, "invalid");
  }
  return value;
}

function requireStrings(value: unknown, what: string): string[] {
  if (value === undefined) return [];
  if (!Array.isArray(value) || value.some((v) => typeof v !== "string" || !v.trim())) {
    throw new PrismError(`${what} must be an array of non-empty strings`, "invalid");
  }
  return value as string[];
}

function searchQuery(query: string, options: SearchOptions = {}): string {
  const params = new URLSearchParams({ q: query });
  if (options.limit !== undefined) params.set("limit", String(options.limit));
  return params.toString();
}

/** The answer the credential proxy wraps an upstream response in. */
interface ProxyAnswer {
  status: number;
  body: string;
}

export class PrismClient {
  readonly url: string;
  readonly #token: string;
  readonly #timeoutMs: number;
  readonly #fetch: typeof fetch;

  /** Progressive, on-demand API docs. */
  readonly docs: DocsApi;
  /** Shared cross-agent memory. */
  readonly memory: MemoryApi;
  /** This thread's status, which the owner sees on their phone. */
  readonly status: StatusApi;
  /** Messages sent as the owner, once they approve. */
  readonly messages: MessagesApi;
  /** The owner's email accounts: read-only search, metadata inspection, sending and replies. */
  readonly mail: MailApi;
  /** The T3 thread this client speaks for, if known (`PRISM_THREAD_ID`, then `T3CODE_THREAD_ID`). */
  readonly threadId: string | undefined;

  constructor(options: PrismClientOptions = {}) {
    const config = resolveConfig(options, options.sources);
    this.url = config.url;
    this.#token = config.token;
    this.#timeoutMs = options.timeoutMs ?? 30_000;
    this.#fetch = options.fetch ?? globalThis.fetch.bind(globalThis);
    const env = options.sources?.env ?? process.env;
    this.threadId = [options.threadId, env.PRISM_THREAD_ID, env.T3CODE_THREAD_ID].map((v) => v?.trim()).find((v) => v) || undefined;
    this.docs = new DocsApi(this);
    this.memory = new MemoryApi(this);
    this.status = new StatusApi(this);
    this.messages = new MessagesApi(this);
    this.mail = new MailApi(this);
  }

  /** @internal The thread a call is about: the one it names, else this client's. */
  thread(explicit: string | undefined, what: string): string {
    const id = explicit?.trim() || this.threadId;
    if (!id) {
      throw new PrismError(
        `${what} needs the T3 thread: T3 sets T3CODE_THREAD_ID in its agents' shells; elsewhere set PRISM_THREAD_ID or pass { threadId }`,
        "config",
      );
    }
    return id;
  }

  /** @internal Sends one request to Prism and returns its raw answer, throwing on network errors. */
  async send(method: string, path: string, body?: unknown): Promise<Response> {
    const headers: Record<string, string> = { accept: "application/json" };
    if (this.#token) headers.authorization = `Bearer ${this.#token}`;
    if (body !== undefined) headers["content-type"] = "application/json";
    try {
      return await this.#fetch(`${this.url}${path}`, {
        method,
        headers,
        body: body === undefined ? undefined : JSON.stringify(body),
        signal: AbortSignal.timeout(this.#timeoutMs),
      });
    } catch (err) {
      const reason = (err as Error)?.name === "TimeoutError" ? `no answer within ${this.#timeoutMs} ms` : String((err as Error)?.message ?? err);
      throw new PrismError(`${method} ${path}: ${reason}`, "network", 0, { cause: err });
    }
  }

  /** @internal Sends a request and decodes Prism's JSON answer. */
  async call<T>(method: string, path: string, body?: unknown): Promise<T> {
    const res = await this.send(method, path, body);
    if (!res.ok) throw await errorFromResponse(res, `${method} ${path}`);
    if (res.status === 204) return undefined as T;
    const text = await res.text();
    try {
      return JSON.parse(text) as T;
    } catch (err) {
      throw new PrismError(`${method} ${path}: answer is not JSON`, "invalid", res.status, { cause: err });
    }
  }

  /**
   * Makes an outbound HTTP request with an integration's credentials, without
   * the script ever seeing them. Prism's credential proxy injects the secret
   * server-side and only lets the request through to hosts on that
   * integration's allowlist. Returns the 2xx upstream answer as a standard
   * `Response`; a refusal by the proxy (unknown integration, host not allowed)
   * or an upstream error/redirect throws a PrismError. Only `accept` and
   * `content-type` headers are forwarded; do not set `Authorization` yourself.
   *
   * @topic fetch
   * @example
   * const res = await prism.fetch("issues", "https://git.example.com/api/v1/repos/me/app/issues?state=open");
   * const issues = await res.json();
   * @example
   * await prism.fetch("chat", "https://chat.example.com/api/messages", {
   *   method: "POST",
   *   headers: { "content-type": "application/json" },
   *   body: JSON.stringify({ text: "deploy finished" }),
   * });
   */
  async fetch(integration: string, url: string | URL, init?: RequestInit): Promise<Response> {
    requireText(integration, "integration");
    let request: Request;
    try {
      request = new Request(url, init);
    } catch (err) {
      throw new PrismError(`fetch: ${(err as Error).message}`, "invalid", 0, { cause: err });
    }
    const accept = request.headers.get("accept") ?? undefined;
    const contentType = request.headers.get("content-type") ?? undefined;
    const body = request.body ? await request.text() : undefined;
    const answer = await this.call<ProxyAnswer>("POST", "/v1/proxy/fetch", {
      integration,
      url: request.url,
      method: request.method,
      ...(body !== undefined ? { body } : {}),
      ...(accept !== undefined ? { accept } : {}),
      ...(contentType !== undefined ? { content_type: contentType } : {}),
    });
    if (typeof answer?.status !== "number") {
      throw new PrismError("POST /v1/proxy/fetch: answer has no upstream status", "invalid", 200);
    }
    // Response rejects a body on null-body statuses (204, 304, …).
    const nullBody = [101, 103, 204, 205, 304].includes(answer.status);
    return new Response(nullBody ? null : (answer.body ?? ""), {
      status: answer.status,
    });
  }
}

export class DocsApi {
  readonly #client: PrismClient;
  constructor(client: PrismClient) {
    this.#client = client;
  }

  /**
   * Searches the API docs and returns short hits (topic, title, summary,
   * signature), so an agent loads only what it needs. With `scope: "sdk"`
   * it searches only the SDK's own docs, offline; the default `"all"` adds
   * topics from the Prism host, such as integrations.
   *
   * @topic docs.search
   * @example
   * const hits = await prism.docs.search("credential proxy");
   * const entry = await prism.docs.get(hits[0].topic);
   */
  async search(query: string, options: SearchOptions & { scope?: "sdk" | "all" } = {}): Promise<DocHit[]> {
    requireText(query, "query");
    const local = searchLocalDocs(query);
    let hits = local;
    if (options.scope !== "sdk") {
      const answer = await this.#client.call<{ hits: DocHit[] }>("GET", `/v1/docs?${searchQuery(query, options)}`);
      const seen = new Set(local.map((h) => h.topic));
      hits = [...local, ...(answer.hits ?? []).filter((h) => !seen.has(h.topic)).map((h) => ({ ...h, source: "host" as const }))];
    }
    return options.limit === undefined ? hits : hits.slice(0, options.limit);
  }

  /**
   * Loads one docs topic in full: body, signature, examples and related
   * topics. SDK topics (like `memory.get` or `types.MemoryEntry`) answer offline;
   * other topics come from the Prism host.
   *
   * @topic docs.get
   * @example
   * const doc = await prism.docs.get("fetch");
   * console.log(doc.signature, doc.examples[0]);
   */
  async get(topic: string): Promise<DocEntry> {
    requireText(topic, "topic");
    const local = getLocalDoc(topic);
    if (local) return local;
    const entry = await this.#client.call<DocEntry>("GET", `/v1/docs/${seg(topic)}`);
    return { ...entry, source: "host" };
  }
}

export class MemoryApi {
  readonly #client: PrismClient;
  constructor(client: PrismClient) {
    this.#client = client;
  }

  /**
   * Searches the shared memory every agent reads and writes, independent of
   * threads or harness sessions. Omit `query` (or pass `""`) to list all
   * memories. Memories can go stale: check `verifiedAt` and verify a memory
   * before acting on it.
   *
   * @topic memory.search
   * @example
   * const notes = await prism.memory.search("staging database", { limit: 5 });
   */
  async search(query = "", options?: SearchOptions): Promise<MemoryEntry[]> {
    if (typeof query !== "string") {
      throw new PrismError("query must be a string", "invalid");
    }
    const trimmed = query.trim();
    const path = trimmed ? `/v1/memories?${new URLSearchParams({ q: trimmed }).toString()}` : "/v1/memories";
    const answer = await this.#client.call<{ memories: MemoryEntry[] }>("GET", path);
    const memories = answer.memories ?? [];
    return options?.limit === undefined ? memories : memories.slice(0, options.limit);
  }

  /**
   * Loads one memory by key.
   *
   * @topic memory.get
   */
  async get(key: string): Promise<MemoryEntry> {
    requireText(key, "key");
    const answer = await this.#client.call<{ memory: MemoryEntry }>("GET", `/v1/memories/${seg(key)}`);
    return answer.memory;
  }

  /**
   * Saves a new memory or updates an existing one (verify-first). Omit
   * `expectedVersion` when creating a new memory; pass the version you read
   * and verified when updating. A version mismatch throws `409 conflict`.
   *
   * @topic memory.save
   * @example
   * await prism.memory.save({ key: "staging.db", content: "Staging DB moved to db-2.internal", tags: ["staging"] });
   */
  async save(input: SaveMemoryInput): Promise<MemoryEntry> {
    const key = requireText(input?.key, "key");
    const body = {
      content: requireText(input?.content, "content"),
      tags: requireStrings(input.tags, "tags"),
      ...(input.expectedVersion !== undefined ? { expectedVersion: input.expectedVersion } : {}),
      ...(input.sourceAgent !== undefined ? { sourceAgent: input.sourceAgent } : {}),
    };
    const answer = await this.#client.call<{ memory: MemoryEntry }>("PUT", `/v1/memories/${seg(key)}`, body);
    return answer.memory;
  }

  /**
   * Deletes one memory by key. Pass `expectedVersion` to guard against
   * deleting a memory that changed since you read it (`409 conflict`).
   *
   * @topic memory.delete
   * @example
   * await prism.memory.delete("staging.db", { expectedVersion: 2 });
   */
  async delete(key: string, options?: DeleteMemoryOptions): Promise<void> {
    requireText(key, "key");
    const qs = options?.expectedVersion !== undefined ? `?${new URLSearchParams({ expectedVersion: String(options.expectedVersion) }).toString()}` : "";
    await this.#client.call<void>("DELETE", `/v1/memories/${seg(key)}${qs}`);
  }
}

/** Prism's A2UI catalog, the only one a status surface may use. */
export const PRISM_CATALOG_ID = "https://prism.quickme.at/a2ui/catalog/v1";

/**
 * A status surface from a few fields: a title, an optional detail, progress
 * bar, metric tiles and checklist, in that order. `prism.status.set` calls it
 * for a `StatusSummary`.
 */
export function statusSurface(summary: StatusSummary, surfaceId = "status"): StatusSurface {
  requireText(summary?.title, "title");
  const components: StatusSurface["components"] = [];
  const children: string[] = [];
  const add = (c: StatusSurface["components"][number]) => {
    components.push(c);
    children.push(c.id);
  };
  add({ id: "title", component: "Text", text: summary.title, variant: "h3" });
  if (summary.detail) add({ id: "detail", component: "Text", text: summary.detail });
  if (summary.progress !== undefined) {
    const value = Math.min(1, Math.max(0, Number(summary.progress)));
    add({ id: "progress", component: "Progress", value, ...(summary.progressLabel ? { label: summary.progressLabel } : {}) });
  }
  if (summary.metrics?.length) {
    const tiles = summary.metrics.map((m, i) => {
      const tile: StatusSurface["components"][number] = { id: `metric${i}`, component: "Metric", label: m.label, value: m.value };
      if (m.unit !== undefined) tile.unit = m.unit;
      if (m.caption !== undefined) tile.caption = m.caption;
      if (m.tone !== undefined) tile.tone = m.tone;
      return tile;
    });
    add({ id: "metrics", component: "Row", children: tiles.map((t) => t.id) });
    components.push(...tiles);
  }
  if (summary.steps?.length) {
    add({ id: "steps", component: "Checklist", items: summary.steps.map((s) => ({ label: s.label, state: s.state })) });
  }
  return {
    surfaceId,
    catalogId: PRISM_CATALOG_ID,
    components: [{ id: "root", component: "Column", children }, ...components],
    dataModel: {},
  };
}

export class StatusApi {
  readonly #client: PrismClient;
  constructor(client: PrismClient) {
    this.#client = client;
  }

  /**
   * Publishes this thread's current status, which the owner sees on their
   * phone with the thread's activity. Pass a `StatusSummary` (title, detail,
   * progress, metrics, steps) or a full A2UI v1.0 `StatusSurface` in Prism's
   * catalog. Choose the layout that fits the task; call it again whenever
   * the task or its progress changes (after the owner steers you, too). It
   * replaces the previous status. Prism checks the surface: display-only
   * components (Text, Image, Icon, Row, Column, List, Card, Tabs, Divider,
   * Progress, Metric, Checklist), no actions, at most 100 components and
   * 16 KiB; a refusal throws `invalid` with every problem in its message.
   * Prism takes one status every five seconds per thread: a sooner update
   * waits out Prism's `retryAfter` once, then throws `rate_limited`.
   *
   * @topic status.set
   * @example
   * await prism.status.set({
   *   title: "Fixing the flaky upload test",
   *   progress: 0.4,
   *   progressLabel: "2 of 5 steps",
   *   metrics: [{ label: "Tests", value: "412/415", tone: "warning" }],
   *   steps: [
   *     { label: "Reproduce", state: "done" },
   *     { label: "Find the race", state: "active" },
   *     { label: "Fix and verify", state: "pending" },
   *   ],
   * });
   * @example
   * await prism.status.set({
   *   surfaceId: "status",
   *   components: [
   *     { id: "root", component: "Column", children: ["head", "bar"] },
   *     { id: "head", component: "Text", text: { "@path": "/headline" }, variant: "h3" },
   *     { id: "bar", component: "Progress", value: 0.8, label: "Deploying" },
   *   ],
   *   dataModel: { headline: "Rolling out v2.3" },
   * });
   */
  async set(status: StatusSurface | StatusSummary, options: StatusOptions = {}): Promise<AgentStatus> {
    const thread = this.#client.thread(options.threadId, "status.set");
    if (!status || typeof status !== "object") throw new PrismError("status must be an object", "invalid");
    const surface = "components" in status ? status : statusSurface(status as StatusSummary);
    const put = () => this.#client.call<{ status: AgentStatus }>("PUT", `/v1/threads/${seg(thread)}/status`, { surface });
    try {
      return (await put()).status;
    } catch (err) {
      // Prism takes one status every few seconds per thread: wait out a short
      // refusal once rather than drop the update.
      const wait = err instanceof PrismError && err.code === "rate_limited" ? err.retryAfter : undefined;
      if (wait === undefined || wait > STATUS_RETRY_MAX_SECS) throw err;
      await new Promise((done) => setTimeout(done, wait * 1000));
      return (await put()).status;
    }
  }

  /**
   * Reads the status this thread (or `threadId`) published last, or null
   * when it has none.
   *
   * @topic status.get
   */
  async get(options: StatusOptions = {}): Promise<AgentStatus | null> {
    const thread = this.#client.thread(options.threadId, "status.get");
    try {
      const answer = await this.#client.call<{ status: AgentStatus }>("GET", `/v1/threads/${seg(thread)}/status`);
      return answer.status;
    } catch (err) {
      if (err instanceof PrismError && err.code === "not_found") return null;
      throw err;
    }
  }

  /**
   * Removes this thread's status, for instance when its work is done and a
   * final summary says it all. Clearing a thread without a status is fine.
   *
   * @topic status.clear
   * @example
   * await prism.status.clear();
   */
  async clear(options: StatusOptions = {}): Promise<void> {
    const thread = this.#client.thread(options.threadId, "status.clear");
    await this.#client.call<void>("DELETE", `/v1/threads/${seg(thread)}/status`);
  }
}

const FINISHED = new Set(["sent", "failed", "declined", "expired"]);

export class MessagesApi {
  readonly #client: PrismClient;
  constructor(client: PrismClient) {
    this.#client = client;
  }

  /**
   * Asks to send a message as the owner over Matrix. The phone resolves a
   * room name, contact or room ID the same way as its assistant. The owner
   * sees the resolved room, Matrix account and exact text before approving.
   * The phone verifies that signed approval and sends with its Matrix session.
   * A new request returns as `resolving`. Use `prism.messages.wait(id)` or
   * `prism.messages.get(id)` to follow it. Requests expire after 24 hours.
   *
   * @topic messages.send
   * @example
   * const msg = await prism.messages.send({ to: "Papa", text: "Landing at 18:40" });
   * const done = await prism.messages.wait(msg.id);
   * if (done.state !== "sent") console.log(`Not sent: ${done.state} ${done.error ?? ""}`);
   */
  async send(input: SendMessageInput): Promise<OutboundMessage> {
    const body = {
      to: requireText(input?.to, "to"),
      text: requireText(input?.text, "text"),
      network: input.network ?? "matrix",
      requestId: input.requestId ?? crypto.randomUUID(),
      ...((input.threadId ?? this.#client.threadId) ? { threadId: input.threadId ?? this.#client.threadId } : {}),
    };
    const answer = await this.#client.call<{ message: OutboundMessage }>("POST", "/v1/outbound-messages", body);
    return answer.message;
  }

  /**
   * Reads the message's current state, from resolving the recipient to the
   * outcome. A sent message includes the room and event. A failure includes
   * its reason.
   *
   * @topic messages.get
   */
  async get(id: string): Promise<OutboundMessage> {
    requireText(id, "id");
    const answer = await this.#client.call<{ message: OutboundMessage }>("GET", `/v1/outbound-messages/${seg(id)}`);
    return answer.message;
  }

  /**
   * Waits until a message is sent, failed, declined or expired, and returns
   * it; after `timeoutMs` (10 minutes by default) it returns the message as
   * it is then. The owner may take longer to answer: check `state`.
   *
   * @topic messages.wait
   * @example
   * const msg = await prism.messages.wait(id, { timeoutMs: 120_000 });
   */
  async wait(id: string, options: WaitOptions = {}): Promise<OutboundMessage> {
    const deadline = Date.now() + (options.timeoutMs ?? 600_000);
    const interval = Math.max(10, options.intervalMs ?? 5_000);
    for (;;) {
      const message = await this.get(id);
      if (FINISHED.has(message.state) || Date.now() + interval > deadline) return message;
      await new Promise((resolve) => setTimeout(resolve, interval));
    }
  }
}

function splitAddressList(raw: string): string[] {
  const out: string[] = [];
  let cur = "";
  let inQuotes = false;
  let escaped = false;
  for (const ch of raw) {
    if (escaped) {
      cur += ch;
      escaped = false;
      continue;
    }
    if (ch === "\\" && inQuotes) {
      cur += ch;
      escaped = true;
      continue;
    }
    if (ch === '"') {
      inQuotes = !inQuotes;
      cur += ch;
      continue;
    }
    if (ch === "," && !inQuotes) {
      const trimmed = cur.trim();
      if (trimmed) out.push(trimmed);
      cur = "";
      continue;
    }
    cur += ch;
  }
  const trimmed = cur.trim();
  if (trimmed) out.push(trimmed);
  return out;
}

function bareEmail(addr: string): string {
  const s = addr.trim();
  const open = s.lastIndexOf("<");
  const close = open >= 0 ? s.indexOf(">", open + 1) : -1;
  return (open >= 0 && close > open ? s.slice(open + 1, close) : s).trim().toLowerCase();
}

function isRfcMessageId(id: string): boolean {
  const s = id.trim();
  return s.startsWith("<") && s.endsWith(">") && s.length >= 3;
}

function normalizeAddresses(value: string | string[] | undefined, what: string, required: boolean): string[] {
  if (value === undefined) {
    if (required) throw new PrismError(`${what} is required`, "invalid");
    return [];
  }
  const list = Array.isArray(value) ? value : [value];
  const cleaned = list.flatMap((s) => (typeof s === "string" ? splitAddressList(s) : [])).filter(Boolean);
  if (required && cleaned.length === 0) {
    throw new PrismError(`${what} must contain at least one email address`, "invalid");
  }
  return cleaned;
}

export class MailApi {
  readonly #client: PrismClient;
  constructor(client: PrismClient) {
    this.#client = client;
  }

  /**
   * Searches the owner's mail accounts read-only (nothing is marked read),
   * newest first. Uses the same arguments and result shape as the script
   * runtime's `mail.search`.
   *
   * @topic mail.search
   * @example
   * const hits = await prism.mail.search({ from: "github.com", unseen: true, limit: 10 });
   */
  async search(query: MailSearchQuery = {}): Promise<MailItem[]> {
    const params = new URLSearchParams();
    if (query.from) params.set("from", query.from);
    if (query.to) params.set("to", query.to);
    if (query.subject) params.set("subject", query.subject);
    if (query.text) params.set("text", query.text);
    if (query.since !== undefined) {
      const since = query.since instanceof Date ? Math.floor(query.since.getTime() / 1000) : query.since;
      params.set("since", String(since));
    }
    if (query.unseen !== undefined) params.set("unseen", String(query.unseen));
    if (query.account) params.set("account", query.account);
    if (query.limit !== undefined) params.set("limit", String(query.limit));
    const qs = params.toString();
    const answer = await this.#client.call<{ messages: MailItem[] }>("GET", qs ? `/v1/mail/search?${qs}` : "/v1/mail/search");
    return answer.messages ?? [];
  }

  /**
   * Inspects one email read-only by its `id` (Message-ID from `mail.search`),
   * returning metadata headers (`From`, `To`, `Cc`, `Reply-To`, `In-Reply-To`,
   * `References`, `List-Id`, …), plain/HTML body, and attachment metadata.
   *
   * @topic mail.get
   * @example
   * const msg = await prism.mail.get(hits[0].id, { account: hits[0].account });
   * console.log(msg.headers, msg.attachments);
   */
  async get(id: string, options: MailGetOptions = {}): Promise<MailMessage> {
    requireText(id, "id");
    const qs = options.account ? `?${new URLSearchParams({ account: options.account }).toString()}` : "";
    const answer = await this.#client.call<{ message: MailMessage }>("GET", `/v1/mail/messages/${seg(id)}${qs}`);
    return answer.message;
  }

  /**
   * Sends an email from one of the owner's configured mail accounts, with
   * optional `cc`, `bcc`, `html`, `inReplyTo`, `references` and base64
   * `attachments`.
   *
   * @topic mail.send
   * @example
   * await prism.mail.send({
   *   to: "alice@example.com",
   *   cc: ["bob@example.com"],
   *   subject: "Build report",
   *   text: "Attached is the summary.",
   *   attachments: [{ filename: "report.txt", contentType: "text/plain", contentBase64: btoa("ok") }],
   * });
   */
  async send(input: SendMailInput): Promise<SentMail> {
    const to = normalizeAddresses(input?.to, "to", true);
    const cc = normalizeAddresses(input?.cc, "cc", false);
    const bcc = normalizeAddresses(input?.bcc, "bcc", false);
    const subject = requireText(input?.subject, "subject");
    if (!input.text && !input.html) {
      throw new PrismError("mail.send requires text or html", "invalid");
    }
    const payload: Record<string, unknown> = {
      to,
      cc,
      bcc,
      subject,
      ...(input.text !== undefined ? { text: input.text } : {}),
      ...(input.html !== undefined ? { html: input.html } : {}),
      ...(input.account ? { account: input.account } : {}),
      ...(input.inReplyTo ? { inReplyTo: input.inReplyTo } : {}),
      ...(input.references?.length ? { references: input.references } : {}),
      ...(input.attachments?.length ? { attachments: input.attachments } : {}),
      ...(input.approvalId ? { approvalId: input.approvalId } : {}),
    };
    const first = await this.#client.call<{
      sent?: SentMail;
      approval?: { approvalId: string; state: string };
    }>("POST", "/v1/mail/send", payload);
    if (first.sent) return first.sent;
    const approvalId = first.approval?.approvalId;
    if (!approvalId) {
      throw new PrismError("POST /v1/mail/send: missing approvalId", "invalid", 202);
    }
    const deadline = Date.now() + (input.approvalTimeoutMs ?? 900_000);
    const interval = Math.max(50, input.approvalIntervalMs ?? 2_000);
    for (;;) {
      let status: { approval: { approvalId: string; state: string } };
      try {
        status = await this.#client.call<{
          approval: { approvalId: string; state: string };
        }>("GET", `/v1/mail/approvals/${seg(approvalId)}`);
      } catch (err) {
        if (err instanceof PrismError && err.status === 429) {
          if (Date.now() + interval > deadline) {
            throw new PrismError("Timed out waiting for the owner to approve sending this email.", "approval_timeout", 408);
          }
          await new Promise((resolve) => setTimeout(resolve, interval));
          continue;
        }
        throw err;
      }
      const state = status.approval?.state;
      if (state === "approved") {
        // The owner's answer may land on the dev host's replica slightly before
        // it replicates to the leader pod. Retry transient replication-lag and
        // non-leader responses until the deadline instead of failing and
        // forcing a duplicate approval.
        for (;;) {
          try {
            const final = await this.#client.call<{ sent: SentMail }>("POST", "/v1/mail/send", {
              ...payload,
              approvalId,
            });
            return final.sent;
          } catch (err) {
            const retryable =
              err instanceof PrismError &&
              ((err.status === 403 && err.code === "approval_required") ||
                err.status === 404 ||
                err.status === 503);
            if (retryable && Date.now() + interval <= deadline) {
              await new Promise((resolve) => setTimeout(resolve, interval));
              continue;
            }
            throw err;
          }
        }
      }
      if (state === "declined") {
        throw new PrismError("The owner declined sending this email.", "approval_denied", 403);
      }
      if (state === "expired") {
        throw new PrismError("The email send approval expired.", "approval_expired", 410);
      }
      if (state === "sending") {
        throw new PrismError("This email approval is already being sent.", "approval_in_progress", 409);
      }
      if (state === "sent") {
        throw new PrismError("This email approval was already used and sent.", "approval_replayed", 409);
      }
      if (state === "failed") {
        throw new PrismError("Sending this email failed after approval.", "send_failed", 502);
      }
      if (Date.now() + interval > deadline) {
        throw new PrismError("Timed out waiting for the owner to approve sending this email.", "approval_timeout", 408);
      }
      await new Promise((resolve) => setTimeout(resolve, interval));
    }
  }

  /**
   * Replies to an existing email by its `messageId`, automatically populating
   * `In-Reply-To`, `References`, `Re:` subject, and recipients (or all
   * participants when `replyAll: true`).
   *
   * @topic mail.reply
   * @example
   * await prism.mail.reply({
   *   messageId: hits[0].id,
   *   text: "Sounds good, thanks!",
   *   cc: ["team@example.com"],
   * });
   */
  async reply(input: ReplyMailInput): Promise<SentMail> {
    const messageId = requireText(input?.messageId, "messageId");
    const original = await this.get(messageId, { account: input.account });
    const to = input.to
      ? normalizeAddresses(input.to, "to", true)
      : splitAddressList(original.replyTo || original.from);
    if (to.length === 0) {
      throw new PrismError("mail.reply could not determine a recipient from the original message", "invalid");
    }
    let cc = normalizeAddresses(input.cc, "cc", false);
    if (input.replyAll) {
      const self = bareEmail(original.account);
      const toSet = new Set(to.map(bareEmail));
      const extra = [
        ...splitAddressList(original.to),
        ...original.cc.flatMap(splitAddressList),
      ].filter((a) => {
        const b = bareEmail(a);
        return b !== self && !toSet.has(b);
      });
      cc = Array.from(new Set([...cc, ...extra]));
    }
    const baseSubject = original.subject.trim();
    const subject = input.subject?.trim() || (/^re:/i.test(baseSubject) ? baseSubject : `Re: ${baseSubject}`);
    const refIds = original.references.filter(isRfcMessageId);
    if (isRfcMessageId(original.id)) refIds.push(original.id);
    const references = Array.from(new Set(refIds));
    return this.send({
      to,
      cc,
      bcc: input.bcc,
      subject,
      text: input.text,
      html: input.html,
      account: input.account ?? original.account,
      inReplyTo: isRfcMessageId(original.id) ? original.id : undefined,
      references,
      attachments: input.attachments,
      approvalId: input.approvalId,
      approvalTimeoutMs: input.approvalTimeoutMs,
      approvalIntervalMs: input.approvalIntervalMs,
    });
  }
}
