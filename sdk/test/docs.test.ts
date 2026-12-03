import { describe, expect, test } from "bun:test";
import { readFileSync } from "node:fs";
import { generate, OUTPUT } from "../scripts/gen-docs.ts";
import { DocsApi, MemoryApi, PrismError, ToolsApi } from "../src/index.ts";
import { LOCAL_DOCS } from "../src/docs/registry.ts";
import { json, mockClient } from "./helpers.ts";

const offline = () => mockClient(() => {
  throw new Error("docs must not hit the network here");
});

describe("generated docs", () => {
  test("signatures.generated.ts is current (run `bun run gen:docs`)", () => {
    expect(readFileSync(OUTPUT, "utf8")).toBe(generate());
  });

  test("every public SDK method has a docs topic", () => {
    const topics = new Set(LOCAL_DOCS.map((d) => d.topic));
    const methods = (proto: object) =>
      Object.getOwnPropertyNames(proto).filter((n) => n !== "constructor" && typeof (proto as Record<string, unknown>)[n] === "function");
    const expected = [
      ...methods(ToolsApi.prototype).map((m) => `tools.${m}`),
      ...methods(DocsApi.prototype).map((m) => `docs.${m}`),
      ...methods(MemoryApi.prototype).map((m) => `memory.${m}`),
      "fetch",
    ];
    expect(expected).toHaveLength(11);
    for (const topic of expected) expect(topics.has(topic)).toBe(true);
  });

  test("topics are unique and every related topic exists", () => {
    const topics = LOCAL_DOCS.map((d) => d.topic);
    expect(new Set(topics).size).toBe(topics.length);
    for (const doc of LOCAL_DOCS) for (const r of doc.related) expect(topics).toContain(r);
  });

  test("method entries carry their TS signature and link the types they use", () => {
    const save = LOCAL_DOCS.find((d) => d.topic === "tools.save")!;
    expect(save.signature).toBe("prism.tools.save(input: SaveToolInput): Promise<SavedTool>");
    expect(save.related).toEqual(["types.SaveToolInput", "types.SavedTool"]);
    expect(save.examples.length).toBeGreaterThan(0);
    const info = LOCAL_DOCS.find((d) => d.topic === "types.ToolInfo")!;
    expect(info.signature).toStartWith("interface ToolInfo extends ToolSummary {");
    expect(info.signature).toContain("scopes: string[];");
  });
});

describe("prism.docs.search", () => {
  test("sdk scope answers offline with compact hits", async () => {
    const { client, calls } = offline();
    const hits = await client.docs.search("credential proxy", { scope: "sdk" });
    expect(hits[0]!.topic).toBe("fetch");
    expect(hits[0]!).not.toHaveProperty("body");
    expect(hits[0]!).not.toHaveProperty("examples");
    expect(calls).toHaveLength(0);
  });

  test("an exact topic name ranks first", async () => {
    const { client } = offline();
    const hits = await client.docs.search("tools.run", { scope: "sdk" });
    expect(hits[0]!.topic).toBe("tools.run");
  });

  test("prefix matches find related words", async () => {
    const { client } = offline();
    const topics = (await client.docs.search("memor", { scope: "sdk" })).map((h) => h.topic);
    expect(topics).toContain("memory.search");
    expect(topics).toContain("memory.save");
  });

  test("an unrelated query has no hits", async () => {
    const { client } = offline();
    expect(await client.docs.search("zzzqqq", { scope: "sdk" })).toEqual([]);
  });

  test("default scope merges host topics after the SDK's, without duplicates", async () => {
    const { client, calls } = mockClient(() =>
      json({
        hits: [
          { topic: "fetch", title: "dup", summary: "dup", source: "host" },
          { topic: "integrations.issues", title: "issues integration", summary: "Allowed hosts and scopes", source: "sdk" },
        ],
      }),
    );
    const hits = await client.docs.search("issues fetch", { limit: 50 });
    expect(calls[0]!.url.pathname).toBe("/v1/docs");
    expect(calls[0]!.url.searchParams.get("q")).toBe("issues fetch");
    expect(hits.filter((h) => h.topic === "fetch")).toHaveLength(1);
    expect(hits.at(-1)).toMatchObject({ topic: "integrations.issues", source: "host" });
  });

  test("limit caps the merged hits", async () => {
    const { client } = mockClient(() => json({ hits: [] }));
    expect(await client.docs.search("prism", { limit: 2 })).toHaveLength(2);
  });

  test("a host failure is not swallowed", async () => {
    const { client } = mockClient(() => json({ error: "down", code: "unavailable" }, 503));
    await expect(client.docs.search("fetch")).rejects.toBeInstanceOf(PrismError);
  });

  test("an empty query is rejected", async () => {
    const { client } = offline();
    await expect(client.docs.search("  ")).rejects.toThrow(/query/);
  });
});

describe("prism.docs.get", () => {
  test("SDK topics load offline in full", async () => {
    const { client, calls } = offline();
    const doc = await client.docs.get("tools.search");
    expect(doc.signature).toBe("prism.tools.search(query: string, options?: SearchOptions): Promise<ToolSummary[]>");
    expect(doc.body).toContain("Finds saved tools");
    expect(doc.related).toContain("types.ToolSummary");
    expect((await client.docs.get("types.ToolSummary")).signature).toContain("signature: string;");
    expect((await client.docs.get("Overview")).topic).toBe("overview");
    expect(calls).toHaveLength(0);
  });

  test("returned entries are copies", async () => {
    const { client } = offline();
    (await client.docs.get("fetch")).examples.push("mutated");
    expect((await client.docs.get("fetch")).examples).not.toContain("mutated");
  });

  test("other topics come from the host", async () => {
    const entry = { topic: "integrations.issues", title: "t", summary: "s", body: "b", examples: [], related: [] };
    const { client, calls } = mockClient(() => json(entry));
    expect(await client.docs.get("integrations.issues")).toEqual({ ...entry, source: "host" });
    expect(calls[0]!.url.pathname).toBe("/v1/docs/integrations.issues");
  });

  test("an unknown topic is not_found", async () => {
    const { client } = mockClient(() => json({ error: "no such topic", code: "not_found" }, 404));
    await expect(client.docs.get("nope")).rejects.toMatchObject({ code: "not_found", status: 404 });
  });
});
