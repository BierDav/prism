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
    const { client, calls } = mockClient(() => json({ memory: { key: "x", version: 2 } }));
    await client.memory.save({ key: "x", content: "a note" });
    expect(calls[0]!.headers.get("authorization")).toBe("Bearer tok");
    expect(calls[0]!.headers.get("content-type")).toBe("application/json");
  });

  test("a loopback client without a token sends no Authorization header", async () => {
    const { client, calls } = mockClient(() => json({ memories: [] }), { url: "http://127.0.0.1:7412", token: "" });
    await client.memory.search("x");
    expect(calls[0]!.headers.has("authorization")).toBe(false);
  });
});

describe("errors", () => {
  test("a non-JSON error derives its code from the status", async () => {
    const { client } = mockClient(() => new Response("bad gateway", { status: 502 }));
    const err = await rejection(client.memory.get("x"));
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
    const err = await rejection(client.memory.search("x"));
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
    expect((await rejection(client.memory.search("x"))).message).toContain("no answer within 5 ms");
  });

  test("a 2xx answer that is not JSON fails loudly", async () => {
    const { client } = mockClient(() => new Response("<html>", { status: 200 }));
    expect((await rejection(client.memory.get("x"))).message).toContain("not JSON");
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
