# Run the tools locally

Everything here runs from a clone after one full build ([Build and test](build-and-test.md)). The editor extensions
load workspace packages through their `dist/` entry points, so `pnpm install` alone is not enough:

```sh
pnpm install && pnpm -r build
```

## The TTR-M VS Code extension

1. Open `packages/vscode-ext` in VS Code (the folder with the extension's `package.json`, not the repo root).
2. Press **F5**. A second window, **Extension Development Host**, opens with this build loaded.
3. Open a `.ttrm` file in that window, for example from `samples/v1.1-mini/`.

To use the development build in your everyday editor, link it into the extensions folder and reload the window:

```sh
ln -s "$(pwd)/packages/vscode-ext" ~/.vscode/extensions/ttr-modeler-vsc-dev
```

After a pull: `pnpm install && pnpm -r build`, then **Developer: Reload Window**.

**Check it worked:** `pnpm --filter ttr-modeler-vsc test:smoke` boots a real VS Code and passes its cases (the first
run downloads VS Code into `packages/vscode-ext/.vscode-test/`). Detail:
[vscode-ext](../reference/units/vscode-ext.md).

## The TTR-P language server and its VS Code extension

1. Build the stdio launcher:

    ```sh
    ./gradlew :packages:kotlin:ttrp-lsp:installDist
    # packages/kotlin/ttrp-lsp/build/install/ttrp-lsp/bin/ttrp-lsp
    ```

    The launcher speaks LSP over stdin and stdout; logs go to stderr.
2. Open `packages/ttrp-vscode-ext` in VS Code and press **F5**. With the setting `ttrp.server.path` empty, the
   extension starts the `installDist` launcher from the monorepo; set it to a launcher script or `.jar` to use another
   build.

**Check it worked:** `pnpm --filter @tatrman/integration-tests exec vitest run src/ttrp-lsp-stdio.test.ts` passes
against the launcher. Detail: [ttrp-vscode-ext](../reference/units/ttrp-vscode-ext.md).

## The Designer backend

```sh
./gradlew :packages:kotlin:ttr-designer-server:run --args='--repo <model-repo> --port 7270'
```

It binds `127.0.0.1` only and serves two WebSocket endpoints: `/ttrm` (TTR-M model metadata, JSON-RPC 2.0) and
`/lsp` (the TTR-P language server). Detail: [ttr-designer-server](../reference/units/ttr-designer-server.md).

## The MD dot-path agent (MCP)

```sh
MD_AGENT_MODEL_ROOT=path/to/models MD_AGENT_DEFAULT_MODEL=md \
  ./gradlew :packages:kotlin:ttr-md-agent:run
```

It serves MCP over streamable HTTP at `http://127.0.0.1:3535/mcp`. Detail:
[ttr-md-agent](../reference/units/ttr-md-agent.md); its variables are in
[Configuration](../reference/configuration.md).

## The command-line tools

Each CLI module builds an installable distribution with `installDist`; the launcher is under
`packages/kotlin/<module>/build/install/<name>/bin/`.

| Module | Launcher | Build |
|---|---|---|
| `ttr-metadata-cli` | `ttr-metadata` | `just build-metadata-cli` |
| `ttr-report-cli` | `ttr-report` | `just build-report-cli` |
| `ttr-lexicon-cli` | `ttr-lexicon` | `./gradlew :packages:kotlin:ttr-lexicon-cli:installDist` |
| `ttrp-cli` | `ttrp-cli` | `./gradlew :packages:kotlin:ttrp-cli:installDist` |
| `ttr-concept` | `ttr` (`ttr cn …`) | `just cn-hygiene`, `just cn-materialize`, `just render-types` build and run it |
| `ttr-import-schema` | `ttr` (`ttr import-schema …`) | `./gradlew :packages:kotlin:ttr-import-schema:installDist` |
| `ttr-security-gen` | `ttr` | `./gradlew :packages:kotlin:ttr-security-gen:installDist` |
| `ttr-yaml` | `ttr-yaml-migrate` (the bridge `@tatrman/migrate` calls) | `./gradlew :packages:kotlin:ttr-yaml:installDist` |

Three modules name their launcher `ttr`; each is a separate distribution, and there is no umbrella launcher.
The `ttr-metadata` commands are documented in the manual: [Metadata loader CLI](../manual/metadata-cli.md);
`ttr-report` in [Reports](../manual/reports.md).
