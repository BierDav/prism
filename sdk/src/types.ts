// Wire types of the SDK's HTTP contract (docs/prism-sdk.md).
// `scripts/gen-docs.ts` copies every exported interface here into the docs
// registry, so keep each one documented and self-contained.

/** A saved tool as search lists it: enough to decide whether to load it. */
export interface ToolSummary {
  name: string;
  /** Monotonic; bumped by every save. */
  version: number;
  description: string;
  tags: string[];
  /** TypeScript signature of the tool's default export, e.g. `(args: { repo: string }) => Promise<string>`. */
  signature: string;
}

/** A saved tool with everything needed to call or edit it. */
export interface ToolInfo extends ToolSummary {
  /** Permissions the tool declared; `run()` checks them at execution time. */
  scopes: string[];
  /** Compact TypeScript source (no node_modules). */
  source: string;
  /** Unix seconds. */
  updatedAt: number;
  /** Device or agent that saved this version. */
  updatedBy: string;
}

/** Input of `prism.tools.save`. */
export interface SaveToolInput {
  /** A valid JS identifier: it becomes `import { name } from '@prism/tools'`. */
  name: string;
  description: string;
  /** TypeScript source whose default export is the tool function. */
  source: string;
  scopes?: string[];
  tags?: string[];
}

/** What a save published. */
export interface SavedTool {
  name: string;
  version: number;
}

/** One finished `prism.tools.run`. */
export interface ToolRun<T = unknown> {
  /** Audit id of this run (run records). */
  runId: string;
  result: T;
}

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
  id: string;
  content: string;
  tags: string[];
  /** Who wrote it (agent, thread or device). */
  author: string;
  createdAt: number;
  updatedAt: number;
  /** Unix seconds of the last time someone confirmed it still holds; 0 if never. Verify before acting on stale memories. */
  verifiedAt: number;
}

/** Input of `prism.memory.save`; pass `id` to update an existing memory. */
export interface SaveMemoryInput {
  id?: string;
  content: string;
  tags?: string[];
  /** Mark the memory as just verified. */
  verified?: boolean;
}

/** Options of the search calls. */
export interface SearchOptions {
  /** At most this many hits (the host may cap it). */
  limit?: number;
}
