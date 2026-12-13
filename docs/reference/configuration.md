# Configuration

Environment variables read by the shipped code (test-only switches are in
[Run the conformance suites](../how-to/run-conformance.md)). Libraries read none; the variables belong to the
applications and command-line tools below.

## `ttr-md-agent`

`MD_AGENT_HOST`, `MD_AGENT_PORT`, `MD_AGENT_MODEL_ROOT` and `MD_AGENT_DEFAULT_MODEL`: see the unit page
[ttr-md-agent](units/ttr-md-agent.md#run).

## `ttrp-cli`

| Variable | Read by | Meaning |
|---|---|---|
| `TTR_CONN_<NAME>` | `conform` | connection URLs, one per engine or connection name (for example `TTR_CONN_ERP_PG=postgresql://…`), passed to the bundles the conformance runner invokes; emitted `run.sh` bundles read the same variables |
| `TTR_METADATA_TOKEN` | `fetch` | bearer token for the metadata server, when the manifest names none |
| `TTR_DEPLOY_TOKEN` | `deploy` | bearer token for the deploy door, when `--token` is not given |
| `TTR_BEARER` | `emit --deploy` | the engine bearer; `--token-env <variable>` names another variable |

Source: `packages/kotlin/ttrp-cli/src/main/kotlin/org/tatrman/ttrp/cli/`.

## `ttrp-conform`

| Variable | Meaning |
|---|---|
| `TTRP_CONFORM_POLARS` | `1` runs the Polars path of a recipe |
| `TTRP_PYTHON` | the Python interpreter for the Polars path (default `python3`); setting it also turns the path on |

## Variables named on the command line

These tools read a variable whose name you pass, so no secret appears in the command:

| Tool | Option |
|---|---|
| `ttr import-schema` | `--password-env <variable>`: the database password |
| `ttr-metadata snapshot` | `--token-env <variable>`: the OpenMetadata bearer token |
| `ttrp-cli emit --deploy` | `--token-env <variable>`: the engine bearer |

## Other

| Variable | Tool | Meaning |
|---|---|---|
| `SOURCE_DATE_EPOCH` | `ttr-lexicon build` | the build time stamped into the archive (default `0`, for reproducible output) |
| `TTR_YAML_BRIDGE` | `modeler-migrate` (`@tatrman/migrate`) | default for `--bridge`: the `ttr-yaml-migrate` launcher |

The TTR-P VS Code extension reads VS Code settings, not variables: `ttrp.server.path`, `ttrp.trace.server`,
`ttrp.literateRecipes.glob` and the `ttrp.assist.*` settings (`packages/ttrp-vscode-ext/package.json`).
