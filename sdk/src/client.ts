// The Prism SDK client. Every public method carries a `@topic` JSDoc tag:
// `scripts/gen-docs.ts` turns these comments and signatures into the docs
// registry behind `prism.docs`, and `bun test` fails when it is stale.

import { resolveConfig, type ConfigSources } from "./config.ts";
import { PrismError, errorFromResponse } from "./errors.ts";
import { getLocalDoc, searchLocalDocs } from "./docs/registry.ts";
import type {
  DeleteMemoryOptions,
  DocEntry,
  DocHit,
  MemoryEntry,
  SaveMemoryInput,
  SaveToolInput,
  SavedTool,
  SearchOptions,
  ToolInfo,
  ToolRun,
  ToolSummary,
} from "./types.ts";

export interface PrismClientOptions {
  /** Prism's base URL; defaults to `PRISM_URL`, then the loopback `prism host`. */
  url?: string;
  /** Bearer token; defaults to `PRISM_TOKEN`, then `PRISM_TOKEN_FILE`. */
  token?: string;
  /** Per-request timeout in milliseconds (default 30 000). */
  timeoutMs?: number;
  /** The fetch implementation (tests pass their own). */
  fetch?: typeof fetch;
  /** Where configuration comes from (tests pass their own). */
  sources?: ConfigSources;
}

const TOOL_NAME = /^[A-Za-z_$][A-Za-z0-9_$]*$/;

const seg = (value: string) => encodeURIComponent(value);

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

  /** Saved scripts as first-class tools. */
  readonly tools: ToolsApi;
  /** Progressive, on-demand API docs. */
  readonly docs: DocsApi;
  /** Shared cross-agent memory. */
  readonly memory: MemoryApi;

  constructor(options: PrismClientOptions = {}) {
    const config = resolveConfig(options, options.sources);
    this.url = config.url;
    this.#token = config.token;
    this.#timeoutMs = options.timeoutMs ?? 30_000;
    this.#fetch = options.fetch ?? globalThis.fetch.bind(globalThis);
    this.tools = new ToolsApi(this);
    this.docs = new DocsApi(this);
    this.memory = new MemoryApi(this);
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

export class ToolsApi {
  readonly #client: PrismClient;
  constructor(client: PrismClient) {
    this.#client = client;
  }

  /**
   * Finds saved tools by name, description or tag. Returns compact summaries
   * with each tool's TypeScript signature; load the source with `info`.
   *
   * @topic tools.search
   * @example
   * const hits = await prism.tools.search("open pull requests");
   * for (const t of hits) console.log(t.name, t.signature);
   */
  async search(query: string, options?: SearchOptions): Promise<ToolSummary[]> {
    requireText(query, "query");
    const answer = await this.#client.call<{ tools: ToolSummary[] }>("GET", `/v1/tools?${searchQuery(query, options)}`);
    return answer.tools ?? [];
  }

  /**
   * Loads one saved tool: its declared scopes, its source and who saved it last.
   *
   * @topic tools.info
   * @example
   * const tool = await prism.tools.info("summarizeAlerts");
   * console.log(tool.version, tool.scopes, tool.source);
   */
  async info(name: string): Promise<ToolInfo> {
    requireText(name, "name");
    return this.#client.call<ToolInfo>("GET", `/v1/tools/${seg(name)}`);
  }

  /**
   * Saves a script as a tool, or a new version of an existing one. Prism
   * validates the name, metadata and types, bumps the version and publishes
   * it at once (it syncs to every host through Rocky and appears in
   * `@prism/tools`). Safety is enforced when it runs, not when it is saved.
   *
   * @topic tools.save
   * @example
   * await prism.tools.save({
   *   name: "openIssues",
   *   description: "Open issues of a repository",
   *   scopes: ["proxy:issues"],
   *   source: `import { prism } from "@prism/sdk";
   * export default async ({ repo }: { repo: string }) =>
   *   (await prism.fetch("issues", \`https://git.example.com/api/v1/repos/\${repo}/issues\`)).json();`,
   * });
   */
  async save(input: SaveToolInput): Promise<SavedTool> {
    const name = requireText(input?.name, "name");
    if (!TOOL_NAME.test(name)) {
      throw new PrismError(`name must be a JavaScript identifier (it becomes an export of @prism/tools): ${name}`, "invalid");
    }
    const body = {
      name,
      description: requireText(input.description, "description"),
      source: requireText(input.source, "source"),
      scopes: requireStrings(input.scopes, "scopes"),
      tags: requireStrings(input.tags, "tags"),
    };
    return this.#client.call<SavedTool>("PUT", `/v1/tools/${seg(name)}`, body);
  }

  /**
   * Runs a saved tool on the Prism host with JSON arguments. This is the
   * single execution boundary: Prism checks the tool's scopes against the
   * caller, records the run, and returns the tool's JSON result.
   *
   * @topic tools.run
   * @example
   * const { result, runId } = await prism.tools.run<string[]>("openIssues", { repo: "me/app" });
   */
  async run<T = unknown>(name: string, args: unknown = {}): Promise<ToolRun<T>> {
    requireText(name, "name");
    return this.#client.call<ToolRun<T>>("POST", `/v1/tools/${seg(name)}/run`, { args });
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
   * the Prism host's topics (integrations, saved tools).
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
   * topics. SDK topics (like `tools.run` or `types.ToolInfo`) answer offline;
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
