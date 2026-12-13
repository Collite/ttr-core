# CLAUDE.md

Guidance for Claude Code (claude.ai/code) and other coding agents working in this repository. Facts that the
engineering site holds are linked, not repeated: start at [`docs/index.md`](docs/index.md).

## Project

**Tatrman** is the TTR language family: **TTR-M** (modeling; `.ttrm`, `.ttrg`, the `.ttrl` view-state sidecar) and
**TTR-P** (processing; `.ttrp`, literate recipes in Markdown, fragments `.ttr.sql` / `.ttr.py`, natural-language
surface TTR-B). This repository is editor and compiler tooling: grammars, parsers, semantics, the model loader, the
translator and plan wire format, emit plugins, language servers, editor extensions and CLIs. A compile is a pure
function of local, cached inputs; nothing here calls a runtime service mid-compile.

- What the repo is and how the units fit: [`docs/overview/index.md`](docs/overview/index.md).
- Architecture, build domains and invariants: [`docs/overview/architecture.md`](docs/overview/architecture.md).
- Every unit with its type and dependencies (generated): [`docs/catalog/units.md`](docs/catalog/units.md).

## Commands

- Build, test, lint: [`docs/how-to/build-and-test.md`](docs/how-to/build-and-test.md) — `just build|test|lint
  [module]`, `just check` before a pull request.
- One TS package: `pnpm --filter @tatrman/<pkg> test`; one test: `pnpm --filter @tatrman/<pkg> test -- <pattern>`.
- One Kotlin module: `./gradlew :packages:kotlin:<module>:test`.
- Grammar changes: [`docs/how-to/change-the-grammar.md`](docs/how-to/change-the-grammar.md). `TTR.g4` is never
  copied anywhere; the TS, Kotlin and Python parsers generate from it, and `just conformance` keeps them in step.
- Releases: [`docs/how-to/release.md`](docs/how-to/release.md) (`just publish …`, tag-driven; never cut a release
  unless asked).
- After adding or renaming a unit: `just docs-gen`, and commit the generated files.

## Rules that are easy to break

- **Text is canonical.** Graphical hosts send structured edits; the LSP answers with `WorkspaceEdit`s.
- **One LSP across hosts.** Language features go into `parser` / `semantics` / `lsp`; hosts stay thin.
- **The parser stays mechanical.** Resolution belongs to `@tatrman/semantics`.
- **`SourceLocation` is ANTLR-style.** `line`/`endLine` 1-based, `column`/`endColumn` 0-based, offsets 0-based with
  an exclusive end. For multi-token spans, `endColumn = stopToken.column + stopTokenLength`, not
  `startColumn + spanLength`.
- **`vscode-languageserver` deep import.** Under Node16 resolution use
  `import { createConnection, ProposedFeatures } from 'vscode-languageserver/lib/node/main.js'` in sources; tests may
  use `'vscode-languageserver/node'`. Never silence overload errors with `as any`.
- **Dot-path tokenizing.** In `TTRP.g4` a dot followed by a non-digit is always a `DOT`, never a decimal point
  (`INT DOT INT` composes a float in the parser). Any grammar edit keeps that invariant; `ttrp-frontend`'s
  `float-path.cases` guards it.
- **ESM everywhere.** Packages are `"type": "module"`; relative TS imports carry `.js`. ESLint forbids `any` outside
  `generated/**`.
- **Generated folders** (`packages/*/src/generated/`, Python `_generated/`) are gitignored; never hand-edit them.
- **Cross-package LSP tests** go into `tests/integration/` (the paired-connection harness there), not into a
  package's `src/__tests__/`.
- **Public repository.** No internal hostnames, private repository paths, client data, personal data or secrets in
  any file. New examples use the Hartland US sample world.
- **Commits** are signed off (`git commit -s`, DCO) and every source file carries the SPDX header
  (`bash scripts/check-spdx.sh`).
