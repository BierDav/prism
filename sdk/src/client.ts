import { DOC_REGISTRY, searchDocs } from "./docs/registry.ts";
import { PrismError, normalizeErrorCode, type PrismErrorBody } from "./errors.ts";
import type {
  DocEntry,
  DocSearchResult,
  FetchLike,
  MemoryEntry,
  MemorySaveInput,
  MemorySearchParams,
  PrismClientOptions,
  ProxyFetchInit,
  ProxyFetchPayload,
  ProxyFetchResponse,
  SavedTool,
  SavedToolSummary,
  ToolRunResult,
  ToolSaveInput,
  ToolSearchParams,
} from "./types.ts";

export const DEFAULT_PRISM_URL = "http://127.0.0.1:7412";

function resolveEnv(env?: Record<string, string | undefined>): Record<string, string | undefined> {
  if (env) return env;
  if (typeof process !== "undefined" && process.env) {
    return process.env;
  }
  return {};
}

function normalizeBaseUrl(raw: string): string {
  const trimmed = raw.trim().replace(/\/+$/, "");
  let parsed: URL;
  try {
    parsed = new URL(trimmed);
  } catch {
    throw new PrismError("invalid", `Invalid Prism base URL: "${raw}"`);
  }
  if (parsed.protocol !== "http:" && parsed.protocol !== "https:") {
    throw new PrismError("invalid", `Prism base URL must use http or https: "${raw}"`);
  }
  return trimmed;
}

function hasHeader(headers: Record<string, string>, name: string): boolean {
  const lower = name.toLowerCase();
  return Object.keys(headers).some((k) => k.toLowerCase() === lower);
}

export interface ToolsClient {
  search(query: string | ToolSearchParams): Promise<SavedToolSummary[]>;
  info(name: string): Promise<SavedTool>;
  save(input: ToolSaveInput): Promise<SavedTool>;
  run<T = unknown>(name: string, args?: Record<string, unknown>): Promise<ToolRunResult<T>>;
}

export interface DocsClient {
  list(): DocSearchResult[];
  search(query: string): DocSearchResult[];
  get(topic: string): DocEntry;
}

export interface MemoryClient {
  search(query: string | MemorySearchParams): Promise<MemoryEntry[]>;
  get(id: string): Promise<MemoryEntry>;
  save(input: MemorySaveInput): Promise<MemoryEntry>;
}

export class PrismClient {
  readonly baseUrl: string;
  private readonly token?: string;
  private readonly fetchImpl: FetchLike;

  readonly tools: ToolsClient;
  readonly docs: DocsClient;
  readonly memory: MemoryClient;

  constructor(options: PrismClientOptions = {}) {
    const env = resolveEnv(options.env);
    const rawUrl = options.baseUrl ?? env.PRISM_URL ?? DEFAULT_PRISM_URL;
    this.baseUrl = normalizeBaseUrl(rawUrl);

    const rawToken = options.token ?? env.PRISM_TOKEN;
    this.token = rawToken && rawToken.trim().length > 0 ? rawToken.trim() : undefined;

    this.fetchImpl = options.fetch ?? globalThis.fetch.bind(globalThis);

    this.tools = {
      search: (query) => this.searchTools(query),
      info: (name) => this.getToolInfo(name),
      save: (input) => this.saveTool(input),
      run: <T = unknown>(name: string, args?: Record<string, unknown>) =>
        this.runTool<T>(name, args),
    };

    this.docs = {
      list: () => searchDocs(""),
      search: (query) => searchDocs(query),
      get: (topic) => this.getDoc(topic),
    };

    this.memory = {
      search: (query) => this.searchMemory(query),
      get: (id) => this.getMemory(id),
      save: (input) => this.saveMemory(input),
    };
  }

  /**
   * Route an outbound credentialed request through Prism's zero-secret credential proxy
   * (`POST /v1/proxy/fetch`). Secrets are injected server-side under a strict
   * per-integration host allowlist.
   */
  async fetch(
    integration: string,
    url: string,
    init: ProxyFetchInit = {},
  ): Promise<ProxyFetchResponse> {
    const trimmedIntegration = integration.trim();
    if (!trimmedIntegration) {
      throw new PrismError("invalid", "integration is required for prism.fetch()");
    }

    let parsedUrl: URL;
    try {
      parsedUrl = new URL(url);
    } catch {
      throw new PrismError("invalid", `Invalid target URL for prism.fetch(): "${url}"`);
    }
    if (parsedUrl.protocol !== "http:" && parsedUrl.protocol !== "https:") {
      throw new PrismError(
        "invalid",
        `prism.fetch() only supports http(s) URLs, got "${parsedUrl.protocol}"`,
      );
    }

    const headers: Record<string, string> = { ...(init.headers ?? {}) };
    let serializedBody: string | undefined;
    if (init.body !== undefined) {
      if (typeof init.body === "string") {
        serializedBody = init.body;
      } else {
        serializedBody = JSON.stringify(init.body);
        if (!hasHeader(headers, "content-type")) {
          headers["content-type"] = "application/json";
        }
      }
    }

    const payload = await this.requestJson<ProxyFetchPayload>("POST", "/v1/proxy/fetch", {
      integration: trimmedIntegration,
      url: parsedUrl.toString(),
      method: (init.method ?? "GET").toUpperCase(),
      headers,
      ...(serializedBody !== undefined ? { body: serializedBody } : {}),
    });

    const status = payload.status;
    const responseBody = payload.body ?? "";
    const responseHeaders = payload.headers ?? {};

    return {
      status,
      ok: status >= 200 && status < 300,
      headers: responseHeaders,
      body: responseBody,
      text() {
        return responseBody;
      },
      json<T = unknown>() {
        try {
          return JSON.parse(responseBody) as T;
        } catch (err) {
          throw new PrismError(
            "invalid",
            `Failed to parse JSON from proxy response (status ${status})`,
            { status, cause: err },
          );
        }
      },
    };
  }

  private async searchTools(query: string | ToolSearchParams): Promise<SavedToolSummary[]> {
    const params: ToolSearchParams = typeof query === "string" ? { query } : query;
    const searchParams = new URLSearchParams();
    if (params.query.trim()) {
      searchParams.set("q", params.query.trim());
    }
    if (params.tags && params.tags.length > 0) {
      searchParams.set("tags", params.tags.join(","));
    }
    if (params.limit !== undefined) {
      searchParams.set("limit", String(params.limit));
    }

    const qs = searchParams.toString();
    const path = qs ? `/v1/tools?${qs}` : "/v1/tools";
    const data = await this.requestJson<{ tools?: SavedToolSummary[] } | SavedToolSummary[]>(
      "GET",
      path,
    );
    return Array.isArray(data) ? data : (data.tools ?? []);
  }

  private async getToolInfo(name: string): Promise<SavedTool> {
    const trimmed = name.trim();
    if (!trimmed) {
      throw new PrismError("invalid", "Tool name is required");
    }
    const data = await this.requestJson<{ tool?: SavedTool } | SavedTool>(
      "GET",
      `/v1/tools/${encodeURIComponent(trimmed)}`,
    );
    return "tool" in data && data.tool ? data.tool : (data as SavedTool);
  }

  private async saveTool(input: ToolSaveInput): Promise<SavedTool> {
    if (!input.name?.trim()) {
      throw new PrismError("invalid", "Tool name is required");
    }
    if (!input.description?.trim()) {
      throw new PrismError("invalid", "Tool description is required");
    }
    if (!input.source?.trim()) {
      throw new PrismError("invalid", "Tool source is required");
    }

    const data = await this.requestJson<{ tool?: SavedTool } | SavedTool>("POST", "/v1/tools", {
      name: input.name.trim(),
      description: input.description.trim(),
      source: input.source,
      scopes: input.scopes ?? [],
      ...(input.tags ? { tags: input.tags } : {}),
      ...(input.signature ? { signature: input.signature } : {}),
    });
    return "tool" in data && data.tool ? data.tool : (data as SavedTool);
  }

  private async runTool<T = unknown>(
    name: string,
    args: Record<string, unknown> = {},
  ): Promise<ToolRunResult<T>> {
    const trimmed = name.trim();
    if (!trimmed) {
      throw new PrismError("invalid", "Tool name is required");
    }
    return this.requestJson<ToolRunResult<T>>(
      "POST",
      `/v1/tools/${encodeURIComponent(trimmed)}/run`,
      { args },
    );
  }

  private getDoc(topic: string): DocEntry {
    const normalized = topic.trim().toLowerCase();
    const found = DOC_REGISTRY.find((entry) => entry.topic.toLowerCase() === normalized);
    if (!found) {
      const available = DOC_REGISTRY.map((entry) => entry.topic).join(", ");
      throw new PrismError(
        "not_found",
        `Unknown docs topic "${topic}". Available topics: ${available}`,
        { status: 404 },
      );
    }
    return found;
  }

  private async searchMemory(query: string | MemorySearchParams): Promise<MemoryEntry[]> {
    const params: MemorySearchParams = typeof query === "string" ? { query } : query;
    const searchParams = new URLSearchParams();
    if (params.query.trim()) {
      searchParams.set("q", params.query.trim());
    }
    if (params.tags && params.tags.length > 0) {
      searchParams.set("tags", params.tags.join(","));
    }
    if (params.scope?.trim()) {
      searchParams.set("scope", params.scope.trim());
    }
    if (params.limit !== undefined) {
      searchParams.set("limit", String(params.limit));
    }

    const qs = searchParams.toString();
    const path = qs ? `/v1/memory?${qs}` : "/v1/memory";
    const data = await this.requestJson<{ entries?: MemoryEntry[] } | MemoryEntry[]>("GET", path);
    return Array.isArray(data) ? data : (data.entries ?? []);
  }

  private async getMemory(id: string): Promise<MemoryEntry> {
    const trimmed = id.trim();
    if (!trimmed) {
      throw new PrismError("invalid", "Memory id is required");
    }
    const data = await this.requestJson<{ entry?: MemoryEntry } | MemoryEntry>(
      "GET",
      `/v1/memory/${encodeURIComponent(trimmed)}`,
    );
    return "entry" in data && data.entry ? data.entry : (data as MemoryEntry);
  }

  private async saveMemory(input: MemorySaveInput): Promise<MemoryEntry> {
    if (!input.content?.trim()) {
      throw new PrismError("invalid", "Memory content is required");
    }
    const data = await this.requestJson<{ entry?: MemoryEntry } | MemoryEntry>(
      "POST",
      "/v1/memory",
      {
        ...(input.key ? { key: input.key.trim() } : {}),
        ...(input.title ? { title: input.title.trim() } : {}),
        content: input.content,
        tags: input.tags ?? [],
        ...(input.scope ? { scope: input.scope.trim() } : {}),
        ...(input.source ? { source: input.source.trim() } : {}),
        ...(input.verifiedAt !== undefined ? { verifiedAt: input.verifiedAt } : {}),
      },
    );
    return "entry" in data && data.entry ? data.entry : (data as MemoryEntry);
  }

  private async requestJson<T>(method: string, path: string, body?: unknown): Promise<T> {
    const url = `${this.baseUrl}${path}`;
    const headers: Record<string, string> = {
      accept: "application/json",
    };
    if (this.token) {
      headers.authorization = `Bearer ${this.token}`;
    }
    if (body !== undefined) {
      headers["content-type"] = "application/json";
    }

    let response: Response;
    try {
      response = await this.fetchImpl(url, {
        method,
        headers,
        ...(body !== undefined ? { body: JSON.stringify(body) } : {}),
      });
    } catch (err) {
      throw new PrismError(
        "network_error",
        `Failed to reach Prism at ${url}: ${err instanceof Error ? err.message : String(err)}`,
        { cause: err },
      );
    }

    const rawText = await response.text();
    let parsed: unknown;
    if (rawText.length > 0) {
      try {
        parsed = JSON.parse(rawText);
      } catch {
        parsed = undefined;
      }
    }

    if (!response.ok) {
      const errBody = (parsed && typeof parsed === "object" ? parsed : {}) as PrismErrorBody;
      const code = normalizeErrorCode(errBody.code, response.status);
      const message =
        errBody.error ||
        (rawText.trim().length > 0
          ? rawText.trim()
          : `Prism request failed with HTTP ${response.status}`);
      throw new PrismError(code, message, {
        status: response.status,
        detail: errBody.detail,
      });
    }

    if (parsed === undefined) {
      throw new PrismError("invalid", `Expected JSON response from ${method} ${path}`, {
        status: response.status,
      });
    }

    return parsed as T;
  }
}

export function createPrismClient(options?: PrismClientOptions): PrismClient {
  return new PrismClient(options);
}
