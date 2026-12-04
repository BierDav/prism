import { describe, expect, test } from "bun:test";
import { PRISM_CATALOG_ID, PrismClient, PrismError, statusSurface } from "../src/index.ts";
import { json, mockClient } from "./helpers.ts";

const THREAD = "thread:delegated-task:command%3Amcp%3Aabc";
const env = { T3CODE_THREAD_ID: THREAD };

describe("the calling thread", () => {
  test("comes from T3CODE_THREAD_ID, PRISM_THREAD_ID first, an explicit one before both", () => {
    const sources = (e: Record<string, string>) => ({ env: e, readFile: () => "{}" });
    const url = "http://127.0.0.1:7412";
    expect(new PrismClient({ url, sources: sources(env) }).threadId).toBe(THREAD);
    expect(new PrismClient({ url, sources: sources({ ...env, PRISM_THREAD_ID: "t-own" }) }).threadId).toBe("t-own");
    expect(new PrismClient({ url, threadId: "t-arg", sources: sources(env) }).threadId).toBe("t-arg");
    expect(new PrismClient({ url, sources: sources({ T3CODE_THREAD_ID: "  " }) }).threadId).toBeUndefined();
  });

  test("a status call without a thread is a config error before any request", async () => {
    const { client, calls } = mockClient(() => json({}));
    const err = await client.status.set({ title: "x" }).catch((e) => e);
    expect(err).toBeInstanceOf(PrismError);
    expect(err.code).toBe("config");
    expect(err.message).toContain("T3CODE_THREAD_ID");
    expect(calls).toHaveLength(0);
  });
});

describe("prism.status", () => {
  test("set sends the surface to the thread's status, path-encoded", async () => {
    const { client, calls } = mockClient((req) => json({ status: { threadId: THREAD, machine: "m", surface: (req.body as { surface: unknown }).surface, updatedAt: 1 } }), { sources: { env, readFile: () => "{}" } });
    const surface = {
      surfaceId: "status",
      components: [{ id: "root", component: "Text", text: "Deploying" }],
    };
    const status = await client.status.set(surface);
    expect(calls[0]!.method).toBe("PUT");
    expect(calls[0]!.url.pathname).toBe(`/v1/threads/${encodeURIComponent(THREAD)}/status`);
    expect(calls[0]!.body).toEqual({ surface });
    expect(status.surface).toEqual(surface);
  });

  test("a summary becomes a surface with progress, tiles and a checklist", async () => {
    const { client, calls } = mockClient(() => json({ status: {} }), { threadId: "t1" });
    await client.status.set({
      title: "Fixing the flaky test",
      progress: 1.7,
      progressLabel: "almost",
      metrics: [{ label: "Tests", value: "412/415", tone: "warning" }],
      steps: [{ label: "Reproduce", state: "done" }],
    });
    const surface = (calls[0]!.body as { surface: ReturnType<typeof statusSurface> }).surface;
    expect(surface.catalogId).toBe(PRISM_CATALOG_ID);
    const byId = Object.fromEntries(surface.components.map((c) => [c.id, c]));
    expect(byId.root).toEqual({ id: "root", component: "Column", children: ["title", "progress", "metrics", "steps"] });
    expect(byId.progress).toEqual({ id: "progress", component: "Progress", value: 1, label: "almost" });
    expect(byId.metrics).toEqual({ id: "metrics", component: "Row", children: ["metric0"] });
    expect(byId.metric0).toEqual({ id: "metric0", component: "Metric", label: "Tests", value: "412/415", tone: "warning" });
    expect(byId.steps).toEqual({ id: "steps", component: "Checklist", items: [{ label: "Reproduce", state: "done" }] });
  });

  test("Prism's refusal of a surface surfaces as invalid with its problems", async () => {
    const { client } = mockClient(
      () => json({ error: "The status surface is invalid: \"Button\" can't be in a status surface", code: "invalid" }, 400),
      { threadId: "t1" },
    );
    const err = await client.status.set({ surfaceId: "s", components: [{ id: "root", component: "Button" }] }).catch((e) => e);
    expect(err).toMatchObject({ code: "invalid", status: 400 });
    expect(err.message).toContain("Button");
  });

  test("a rate-limited set waits out retryAfter once, then gives up", async () => {
    let refusals = 1;
    const { client, calls } = mockClient(
      () =>
        refusals-- > 0
          ? json({ error: "One status every 5 seconds", code: "rate_limited", retryAfter: 0 }, 429)
          : json({ status: { threadId: "t1" } }),
      { threadId: "t1" },
    );
    expect(await client.status.set({ title: "Busy" })).toEqual({ threadId: "t1" } as never);
    expect(calls).toHaveLength(2);

    refusals = 5;
    const err = await client.status.set({ title: "Busier" }).catch((e) => e);
    expect(err).toMatchObject({ code: "rate_limited", status: 429, retryAfter: 0 });
    expect(calls).toHaveLength(4);

    refusals = 1;
    const { client: slow, calls: slowCalls } = mockClient(
      () => json({ error: "later", code: "rate_limited", retryAfter: 60 }, 429),
      { threadId: "t1" },
    );
    await expect(slow.status.set({ title: "Busy" })).rejects.toMatchObject({ code: "rate_limited", retryAfter: 60 });
    expect(slowCalls).toHaveLength(1);
  });

  test("get returns null without a status; clear sends DELETE", async () => {
    const { client, calls } = mockClient(
      (req) => (req.method === "GET" ? json({ error: "none", code: "not_found" }, 404) : new Response(null, { status: 204 })),
      { threadId: "t1" },
    );
    expect(await client.status.get()).toBeNull();
    await client.status.clear({ threadId: "t2" });
    expect(calls.map((c) => `${c.method} ${c.url.pathname}`)).toEqual(["GET /v1/threads/t1/status", "DELETE /v1/threads/t2/status"]);
  });
});

describe("prism.messages", () => {
  const message = (state: string) => ({ id: "msg-1", network: "matrix", to: "Papa", text: "hi", state, threadId: "t1", machine: "m", createdAt: 1, updatedAt: 1, expiresAt: 2 });

  test("send posts the message with this thread and a request ID", async () => {
    const { client, calls } = mockClient(() => json({ message: message("resolving") }, 202), { threadId: "t1" });
    const sent = await client.messages.send({ to: "Papa", text: "Landing at 18:40" });
    expect(sent.state).toBe("resolving");
    expect(calls[0]!.method).toBe("POST");
    expect(calls[0]!.url.pathname).toBe("/v1/outbound-messages");
    const body = calls[0]!.body as Record<string, string>;
    expect(body).toMatchObject({ to: "Papa", text: "Landing at 18:40", network: "matrix", threadId: "t1" });
    expect(body.requestId).toMatch(/^[0-9a-f-]{36}$/);
  });

  test("send works outside a thread and rejects an empty recipient or text", async () => {
    const { client, calls } = mockClient(() => json({ message: message("awaiting_approval") }, 202));
    await client.messages.send({ to: "!room:example.org", text: "hi", requestId: "r1" });
    expect(calls[0]!.body).toEqual({ to: "!room:example.org", text: "hi", network: "matrix", requestId: "r1" });
    expect((await client.messages.send({ to: " ", text: "x" }).catch((e) => e)).code).toBe("invalid");
    expect((await client.messages.send({ to: "x", text: "" }).catch((e) => e)).code).toBe("invalid");
  });

  test("wait follows the message until it is finished", async () => {
    const states = ["awaiting_approval", "approved", "sending", "sent"];
    const { client, calls } = mockClient(() => json({ message: message(states.shift() ?? "sent") }));
    const done = await client.messages.wait("msg-1", { intervalMs: 10, timeoutMs: 5_000 });
    expect(done.state).toBe("sent");
    expect(calls).toHaveLength(4);
    expect(calls[0]!.url.pathname).toBe("/v1/outbound-messages/msg-1");
  });

  test("wait gives up after its timeout with the message as it is", async () => {
    const { client } = mockClient(() => json({ message: message("awaiting_approval") }));
    const late = await client.messages.wait("msg-1", { intervalMs: 10, timeoutMs: 30 });
    expect(late.state).toBe("awaiting_approval");
  });
});

describe("discovery", () => {
  test("docs.search finds the status and messages topics offline", async () => {
    const { client, calls } = mockClient(() => json({}));
    expect((await client.docs.search("status", { scope: "sdk" }))[0]!.topic).toBe("status");
    expect((await client.docs.search("messages", { scope: "sdk" }))[0]!.topic).toBe("messages");
    const send = await client.docs.get("messages.send");
    expect(send.signature).toBe("prism.messages.send(input: SendMessageInput): Promise<OutboundMessage>");
    expect(send.related).toEqual(["types.SendMessageInput", "types.OutboundMessage"]);
    expect(calls).toHaveLength(0);
  });
});
