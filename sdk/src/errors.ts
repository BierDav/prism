export type PrismErrorCode =
  | "invalid"
  | "unauthorized"
  | "forbidden"
  | "not_found"
  | "conflict"
  | "unavailable"
  | "network_error"
  | "unknown";

export interface PrismErrorBody {
  error?: string;
  code?: string;
  detail?: string;
}

export class PrismError extends Error {
  readonly code: PrismErrorCode;
  readonly status: number;
  readonly detail?: string;

  constructor(
    code: PrismErrorCode,
    message: string,
    options: { status?: number; detail?: string; cause?: unknown } = {},
  ) {
    super(message, options.cause !== undefined ? { cause: options.cause } : undefined);
    this.name = "PrismError";
    this.code = code;
    this.status = options.status ?? 0;
    this.detail = options.detail;
  }
}

export function normalizeErrorCode(code: string | undefined, status: number): PrismErrorCode {
  switch (code) {
    case "invalid":
    case "unauthorized":
    case "forbidden":
    case "not_found":
    case "conflict":
    case "unavailable":
    case "network_error":
      return code;
    default:
      break;
  }

  switch (status) {
    case 400:
      return "invalid";
    case 401:
      return "unauthorized";
    case 403:
      return "forbidden";
    case 404:
      return "not_found";
    case 409:
      return "conflict";
    case 502:
    case 503:
    case 504:
      return "unavailable";
    default:
      return "unknown";
  }
}
