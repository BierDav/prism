/**
 * The error codes of Prism's API (docs/prism-api.md, "Conventions"), plus
 * `network` for a request that never got an answer and `config` for a client
 * that cannot be set up.
 */
export type PrismErrorCode =
  | "invalid"
  | "unauthorized"
  | "forbidden"
  | "not_found"
  | "conflict"
  | "unavailable"
  | "network"
  | "config"
  | "rate_limited"
  | (string & {});

/** Every failure the SDK reports: a refusal from Prism, a network error, or bad input. */
export class PrismError extends Error {
  override readonly name = "PrismError";
  /** The HTTP status, or 0 when no answer arrived (or the request was never sent). */
  readonly status: number;
  readonly code: PrismErrorCode;
  /** For `rate_limited` (HTTP 429): the seconds Prism asks to wait before trying again. */
  readonly retryAfter?: number;

  constructor(
    message: string,
    code: PrismErrorCode,
    status = 0,
    options?: { cause?: unknown; retryAfter?: number },
  ) {
    super(message, options);
    this.code = code;
    this.status = status;
    if (options?.retryAfter !== undefined) this.retryAfter = options.retryAfter;
  }
}

const CODE_BY_STATUS: Record<number, PrismErrorCode> = {
  400: "invalid",
  401: "unauthorized",
  403: "forbidden",
  404: "not_found",
  409: "conflict",
  429: "rate_limited",
  503: "unavailable",
};

/** Turns a non-2xx answer into a PrismError, keeping Prism's `{error, code}` when present. */
export async function errorFromResponse(res: Response, what: string): Promise<PrismError> {
  const text = await res.text().catch(() => "");
  let message = "";
  let code: PrismErrorCode | undefined;
  let retryAfter: number | undefined;
  try {
    const body = JSON.parse(text) as { error?: unknown; code?: unknown; retryAfter?: unknown };
    if (typeof body.error === "string") message = body.error;
    if (typeof body.code === "string") code = body.code;
    if (typeof body.retryAfter === "number" && body.retryAfter >= 0) retryAfter = body.retryAfter;
  } catch {
    // Not Prism's JSON error shape: report the raw text below.
  }
  if (!message) message = text.trim() || res.statusText || "no details";
  code ??= CODE_BY_STATUS[res.status] ?? (res.status >= 500 ? "unavailable" : "invalid");
  return new PrismError(
    `${what}: ${message} (HTTP ${res.status})`,
    code,
    res.status,
    retryAfter === undefined ? undefined : { retryAfter },
  );
}
