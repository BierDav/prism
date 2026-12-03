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
