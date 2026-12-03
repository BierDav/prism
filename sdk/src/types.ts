export type FetchLike = (
  input: string | URL | Request,
  init?: RequestInit,
) => Promise<Response>;

export interface PrismClientOptions {
  /** Base URL of `prism host` (defaults to `PRISM_URL` or `http://127.0.0.1:7412`). */
  baseUrl?: string;
  /** Bearer token for `prism host` (defaults to `PRISM_TOKEN`). */
  token?: string;
  /** Optional custom `fetch` implementation (useful for tests). */
  fetch?: FetchLike;
  /** Optional environment map override (defaults to `process.env`). */
  env?: Record<string, string | undefined>;
}

// --- Saved Tools (`prism.tools`) ---

export interface SavedToolSummary {
  name: string;
  version: number;
  description: string;
  tags: string[];
  scopes: string[];
  signature?: string;
  updatedAt?: number;
}

export interface SavedTool extends SavedToolSummary {
  source: string;
  createdAt?: number;
}

export interface ToolSearchParams {
  query: string;
  tags?: string[];
  limit?: number;
}

export interface ToolSaveInput {
  name: string;
  description: string;
  source: string;
  scopes?: string[];
  tags?: string[];
  signature?: string;
}

export interface ToolRunResult<T = unknown> {
  name: string;
  version: number;
  ok: boolean;
  output: T;
  durationMs?: number;
  runId?: string;
}

// --- Credential Proxy Fetch (`prism.fetch`) ---

export interface ProxyFetchInit {
  method?: string;
  headers?: Record<string, string>;
  body?: string | Record<string, unknown>;
}

export interface ProxyFetchPayload {
  status: number;
  headers: Record<string, string>;
  body: string;
}

export interface ProxyFetchResponse {
  readonly status: number;
  readonly ok: boolean;
  readonly headers: Record<string, string>;
  readonly body: string;
  text(): string;
  json<T = unknown>(): T;
}

// --- Cross-Agent Memory (`prism.memory`) ---

export interface MemoryEntry {
  id: string;
  key?: string;
  title?: string;
  content: string;
  tags: string[];
  scope?: string;
  source?: string;
  verifiedAt?: number;
  createdAt?: number;
  updatedAt?: number;
}

export interface MemorySearchParams {
  query: string;
  tags?: string[];
  scope?: string;
  limit?: number;
}

export interface MemorySaveInput {
  key?: string;
  title?: string;
  content: string;
  tags?: string[];
  scope?: string;
  source?: string;
  verifiedAt?: number;
}

// --- On-Demand API Docs (`prism.docs`) ---

export interface DocEndpoint {
  method: "GET" | "POST" | "PUT" | "DELETE";
  path: string;
  description: string;
}

export interface DocEntry {
  topic: string;
  title: string;
  summary: string;
  keywords: string[];
  signatures: string;
  examples: string[];
  endpoints: DocEndpoint[];
  related: string[];
}

export interface DocSearchResult {
  topic: string;
  title: string;
  summary: string;
  score: number;
}
