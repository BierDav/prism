// @prism/sdk: scripting-first access to Prism.
//
//   import { prism } from "@prism/sdk";
//   const hits = await prism.docs.search("credential proxy");

import { PrismClient } from "./client.ts";

export { PrismClient, DocsApi, MemoryApi, StatusApi, MessagesApi, MailApi, statusSurface, PRISM_CATALOG_ID, type PrismClientOptions } from "./client.ts";
export { PrismError, type PrismErrorCode } from "./errors.ts";
export { resolveConfig, isLoopbackUrl, LOCAL_HOST_API, DEFAULT_CLIENT_CONFIG, type ResolvedConfig } from "./config.ts";
export type * from "./types.ts";

let shared: PrismClient | undefined;

/**
 * The client configured from the environment. It is created on first use,
 * so importing the SDK never throws; a missing configuration surfaces as a
 * PrismError (code `config`) at the first call.
 */
export const prism: PrismClient = new Proxy({} as PrismClient, {
  get(_target, key) {
    shared ??= new PrismClient();
    const value = Reflect.get(shared, key, shared);
    return typeof value === "function" ? value.bind(shared) : value;
  },
});
