# Run the CI locally

Every workflow lives in `.github/workflows/`. This page says what each one checks and the command that reproduces
it on a laptop. Prerequisites: [Build and test](build-and-test.md).

## Pull-request workflows

### `ci.yml` — on every push and pull request to `master`, nightly, and by hand

| Job | Checks | Reproduce |
|---|---|---|
| `ci` | build, test and lint every TS package; the family publish specs; the two TextMate grammars match their generators | `pnpm install --frozen-lockfile && pnpm -r build && pnpm -r test && pnpm test:family && pnpm -r lint`, then `cd packages/vscode-ext && pnpm run regen-tmgrammar && git diff --exit-code syntaxes/` (the same in `packages/ttrp-vscode-ext`) |
| `grammar-consumer-smoke` | the packed `@tatrman/grammar` installs and works in a throwaway consumer | `node scripts/grammar-consumer-smoke.mjs` |
| `canonical-schema-drift` | the committed canonical YAML schemas match their generator | `node packages/grammar/scripts/generate-canonical-schemas.mjs --check` |
| `edit-consumer-smoke` | the packed `@tatrman/edit` works in a throwaway consumer | `node scripts/edit-consumer-smoke.mjs` |
| `vscode-smoke` | the VS Code extension starts and serves the language in a real VS Code | `pnpm --filter "ttr-modeler-vsc..." build && xvfb-run -a pnpm --filter ttr-modeler-vsc test:smoke` (drop `xvfb-run -a` on a desktop) |
| `kotlin` | build and test every Kotlin module | `pnpm --filter @tatrman/grammar prebuild && ./gradlew build` |
| `import-schema-determinism` | the import-schema golden outputs are byte-stable | `./gradlew :packages:kotlin:ttr-import-schema:test` |
| `import-schema-component` | nightly and by hand only: the JDBC edge against real databases (Testcontainers) | `./gradlew :packages:kotlin:ttr-import-schema:componentTest` (needs Docker) |
| `dco` | every commit of the pull request has a `Signed-off-by:` line | commit with `git commit -s` |
| `spdx` | every tracked source file carries the Apache-2.0 SPDX header | `bash scripts/check-spdx.sh` (fix with `./scripts/add-spdx.sh`) |
| `persona-gate` | no retired product name appears in publishable Kotlin or Python sources | the `grep` in the job's `run:` block |
| `docs-site` | the public product site (`docs-site/`) builds strictly and relative-links nothing in the repo's `docs/` | `pip install -r docs-site/requirements.txt && (cd docs-site && mkdocs build --strict) && bash scripts/check-docs-site-boundary.sh` |
| `docs-check` | the generator's specs; the generated catalog is current; this site builds strictly | `python3 -m unittest discover -s scripts/tests -p 'test_catalog_gen.py'` and `just docs-check` |
| `ttrp-lsp` | the TTR-P language server, its stdio contract and the TTR-P VS Code extension | `./gradlew :packages:kotlin:ttrp-lsp:test :packages:kotlin:ttrp-lsp:installDist && pnpm --filter @tatrman/integration-tests exec vitest run src/ttrp-lsp-stdio.test.ts && pnpm --filter @tatrman/ttrp-vscode-ext build && pnpm --filter @tatrman/ttrp-vscode-ext test` |

### `conformance.yml` — on every push and pull request

The TypeScript, Kotlin and Python parsers dump the shared fixtures under `tests/conformance/fixtures/`; the diff jobs
compare the dumps byte for byte. Reproduce with `just conformance`; see [Run the conformance suites](run-conformance.md).

### `conformance-ttrp.yml` — on pull requests touching Kotlin, the grammar or the TTR-P contracts

Runs the TTR-P conformance suite, the row-write translator cases and the conceptual-model live suite against a
PostgreSQL 16 service. Reproduce with the steps in [Run the conformance suites](run-conformance.md#the-live-postgresql-suites).

### `publish-ts.yml` — also on pull requests that touch the published TS packages

A dry run of the `lsp` family lane: build, pack and consumer smoke, nothing released. Reproduce with
`pnpm test:family`.

## Release and site workflows

| Workflow | Trigger | What it does |
|---|---|---|
| `publish.yml` | tags `grammar/v*`, `ttr-parser/v*`, `ttr-semantics/v*`, `ttr-writer/v*`, `translator/v*`, `validator/v*`, `security-gen/v*` (`metadata/v*` only refuses) | publishes the Kotlin artefacts; see [Release](release.md) |
| `publish-ts.yml` | tags `ts-grammar/v*`, `lsp/v*` (`edit/v*` and `designer/v*` only refuse) | publishes the npm packages |
| `publish-python.yml` | tags `python/v*`, `python-plan/v*` | publishes the two wheels to PyPI, only for `-RELEASE` tags |
| `release-extensions.yml` | tags `vscode/v*`, `intellij/v*` | builds the editor extensions, attaches them to a GitHub Release, and publishes `-RELEASE` tags to the marketplaces |
| `docs-publish.yml` | push to `master` touching `docs-site/` | deploys the public product site |
| `ttrp-check.yml` | `workflow_call` from another repository | checks committed TTR-P recipes with a published `ttrp-cli` version |
| `validate-central-token.yml` | by hand | probes the Maven Central credentials |

## How to check it worked

A local run of each command above exits 0. On GitHub the pull request shows every job green.
