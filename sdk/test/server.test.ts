// End to end over real HTTP with the default fetch: a tiny stand-in for the
// Prism host's SDK routes (docs/prism-sdk.md).

import { afterAll, beforeAll, expect, test } from "bun:test";
import { PrismClient } from "../src/index.ts";

let server: ReturnType<typeof Bun.serve>;
let client: PrismClient;

beforeAll(() => {
  server = Bun.serve({
    port: 0,
    hostname: "127.0.0.1",
    async fetch(req) {
      const url = new URL(req.url);
      if (req.headers.get("authorization") !== "Bearer secret-token") {
        return Response.json({ error: "who are you?", code: "unauthorized" }, { status: 401 });
      }
      if (req.method === "POST" && url.pathname === "/v1/proxy/fetch") {
        const body = (await req.json()) as { integration: string; url: string; body?: string };
        const sent = body.body ? Buffer.from(body.body, "base64").toString() : "";
        return Response.json({
          status: 200,
          headers: { "content-type": "text/plain" },
          body: Buffer.from(`${body.integration} ${body.url} ${sent}`).toString("base64"),
          bodyEncoding: "base64",
        });
      }
      if (req.method === "POST" && url.pathname === "/v1/tools/echo/run") {
        const { args } = (await req.json()) as { args: unknown };
        return Response.json({ runId: "run_42", result: args });
      }
      return Response.json({ error: "no such route", code: "not_found" }, { status: 404 });
    },
  });
  client = new PrismClient({ url: `http://127.0.0.1:${server.port}`, token: "secret-token", sources: { env: {}, readFile: () => "{}" } });
});

afterAll(() => server.stop(true));

test("runs a tool over HTTP", async () => {
  expect(await client.tools.run("echo", { n: 1 })).toEqual({ runId: "run_42", result: { n: 1 } });
});

test("proxies a fetch over HTTP", async () => {
  const res = await client.fetch("chat", "https://chat.example/api", { method: "POST", body: "hi" });
  expect(await res.text()).toBe("chat https://chat.example/api hi");
  expect(res.headers.get("content-type")).toBe("text/plain");
});

test("a 401 surfaces Prism's error", async () => {
  const anon = new PrismClient({ url: `http://127.0.0.1:${server.port}`, sources: { env: {}, readFile: () => "{}" } });
  await expect(anon.tools.info("echo")).rejects.toMatchObject({ code: "unauthorized", status: 401 });
});

test("a refused connection is a network error", async () => {
  const dead = new PrismClient({ url: "http://127.0.0.1:1", token: "t", sources: { env: {}, readFile: () => "{}" } });
  await expect(dead.tools.search("x")).rejects.toMatchObject({ code: "network", status: 0 });
});
