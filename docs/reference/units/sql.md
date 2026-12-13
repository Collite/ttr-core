# sql

`@tatrman/sql` is the embedded-SQL tooling for TTR-M: lexers and parsers for T-SQL and PostgreSQL, generated
with `antlr-ng` from vendored ANTLR grammars, a placeholder-masking pre-pass, a lexer service with a source map,
token classification for semantic highlighting, and per-dialect adapters that extract table, column, CTE and
parameter references from a parse tree.

## Entry points

| Entry | Exports | Where it runs |
|---|---|---|
| `@tatrman/sql/lexers` | `TSqlLexer`, `PostgreSQLLexer`, `maskPlaceholders`, `lexSql`, `resolveDialect`, `classifyToken` and their types | Browser-safe; the LSP's Web Worker uses only this entry. |
| `@tatrman/sql` | Everything in `lexers` plus `TSqlParser`, `PostgreSQLParser`, `parseSql`, `extract` and the reference model types (`SqlRefModel`, `SqlTableRef`, `SqlColumnRef`, `SqlCte`, `SqlParamRef`, `SqlScope`, `SqlParseErrorSpan`) | Node only. The parsers are much larger than the lexers and must not reach the worker bundle; the LSP's stdio entry imports them. |

## Grammars

The grammars are copied verbatim from [`antlr/grammars-v4`](https://github.com/antlr/grammars-v4) at a pinned
commit; [`vendor/PINNED.md`](https://github.com/Collite/ttr-core/blob/master/packages/sql/vendor/PINNED.md)
records the commit and the file list. Files in `vendor/` are never edited. Fixes for queries that fail to parse
are tracked in [`LAZY-PATCH.md`](https://github.com/Collite/ttr-core/blob/master/packages/sql/LAZY-PATCH.md).

```sh
pnpm --filter @tatrman/sql generate   # regenerate src/generated/ from vendor/ (prebuild runs it)
pnpm --filter @tatrman/sql vendor     # download the grammars again at the pinned commit (rare)
```

`scripts/generate.sh` injects the PostgreSQL base-class `@header` import into a temporary copy of the grammar,
so `vendor/` stays unchanged, and copies the PostgreSQL lexer and parser base classes beside the output.
`src/generated/` is gitignored and rebuilt at build time.

Generation prints two PostgreSQL lexer warnings that are known and harmless (unverified in this revision):

```
warning(79): PostgreSQLLexer.g4: non-fragment lexer rule
  AfterEscapeStringConstantMode_NotContinued can match the empty string
warning(79): PostgreSQLLexer.g4: non-fragment lexer rule
  AfterEscapeStringConstantWithNewlineMode_NotContinued can match the empty string
```

They come from the upstream escape-string handling; the lexer tokenizes correctly. T-SQL generates without
warnings.

## Build and test

```sh
pnpm --filter @tatrman/sql... build
pnpm --filter @tatrman/sql test
```
