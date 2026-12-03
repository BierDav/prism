import { readFileSync } from "node:fs";
import { PrismError } from "./errors.ts";

/** Where fleet installs the client settings (same file the `prism` CLI reads). */
export const DEFAULT_CLIENT_CONFIG = "/etc/prism/client.json";
/** The resident `prism host` API on this machine. */
export const LOCAL_HOST_API = "http://127.0.0.1:7412";

export interface ResolvedConfig {
  /** Base URL without a trailing slash. */
  url: string;
  /** Bearer token; empty only for a loopback `prism host`. */
  token: string;
}

export interface ConfigSources {
  env?: Record<string, string | undefined>;
  /** Reads a file as text; throws when it is missing. */
  readFile?: (path: string) => string;
}

interface ClientConfigFile {
  url?: string;
  urls?: string[];
  token_file?: string;
}

export function isLoopbackUrl(raw: string): boolean {
  try {
    const host = new URL(raw).hostname;
    return host === "localhost" || host === "[::1]" || host === "::1" || /^127\./.test(host);
  } catch {
    return false;
  }
}

const readText = (path: string) => readFileSync(path, "utf8");

function readClientConfig(env: Record<string, string | undefined>, readFile: (p: string) => string) {
  const explicit = env.PRISM_CLIENT_CONFIG || undefined;
  const path = explicit ?? DEFAULT_CLIENT_CONFIG;
  let raw: string;
  try {
    raw = readFile(path);
  } catch (err) {
    // The default file may be missing (not every machine is fleet-managed);
    // a file the caller named must exist.
    if (explicit) throw new PrismError(`cannot read ${path}: ${(err as Error).message}`, "config", 0, { cause: err });
    return { path, cfg: {} as ClientConfigFile };
  }
  try {
    return { path, cfg: JSON.parse(raw) as ClientConfigFile };
  } catch (err) {
    throw new PrismError(`${path}: ${(err as Error).message}`, "config", 0, { cause: err });
  }
}

/**
 * Resolves where Prism is and how to authenticate, in the same order as the
 * `prism` CLI: explicit options, then `PRISM_URL` / `PRISM_TOKEN` /
 * `PRISM_TOKEN_FILE`, then the client settings file. Without a URL it talks to
 * the loopback `prism host`.
 */
export function resolveConfig(
  options: { url?: string; token?: string } = {},
  sources: ConfigSources = {},
): ResolvedConfig {
  const env = sources.env ?? process.env;
  const readFile = sources.readFile ?? readText;
  const { path, cfg } = readClientConfig(env, readFile);

  const loopbackFromFile = (cfg.urls ?? []).find(isLoopbackUrl);
  const url = (options.url || env.PRISM_URL || loopbackFromFile || LOCAL_HOST_API).trim().replace(/\/+$/, "");
  try {
    new URL(url);
  } catch {
    throw new PrismError(`Prism URL is not a valid URL: ${url}`, "config");
  }

  let token = options.token || env.PRISM_TOKEN || "";
  const tokenFile = env.PRISM_TOKEN_FILE || cfg.token_file || "";
  if (!token && tokenFile) {
    try {
      token = readFile(tokenFile).trim();
    } catch (err) {
      throw new PrismError(`cannot read the Prism token: ${(err as Error).message}`, "config", 0, { cause: err });
    }
  }
  if (!token && !isLoopbackUrl(url)) {
    throw new PrismError(
      `Prism is not configured: set PRISM_TOKEN (or PRISM_TOKEN_FILE, or token_file in ${path}) for ${url}`,
      "config",
    );
  }
  return { url, token };
}
