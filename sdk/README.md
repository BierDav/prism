# `@prism/sdk`

Scripting-first TypeScript SDK for Prism (Bun / ES2022).

## Configuration

`PrismClient` reads `PRISM_URL` and `PRISM_TOKEN` from the environment, falling back to loopback `prism host` (`http://127.0.0.1:7412`).

```ts
import { PrismClient } from "@prism/sdk";

const prism = new PrismClient();
```

## Capabilities

- **On-demand API docs (`prism.docs`)**: `search(query)`, `get(topic)`, `list()` — progressive discovery with compact search results and full TypeScript signatures on demand.
- **Saved tools (`prism.tools`)**: `search(query)`, `info(name)`, `save({ name, description, source, scopes? })`, `run(name, args)`.
- **Zero-secret credential proxy (`prism.fetch`)**: `prism.fetch(integration, url, init?)` routes outbound credentialed requests through `POST /v1/proxy/fetch` so scripts never see raw secrets.
- **Cross-agent memory (`prism.memory`)**: `search(query)`, `get(id)`, `save(input)` for shared verify-first memory.

## Testing

```bash
cd sdk && bun test
```
