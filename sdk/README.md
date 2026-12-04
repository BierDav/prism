# @prism/sdk

Use the Prism SDK in Bun scripts to discover API docs, call integrations,
read and write shared memory, publish thread status, and request messages
that the owner approves on their phone.

```ts
import { prism } from "@prism/sdk";

await prism.docs.search("credential proxy", { scope: "sdk" });
await prism.fetch("issues", "https://git.example.com/api/v1/issues");
await prism.memory.search("staging database");
await prism.status.set({ title: "Checking the deployment", progress: 0.5 });
const message = await prism.messages.send({ to: "Anna", text: "The deployment is ready." });
console.log((await prism.messages.wait(message.id)).state);
```

The client uses `PRISM_URL` and `PRISM_TOKEN` or the dev host's settings in
`/etc/prism/client.json`. Status calls use `T3CODE_THREAD_ID` by default.

The configuration, the HTTP contract and the design are in
[docs/prism-sdk.md](../docs/prism-sdk.md).

```sh
bun install
bun run check     # generated docs current, typecheck, tests
bun run gen:docs  # after changing src/client.ts or src/types.ts
```
