# Tatrman

**Tatrman** ("table transformation manager") is the home of the **TTR** language family and its open toolchain:

- **TTR-M**, the modeling language: database, entity-relation, multidimensional and conceptual models, with packages,
  graphs and bindings.
- **TTR-P**, the processing language: dataflow recipes over TTR-M models, compiled to SQL or Polars and to
  orchestration files. Fragment dialects TTR-SQL and TTR-pandas; natural-language surface TTR-B.

This repository holds the grammars (`packages/grammar/src/TTR.g4` is the canonical one), the TypeScript, Kotlin and
Python parsers generated from it, the semantic engines, the model loader and exporters, the translator and the plan
wire format, the emit plugins, the language servers, the VS Code and IntelliJ extensions and the command-line tools.
Sample projects are under `samples/`.

## Part of the Tatrman ecosystem

> The **Tatrman Platform** is the Tatrman Server, Kantheon and the Tatrman Studio. The language, the contracts and an
> engine that answers through the LLM are open source under Apache-2.0 (`ttr-core`, `ttr-server`). The
> commercial modules of the Server, the Kantheon personas and the Studio are closed source; the Golem, Iris, Kleio and
> Studio Free are free to run.

Tatrman is built on one conviction: **use the LLM for what it is good at — understanding intent — and make
everything between intent and data deterministic.** Models carry the semantics machine-readably; an agent structures
a question over the modeled entities, never over physical tables; translation, row-level security and execution are
deterministic and auditable. The runtime that serves modeled data this way is
[`ttr-server`](https://github.com/Collite/ttr-server). The Studio builds on this repository's open formats and on the
packages `@tatrman/lsp`, `@tatrman/parser`, `@tatrman/tokens` and `@tatrman/edit`; see
[TRADEMARKS.md](TRADEMARKS.md) for Studio Free.

## Documentation

- The engineering site of this repository: [`docs/index.md`](docs/index.md) — overview, architecture, how-to pages
  (build and test, run locally, CI, conformance, grammar changes, release) and reference (units, APIs,
  configuration, recipes).
- The TTR-M user manual: [`docs/manual/en/Home.md`](docs/manual/en/Home.md).
- The product site: <https://docs.tatrman.org>, built from `docs-site/`.

## Quick start

```sh
pnpm install && pnpm -r build
just test
```

Prerequisites and the per-language lanes: [Build and test](docs/how-to/build-and-test.md).

## License, governance and contributing

Tatrman is open source under the **[Apache License 2.0](LICENSE)** (see also [NOTICE](NOTICE)). "Tatrman" is a
trademark of Collite; see the **[Trademark Policy](TRADEMARKS.md)**.

- **[CONTRIBUTING.md](CONTRIBUTING.md)** — how to contribute (DCO sign-off, edges and core).
- **[GOVERNANCE.md](GOVERNANCE.md)** — the steward model and the RFC process.
- **[SECURITY.md](SECURITY.md)** — report a vulnerability privately.
- **[CODE_OF_CONDUCT.md](CODE_OF_CONDUCT.md)** — Contributor Covenant 2.1.
