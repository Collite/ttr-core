# What ttr-core is

ttr-core is the home of the **TTR language family** and its open toolchain (Apache-2.0):

- **TTR-M**, the modeling language: models of databases, entities and relations, multidimensional (MD) and
  conceptual (cn) layers, with packages, graphs and bindings between the layers. Files: `.ttrm`, `.ttrg`, with the
  `.ttrl` view-state sidecar.
- **TTR-P**, the processing language: dataflow recipes over TTR-M models (`.ttrp`, and literate recipes in
  Markdown), compiled to SQL or Polars and to orchestration files for several engines. SQL and pandas fragments are
  written in the dialects TTR-SQL and TTR-pandas.

The repository holds the grammars, three parsers generated from one grammar (TypeScript, Kotlin, Python), the
semantic engines, the model loader and exporters, the translator and the plan wire format, the emit plugins, two
language servers, the VS Code and IntelliJ extensions, and the command-line tools. It is editor and compiler
tooling: a compile is a pure function of local, cached inputs and never calls a service (`ttrp-cli fetch` fills the
cache beforehand).

## The units and how they fit

```mermaid
flowchart LR
  G["grammar<br/>TTR.g4 · TTRP.g4"]
  subgraph TS["TypeScript (pnpm)"]
    P[parser] --> S[semantics] --> L[lsp]
    E[edit] --> L
    L --> V[vscode-ext]
    L --> I[intellij-plugin]
  end
  subgraph KT["Kotlin (Gradle)"]
    KP[ttr-parser] --> KS[ttr-semantics] --> M[ttr-metadata]
    M --> CLI["ttr-metadata-cli · ttr-lexicon-cli · ttr-report-cli"]
    TF[ttrp-frontend] --> TG[ttrp-graph] --> TE[ttrp-emit]
    PP[ttr-plan-proto] --> TR[ttr-translator] --> TE
    TE --> EP["emit plugins"]
    TE --> TC[ttrp-cli]
    TC --> TL[ttrp-lsp] --> DS[ttr-designer-server]
    M --> TF
  end
  subgraph PY["Python (uv)"]
    PYP["ttr-parser wheel"]
    PYPP["ttr-plan-proto wheel"]
  end
  G --> P
  G --> KP
  G --> TF
  G --> PYP
  PP -.same protos.-> PYPP
```

The full list, with each unit's type, APIs and dependencies read from the code, is [Units](../catalog/units.md).
How the pieces are built and why they are cut this way: [Architecture](architecture.md).

## Where ttr-core sits in the Tatrman ecosystem

The Tatrman Platform serves modeled data to AI agents through a deterministic, governed query path: the LLM
understands intent, and everything from intent to data execution is deterministic.

- **ttr-core** (this repository, open): the languages, the formats, the translator, the language servers and the
  editor extensions.
- **[ttr-server](https://github.com/Collite/ttr-server)** (open): the runtime that loads TTR models, translates
  entity-level queries into plans with row-level security and serves them over MCP. It consumes ttr-core's
  published Maven artefacts (`org.tatrman:*`).
- The commercial modules of the Server, the personas and the Tatrman Studio are closed source; the Studio builds on
  the open packages `@tatrman/parser`, `@tatrman/tokens`, `@tatrman/edit` and `@tatrman/lsp`.

The public product documentation is published from `docs-site/` at <https://docs.tatrman.org>.
