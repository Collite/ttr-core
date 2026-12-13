# vscode-ext

`ttr-modeler-vsc` is the VS Code extension for TTR-M (display name "TTR Modeler", publisher `collite`, so the
Marketplace id is `collite.ttr-modeler-vsc`). It is a thin shim around the shared [lsp](lsp.md) server: it
registers the languages, ships the TextMate grammars and starts the language client. All language understanding
lives in the server. The user-facing guide is the manual page [VS Code](../../manual/en/13-vscode.md).

## What it contributes

| Language id | Files | Grammar |
|---|---|---|
| `ttr` | `.ttrm` | `syntaxes/ttrm.tmLanguage.json`, generated from `TTR.g4` |
| `ttrg` | `.ttrg` | `syntaxes/ttrg.tmLanguage.json` |
| `ttr-yaml` | YAML model files (assigned at runtime) | `syntaxes/ttr-yaml.tmLanguage.json`, reusing VS Code's YAML grammar |

Through the server: diagnostics, hover, go-to-definition, find references, workspace and document symbols,
completion, rename, formatting, code actions, code lenses and semantic highlighting.

Commands: `modeler.mdHopReport` ("TTR: md → er hop report") and `modeler.cnHygieneReport` ("TTR: Concept
hygiene report"), which preview the reports of `modeler/getMdHop` and `modeler/getCnHygiene`.

Settings:

| Setting | Default | Meaning |
|---|---|---|
| `ttr.trace.server` | `off` | Trace of the client-server traffic: `off`, `messages`, `verbose`. |
| `modeler.completion.autoImport` | `true` | Insert the import when completing a reference to an unimported symbol. |
| `modeler.completion.preselectFullyQualified` | `false` | Preselect the fully qualified name over the bare name. |
| `modeler.format.separator` | `preserve` | Property separator when formatting: `newline`, `comma` or `preserve`. |
| `modeler.format.alignKeys` | `false` | Align property values by padding keys. |
| `modeler.format.indentSpaces` | `4` | Spaces per indentation level. |
| `modeler.format.width` | `100` | Preferred maximum line width. |

The extension activates on the three languages and in a workspace that contains a `ttr.yaml`.

## YAML models

In a workspace with `ttr.yaml`, YAML documents below the nearest marker that declares a profile get the
`ttr-yaml` language; other YAML keeps its normal mode. Once the extension is active, a per-file dialect or
canonical `ttr:` header also opts a file in, and **TTR YAML** can be chosen by hand (manual choices are kept).
Diagnostics, hover, document symbols and go-to-definition point at the authored file and keys. Editing or saving
`ttr.yaml` or `ttr-profile.yaml` refreshes the model; YAML edits are coalesced after 200 ms of quiet. Rename,
completion, formatting and code actions are not available in dialect files.

## Server location

`resolveServerPath` in `src/extension.ts`:

- **Installed `.vsix`** (production mode): `dist/server/server-stdio.mjs`, a fully inlined ESM bundle of the
  server (all `@tatrman/*` packages, `antlr4ng`, `vscode-languageserver`) with the stock vocabulary in
  `dist/server/stock/`.
- **Development and tests**: `require.resolve('@tatrman/lsp/server-stdio')`, the live workspace build, so a stale
  bundle on disk never hides server changes.

The client starts the server as a separate Node process over stdio. The extension package is CommonJS (VS Code
loads `dist/extension.js` with `require()`); the server bundle is ESM, which is fine across the process
boundary.

## Develop

```sh
pnpm install
pnpm --filter "ttr-modeler-vsc..." build   # builds @tatrman/lsp and its dependencies first
```

Then open `packages/vscode-ext` in VS Code, press **F5** and open a `.ttrm` file, for example from
`samples/v1-metadata/`.

After a grammar change, `pnpm --filter ttr-modeler-vsc run regen-tmgrammar` (or `just regen-grammar`, which
also regenerates the TypeScript parser) rebuilds `syntaxes/ttrm.tmLanguage.json`.

## Test

```sh
pnpm --filter ttr-modeler-vsc test         # vitest unit tests
pnpm --filter ttr-modeler-vsc test:smoke   # real VS Code window via @vscode/test-electron
xvfb-run -a pnpm --filter ttr-modeler-vsc test:smoke   # the same on a Linux machine without a display
```

The smoke suite opens the `samples/v1-metadata/` workspace and runs five Mocha cases
(`src/test/suite/extension.smoke.test.ts`; runner `src/test/runTests.ts`). A `before` hook waits until the
server answers `workspace/symbol`.

| Case | Asserts |
|---|---|
| TC1 language detection | `er.ttrm` opens with `languageId === 'ttr'` |
| TC2 clean diagnostics | no error-severity diagnostics on the known-good sample |
| TC3 go-to-definition | a `to: er.entity.item` reference jumps to the line of `def entity item` |
| TC4 unresolved reference | inserting a relation to a missing entity yields `ttr/unresolved-reference`; the edit is reverted, the file is never saved |
| TC5 workspace symbols | a workspace symbol query `ite` returns a symbol whose name contains `item` |

The CI job `vscode-smoke` in
[`ci.yml`](https://github.com/Collite/ttr-core/blob/master/.github/workflows/ci.yml) runs the suite on every
pull request.

## Package and release

The private recipe `_build-vsix <version>` builds a self-contained `.vsix` at the version already in
`package.json`:

```sh
just _build-vsix "$(node -p "require('./packages/vscode-ext/package.json').version")"
```

It builds `@tatrman/lsp` and its dependencies, compiles the extension, bundles the extension entry with
`vscode-languageclient` inlined, bundles the server into `dist/server/server-stdio.mjs`, copies the stock
`.ttrm` files beside it, and runs `vsce package --no-dependencies`. Output:
`packages/vscode-ext/ttr-modeler-vsc-<version>.vsix`.

`just publish vscode [release] [major|minor|patch|set <version>]` bumps `version` in `package.json`, builds the
`.vsix`, commits the bump and pushes the tag `vscode/v<x.y.z>`. The workflow
[`release-extensions.yml`](https://github.com/Collite/ttr-core/blob/master/.github/workflows/release-extensions.yml)
attaches the `.vsix` to a GitHub Release for every tag; a `-RELEASE` tag also publishes it to the VS Code
Marketplace once the `VSCE_PAT` secret is set.
