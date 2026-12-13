# ttrp-vscode-ext

`@tatrman/ttrp-vscode-ext` is the VS Code extension for TTR-P, the Tatrman processing language (private package,
display name "TTR-P", publisher `collite`). It gives live diagnostics, hover with types and er provenance,
go-to-definition, SSA-aware rename, formatting, and Build, Run and Explain commands. All of it comes from the
Kotlin language server `packages/kotlin/ttrp-lsp`, which the extension starts as a JVM process over stdio.

It is a separate extension from [vscode-ext](vscode-ext.md) (TTR-M) because the TTR-M extension runs a Node
server while this one runs a JVM process with its own lifecycle, settings and packaging; the two languages
version and ship separately.

## Languages

| Language id | Files | Grammar |
|---|---|---|
| `ttrp` | `.ttrp` | `syntaxes/ttrp.tmLanguage.json`, generated from `packages/grammar/src/TTRP.g4` |
| `ttr-sql` | `*.ttr.sql` | `syntaxes/ttr-sql.tmLanguage.json`, a hand-written wrapper over `source.sql` |
| `ttr-pandas` | `*.ttr.py` | `syntaxes/ttr-pandas.tmLanguage.json`, a hand-written wrapper over `source.python` |
| `ttrb`, `ttrb-cs` | `.ttrb`, `.ttrb-cs` | none |
| `ttrl` | `.ttrl` | none |

Regenerate the TTR-P TextMate grammar with `pnpm --filter @tatrman/ttrp-vscode-ext run regen-tmgrammar`; CI
fails when the committed `syntaxes/ttrp.tmLanguage.json` differs from the generated one.

## Run it in development

1. Build the server launcher: `./gradlew :packages:kotlin:ttrp-lsp:installDist`
2. Build the extension: `pnpm --filter @tatrman/ttrp-vscode-ext build`
3. Open `packages/ttrp-vscode-ext` in VS Code and press **F5** (Extension Development Host).
4. Open a `.ttrp` file. Diagnostics appear and update as you edit; **Format Document** reflows chains and leaves
   the inside of `"""sql` blocks byte-identical.

The extension looks for the server in this order (`resolveServerExecutable` in `src/extension.ts`):

1. the `ttrp.server.path` setting: a launcher script, or a `.jar` started with `java -jar`;
2. the bundled server under `dist/server/bin/` in a packaged `.vsix` (copied there by
   `pnpm run bundle-server` from the `installDist` tree);
3. the `installDist` launcher in the repo, `packages/kotlin/ttrp-lsp/build/install/ttrp-lsp/bin/`.

If none exists, activation fails with a message that names the Gradle command. Format on save uses the standard
`editor.formatOnSave`; the server returns no edits when the file is already canonical.

## Commands

| Command | Title | LSP request |
|---|---|---|
| `ttrp.build` | TTR-P: Build Bundle | `ttrp/transpile` |
| `ttrp.run` | TTR-P: Run | `ttrp/run` |
| `ttrp.explain` | TTR-P: Explain | `ttrp/explain` |
| `ttrp.assist.generate` | TTR-P: Generate with Assist | `ttrp/authoringContext`, then `ttrp/validate` per round |
| `ttrp.assist.setApiKey` | TTR-P: Set Assist API Key | none; stores the key in VS Code SecretStorage |

The assist is a reference host loop: generate, validate, repair. The model is called by the extension, never by
the language server; generated text is never applied without confirmation.

## Settings

| Setting | Default | Meaning |
|---|---|---|
| `ttrp.server.path` | `""` | Launcher script or `.jar` of the TTR-P server; empty uses the bundled or `installDist` server. |
| `ttrp.trace.server` | `off` | JSON-RPC trace: `off`, `messages`, `verbose`. |
| `ttrp.literateRecipes.glob` | `**/recipes/**/*.md` | Markdown recipe files sent to the server. |
| `ttrp.assist.endpoint` | `mock:` | `mock:` is a deterministic offline provider; otherwise an HTTPS URL the extension POSTs to. |
| `ttrp.assist.model` | `""` | Model id passed to the endpoint. |
| `ttrp.assist.maxRepairs` | `3` | Rounds of generate, validate, repair before the assist gives up. |
| `ttrp.assist.dumpCandidatesDir` | `""` | When set, each applied candidate is also written to `<dir>/<corpus-id>.ttrp`. |

## Literate recipes

Markdown files take part only when they match `ttrp.literateRecipes.glob`. The extension activates for a
workspace that contains such recipes, for a TTR-P file or for a TTR-P command; a custom glob outside `recipes/`
activates only through a `.ttrp` file or a command, and the window must be reloaded after the setting changes.
Diagnostics, code lenses, completion and recipe parameter hover work in Markdown. Rename refuses there, and
definition and checker hover stay off until source navigation is mapped through the generated `.ttrd`
([ttr-core#282](https://github.com/Collite/ttr-core/issues/282)). The manual page
[Literate recipes](../../manual/en/literate-recipes.md) describes the format.

## Test

```sh
pnpm --filter @tatrman/ttrp-vscode-ext test
```

The CI job `ttrp-lsp` runs the server tests, `installDist`, the stdio integration suite
(`tests/integration/src/ttrp-lsp-stdio.test.ts`), then builds and tests this extension. The package is not
published.
