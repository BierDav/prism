# The prism worker (worker/) and the `prism` CLI (cli/), whose admin
# commands (pair, machines) run in the worker's
# pod: `kubectl exec prism-worker-0 -- /prism machines`.
#
# Two ways to build it:
# - From source (the default target), with the repository root as the
#   context, where the cargo workspace is: tests, then the release build.
# - From prebuilt binaries (`--target prebuilt`), with a directory holding
#   `prism-worker` and `prism` as the context. CI does this: it tests and
#   builds natively on an x64 and an arm64 runner, outside Docker, with a
#   cargo cache (.github/workflows/worker.yaml).
FROM docker.io/oven/bun:1.4.4-debian@sha256:93d5032fe06d163427822dc1598f420363759bb18155c9cc90eb1be05a64a19e AS bun

FROM gcr.io/distroless/cc-debian13:nonroot@sha256:cb87acc574abe719b6e5c547384defa2f7b1f24af9605d3f618cf852495d8be2 AS runtime
COPY --from=bun /usr/local/bin/bun /usr/local/bin/bun
EXPOSE 7411 8080
ENTRYPOINT ["/prism-worker"]

FROM runtime AS prebuilt
COPY prism-worker prism /

FROM docker.io/library/rust:1.99-trixie@sha256:8a4e90c7946b74626488b1446f712c0fe0ed1a596cbd3d871684bc9c5433ae07 AS chef
COPY --from=bun /usr/local/bin/bun /usr/local/bin/bun
# Rocky's bundled SQLite generates its bindings with bindgen.
RUN apt-get update && apt-get install -y --no-install-recommends libclang-dev clang \
    && rm -rf /var/lib/apt/lists/*
RUN cargo install cargo-chef --locked --version 0.1.77
WORKDIR /src
ENV LIBSQLITE3_SYS_USE_PKG_CONFIG=0
ENV CARGO_PROFILE_DEV_DEBUG=0 CARGO_INCREMENTAL=0

# The dependencies only (recipe.json: the manifests and the lockfile), so the
# layer that compiles them, Rocky and SQLite included, stays cached until
# Cargo.toml or Cargo.lock change.
FROM chef AS plan
# .dockerignore keeps the apps and build output out.
COPY . .
RUN cargo chef prepare --recipe-path recipe.json

FROM chef AS build
COPY --from=plan /src/recipe.json recipe.json
RUN cargo chef cook --locked --workspace --tests --recipe-path recipe.json \
    && cargo chef cook --locked --release -p prism-worker -p prism-cli --recipe-path recipe.json
COPY . .
RUN cargo test --locked --workspace \
    && cargo build --locked --release -p prism-worker -p prism-cli \
    && install -D target/release/prism-worker /out/prism-worker \
    && install -D target/release/prism /out/prism

FROM runtime
COPY --from=build /out/prism-worker /prism-worker
COPY --from=build /out/prism /prism
