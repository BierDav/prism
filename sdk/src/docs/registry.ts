import type { DocEntry, DocSearchResult } from "../types.ts";

/**
 * Structured on-demand API documentation registry for `@prism/sdk`.
 *
 * Agents call `prism.docs.search(query)` to discover relevant topics with minimal
 * context overhead, then call `prism.docs.get(topic)` to load full TypeScript
 * signatures, endpoints, and examples only for what they need.
 */
export const DOC_REGISTRY: readonly DocEntry[] = [
  {
    topic: "overview",
    title: "Prism SDK Overview & Configuration",
    summary:
      "Initialize PrismClient from PRISM_URL + PRISM_TOKEN or loopback prism host (http://127.0.0.1:7412).",
    keywords: ["client", "config", "init", "url", "token", "loopback", "host", "env", "quickstart"],
    signatures: `export class PrismClient {
  constructor(options?: PrismClientOptions);
  readonly baseUrl: string;
  readonly tools: ToolsClient;
  readonly docs: DocsClient;
  readonly memory: MemoryClient;
  fetch(integration: string, url: string, init?: ProxyFetchInit): Promise<ProxyFetchResponse>;
}

export interface PrismClientOptions {
  baseUrl?: string; // defaults to PRISM_URL or "http://127.0.0.1:7412"
  token?: string;   // defaults to PRISM_TOKEN
  fetch?: FetchLike;
  env?: Record<string, string | undefined>;
}

export function createPrismClient(options?: PrismClientOptions): PrismClient;`,
    examples: [
      `import { PrismClient } from "@prism/sdk";

// Uses PRISM_URL + PRISM_TOKEN, or defaults to loopback http://127.0.0.1:7412
const prism = new PrismClient();`,
    ],
    endpoints: [],
    related: ["tools", "proxy-fetch", "memory", "docs", "errors"],
  },
  {
    topic: "tools",
    title: "Saved Tools (prism.tools)",
    summary:
      "Search, inspect, save, and run versioned TypeScript tools stored in Rocky and synced P2P.",
    keywords: ["tools", "saved", "scripts", "search", "info", "save", "run", "rocky", "scopes"],
    signatures: `interface ToolsClient {
  search(query: string | ToolSearchParams): Promise<SavedToolSummary[]>;
  info(name: string): Promise<SavedTool>;
  save(input: ToolSaveInput): Promise<SavedTool>;
  run<T = unknown>(name: string, args?: Record<string, unknown>): Promise<ToolRunResult<T>>;
}

interface ToolSaveInput {
  name: string;
  description: string;
  source: string;
  scopes?: string[];
  tags?: string[];
  signature?: string;
}`,
    examples: [
      `const matches = await prism.tools.search("deploy");
const tool = await prism.tools.info("check-health");
const saved = await prism.tools.save({
  name: "check-health",
  description: "Check service health via proxy",
  source: "export default async function(args) { return { ok: true }; }",
  scopes: ["proxy:read"],
});
const result = await prism.tools.run("check-health", { timeoutMs: 5000 });`,
    ],
    endpoints: [
      { method: "GET", path: "/v1/tools?q={query}", description: "Search saved tools" },
      { method: "GET", path: "/v1/tools/{name}", description: "Fetch full tool metadata and source" },
      { method: "POST", path: "/v1/tools", description: "Save or update a versioned tool" },
      { method: "POST", path: "/v1/tools/{name}/run", description: "Execute a saved tool through the auth gate" },
    ],
    related: ["overview", "proxy-fetch", "errors"],
  },
  {
    topic: "proxy-fetch",
    title: "Zero-Secret Credential Proxy (prism.fetch)",
    summary:
      "Route outbound credentialed HTTP requests through Prism's proxy so scripts never see raw tokens or keys.",
    keywords: [
      "fetch",
      "proxy",
      "credentials",
      "secrets",
      "auth",
      "integration",
      "allowlist",
      "http",
      "zero-secret",
    ],
    signatures: `prism.fetch(
  integration: string,
  url: string,
  init?: ProxyFetchInit,
): Promise<ProxyFetchResponse>;

interface ProxyFetchInit {
  method?: string;
  headers?: Record<string, string>;
  body?: string | Record<string, unknown>;
}

interface ProxyFetchResponse {
  readonly status: number;
  readonly ok: boolean;
  readonly headers: Record<string, string>;
  readonly body: string;
  text(): string;
  json<T = unknown>(): T;
}`,
    examples: [
      `const res = await prism.fetch("issue-tracker", "https://api.example.com/v1/items", {
  method: "POST",
  body: { title: "Investigate alert" },
});
if (!res.ok) throw new Error(\`Upstream failed: \${res.status}\`);
const data = res.json<{ id: string }>();`,
    ],
    endpoints: [
      {
        method: "POST",
        path: "/v1/proxy/fetch",
        description: "Execute an outbound credentialed request with server-side secret injection and host allowlist enforcement",
      },
    ],
    related: ["overview", "tools", "errors"],
  },
  {
    topic: "memory",
    title: "Cross-Agent Memory (prism.memory)",
    summary:
      "Search, read, and save shared verify-first memory entries decoupled from individual chat threads.",
    keywords: ["memory", "knowledge", "search", "get", "save", "verify-first", "shared", "cross-agent"],
    signatures: `interface MemoryClient {
  search(query: string | MemorySearchParams): Promise<MemoryEntry[]>;
  get(id: string): Promise<MemoryEntry>;
  save(input: MemorySaveInput): Promise<MemoryEntry>;
}

interface MemorySaveInput {
  key?: string;
  title?: string;
  content: string;
  tags?: string[];
  scope?: string;
  source?: string;
  verifiedAt?: number;
}`,
    examples: [
      `const notes = await prism.memory.search("staging deploy");
const entry = await prism.memory.get(notes[0]!.id);
await prism.memory.save({
  key: "deploy-window",
  title: "Maintenance window",
  content: "Deployments run on Tuesdays 06:00 UTC.",
  tags: ["ops"],
});`,
    ],
    endpoints: [
      { method: "GET", path: "/v1/memory?q={query}", description: "Search cross-agent memory entries" },
      { method: "GET", path: "/v1/memory/{id}", description: "Fetch a single memory entry by id" },
      { method: "POST", path: "/v1/memory", description: "Create or update a memory entry" },
    ],
    related: ["overview", "docs", "errors"],
  },
  {
    topic: "docs",
    title: "On-Demand API Docs Discovery (prism.docs)",
    summary:
      "Progressive documentation discovery returning compact search hits and full TypeScript signatures on demand.",
    keywords: ["docs", "discovery", "search", "get", "list", "signatures", "help", "reference"],
    signatures: `interface DocsClient {
  list(): DocSearchResult[];
  search(query: string): DocSearchResult[];
  get(topic: string): DocEntry;
}`,
    examples: [
      `const hits = prism.docs.search("credential proxy");
const doc = prism.docs.get(hits[0]!.topic);
console.log(doc.signatures);`,
    ],
    endpoints: [],
    related: ["overview", "tools", "proxy-fetch", "memory"],
  },
  {
    topic: "errors",
    title: "Error Handling (PrismError)",
    summary:
      "Structured PrismError codes (invalid, unauthorized, forbidden, not_found, conflict, unavailable, network_error).",
    keywords: ["error", "exception", "status", "code", "unauthorized", "not_found", "unavailable"],
    signatures: `export type PrismErrorCode =
  | "invalid"
  | "unauthorized"
  | "forbidden"
  | "not_found"
  | "conflict"
  | "unavailable"
  | "network_error"
  | "unknown";

export class PrismError extends Error {
  readonly code: PrismErrorCode;
  readonly status: number;
  readonly detail?: string;
}`,
    examples: [
      `import { PrismError } from "@prism/sdk";

try {
  await prism.tools.info("missing-tool");
} catch (err) {
  if (err instanceof PrismError && err.code === "not_found") {
    console.log("Tool does not exist yet");
  }
}`,
    ],
    endpoints: [],
    related: ["overview", "tools", "proxy-fetch"],
  },
];

export function searchDocs(query: string, registry: readonly DocEntry[] = DOC_REGISTRY): DocSearchResult[] {
  const normalized = query.trim().toLowerCase();
  if (!normalized) {
    return registry.map((entry) => ({
      topic: entry.topic,
      title: entry.title,
      summary: entry.summary,
      score: 1,
    }));
  }

  const terms = normalized.split(/\s+/).filter(Boolean);
  const results: DocSearchResult[] = [];

  for (const entry of registry) {
    const topicLower = entry.topic.toLowerCase();
    const titleLower = entry.title.toLowerCase();
    const summaryLower = entry.summary.toLowerCase();
    const keywordsLower = entry.keywords.map((k) => k.toLowerCase());
    const sigLower = entry.signatures.toLowerCase();

    let score = 0;
    for (const term of terms) {
      if (topicLower === term) score += 10;
      else if (topicLower.includes(term)) score += 6;

      if (keywordsLower.some((k) => k === term)) score += 5;
      else if (keywordsLower.some((k) => k.includes(term))) score += 3;

      if (titleLower.includes(term)) score += 4;
      if (summaryLower.includes(term)) score += 2;
      if (sigLower.includes(term)) score += 1;
    }

    if (score > 0) {
      results.push({
        topic: entry.topic,
        title: entry.title,
        summary: entry.summary,
        score,
      });
    }
  }

  results.sort((a, b) => b.score - a.score || a.topic.localeCompare(b.topic));
  return results;
}
