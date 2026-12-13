# lsp

`@tatrman/lsp` is the one language server for TTR-M. The VS Code extension and the IntelliJ plugin run it as a
Node process over stdio; the Tatrman Studio runs it as a browser Web Worker. All language features live here
(with [parser](parser.md), [semantics](semantics.md) and [edit](edit.md)); the hosts stay thin.

## Entry points

| Source | Built file | Transport | Used by |
|---|---|---|---|
| `src/server-stdio.ts` | `dist/server-stdio.js` (export `@tatrman/lsp/server-stdio`) | stdio | [vscode-ext](vscode-ext.md) in development, [intellij-plugin](intellij-plugin.md) and the packaged `.vsix` through a fully inlined bundle |
| `src/server-browser.ts` | `dist/server-browser.js`, copied to `dist/browser.worker.js` (exports `@tatrman/lsp/browser`, `@tatrman/lsp/browser.worker.js`) | Web Worker messages | the Studio |
| `src/server.ts` | `dist/server.js` (export `@tatrman/lsp/server`) | any connection | `createServerConnection(connection, options)`, shared by both entries and by the integration tests |

The stdio entry adds the desktop-only parts: the SQL parsers from `@tatrman/sql`, disk access through
`@tatrman/semantics/node-only`, and the YAML workspace loader. The browser entry keeps layouts in an in-memory
store keyed by project root and expects the host to supply `modeler.toml` through `modeler/setProjectRoot`.

## Build and test

```sh
pnpm --filter @tatrman/lsp... build   # prebuild (layout validator), tsc, both esbuild bundles, dist/package
pnpm --filter @tatrman/lsp test
```

End-to-end LSP tests live in the `tests/integration` workspace member: `pnpm --filter @tatrman/integration-tests test`.

`@tatrman/lsp` is released with `@tatrman/{parser,tokens,edit}` at one version under the `lsp/v*` tag
(`just publish lsp set <version>`): a bare tag makes an internal GitHub release, `-RELEASE` also publishes to
public npm.

## Standard LSP features

Advertised in the `initialize` result (`src/server.ts`):

| Capability | Notes |
|---|---|
| Text document sync | open/close, full content on change |
| `textDocument/definition`, `textDocument/references`, `textDocument/hover` | |
| `workspace/symbol`, `textDocument/documentSymbol` | |
| `textDocument/completion` | trigger character `.`; `resolveProvider: true` is advertised |
| `textDocument/rename` | with `prepareRename` |
| `textDocument/formatting` | |
| `textDocument/codeAction` | kinds `quickfix`, `refactor.extract` |
| `textDocument/codeLens` | no resolve |
| `textDocument/semanticTokens/full` | token types `namespace, type, class, property, string, number, comment, keyword, variable, packageName, importedSymbol, localSymbol, unimportedReference, operator, parameter`; modifiers `declaration, readonly, deprecated` |
| `textDocument/publishDiagnostics` | on every change |
| `workspace/didChangeWatchedFiles` | keeps `.ttrm`, YAML model files, `.ttrlint.toml` and `model/tests/*.mjs` in sync with the disk |

## Custom requests

The server registers 23 `modeler/*` requests with `connection.onRequest` in `src/server.ts`. The parameter and
result types are exported from `src/index.ts` (`ModelGraph`, `SymbolDetail`, `LayoutFile`,
`ModelerEditParams`, `ListSymbolsParams`, …). The [request manual](../../manual/lsp-requests.md) covers
project roots, schema subjects, symbol pages, layouts and structured authoring in detail.

| Request | Parameters | What it does |
|---|---|---|
| `modeler/setProjectRoot` | `projectRoot`, `manifest?`, `deferDiagnostics?` | Sets the project root (needed by hosts without a workspace folder), loads `modeler.toml` (or the text the host passes), reindexes and returns `{ ok, projectRoot, manifest }`. |
| `modeler/getProjectInfo` | `textDocument.uri` | The resolved manifest plus `root`, `ttrFileCount`, the package graph (`packages` with dependencies and dependents) and the subject areas with member counts. |
| `modeler/listSchemaSubjects` | none | The models that have objects (`er`, `db`, `md`, `cnc`) with object and package counts. |
| `modeler/getModelGraph` | `textDocument.uri`, `schema` (`db`, `er`, `md`, `cnc`), `preferredLanguage?` | Nodes and edges of one model across the project; other schema codes return an empty graph. |
| `modeler/listGraphs` | `projectRoot` | The `.ttrg` graph files of the project with their metadata. |
| `modeler/getGraph` | `uri`, `preferredLanguage?` | One `.ttrg` graph with its objects and layout. |
| `modeler/getPackageGraph` | none | The package dependency graph. |
| `modeler/getBindings` | `preferredLanguage?` | The er-to-db binding map, keyed by the same qnames as the er and db graphs. |
| `modeler/getSymbolDetail` | `qname` | Detail of one symbol, with `referencedBy` (the qnames of the referring definitions); `null` when not found. |
| `modeler/listSymbols` | `kind?`, `kinds?`, `package?`, `includeMembers?`, `limit?` (default 500), `cursor?` | One page of `{ symbols, total, nextCursor? }`; a cursor from an older symbol generation is refused as stale. |
| `modeler/getLayout` | `graphUri?` or `projectRoot?` | The layout (`LayoutFile`) from a `.ttrg` file's in-file layout block, or from the host's layout store; empty when there is none. |
| `modeler/setLayout` | `graphUri?` or `projectRoot?`, `layout` | For a `.ttrg`, returns a `WorkspaceEdit` that writes the layout block; for a project root, stores the layout in the host's layout store. |
| `modeler/exportLayout` | `graphUri?` or `projectRoot?` | Returns the layout, as `modeler/getLayout` does. |
| `modeler/addObjectToGraph` | `uri`, `qname`, `autoImport` | A `WorkspaceEdit` that adds an object to a `.ttrg`, with an import when `autoImport` is set. |
| `modeler/removeObjectFromGraph` | `uri`, `qname`, `pruneUnusedImport` | A `WorkspaceEdit` that removes an object from a `.ttrg`. |
| `modeler/createGraph` | `uri` (must end in `.ttrg`), `name`, `schema`, `packages`, `objects`, `description?`, `tags?` | A `WorkspaceEdit` that creates a graph file. |
| `modeler/edit` | `op`, `args`, `dryRun?` | Runs one [edit](edit.md) operation, applies it to the server's cache unless `dryRun`, and returns the edit, `touched` and post-edit diagnostics, or a refusal. The host still applies the edit to its own files. |
| `modeler/applyWorkspaceEdit` | `edit`, `dryRun?` | Applies a host-made `WorkspaceEdit` to the server's cache and returns `touched` and diagnostics. |
| `modeler/applyGraphEdit` | `nodeRef`, `text`, `dryRun?` (or `op: 'set-source'`, `args`) | Deprecated alias of `modeler/edit` with `op: 'set-source'`; responses add `deprecated: 'modeler/edit'`. |
| `modeler/reloadLintConfig` | none | Rereads `.ttrlint.toml`, republishes diagnostics and returns `{ reloaded: true }`. |
| `modeler/getCnHygiene` | none | The conceptual-model hygiene report over the project, as data and as markdown. |
| `modeler/getMdHop` | none | The md-to-er hop report (each md element's er target, derived table roles, issues), as data and as markdown. |
| `modeler/yamlLanguage` | `uri`, `text` | Whether a YAML document is a TTR model: returns `ttr-yaml` or `yaml`. |

## Diagnostics

Diagnostic codes have the form `ttr/<name>` (syntax and semantics), plus `ys/*` and `xm/*` from YAML model
files and `lsp/manifest-missing`, `lsp/manifest-invalid` for `modeler.toml`. Examples: `ttr/parse-error`,
`ttr/parse-recovery-info`, `ttr/unresolved-reference`, `ttr/duplicate-definition`,
`ttr/required-property-missing`, `ttr/invalid-type`, `ttr/entity-attribute-not-found`,
`ttr/primary-key-column-not-found`. The codes are defined in
[`packages/parser/src/diagnostics.ts`](https://github.com/Collite/ttr-core/blob/master/packages/parser/src/diagnostics.ts),
the semantics package and the lint rule registry
[`packages/lint/src/registry.ts`](https://github.com/Collite/ttr-core/blob/master/packages/lint/src/registry.ts).

## YAML model workspaces

The desktop server reads `.yaml` and `.yml` files below the nearest `ttr.yaml` that declares a profile and a
grammar, or with a per-file `ttr:` header. It runs the TypeScript profile engine ([profile](profile.md)) before
indexing. Hover, symbols, definition targets and diagnostics point at the authored YAML. Closed YAML files take
part in cross-file resolution; open buffers win over the disk; changes to `ttr.yaml` or `ttr-profile.yaml`
rebuild the YAML index, debounced by 200 ms. Unmarked YAML is ignored. Dialect files are read-only for TTR
editing: completion, rename, formatting and code actions are not available in them.

For diagnostics on the command line, the private `@tatrman/lint` package has the `modeler-lint` CLI:
`modeler-lint <workspace> --profile` (nearest marker or header) or `--profile ./ttr-profile.yaml` (an explicit
profile); `--format json` keeps the `ys/*` and `xm/*` codes beside the `ttr/*` ones; `--fix` edits native TTR
files only.
