# Architecture

## Two build domains, one grammar

The TypeScript workspace (`packages/*`, pnpm) and the Kotlin build (`packages/kotlin/*`, Gradle) share no artefacts.
Both read the canonical grammar `packages/grammar/src/TTR.g4` in place; the Python package `packages/python/ttr-parser`
generates its parser from the same file. Nothing vendors a copy of the grammar. Drift between the three generated
parsers is caught by the conformance harness ([Run the conformance suites](../how-to/run-conformance.md)), not by a
sync step.

The TTR-P grammars (`TTRP.g4` and its fragment and natural-language dialects) are read only by the Kotlin TTR-P
front end.

## The TypeScript side

```mermaid
flowchart LR
  grammar --> parser --> semantics --> lsp --> vscode-ext
  md-catalog --> semantics
  sql --> semantics
  edit --> lsp
  format --> lsp
  lint --> lsp
```

- **`@tatrman/grammar`** owns `TTR.g4`, the generation scripts, the extracted property map and the canonical YAML
  schemas. No runtime logic.
- **`@tatrman/parser`** wraps the generated `antlr4ng` parser: `parseString` and `parseFile` return
  `{ ast, errors, source }`. Cross-references stay opaque strings here. Comments are kept as trivia on AST nodes, so
  the formatter, the linter and edits preserve them.
- **`@tatrman/semantics`** builds the symbol table, resolves references and validates each kind; unresolved-reference
  diagnostics come from here.
- **`@tatrman/edit`** synthesizes `WorkspaceEdit`s for structured graph operations from graphical hosts.
- **`@tatrman/lsp`** is the one language server for every host: `server-stdio` for VS Code and IntelliJ,
  `server-browser` as a Web Worker for browser hosts.
- **`ttr-modeler-vsc`** (`packages/vscode-ext`) is a thin shim: language registration, the TextMate grammar and the
  LSP client.

## The Kotlin side

```mermaid
flowchart TB
  subgraph TTRM["TTR-M toolchain"]
    ttr-parser --> ttr-writer
    ttr-parser --> ttr-semantics --> ttr-profile
    ttr-parser --> ttr-yaml --> ttr-profile --> ttr-metadata
    ttr-md-resolver --> ttr-metadata
    ttr-metadata --> ttr-snapshot
    ttr-metadata --> ttr-metadata-git
    ttr-metadata --> ttr-import --> ttr-metadata-cli
    ttr-lexicon --> ttr-lexicon-compile --> ttr-lexicon-cli
  end
  subgraph PLAN["Plan wire format and translation"]
    ttr-plan-proto --> ttr-translator
  end
  subgraph TTRP["TTR-P toolchain"]
    ttrp-frontend --> ttrp-graph --> ttrp-emit
    ttrp-emit-spi --> ttrp-emit
    ttrp-emit-spi --> plugins["ttr-emit-* plugins"]
    ttrp-emit --> ttrp-doc
    ttrp-emit --> ttrp-conform
    ttrp-emit --> ttrp-cli --> ttrp-lsp --> ttr-designer-server
  end
  ttr-metadata --> ttrp-frontend
  ttr-translator --> ttrp-emit
  ttr-metadata --> ttr-concept
  ttrp-emit --> ttr-concept
```

The edges are a simplified reading of [Units](../catalog/units.md), which lists every in-repo dependency.

- **TTR-M toolchain.** `ttr-parser` (ANTLR-generated parser and typed AST), `ttr-writer` (AST to text),
  `ttr-semantics` (resolver, symbol table, validator), `ttr-yaml` (the canonical YAML codec), `ttr-profile` (YAML
  dialect profiles) and `ttr-metadata` (the model graph, queries and world resolution). Around them: snapshots, Git
  storage, importers, the lexicon compiler and the CLIs.
- **Plan wire format.** `ttr-plan-proto` holds the protos of the plan pipeline ([APIs](../reference/apis.md));
  `ttr-translator` turns SQL islands into Calcite relational trees and back into SQL or `plan.v1`.
- **TTR-P toolchain.** `ttrp-frontend` parses, resolves and type-checks `.ttrp`; `ttrp-graph` builds and normalizes
  the dataflow graph; `ttrp-emit` lowers it to plans and assembles bundles; the emit plugins render orchestration
  files (bash, Kestra, Airflow 3, SQL jobs) and the process of a workflow behind the `ttrp-emit-spi` interface; `ttrp-cli`
  drives build, run, explain and conform; `ttrp-lsp` is the TTR-P language server.
- **Conceptual model.** `ttr-concept` validates and lowers conceptual statements and assertions to plans and E-R rows.
- **Applications.** `ttr-designer-server` (WebSocket metadata protocol and the TTR-P LSP mount for graphical hosts)
  and `ttr-md-agent` (an MCP server over the MD dot-path resolver) are runnable and not published.

## Invariants

- **Text is canonical.** A graphical host never owns model state: it sends a structured edit, the language server
  answers with a `WorkspaceEdit`, the host applies it and the server re-parses. Node positions live in the `.ttrl`
  sidecar beside each `.ttrg` file.
- **One language server across hosts.** New language features go into the parser, the semantics or the server;
  hosts stay thin.
- **The parser stays mechanical.** Resolution belongs to the semantics layer, not to the parser.
- **Source locations on every AST node.** `line` and `endLine` are 1-based, `column` and `endColumn` 0-based,
  offsets 0-based with an exclusive end. Edit synthesis depends on them.
- **Project root.** The root is the nearest directory with a `modeler.toml`; without one, the workspace folder with
  convention defaults. `.modeler/` is a build artefact and is never committed.
- **Determinism.** Emitters, exporters and archives produce byte-identical output for the same input (sorted keys,
  zero timestamps); golden tests compare bytes.
