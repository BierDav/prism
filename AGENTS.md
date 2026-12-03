# AGENTS.md

Lean entrypoint for agents working in **Prism**. Keep this file short; put durable rules in modular docs and prefer mechanical checks over prose.

## Key Maps

- **Principles:** [docs/principles/index.md](docs/principles/index.md) — short, durable engineering rules (open only the principle relevant to your task).
- **Primitives map:** [docs/architecture/primitives.yaml](docs/architecture/primitives.yaml) — taxonomy of Prism's code roots, docs, and ADRs. Validate after structural changes with `python3 scripts/check-primitives.py`.
- **Decision records (ADRs):** [docs/decisions/index.md](docs/decisions/index.md).
- **Platform proposal:** [docs/proposals/agent-platform.md](docs/proposals/agent-platform.md).

## Working Agreements

- **Mechanical enforcement over prose:** if a review comment repeats twice, encode it as a lint/type/test/script check instead of adding another paragraph here.
- **Keep PRs focused and verified:** include the exact commands you ran in the PR description (see [.github/pull_request_template.md](.github/pull_request_template.md)).
- **Update docs & `primitives.yaml` in the same PR** when adding, removing, or reshaping a primitive or ADR.
