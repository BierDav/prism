import { PrismClient, type PrismClientOptions } from "../src/index.ts";

export interface Recorded {
  method: string;
  url: URL;
  headers: Headers;
  body: unknown;
}

type Handler = (req: Recorded) => Response | Promise<Response>;

export const json = (body: unknown, status = 200) =>
  new Response(JSON.stringify(body), { status, headers: { "content-type": "application/json" } });

/** A client whose requests go to `handler` instead of the network. */
export function mockClient(handler: Handler, options: PrismClientOptions = {}) {
  const calls: Recorded[] = [];
  const fakeFetch = (async (input: RequestInfo | URL, init?: RequestInit) => {
    const text = typeof init?.body === "string" ? init.body : undefined;
    const rec: Recorded = {
      method: init?.method ?? "GET",
      url: new URL(String(input)),
      headers: new Headers(init?.headers),
      body: text === undefined ? undefined : JSON.parse(text),
    };
    calls.push(rec);
    return handler(rec);
  }) as typeof fetch;
  const client = new PrismClient({
    url: "https://prism.test",
    token: "tok",
    fetch: fakeFetch,
    sources: { env: {}, readFile: () => { throw new Error("no such file"); } },
    ...options,
  });
  return { client, calls };
}
