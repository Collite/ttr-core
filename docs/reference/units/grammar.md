# grammar

`@tatrman/grammar` holds the canonical ANTLR grammars of the TTR family and the files derived from them: the
property map, the grammar version constant and the canonical YAML schemas. It has no runtime logic beyond
those exports. Every parser in the repo reads the `.g4` files from here directly; nothing keeps a copy.

## Grammar files

| File | Language | Read by |
|---|---|---|
| `src/TTR.g4` | TTR-M (modeling) | `@tatrman/parser` (TypeScript, `antlr-ng`), Kotlin `ttr-parser` (ANTLR Gradle plugin), Python `ttr-parser` (reference ANTLR jar) |
| `src/TTRP.g4` | TTR-P (processing) | Kotlin `ttrp-frontend` |
| `src/TTRSql.g4`, `src/TTRPandas.g4`, `src/TTRB.g4` | TTR-P fragment dialects: TTR-SQL, TTR-pandas, TTR-B controlled sentences | Kotlin `ttrp-frontend` |

The grammars are target-neutral: no `options { language = ... }` block. The TypeScript target is chosen by
`-Dlanguage=TypeScript` in `scripts/generate-typescript-parser.sh`; the Kotlin and Python builds pick their own
targets. Cross-target drift is caught by the conformance suites, not by syncing files.

## Versioning

The TTR-M grammar version is the `// @grammar-version: X.Y` marker in the header of `src/TTR.g4`.

- **X**: a breaking change (new required syntax, removed or renamed constructs, anything that breaks
  previously valid `.ttrm` files).
- **Y**: an additive change (new optional constructs, syntactic sugar, parser bug fixes).

`prebuild` extracts the marker into `src/generated/version.ts`, exported as `TTR_GRAMMAR_VERSION`. To bump it:
edit the marker, add an entry to
[`packages/grammar/CHANGELOG.md`](https://github.com/Collite/ttr-core/blob/master/packages/grammar/CHANGELOG.md),
and run `pnpm --filter @tatrman/grammar build`. The Python wheel's `major.minor` must equal this version; its
publish workflow refuses a tag that does not match (see [python](python.md)).

`src/TTRP.g4` carries its own `@grammar-version` marker for TTR-P.

## Package exports

| Export | Content |
|---|---|
| `@tatrman/grammar` | `PROPERTY_MAP`, `SEARCH_SUB_PROPERTIES`, `TTR_GRAMMAR_VERSION` and the `DefinitionKind`, `PropertyInfo` types |
| `@tatrman/grammar/grammar` | `src/TTR.g4` |
| `@tatrman/grammar/ttrp-grammar` | `src/TTRP.g4` |
| `@tatrman/grammar/ttrb-grammar` | `src/TTRB.g4` |
| `@tatrman/grammar/generated/property-map` | `src/generated/property-map.ts` |
| `@tatrman/grammar/schemas/model-yaml.schema.json` | canonical YAML model schema |
| `@tatrman/grammar/schemas/profile.schema.json` | YAML profile schema |
| `@tatrman/grammar/schemas/pieces-yaml.schema.json` | schema of a workflow, a recipe or a rule set in YAML; written by hand, held by `ttrp-frontend`'s tests |
| `@tatrman/grammar/schemas/canonical-metadata.json` | canonical metadata derived from the grammar |

## Canonical YAML schemas

`prebuild` (`scripts/extract-property-map.ts`) also generates `schemas/model-yaml.schema.json`,
`schemas/profile.schema.json` and `schemas/canonical-metadata.json` from the grammar productions and explicit
structural value adapters. The schema files are committed. The Kotlin `ttr-parser` build runs the same
generator (`scripts/generate-canonical-schemas.mjs`) and packages the files at `/schemas/<filename>` in its jar.
Both schemas use JSON Schema draft 2020-12 with local references. The
[canonical schema manual](../../manual/en/canonical-yaml-schemas.md) describes the document envelope, bodies,
profile targets and checks.

## Build and test

```sh
pnpm --filter @tatrman/grammar build          # prebuild (property map, version, schemas), then tsc
pnpm --filter @tatrman/grammar test           # generation checks (node:test, tests/*.test.mjs)
pnpm --filter @tatrman/grammar schemas:check  # fail on schema drift without rewriting files
```

## Scripts

| Script | What it does |
|---|---|
| `scripts/extract-property-map.ts` | The `prebuild` step: writes `src/generated/property-map.ts` and `src/generated/version.ts`, and regenerates the schemas. |
| `scripts/generate-canonical-schemas.mjs [--check] [--output-dir <dir>]` | Generates (or checks) the canonical YAML schemas. |
| `scripts/generate-typescript-parser.sh` | Runs `antlr-ng` on `TTR.g4` into `packages/parser/src/generated/`, then `generate-ttr-id-words.mjs`. It is `@tatrman/parser`'s `prebuild`. |
| `scripts/generate-ttr-id-words.mjs` | Writes `ttr-id-words.ts`: the lexer keywords the `idPart` rule does not admit (`text`, `date`, `true`, …). `@tatrman/parser/layout` uses the list to decide whether a string is a TTR `id` without loading the ANTLR runtime. |

After a `TTR.g4` change, `just regen-grammar` regenerates the TypeScript parser and the VS Code TextMate
grammar.

## Release

The tag `ts-grammar/v<x.y.z>` publishes `@tatrman/grammar` to public npm; the version in `package.json` stays
`0.0.0` and is set from the tag
([`publish-ts.yml`](https://github.com/Collite/ttr-core/blob/master/.github/workflows/publish-ts.yml)). The
recipe is `just publish ts-grammar [release] [major|minor|patch|set <version>]`. CI job
`grammar-consumer-smoke` packs and installs the tarball without publishing.
