# Prism

Prism connects device clients, host agents and the worker. Use
[the component map](docs/architecture/primitives.yaml) to find the owner.
For changes across clients and workers check [the API](docs/prism-api.md).

- Before a design change consult the relevant [principles](docs/principles/index.md)
  and [decisions](docs/decisions/index.md). For agent integration read the
  [platform proposal](docs/proposals/agent-platform.md).
- Add or reshape a primitive or decision together with its docs and the
  component map. Run `python3 scripts/check-primitives.py` for structural edits.
- Turn recurring review findings into automated checks. Keep PRs focused.
  Include exact verification commands in the [PR template](.github/pull_request_template.md).
