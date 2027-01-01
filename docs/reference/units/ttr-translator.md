# ttr-translator

The TTR-P translation core: island to Calcite RelNode to SQL and `plan.v1` payloads, backed by Apache Calcite. It is
a Kotlin library that the TTR-P compiler (`ttrp-emit`) embeds in-process, and that a translation service can wrap.
Published as `org.tatrman:ttr-translator`.

## Build and test

```sh
./gradlew :packages:kotlin:ttr-translator:test
```

- The build generates a Calcite SQL parser extension: it extracts Calcite's grammar templates from the pinned
  `calcite-core` jar and overlays `src/main/codegen/` (`config.fmpp`, `includes/parserImpls.ftl`), then runs fmpp and
  JavaCC (`assembleParserCodegen`, `generateParserGrammar`, `generateParser`). The parser package is
  `org.tatrman.translator.parser.impl`.
- The test JVM pins Calcite's default charset, national charset and collation to UTF-8, to keep Unicode-literal
  coverage deterministic.
- The executed PostgreSQL row-write specs opt in with `TTRP_CONFORM_PG=1` plus
  `TTR_CONN_ERP_PG=postgresql://user:pass@host:port/db` (the same URI convention as `ttrp-conform`); a configured but
  unreachable PostgreSQL fails the suite. `RowWriteUnparserSpec`, `PhysicalSchemaLiveSpec` and
  `DecimalsBesideWholeNumbersSpec` create and drop schemas of their own. The last one sends each question of
  `src/test/resources/numbers/decimals-beside-whole-numbers.json` twice, directly and as the translator writes it, and
  compares the rows digit for digit.

## API surface

Package root `org.tatrman.translator`:

| Package | Holds |
|---|---|
| `orchestrator` | `Translator`: `parseToRelNode`, `unparseFromRelNode`, `translate`, `explain` |
| `framework` | `TranslatorFramework` and the `ModelHandle` SPI |
| `codec.{sql,transdsl,dfdsl}` | Language codecs |
| `wire` | `PlanNodeEncoder`, `PlanNodeDecoder` (RelNode to and from `plan.v1`) |
| `joiner` | Model joins (below) |
| `dialects`, `schema`, `params`, `functions`, `detect`, `suggest` | Dialects, schema mapping, parameters, functions, language detection, suggestions |

- **Calcite is an `api` dependency**: RelNode types appear in signatures. A consumer that must stay Calcite-free
  enforces that on its side (in `ttrp-emit`, only its `TranslatorFacade` imports `org.tatrman.translator.*`).
- `InMemoryModelHandle`, the `ModelHandle` test double, ships as a test fixture (`java-test-fixtures`), so consumers
  can test against the SPI without a real model:
  `testImplementation(testFixtures("org.tatrman:ttr-translator:<version>"))`.
- The wire types (`plan.v1`, and the `translate.v1` `Language` / `SqlDialect` enums) come from
  [ttr-plan-proto](ttr-plan-proto.md), an `api` dependency.

## Model joins

In the ER catalog, a join between entities written without a condition is conditioned from the model's declared
relations, so a query can say `FROM a JOIN b JOIN c` and let the translator fill in the `ON`s. `joiner.JoinPolicy`
decides the join: the new entity against every entity already on the other side; exactly one relation must resolve;
all its pairs are `AND`-ed. `codec.sql.ModelJoinRewriter` carries it in SQL (before validation) and
`joiner.JoinerLogical` / `JoinerPhysical` on the wire. What cannot be resolved stays a Cartesian product with a
warning on `ParseResult.Success.warnings` (`joiner.JoinerMessages` renders code, severity and text).

| Form | Result |
|---|---|
| `a JOIN b`, `a INNER JOIN b`, `a LEFT JOIN b`, `a RIGHT JOIN b`, `a FULL JOIN b` (no `ON`/`USING`) | Conditioned from the model in SQL; join type kept |
| `a, b`, `a CROSS JOIN b` | Conditioned from the model on the wire (`JoinerLogical`) as `INNER`; the key-name collision guard applies |
| `a JOIN b ON …`, `USING (…)`, `NATURAL JOIN` | Untouched |
| `a JOIN b JOIN c …` (a chain of any length, parentheses allowed) | Each join decided against the full entity set of its other side |
| `a JOIN (SELECT …) s`, `a JOIN db_table` | The non-entity side contributes no entity: `ON TRUE` and `JOIN_NO_RELATION` |
| Aliases, `FROM zákazník z JOIN dodací_místo dm` | The conditions use the aliases |

Warnings: `JOIN_NO_RELATION`; `JOIN_AMBIGUOUS_RELATIONS` (two relations, or an entity repeated across the join;
write the `ON`); `JOIN_RELATION_WITHOUT_PAIRS` (INFO; left to the FK after `MAP_TO_PHYSICAL`);
`JOIN_KEY_NAME_COLLISION` (wire carrier only). An entity that already has its `ON` does not block a later bare join.
`explain` shows the rewritten statement as stage `model_joins`.

## Table names in the SQL

`ModelTable.physicalSchema` is the database schema that the model gives a table: `db-schema` under `[schemas.<handle>]`
in `modeler.toml`. `null` or blank means that the model gives none. The namespace handle of the model (`dbo`) is not a
schema of the database.

| Dialect | Table with a schema | Table without one |
|---|---|---|
| PostgreSQL | `"Sales"."ITEM"` | `"ITEM"`, found through the connection's `search_path` |
| SQL Server | `[Sales].[ITEM]` | `[dbo].[ITEM]`, with the handle |
| MySQL/MariaDB | `` `Sales`.`ITEM` `` | `` `dbo`.`ITEM` ``, with the handle |
| DuckDB | `"ITEM"` | `"ITEM"` |

- For PostgreSQL this holds for reads, for row writes with their prior read, and for the target of a `StoreNode`
  (`"Sales".plan`: a store writes its target's name without quotes, as before, and quotes the schema).
- **The schema is quoted, so `db-schema` must be the schema's name letter by letter.** A `db-schema` that the database
  does not have was without effect on PostgreSQL before; now the statement fails, because the table is not found.
- A table without a schema in the model stays a bare name also in a statement with others that have one. A view for
  which the `ModelHandle` gives no `physicalSchema` is such a table.
- PostgreSQL SQL is refused (`sql_unparse_failed`) when a statement names two different tables that would be written
  alike: two of one name without a schema, or two handles over the same schema. Two tables of one name in two schemas
  can stand in one statement.

## Row-write plans

`PlanNode.row_writes` (oneof field 18) is an ordered batch of INSERT, UPDATE and DELETE row writes, separate from the
MD `StoreNode`. The wire vocabulary is `RowWrites`, `RowWrite`, `RowWriteOp` and `ColumnValue` (`name` plus
`value: Expression`); the existing `QualifiedName` and `Expression` are reused.

**Mapping.** `MapToPhysical.apply` maps an ER target through `ModelHandle.entityMapping` (`ToTable` only). Values,
`read_before` and predicate columns must be declared attributes of the ER entity; physical column names alone refuse
with `row_writes_attribute_unknown`. Declared attributes map through `attributeColumnRenames[attr] ?: attr` and must
then exist in `columns(table)`; missing entities or columns give named diagnostics. Query-backed or filtered bindings
refuse. The `REL_NODE` front half keeps writes without a Calcite read round trip; read walkers (including fingerprint
callers) see no scans or output columns.

**Unparsing.** `RowWriteUnparser.unparse(row, POSTGRESQL, bindings, keyColumns)` returns one SQL statement and its
parameters in placeholder order. Literals and named parameters are bound, identifiers quoted. The executor runs the
statements in order in one transaction and attaches `seq` to the answers. `Translator.unparseFromRelNode` takes one
`RowWrite` per call; a larger batch refuses with `row_writes_one_row`. The parse half can lower a whole batch before
the executor splits it. The target is written as on the read path: with the schema that the model gives it, else by
its bare name ([Table names in the SQL](#table-names-in-the-sql)). A direct `RowWriteUnparser` call knows no model and
writes the bare name.

**Prior read and keys.** For `read_before`, a materialized key-only SELECT locks the row before the modifying CTE
evaluates its guard. A CAS miss still returns the locked prior; an absent key returns null. `prior` holds only the
`read_before` columns, aliased to `prior_keys` (field 7): the names as sent, so an ER writer reads attribute names
such as `prior.state`. Empty `prior_keys` means use `read_before` as the keys (for direct DB-coded calls).
UPDATE and DELETE need the table's physical primary key from the model, with a top-level
`eq(column, literal | parameter)` conjunct for every key column. A table without a PK, or a missing key equality,
refuses with `row_writes_key`, with or without a prior read. Direct `RowWriteUnparser` callers must supply
`keyColumns`; no key is inferred. Each statement returns exactly one row `(rows_affected bigint, prior text)`. Other
dialects refuse with `row_writes_unsupported_dialect`.

**Operators.** Predicates use `and`, `or`, `eq`, `ne`, `lt`, `le`, `gt`, `ge`, `in`, `is_null` and `is_not_null`.
Values accept only literals and parameters; predicates accept column refs, literals, parameters and these functions.
CAST, `not` and aliases such as `neq`, `gte`, `lte` or `not_in` refuse during lowering as well as during unparse.

## Procedure calls

`PlanNode.procedure_call` (oneof field 19) is one call of a stored procedure: the connection, the procedure as
`schema.name`, arguments bound by name, the declared outputs and the output that holds the code. It names physical
objects only, so the translator reads no model for it.

- `parseToRelNode` returns a `REL_NODE` source that is a procedure call as it came, for every target schema, and
  `unparseFromRelNode` to `REL_NODE` returns its bytes. The translator does not check the call's fields: that is the
  executor's part.
- The node is a whole plan. Under any other node, or in a subquery inside an expression, both halves refuse it with
  `procedure_call_nested`; so does a TransDSL parse whose `queryRefs` hold one.
- It has no text form. SQL (every dialect), TransDSL and the DataFrame DSL refuse it with `procedure_call_no_text`.

## Release

Released together with `ttr-plan-proto` under the tag `translator/v<x.y.z>` (lane `translator` in
[`.github/workflows/publish.yml`](https://github.com/Collite/ttr-core/blob/master/.github/workflows/publish.yml)).
The grammar bundle pins `ttr-translator` to its latest `translator/v*` tag and refuses to publish if translator or
plan-proto sources changed since that tag.
