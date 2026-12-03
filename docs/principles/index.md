# Engineering Principles

Short, durable rules for how we build Prism. Keep each rule crisp and prefer mechanical checks over prose.

| Principle | Rule of thumb |
| --- | --- |
| **Vendor-agnostic platform** | No provider-named types, branches, or handlers in core platform code; express differences as generic config/presets ([ADR 0001](../decisions/0001-vendor-agnostic-platform.md)). |
| **Mechanical enforcement over prose** | If a mistake or review comment repeats twice, encode it in a lint rule, type, test, or check script (`scripts/check-primitives.py`) rather than adding a paragraph to `AGENTS.md`. |
| **Keep agent context lean** | Keep `AGENTS.md` small and navigable; link to focused docs loaded only when needed. |
| **Normalized source of truth** | Do not add a second store or cache for a fact that already has an authoritative record in Rocky or Git. |
| **Cleanup after migrations** | Delete old lanes, flags, and shims in the same change when safe; otherwise record what to delete in the PR's `Cleanup` field. |
| **Two-way vs one-way doors** | Ship two-way doors fast; spend review energy on one-way doors (stored Rocky shapes, public contracts, destructive migrations). |
| **Fail loudly at the right layer** | Never swallow errors so a partial or silent failure continues. |
