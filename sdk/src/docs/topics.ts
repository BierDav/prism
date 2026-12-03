// Hand-written concept topics. Method and type topics are generated from the
// source (signatures.generated.ts); keep these few and short.

import type { DocEntry } from "../types.ts";

export const CONCEPT_DOCS: DocEntry[] = [
  {
    topic: "overview",
    title: "Prism SDK overview",
    summary: "Write normal TypeScript scripts against Prism instead of loading a large tool catalog.",
    source: "sdk",
    body: [
      'Import the ready client with `import { prism } from "@prism/sdk"` and run scripts with Bun.',
      "Namespaces: `prism.tools` (saved scripts as tools), `prism.fetch` (credentialed requests through the proxy), `prism.docs` (these docs), `prism.memory` (shared cross-agent memory).",
      "Load docs progressively: `prism.docs.search(query)` returns short hits; `prism.docs.get(topic)` loads one topic with its signature, examples and related topics.",
    ].join("\n\n"),
    examples: ['import { prism } from "@prism/sdk";\nconst hits = await prism.docs.search("save a tool");'],
    related: ["config", "errors", "tools.search", "fetch", "docs.search", "memory.search"],
  },
  {
    topic: "config",
    title: "Configuration and authentication",
    summary: "The client reads PRISM_URL and PRISM_TOKEN, falling back to the loopback prism host.",
    source: "sdk",
    body: [
      "Order: options passed to `new PrismClient({ url, token })`, then `PRISM_URL` and `PRISM_TOKEN` (or `PRISM_TOKEN_FILE`), then the client settings file (`PRISM_CLIENT_CONFIG`, default /etc/prism/client.json) — the same sources the `prism` CLI uses.",
      "Without a URL the client talks to the local `prism host` at http://127.0.0.1:7412 (or the loopback URL in the settings file). A token is required for any non-loopback URL.",
      "The default `prism` export resolves its configuration on first use, so importing the SDK never throws.",
    ].join("\n\n"),
    examples: ['import { PrismClient } from "@prism/sdk";\nconst prism = new PrismClient({ url: "https://prism.example.com", token: process.env.MY_TOKEN });'],
    related: ["overview", "errors"],
  },
  {
    topic: "errors",
    title: "Errors",
    summary: "Every failure throws a PrismError with an HTTP status and a code.",
    source: "sdk",
    body: [
      "Codes: `invalid` (400), `unauthorized` (401), `forbidden` (403, e.g. a tool run without its scopes), `not_found` (404), `conflict` (409), `unavailable` (503 and other 5xx), `network` (no answer; status 0) and `config` (the client cannot be set up).",
      "The message carries Prism's `error` text, which is written for the owner and safe to show.",
      "`prism.fetch` is the exception for upstream answers: a non-2xx status from the upstream service comes back as a normal Response; only refusals by the proxy throw.",
    ].join("\n\n"),
    examples: [
      'import { PrismError } from "@prism/sdk";\ntry {\n  await prism.tools.info("missing");\n} catch (err) {\n  if (err instanceof PrismError && err.code === "not_found") console.log("no such tool");\n  else throw err;\n}',
    ],
    related: ["overview", "fetch"],
  },
];
