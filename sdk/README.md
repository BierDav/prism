# @prism/sdk

The scripting-first TypeScript SDK for Prism. It covers saved tools, the
zero-secret credential proxy, on-demand API docs and shared memory.

```ts
import { prism } from "@prism/sdk";

await prism.docs.search("save a tool");            // what can I do?
await prism.tools.run("openIssues", { repo: "me/app" });
await prism.fetch("issues", "https://git.example.com/api/v1/issues");
await prism.memory.search("staging database");
```

The client reads `PRISM_URL` and `PRISM_TOKEN`. Without them it uses the
loopback `prism host` (`http://127.0.0.1:7412`).

The configuration, the HTTP contract and the design are in
[docs/prism-sdk.md](../docs/prism-sdk.md).

```sh
bun install
bun run check     # generated docs current, typecheck, tests
bun run gen:docs  # after changing src/client.ts or src/types.ts
```
