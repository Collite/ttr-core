# Recipes

The `just` recipes of the root `justfile`. `just` with no argument lists them. A `module` argument takes a name
(`ttr-parser`) or a path (`packages/kotlin/ttr-parser`); a name that exists under two languages (`ttr-parser`,
`ttr-plan-proto`) needs the path form.

## Build, test, lint

| Recipe | Does |
|---|---|
| `just build [module]` | builds everything (TS, Kotlin, Python) or one module |
| `just test [module]` | tests everything or one module; the bare TS lane also runs `pnpm test:family` |
| `just lint [module]` | ESLint, ktlint and ruff, or one module |
| `just typecheck` | `pnpm -r typecheck` |
| `just build-ts`, `just test-ts`, `just lint-ts [path]` | the TypeScript lane |
| `just build-kt`, `just test-kt`, `just lint-kt [module]` | the Kotlin lane (`./gradlew build`, `test`, `ktlintCheck`) |
| `just build-py`, `just test-py`, `just lint-py [module]` | the Python lane (`uv sync`, pytest, ruff) |
| `just check` | `lint`, `test`, then `docs-check` |
| `just conformance` | the three-runtime parity suite; needs the built TS workspace |

## Docs and catalog

| Recipe | Does |
|---|---|
| `just docs-gen` | writes the generated catalog files from the code |
| `just docs-check` | fails when a generated catalog file is stale or a unit has no `docs/unit.toml`, and builds this site with `mkdocs build --strict` |

## Tools

| Recipe | Does |
|---|---|
| `just build-metadata-cli` | installs the `ttr-metadata` launcher under `packages/kotlin/ttr-metadata-cli/build/install/` |
| `just build-report-cli` | installs the `ttr-report` launcher |
| `just test-report` | the report format and CLI tests, including the distribution test |
| `just cn-hygiene <model-dir> [--format text\|json] [--fail-on error\|warning]` | the conceptual-model hygiene report (`ttr cn hygiene`) |
| `just cn-materialize <model-dir> <cn.Phase> [--dialect …] [--out <dir>]` | a phase as model text (`ttr cn materialize`) |
| `just render-types --model <model-dir> --entities <a,b> --out <pack-dir>` | JSON Schemas of the extraction types (`ttr cn render-types`) |
| `just md-hop …` | MD landings and derived warehouse roles (`ttr md hop`) |
| `just regen-grammar` | regenerates the TS parser and the TTR-M TextMate grammar |

## Release

| Recipe | Does |
|---|---|
| `just publish <what> [release] [major\|minor\|patch\|set X.Y.Z]` | tags a release and pushes the tag; see [Release](../how-to/release.md) |
