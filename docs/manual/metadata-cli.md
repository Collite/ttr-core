# Metadata loader CLI

`ttr-metadata` loads a checkout through the same Kotlin `MetadataLoader`, `FileBasedSource` and stock vocabulary used by serving consumers. It validates cached local inputs; it makes no service calls.

Build from the ttr-core root:

```sh
just build-metadata-cli
packages/kotlin/ttr-metadata-cli/build/install/ttr-metadata/bin/ttr-metadata load /path/to/checkout --strict --json
```

A project has `modeler.toml` at its root and model documents under `model/`. The loader recursively reads `.ttrm` and legacy `.ttr` documents. Layouts and sidecars are outside this gate.

```text
ttr-metadata load <root> [--strict] [--expect-version <v>] [--json]
```

| Exit | Meaning |
|---|---|
| 0 | Loaded. Without `--strict`, recoverable model errors remain in the report. |
| 1 | Strict report has errors (including dropped files); also used for a missing `model/` directory or an unrecoverable storage/load failure in either mode. |
| 2 | `--expect-version` differs from the build-stamped module version. |
| 3 | The root has no `modeler.toml`. |
| 64 | Invalid command usage, such as an unknown flag or a missing/extra root argument. `--help` exits 0. |

Diagnostics and a summary go to stderr. `--json` writes one JSON document to stdout, including on exit 1:

```json
{"version":"0.17.5","sources":[{"path":"model/items.ttrm","objects":1}],"issues":[]}
```

`sources` lists successfully parsed input documents, with paths relative to the checkout and counts of authored top-level definitions. The built-in stock vocabulary is omitted from that file list. Each issue has `file`, `line`, `code`, `severity` and `message`; line numbers are one-based when available, `-1` when unknown. Severities are `error`, `warning` and `info`. Parse failures use `dropped-file`. Every other severity retains the category slug: `duplicate-qname`, `package-mismatch`, `semantics-invalid`, `unresolved-reference`, `ambiguous-reference`, `unimported-reference`, `wrong-file-kind`, `protected-qname`, `binding-inconsistency`, `world-malformed`, `storage-unreadable`, `parse-error`, or `other`. CLI input diagnostics additionally use `manifest-invalid`, `manifest-package-layout`, and `no-model-dir`. Duplicate messages use storage-relative locations such as `model/b.ttrm:2`. A `duplicate-qname` is an error where one package defines a name in two texts, and where a row schema is defined twice. It is a warning where one text defines any other name twice, or two packages define it: the model then has one of the two. Exits 2 and 3 print a human diagnostic without a load report.

The version comes from Gradle's `project.version`, stamped into the CLI jar during the build. A gate that checks a checkout for a deployed service builds the CLI at that service's `ttr-metadata` version:

```sh
./gradlew --no-configuration-cache -Pversion=0.17.5 :packages:kotlin:ttr-metadata-cli:installDist
packages/kotlin/ttr-metadata-cli/build/install/ttr-metadata/bin/ttr-metadata load /path/to/checkout --expect-version 0.17.5 --strict --json
```

The grammar release bundle publishes `org.tatrman:ttr-metadata-cli` at the same version as `ttr-metadata`, plus a `dist` ZIP containing `bin/ttr-metadata` and `lib/`. Internal tags publish to GitHub Packages; `-RELEASE` tags also publish to Maven Central.

Library consumers opt in with `MetadataLoader(...).load(LoadOptions(strict = true))`. `LoadResult.report` is null unless strict reporting was requested; a collected report contains `issues`, `droppedFiles`, `sources` (including source identity) and `ok`. Strict reporting detects within-source duplicates from the canonical symbol table before they disappear into source maps, using the same duplicate-definition rule as the semantic Validator. Existing `load()` callers retain their previous model and issue behavior; strict mode does not change refresh/registry swap policy.

The CLI reads `[packages].layout` from `modeler.toml` using TOML parsing. Package-declaration mismatches follow TypeScript lint policy: `"off"` suppresses them, `"flexible"` (the default) reports warnings, and `"strict"` reports errors. Malformed TOML applies the default policy and adds located `manifest-invalid` errors; strict loading fails. An unknown layout value applies the default and adds a `manifest-package-layout` warning. A missing `model/` directory returns `no-model-dir` and exit 1 in either mode.

Library callers pass this policy through `LoadOptions(strict = true, packageLayout = PackageLayout.Off)` (or `Flexible` / `Strict`). A server that loads a branch reads it from that branch's own manifest. This grading changes only the strict report: legacy `LoadResult.issues`, declared-package model construction, and serving refresh behavior remain unchanged.

## The released jar

From grammar 0.22.4, each `grammar/v<v>` GitHub release carries `ttr-metadata-cli-<v>.jar`, a self-contained jar, with `ttr-metadata-cli-<v>.jar.sha256` beside it (`sha256sum -c`). A consumer pins it like `model-validator.jar`:

```sh
java -jar ttr-metadata-cli-<v>.jar lint --root <tree> --strict --format github
java -jar ttr-metadata-cli-<v>.jar lint --codes
```

It has the same commands and exit codes as the installed distribution (`lint`, `profile check|apply`, `snapshot`, `load`, `export`). On a YAML tree it prints nothing on stderr. **Known upstream print:** on a `.ttrm` checkout with a `modeler.toml`, and for `export`, the bundled TOML reader (tomlj 1.1.1) prints four lines to stderr: `ANTLR Tool version 4.11.1 used for code generation does not match the current runtime version 4.13.2` and `ANTLR Runtime version 4.11.1 used for parser compilation does not match the current runtime version 4.13.2`, each twice. It comes from tomlj's prebuilt parser; ttr-core's own parsers are generated with 4.13.2. The print is harmless, and the result and exit code are unaffected.

## Export a model (graph.json · defs.json · cn.ttl · xmi)

Install the `ttr-metadata-cli` distribution from the grammar bundle, or build it locally:

```bash
./gradlew :packages:kotlin:ttr-metadata-cli:installDist
packages/kotlin/ttr-metadata-cli/build/install/ttr-metadata/bin/ttr-metadata export /path/to/world --format graph.json --out /tmp/model-export
```

The checkout must contain `modeler.toml` and `model/`. All formats use the same parsed definitions.
Each successful export writes its files and `.snapshot` (one version line) under `--out`.

```bash
ttr-metadata export /path/to/world --model world --format defs.json --out /tmp/definitions
ttr-metadata export /path/to/world --model cn --format ttl --profile owl --out /tmp/concepts
ttr-metadata export /path/to/world --format xmi --profile ttr-mdg/1 --out /tmp/ea
ttr-metadata export /path/to/world --format graph.json --since /tmp/previous/graph.json --out /tmp/current
ttr-metadata export /path/to/world --model cn,er --format ttr --out /tmp/ttr --tar
```

`--model` defaults to `world`; selectors are `cn`, `md`, `er`, `db`, `lexicon`, `bindings`, the binding families
`cn2md|cn2er|cn2db|md2er|md2db|er2db`, or comma-separated combinations. `--package` and `--area` scope before projection.
`--format` and `--out` are required. `graph.json`, `defs.json`, `dot`, `ttl`, `xmi` and canonical `ttr` are implemented.
Turtle profiles are `skos`, `owl`, `both` (default); XMI defaults to `ttr-mdg/1`. `yaml`, `ossie`, `uc`, `tmdl`,
`pdm`, `ldm`, `cdm` and XMI `ea-erd/1` are registered for later implementation.

Single files are named `graph.json`, `defs.json`, `model.dot`, `cn.ttl`, or `model.xmi`. TTR writes a directory tree;
`--tar` additionally writes `model.tar.gz` for a bundle. Archives contain zero timestamps. `defs.json` includes only
public connection descriptors (`id`, `database`, `schema`, `locators`) from the snapshot's `connections.toml`.
Authored `renames.yaml` contributes to graph deltas; the CLI reads the previous graph's snapshot and ids.
A delta describes removals from the whole snapshot, even when the new projection is scoped; requesting the current
snapshot yields empty arrays. For complete removal tracking, save a world `graph.json` as the previous input.

Exit codes: `0` success, `1` load/write/sidecar failure, `2` `xm/format-cannot-carry`, `3` `xm/since-unknown`,
`64` usage or a reserved `xm/format-not-built`. Cannot-carry includes MD/ER/DB/bindings/lexicon as Turtle,
lexicon as XMI, and scoped models as DOT (DOT supports `world`). Diagnostics go to stderr.
See the [TTR RDF vocabulary](../reference/rdf-vocabulary.md) and [Import a model into Enterprise Architect](../how-to/import-to-enterprise-architect.md).

## Import PowerDesigner models (`pdm/16`)

`ttr-metadata import-pdm --from <file-or-directory> --profile pdm/16 --out <directory>`
reads PowerDesigner 16 CDM/LDM/PDM models and their generation bindings. Package Codes
are lower-cased; directory input labels are relative paths, and reused labels are refused.
Duplicate relationship Codes are ordered by ObjectID: the first keeps its Code, later
ones receive `__<first-8-ObjectID-hex>` and a located warning. Repeated identities remain
errors. See the [reader fixtures and rules](https://github.com/Collite/ttr-core/blob/master/tests/conformance/readers/pdm/README.md),
including the opt-in public PD 16.7 regression (`TTR_PDM_PUBLIC_CDM` points at a local
[upstream file](https://github.com/DeytaLevel39/PowerDesigner_Docs/blob/master/src/testpdm/project.cdm),
SHA-256 `e4448550a611932e00e122c381b802a74d052c4ba3bf0c8bef0970ab12873bf5`).
The public-file test is skipped when unset; no third-party fixture is committed.
PD 15 is refused; multidimensional imports remain deferred.
