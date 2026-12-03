export {
  DEFAULT_PRISM_URL,
  PrismClient,
  createPrismClient,
  type DocsClient,
  type MemoryClient,
  type ToolsClient,
} from "./client.ts";

export { DOC_REGISTRY, searchDocs } from "./docs/registry.ts";

export { PrismError, normalizeErrorCode, type PrismErrorBody, type PrismErrorCode } from "./errors.ts";

export type {
  DocEndpoint,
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
