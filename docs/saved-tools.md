# Saved tools

Saved tools are small TypeScript scripts an agent saves once and calls again
by name (docs/proposals/agent-platform.md, "Platform primitives", item 7).
Use `prism.tools` to search, inspect, save and run them, or call them through
the typed `@prism/tools` wrappers.

## Storage (`rocky-prism/src/saved_tools.rs`)

Saved tools live only in Rocky, so hosts sync them peer to peer over NetBird
even when Gitea or the cluster is down. Schema version 8 adds two replayed
tables:

- `saved_tools`: each tool's head, one row per name. A save, rollback or
  delete replaces it; a delete leaves a tombstone.
- `saved_tool_revisions`: every saved version, appended and never rewritten.

Each row holds `name`, `version`, `description`, `tags` and `scopes` (JSON
string arrays), `signature` (a TS function type), `source` (compact TS, at
most 64 KiB, no bundled dependencies), `updated_at` and `updated_by`.

`PrismClient` offers `list_saved_tools`, `get_saved_tool`,
`search_saved_tools`, `saved_tool_revisions`, `save_saved_tool`,
`rollback_saved_tool` and `delete_saved_tool`.

- **Versions only grow.** A save writes the highest version the name ever had
  plus one. A rollback copies an old revision into a new version, so one
  version number always means one content. A delete takes a version too, and
  a later save continues after it.
- **Names** are TS identifiers that start with a lowercase letter, are at most
  64 characters, and are not reserved words or `index`. Two names may not
  differ only by case, because macOS can't tell their wrapper files apart.
- **Signatures** must be balanced function types (`(…) => …`) without
  comments, template strings or a top-level `;`. They are only written into
  declaration files.
- **Concurrent saves.** Two replicas that save the same name at the same time
  can both write the same version. Reads then use the latest write.

## Wrappers (`worker/src/saved_tools.rs`)

`prism host` checks Rocky every 10 s. When the tools change, it rewrites
`~/.prism/tools/` as the read-only package `@prism/tools`. Set
`PRISM_HOST_TOOLS_DIR` to use another directory, or to `off` to turn this off.

| File | Contents |
| --- | --- |
| `<name>.ts` | `export const <name> = (args) => prism.tools.run('<name>', args)`, typed as `SavedTools['<name>']` |
| `index.d.ts` | `interface SavedTools` with every signature, plus `export declare const` for each tool |
| `index.ts` | Re-exports every wrapper |
| `package.json` | Names the package `@prism/tools` (types `index.d.ts`, code `index.ts`) |
| `.prism-tools` | Marks the directory as Prism's |

Wrappers contain the validated tool name and delegate execution to the SDK.
Wrappers for deleted tools and other stray files are removed. If the
directory already holds files and has no `.prism-tools` marker, `prism host`
leaves it alone.

## Execution

The worker and `prism host` serve the [saved tools API](prism-sdk.md#saved-tools).
A run executes the current saved version as a TypeScript module and awaits
its default export. Bun runs as the serving Prism process's OS user, so the
dev hosts allowed to invoke this API and the saved scripts they run must be trusted.
The worker image and Nix package supply Bun. Source builds use Bun from `PATH`.

The runner supplies `PRISM_URL` and an ephemeral `PRISM_TOKEN` to the bundled
`@prism/sdk`. The token works only for that run's loopback credential proxy
and only for integrations declared as `proxy:<integration>` in the tool's
`scopes`. Grant those scopes to the calling machine in the executing
server's config, for example `"tool_scopes": {"dev-host": ["proxy:issues"]}`.
Configure the corresponding `proxy_integrations` and secret on that server.
Tools can leave `scopes` empty to run without proxy access.

Runs have a 25-second Bun execution timeout and a 2 MiB JSON result limit.
Prism returns a `runId` for each execution and sends running and final
records to ClickHouse when `run_records_url` is set. The proxy records
outbound writes before sending them. Each run request launches one attempt.
