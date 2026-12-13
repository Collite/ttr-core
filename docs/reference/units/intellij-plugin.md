# intellij-plugin

The IntelliJ IDEA plugin for TTR. It gives `.ttrm` and `.ttrg` files the same editor features as the VS Code
extension (highlighting, diagnostics, go-to-definition, find usages, hover, completion, rename). The plugin is a
thin host: it starts the shared `@tatrman/lsp` server over stdio through
[LSP4IJ](https://github.com/redhat-developer/lsp4ij) and owns no language logic. See [lsp](lsp.md) for the
server.

## Facts

| Item | Value | Where |
|---|---|---|
| Plugin id | `org.tatrman.modeler.intellij` | `src/main/resources/META-INF/plugin.xml` |
| Display name | TTR Modeler | `gradle.properties` `pluginName` |
| Version | `pluginVersion` | `gradle.properties` |
| IDE baseline | IntelliJ IDEA 2024.2 (`sinceBuild` 242), no upper bound; built against IDEA Community | `gradle.properties`, `build.gradle.kts` |
| Plugin dependencies | LSP4IJ (`lsp4ijVersion`, Marketplace), bundled TextMate plugin | `gradle.properties`, `build.gradle.kts` |
| Build tooling | IntelliJ Platform Gradle Plugin 2.16.0, Kotlin 2.0.21, JVM toolchain 17 | `build.gradle.kts` |
| Runtime requirement | Node.js 20 or newer on `PATH`, or a configured Node path | `NodeResolver.kt` |

The plugin is a standalone Gradle build with its own wrapper (`intellij-plugin/gradlew`), separate from the
repo's pnpm workspace and the `packages/kotlin/*` Gradle build.

## How it works

- `.ttrm` maps to LSP language id `ttr`, `.ttrg` to `ttrg`, by file-name pattern and without a native IntelliJ
  language, so TextMate coloring stays in place.
- The plugin ships the same fully inlined server bundle as the `.vsix` (`server/server-stdio.mjs` plus
  `server/stock/*.ttrm`) and the two TextMate grammars (`ttrm.tmLanguage.json`, `ttrg.tmLanguage.json`, taken
  from `packages/vscode-ext/syntaxes/`). Both are unpacked in the plugin home, not inside the jar: `node` runs the
  `.mjs` from disk and the TextMate engine reads the grammars from a directory.
- `src/main/resources/server/` and `src/main/resources/textmate/` are build outputs and are gitignored.

## Settings

*Settings → Languages & Frameworks → TTR Modeler*, stored in `ttr-modeler.xml` (`TtrSettings.kt`):

| Setting | Default | Meaning |
|---|---|---|
| Node path | blank | Blank finds `node` on `PATH`. |
| Server path override | blank | Blank uses the bundled server. |
| Trace level | `off` | `off`, `messages` or `verbose`; mapped onto LSP4IJ's own server trace. |

## Build

Build order matters. The server bundle is made by esbuild, not by Gradle, and the Gradle task `copyLspBundle`
fails fast when `src/main/resources/server/server-stdio.mjs` is missing. The private recipe `_build-intellij`
in the root `justfile` runs the steps in order; run it from the repo root:

```sh
just _build-intellij
```

The manual equivalent:

```sh
pnpm --filter @tatrman/lsp... build
just _bundle-lsp-server intellij-plugin/src/main/resources/server
cd intellij-plugin && ./gradlew buildPlugin
```

Output: `intellij-plugin/build/distributions/intellij-plugin-<version>.zip`.

There is no `just intellij` recipe, although the `copyLspBundle` error message in `build.gradle.kts` and a
comment in `.gitignore` still name it.

## Other tasks

Run these from the repo root after the server bundle exists:

| Command | Purpose |
|---|---|
| `./intellij-plugin/gradlew --project-dir intellij-plugin runIde` | Start a sandbox IDEA with the plugin and LSP4IJ (needs a desktop). |
| `./intellij-plugin/gradlew --project-dir intellij-plugin verifyPlugin` | Run the Plugin Verifier against the supported IDE range. |
| `./intellij-plugin/gradlew --project-dir intellij-plugin test` | Run the Kotest and platform-fixture tests. |

## Release

`just publish intellij [release] [major|minor|patch|set <version>]` bumps `pluginVersion` in
`gradle.properties`, builds through `_build-intellij`, commits the bump and pushes the tag
`intellij/v<x.y.z>`. The workflow
[`release-extensions.yml`](https://github.com/Collite/ttr-core/blob/master/.github/workflows/release-extensions.yml)
attaches the `.zip` to a GitHub Release for every tag; a `-RELEASE` tag also publishes to the JetBrains
Marketplace, once the Marketplace token and signing secrets are set.
