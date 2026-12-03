import { describe, expect, test } from "bun:test";
import { PrismError } from "../src/index.ts";
import { json, mockClient } from "./helpers.ts";

async function rejection(promise: Promise<unknown>): Promise<PrismError> {
  try {
    await promise;
  } catch (err) {
    expect(err).toBeInstanceOf(PrismError);
    return err as PrismError;
  }
  throw new Error("expected a rejection");
}

describe("requests", () => {
  test("send the bearer token and JSON", async () => {
    const { client, calls } = mockClient(() => json({ name: "x", version: 2 }));
    await client.tools.save({ name: "x", description: "d", source: "export default () => 1" });
    expect(calls[0]!.headers.get("authorization")).toBe("Bearer tok");
    expect(calls[0]!.headers.get("content-type")).toBe("application/json");
  });

  test("a loopback client without a token sends no Authorization header", async () => {
    const { client, calls } = mockClient(() => json({ tools: [] }), { url: "http://127.0.0.1:7412", token: "" });
    await client.tools.search("x");
    expect(calls[0]!.headers.has("authorization")).toBe(false);
  });
});

describe("tools", () => {
  test("search", async () => {
    const tools = [{ name: "openIssues", version: 3, description: "d", tags: [], signature: "() => Promise<void>" }];
    const { client, calls } = mockClient(() => json({ tools }));
    expect(await client.tools.search("issues", { limit: 5 })).toEqual(tools);
    expect(calls[0]!.method).toBe("GET");
    expect(calls[0]!.url.pathname).toBe("/v1/tools");
    expect(calls[0]!.url.searchParams.get("q")).toBe("issues");
    expect(calls[0]!.url.searchParams.get("limit")).toBe("5");
  });

  test("info escapes the name", async () => {
    const { client, calls } = mockClient(() => json({ name: "a/b" }));
    await client.tools.info("a/b");
    expect(calls[0]!.url.pathname).toBe("/v1/tools/a%2Fb");
  });

  test("save sends the validated body with a PUT", async () => {
    const { client, calls } = mockClient(() => json({ name: "openIssues", version: 4 }));
    const saved = await client.tools.save({
      name: "openIssues",
      description: "Open issues",
      source: "export default async () => []",
      scopes: ["proxy:issues"],
    });
    expect(saved).toEqual({ name: "openIssues", version: 4 });
    expect(calls[0]!.method).toBe("PUT");
    expect(calls[0]!.url.pathname).toBe("/v1/tools/openIssues");
    expect(calls[0]!.body).toEqual({
      name: "openIssues",
      description: "Open issues",
      source: "export default async () => []",
      scopes: ["proxy:issues"],
      tags: [],
    });
  });

  test("save rejects bad input before any request", async () => {
    const { client, calls } = mockClient(() => json({}));
    expect((await rejection(client.tools.save({ name: "open-issues", description: "d", source: "s" }))).message).toMatch(/JavaScript identifier/);
    expect((await rejection(client.tools.save({ name: "ok", description: " ", source: "s" }))).code).toBe("invalid");
    expect((await rejection(client.tools.save({ name: "ok", description: "d", source: "" }))).message).toMatch(/source/);
    expect((await rejection(client.tools.save({ name: "ok", description: "d", source: "s", scopes: [""] }))).message).toMatch(/scopes/);
    expect(calls).toHaveLength(0);
  });

  test("run posts the arguments and returns result and run id", async () => {
    const { client, calls } = mockClient(() => json({ runId: "run_1", result: [1, 2] }));
    const run = await client.tools.run<number[]>("sum", { a: 1 });
    expect(run).toEqual({ runId: "run_1", result: [1, 2] });
    expect(calls[0]!.method).toBe("POST");
    expect(calls[0]!.url.pathname).toBe("/v1/tools/sum/run");
    expect(calls[0]!.body).toEqual({ args: { a: 1 } });
  });

  test("a scope refusal keeps Prism's error text and code", async () => {
    const { client } = mockClient(() => json({ error: "openIssues needs scope proxy:issues", code: "forbidden" }, 403));
    const err = await rejection(client.tools.run("openIssues"));
    expect(err.status).toBe(403);
    expect(err.code).toBe("forbidden");
    expect(err.message).toContain("openIssues needs scope proxy:issues");
  });
});

describe("errors", () => {
  test("a non-JSON error derives its code from the status", async () => {
    const { client } = mockClient(() => new Response("bad gateway", { status: 502 }));
    const err = await rejection(client.tools.info("x"));
    expect(err).toMatchObject({ status: 502, code: "unavailable" });
    expect(err.message).toContain("bad gateway");
  });

  test("404 without a body is not_found", async () => {
    const { client } = mockClient(() => new Response(null, { status: 404 }));
    expect((await rejection(client.memory.get("m1"))).code).toBe("not_found");
  });

  test("a network failure is a network error with status 0", async () => {
    const { client } = mockClient(() => {
      throw new TypeError("connection refused");
    });
    const err = await rejection(client.tools.search("x"));
    expect(err).toMatchObject({ status: 0, code: "network" });
    expect(err.message).toContain("connection refused");
  });

  test("a timeout is reported as such", async () => {
    const { client } = mockClient(
      () => {
        const err = new DOMException("timed out", "TimeoutError");
        throw err;
      },
      { timeoutMs: 5 },
    );
    expect((await rejection(client.tools.search("x"))).message).toContain("no answer within 5 ms");
  });

  test("a 2xx answer that is not JSON fails loudly", async () => {
    const { client } = mockClient(() => new Response("<html>", { status: 200 }));
    expect((await rejection(client.tools.info("x"))).message).toContain("not JSON");
  });
});

describe("fetch through the credential proxy", () => {
  test("wraps the request and unwraps the upstream answer", async () => {
    const { client, calls } = mockClient(() =>
      json({ status: 201, body: JSON.stringify([{ id: 1 }]) }),
    );
    const res = await client.fetch("issues", "https://git.example.com/api/v1/issues", {
      method: "POST",
      headers: { "content-type": "application/json", accept: "application/json" },
      body: JSON.stringify({ title: "t" }),
    });
    expect(res.status).toBe(201);
    expect(await res.json()).toEqual([{ id: 1 }]);

    expect(calls[0]!.method).toBe("POST");
    expect(calls[0]!.url.pathname).toBe("/v1/proxy/fetch");
    expect(calls[0]!.body).toEqual({
      integration: "issues",
      url: "https://git.example.com/api/v1/issues",
      method: "POST",
      body: '{"title":"t"}',
      accept: "application/json",
      content_type: "application/json",
    });
  });

  test("a GET sends no body and omits unset optional fields", async () => {
    const { client, calls } = mockClient(() => json({ status: 200, body: "ok" }));
    const res = await client.fetch("issues", new URL("https://git.example.com/x"));
    expect(res.ok).toBe(true);
    expect(res.status).toBe(200);
    expect(await res.text()).toBe("ok");
    expect(calls[0]!.body).toEqual({
      integration: "issues",
      url: "https://git.example.com/x",
      method: "GET",
    });
  });

  test("a 204 upstream answer has no body", async () => {
    const { client } = mockClient(() => json({ status: 204, body: "" }));
    const res = await client.fetch("issues", "https://git.example.com/x", { method: "DELETE" });
    expect(res.status).toBe(204);
    expect(await res.text()).toBe("");
  });

  test("a proxy refusal throws", async () => {
    const { client } = mockClient(() => json({ error: "The destination is outside the integration's allowlist.", code: "host_denied" }, 403));
    const err = await rejection(client.fetch("issues", "https://evil.example/steal"));
    expect(err.code).toBe("host_denied");
    expect(err.message).toContain("allowlist");
  });

  test("rejects an empty integration and a relative URL", async () => {
    const { client, calls } = mockClient(() => json({}));
    expect((await rejection(client.fetch("", "https://x.example"))).code).toBe("invalid");
    expect((await rejection(client.fetch("issues", "/relative"))).code).toBe("invalid");
    expect(calls).toHaveLength(0);
  });
});

describe("memory", () => {
  const entry = {
    key: "host.david-mm",
    content: "The GPU is an M4 Max",
    tags: ["hardware"],
    version: 1,
    verifiedAt: 100,
    updatedAt: 100,
    sourceAgent: "david-mm/claude:t1",
  };

  test("search with query and without query", async () => {
    const { client, calls } = mockClient(() => json({ memories: [entry] }));
    expect(await client.memory.search("gpu")).toEqual([entry]);
    expect(calls[0]!.url.pathname).toBe("/v1/memories");
    expect(calls[0]!.url.searchParams.get("q")).toBe("gpu");

    expect(await client.memory.search()).toEqual([entry]);
    expect(calls[1]!.url.pathname).toBe("/v1/memories");
    expect(calls[1]!.url.searchParams.has("q")).toBe(false);
  });

  test("search applies limit client-side", async () => {
    const { client } = mockClient(() => json({ memories: [entry, { ...entry, key: "k2" }] }));
    expect(await client.memory.search("", { limit: 1 })).toEqual([entry]);
  });

  test("get unwraps { memory }", async () => {
    const { client, calls } = mockClient(() => json({ memory: entry }));
    expect(await client.memory.get("host.david-mm")).toEqual(entry);
    expect(calls[0]!.url.pathname).toBe("/v1/memories/host.david-mm");
  });

  test("save creates and updates with PUT /v1/memories/{key}", async () => {
    const { client, calls } = mockClient(() => json({ memory: entry }));
    expect(await client.memory.save({ key: "host.david-mm", content: "c", tags: ["hardware"], sourceAgent: "claude:t1" })).toEqual(entry);
    expect(await client.memory.save({ key: "host.david-mm", content: "c2", expectedVersion: 1 })).toEqual(entry);

    expect(calls[0]!).toMatchObject({
      method: "PUT",
      body: { content: "c", tags: ["hardware"], sourceAgent: "claude:t1" },
    });
    expect(calls[0]!.url.pathname).toBe("/v1/memories/host.david-mm");

    expect(calls[1]!).toMatchObject({
      method: "PUT",
      body: { content: "c2", tags: [], expectedVersion: 1 },
    });
    expect(calls[1]!.url.pathname).toBe("/v1/memories/host.david-mm");
  });

  test("delete sends DELETE /v1/memories/{key} with optional expectedVersion", async () => {
    const { client, calls } = mockClient(() => new Response(null, { status: 204 }));
    await client.memory.delete("host.david-mm");
    await client.memory.delete("host.david-mm", { expectedVersion: 2 });

    expect(calls[0]!.method).toBe("DELETE");
    expect(calls[0]!.url.pathname).toBe("/v1/memories/host.david-mm");
    expect(calls[0]!.url.searchParams.has("expectedVersion")).toBe(false);

    expect(calls[1]!.method).toBe("DELETE");
    expect(calls[1]!.url.pathname).toBe("/v1/memories/host.david-mm");
    expect(calls[1]!.url.searchParams.get("expectedVersion")).toBe("2");
  });

  test("save rejects empty key or content", async () => {
    const { client } = mockClient(() => json({ memory: entry }));
    expect((await rejection(client.memory.save({ key: "", content: "c" }))).code).toBe("invalid");
    expect((await rejection(client.memory.save({ key: "k", content: "" }))).code).toBe("invalid");
  });
});
