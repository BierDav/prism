import { describe, expect, test } from "bun:test";
import { readFileSync } from "node:fs";
import { generate, OUTPUT } from "../scripts/gen-docs.ts";
import { DocsApi, MemoryApi, MessagesApi, PrismError, StatusApi } from "../src/index.ts";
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
      ...methods(DocsApi.prototype).map((m) => `docs.${m}`),
      ...methods(MemoryApi.prototype).map((m) => `memory.${m}`),
      ...methods(StatusApi.prototype).map((m) => `status.${m}`),
      ...methods(MessagesApi.prototype).map((m) => `messages.${m}`),
      "fetch",
    ];
    expect(expected).toHaveLength(13);
    for (const topic of expected) expect(topics.has(topic)).toBe(true);
  });

  test("topics are unique and every related topic exists", () => {
    const topics = LOCAL_DOCS.map((d) => d.topic);
    expect(new Set(topics).size).toBe(topics.length);
    for (const doc of LOCAL_DOCS) for (const r of doc.related) expect(topics).toContain(r);
  });

  test("method entries carry their TS signature and link the types they use", () => {
    const save = LOCAL_DOCS.find((d) => d.topic === "memory.save")!;
    expect(save.signature).toBe("prism.memory.save(input: SaveMemoryInput): Promise<MemoryEntry>");
    expect(save.related).toEqual(["types.MemoryEntry", "types.SaveMemoryInput"]);
    expect(save.examples.length).toBeGreaterThan(0);
    const input = LOCAL_DOCS.find((d) => d.topic === "types.SaveMemoryInput")!;
    expect(input.signature).toStartWith("interface SaveMemoryInput {");
    expect(input.signature).toContain("expectedVersion?: number;");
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
    const hits = await client.docs.search("memory.save", { scope: "sdk" });
    expect(hits[0]!.topic).toBe("memory.save");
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
    const doc = await client.docs.get("memory.get");
    expect(doc.signature).toBe("prism.memory.get(key: string): Promise<MemoryEntry>");
    expect(doc.body).toContain("Loads one memory by key");
    expect(doc.related).toContain("types.MemoryEntry");
    expect((await client.docs.get("types.MemoryEntry")).signature).toContain("verifiedAt: number;");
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
