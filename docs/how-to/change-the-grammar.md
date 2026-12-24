# Change the grammar

`packages/grammar/src/TTR.g4` is the one TTR-M grammar. Nothing vendors a copy: three parsers are generated from it
and kept in step by the conformance harness.

| Target | Generator | Lives in | Published as |
|---|---|---|---|
| TypeScript | `antlr-ng` (`packages/grammar/scripts/generate-typescript-parser.sh`) | `packages/parser` | `@tatrman/parser` (the `lsp` family) |
| TypeScript, for outside consumers | the consumer generates from the published `.g4` | `packages/grammar` | `@tatrman/grammar` on npmjs |
| Kotlin | the ANTLR Gradle plugin, reading `TTR.g4` in place | `packages/kotlin/ttr-parser` | `org.tatrman:ttr-parser` |
| Python | the reference ANTLR jar (`packages/python/ttr-parser/scripts/generate-python-parser.sh`) | `packages/python/ttr-parser` | the `ttr-parser` wheel on PyPI |

The TTR-P grammars (`TTRP.g4`, the fragment dialects `TTRSql.g4` and `TTRPandas.g4`, and `TTRB.g4`) sit beside it in
`packages/grammar/src/`; the Kotlin TTR-P front end (`ttrp-frontend`) generates from them. After a change to `TTRP.g4`,
also add its new keywords to `KeywordTable.kt` and regenerate the committed TextMate grammar with
`pnpm --filter @tatrman/ttrp-vscode-ext run regen-tmgrammar`.

## Steps

1. Choose the bump: an additive change (new optional construct) raises the minor version; a breaking change (a
   renamed or removed token, a changed shape) raises the major version.
2. Keep `TTR.g4` target-neutral: no `@members` or `@header`, no embedded actions, no semantic predicates, no
   `options { language=… }`. All three targets generate from the one file.
3. Edit `TTR.g4`. A new keyword that may appear in a cross-reference also goes into `idPart` and `cnKey`.
4. Update the `@grammar-version:` marker near the top of `TTR.g4` and add an entry to the change list under it.
5. Regenerate and wire each target:

    ```sh
    pnpm --filter @tatrman/parser run prebuild            # TS parser into packages/parser/src/generated/
    (cd packages/vscode-ext && pnpm run regen-tmgrammar)   # the committed TextMate grammar
    ./gradlew :packages:kotlin:ttr-parser:test :packages:kotlin:ttr-semantics:test
    just test packages/python/ttr-parser                   # hatch_build.py regenerates the Python parser when uv builds it
    ```

    Update the walkers and the semantics of each target to mirror the change; keep source locations exact on every
    AST node. The `generated/` folders are gitignored on every target; only `TTR.g4`, the generation scripts and the
    `syntaxes/*.tmLanguage.json` files are committed.
6. Regenerate the canonical YAML schemas and check them:

    ```sh
    node packages/grammar/scripts/generate-canonical-schemas.mjs
    node packages/grammar/scripts/generate-canonical-schemas.mjs --check
    ```

7. Add or adjust fixtures under `tests/conformance/fixtures/`, refresh the dumps and twins, and run
   `just conformance` ([Run the conformance suites](run-conformance.md)).
8. Add the change to `packages/grammar/CHANGELOG.md` (with migration steps for a major bump).
9. Run the repo gates: `just check`.

## Release the new version

Grammar-coupled artefacts share the grammar's `<major.minor>`; the patch digit is code-only. The publish workflows
refuse a coupled tag whose `<major.minor>` differs from `@grammar-version`: `grammar/v*`, `ttr-parser/v*`,
`ttr-semantics/v*`, `ttr-writer/v*` (`publish.yml`), `python/v*` (`publish-python.yml`) and `ts-grammar/v*`
(`publish-ts.yml`). The plan protos (`translator/v*`, `python-plan/v*`) are independent of the grammar. Cut the
tags with `just publish` as described in [Release](release.md).

## How to check it worked

`just conformance` and `just check` exit 0, and `git status` lists only `TTR.g4`, the TextMate grammars, the
schemas, the fixtures and their dumps and twins, the walkers and the changelog.
