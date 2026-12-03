import { describe, expect, test } from "bun:test";
import {
  DEFAULT_PRISM_URL,
  DOC_REGISTRY,
  PrismClient,
  PrismError,
  createPrismClient,
  type FetchLike,
} from "../src/index.ts";

interface RecordedRequest {
  url: string;
  method: string;
  headers: Record<string, string>;
  body?: unknown;
}

function createMockFetch(
  handler: (req: RecordedRequest) => Response | Promise<Response>,
): { fetch: FetchLike; requests: RecordedRequest[] } {
  const requests: RecordedRequest[] = [];
  const fetch: FetchLike = async (input, init) => {
    const url = typeof input === "string" ? input : input instanceof URL ? input.toString() : input.url;
    const method = (init?.method ?? "GET").toUpperCase();
    const headers: Record<string, string> = {};
    if (init?.headers) {
      for (const [k, v] of Object.entries(init.headers as Record<string, string>)) {
        headers[k.toLowerCase()] = v;
      }
    }
    const rawBody = typeof init?.body === "string" ? init.body : undefined;
    let body: unknown;
    if (rawBody) {
      try {
        body = JSON.parse(rawBody);
      } catch {
        body = rawBody;
      }
    }
    const rec: RecordedRequest = { url, method, headers, body };
    requests.push(rec);
    return handler(rec);
  };
  return { fetch, requests };
}

function jsonResponse(payload: unknown, status = 200): Response {
  return new Response(JSON.stringify(payload), {
    status,
    headers: { "content-type": "application/json" },
  });
}

describe("PrismClient configuration", () => {
  test("defaults to loopback prism host when env is empty", () => {
    const client = new PrismClient({ env: {} });
    expect(client.baseUrl).toBe(DEFAULT_PRISM_URL);
  });

  test("reads PRISM_URL and PRISM_TOKEN from env and strips trailing slash", async () => {
    const { fetch, requests } = createMockFetch(() => jsonResponse({ tools: [] }));
    const client = createPrismClient({
      env: { PRISM_URL: "https://prism.internal:7412///", PRISM_TOKEN: "secret-tok" },
      fetch,
    });

    expect(client.baseUrl).toBe("https://prism.internal:7412");
    await client.tools.search("health");

    expect(requests).toHaveLength(1);
    expect(requests[0]!.url).toBe("https://prism.internal:7412/v1/tools?q=health");
    expect(requests[0]!.headers.authorization).toBe("Bearer secret-tok");
  });

  test("rejects invalid baseUrl", () => {
    expect(() => new PrismClient({ baseUrl: "ftp://bad.host" })).toThrow(PrismError);
    expect(() => new PrismClient({ baseUrl: "not-a-url" })).toThrow(PrismError);
  });
});

describe("prism.tools", () => {
  test("search, info, save, and run hit the expected endpoints", async () => {
    const { fetch, requests } = createMockFetch((req) => {
      if (req.method === "GET" && req.url.includes("/v1/tools?")) {
        return jsonResponse({
          tools: [
            {
              name: "check-health",
              version: 2,
              description: "Check service health",
              tags: ["ops"],
              scopes: ["proxy:read"],
            },
          ],
        });
      }
      if (req.method === "GET" && req.url.endsWith("/v1/tools/check-health")) {
        return jsonResponse({
          tool: {
            name: "check-health",
            version: 2,
            description: "Check service health",
            tags: ["ops"],
            scopes: ["proxy:read"],
            source: "export default async () => ({ ok: true });",
          },
        });
      }
      if (req.method === "POST" && req.url.endsWith("/v1/tools")) {
        return jsonResponse({
          tool: {
            name: "check-health",
            version: 3,
            description: "Check service health v3",
            tags: ["ops"],
            scopes: ["proxy:read"],
            source: "export default async () => ({ ok: true });",
          },
        });
      }
      if (req.method === "POST" && req.url.endsWith("/v1/tools/check-health/run")) {
        return jsonResponse({
          name: "check-health",
          version: 3,
          ok: true,
          output: { healthy: true },
          durationMs: 12,
        });
      }
      return jsonResponse({ error: "unexpected", code: "not_found" }, 404);
    });

    const prism = new PrismClient({ baseUrl: "http://127.0.0.1:7412", fetch });

    const hits = await prism.tools.search({ query: "health", tags: ["ops"], limit: 5 });
    expect(hits).toHaveLength(1);
    expect(hits[0]!.name).toBe("check-health");
    expect(requests[0]!.url).toBe("http://127.0.0.1:7412/v1/tools?q=health&tags=ops&limit=5");

    const info = await prism.tools.info("check-health");
    expect(info.version).toBe(2);
    expect(info.source).toContain("export default");

    const saved = await prism.tools.save({
      name: "check-health",
      description: "Check service health v3",
      source: "export default async () => ({ ok: true });",
      scopes: ["proxy:read"],
      tags: ["ops"],
    });
    expect(saved.version).toBe(3);
    expect(requests[2]!.body).toEqual({
      name: "check-health",
      description: "Check service health v3",
      source: "export default async () => ({ ok: true });",
      scopes: ["proxy:read"],
      tags: ["ops"],
    });

    const res = await prism.tools.run<{ healthy: boolean }>("check-health", { host: "node-1" });
    expect(res.ok).toBe(true);
    expect(res.output.healthy).toBe(true);
    expect(requests[3]!.body).toEqual({ args: { host: "node-1" } });
  });

  test("validates required fields on save and info", async () => {
    const prism = new PrismClient({ env: {} });
    await expect(prism.tools.info("   ")).rejects.toThrow(PrismError);
    await expect(
      prism.tools.save({ name: "", description: "d", source: "s" }),
    ).rejects.toThrow(PrismError);
    await expect(
      prism.tools.save({ name: "x", description: "", source: "s" }),
    ).rejects.toThrow(PrismError);
    await expect(
      prism.tools.save({ name: "x", description: "d", source: "" }),
    ).rejects.toThrow(PrismError);
  });
});

describe("prism.fetch (zero-secret credential proxy)", () => {
  test("routes outbound requests through POST /v1/proxy/fetch", async () => {
    const { fetch, requests } = createMockFetch(() =>
      jsonResponse({
        status: 201,
        headers: { "x-request-id": "req-123" },
        body: JSON.stringify({ id: "item-1" }),
      }),
    );

    const prism = new PrismClient({ baseUrl: "http://127.0.0.1:7412", token: "tok", fetch });
    const res = await prism.fetch("issue-tracker", "https://api.example.com/v1/items", {
      method: "post",
      body: { title: "Alert follow-up" },
    });

    expect(res.status).toBe(201);
    expect(res.ok).toBe(true);
    expect(res.headers["x-request-id"]).toBe("req-123");
    expect(res.json<{ id: string }>()).toEqual({ id: "item-1" });
    expect(res.text()).toBe('{"id":"item-1"}');

    expect(requests).toHaveLength(1);
    expect(requests[0]!.url).toBe("http://127.0.0.1:7412/v1/proxy/fetch");
    expect(requests[0]!.method).toBe("POST");
    expect(requests[0]!.body).toEqual({
      integration: "issue-tracker",
      url: "https://api.example.com/v1/items",
      method: "POST",
      headers: { "content-type": "application/json" },
      body: '{"title":"Alert follow-up"}',
    });
  });

  test("rejects empty integration or non-http(s) URLs client-side", async () => {
    const prism = new PrismClient({ env: {} });
    await expect(prism.fetch("", "https://api.example.com")).rejects.toThrow(PrismError);
    await expect(prism.fetch("svc", "file:///etc/passwd")).rejects.toThrow(PrismError);
    await expect(prism.fetch("svc", "not-a-url")).rejects.toThrow(PrismError);
  });
});

describe("prism.memory", () => {
  test("search, get, and save work against /v1/memory", async () => {
    const { fetch, requests } = createMockFetch((req) => {
      if (req.method === "GET" && req.url.includes("/v1/memory?")) {
        return jsonResponse({
          entries: [{ id: "mem-1", title: "Deploy window", content: "Tuesdays 06:00 UTC", tags: ["ops"] }],
        });
      }
      if (req.method === "GET" && req.url.endsWith("/v1/memory/mem-1")) {
        return jsonResponse({
          entry: { id: "mem-1", title: "Deploy window", content: "Tuesdays 06:00 UTC", tags: ["ops"] },
        });
      }
      if (req.method === "POST" && req.url.endsWith("/v1/memory")) {
        return jsonResponse({
          entry: { id: "mem-2", key: "k1", content: "Verified fact", tags: ["facts"] },
        });
      }
      return jsonResponse({ error: "not found", code: "not_found" }, 404);
    });

    const prism = new PrismClient({ baseUrl: "http://127.0.0.1:7412", fetch });

    const list = await prism.memory.search({ query: "deploy", scope: "infra", limit: 10 });
    expect(list).toHaveLength(1);
    expect(requests[0]!.url).toBe("http://127.0.0.1:7412/v1/memory?q=deploy&scope=infra&limit=10");

    const one = await prism.memory.get("mem-1");
    expect(one.id).toBe("mem-1");

    const saved = await prism.memory.save({
      key: "k1",
      content: "Verified fact",
      tags: ["facts"],
    });
    expect(saved.id).toBe("mem-2");
    expect(requests[2]!.body).toEqual({
      key: "k1",
      content: "Verified fact",
      tags: ["facts"],
    });
  });
});

describe("prism.docs (on-demand API docs discovery)", () => {
  test("list returns all registered topics compactly", () => {
    const prism = new PrismClient({ env: {} });
    const list = prism.docs.list();
    expect(list.length).toBe(DOC_REGISTRY.length);
    expect(list.map((d) => d.topic)).toContain("proxy-fetch");
    expect(list.map((d) => d.topic)).toContain("tools");
  });

  test("search ranks matching topics and get loads full TypeScript signatures", () => {
    const prism = new PrismClient({ env: {} });
    const hits = prism.docs.search("credential proxy");
    expect(hits.length).toBeGreaterThan(0);
    expect(hits[0]!.topic).toBe("proxy-fetch");

    const doc = prism.docs.get("proxy-fetch");
    expect(doc.signatures).toContain("prism.fetch(");
    expect(doc.endpoints.some((e) => e.path === "/v1/proxy/fetch")).toBe(true);
  });

  test("get throws PrismError not_found for unknown topics", () => {
    const prism = new PrismClient({ env: {} });
    try {
      prism.docs.get("nonexistent-topic");
      throw new Error("expected throw");
    } catch (err) {
      expect(err).toBeInstanceOf(PrismError);
      expect((err as PrismError).code).toBe("not_found");
      expect((err as PrismError).message).toContain("Available topics:");
    }
  });
});

describe("error handling", () => {
  test("maps structured Prism HTTP errors to PrismError", async () => {
    const { fetch } = createMockFetch(() =>
      jsonResponse({ error: "Host not in integration allowlist", code: "forbidden" }, 403),
    );
    const prism = new PrismClient({ baseUrl: "http://127.0.0.1:7412", fetch });

    try {
      await prism.fetch("svc", "https://evil.example.com");
      throw new Error("expected throw");
    } catch (err) {
      expect(err).toBeInstanceOf(PrismError);
      const pe = err as PrismError;
      expect(pe.code).toBe("forbidden");
      expect(pe.status).toBe(403);
      expect(pe.message).toBe("Host not in integration allowlist");
    }
  });

  test("wraps network failures as PrismError with network_error code", async () => {
    const fetch: FetchLike = async () => {
      throw new Error("ECONNREFUSED");
    };
    const prism = new PrismClient({ baseUrl: "http://127.0.0.1:7412", fetch });

    try {
      await prism.tools.search("anything");
      throw new Error("expected throw");
    } catch (err) {
      expect(err).toBeInstanceOf(PrismError);
      const pe = err as PrismError;
      expect(pe.code).toBe("network_error");
      expect(pe.message).toContain("ECONNREFUSED");
    }
  });
});
