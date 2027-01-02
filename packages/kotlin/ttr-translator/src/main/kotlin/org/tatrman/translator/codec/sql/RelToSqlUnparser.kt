// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translator.codec.sql

import org.tatrman.translate.v1.SqlDialect as SqlDialectProto
import org.apache.calcite.rel.RelNode
import org.apache.calcite.sql.SqlDialect
import org.apache.calcite.sql.SqlIdentifier
import org.apache.calcite.sql.SqlNode
import org.apache.calcite.sql.dialect.MssqlSqlDialect
import org.apache.calcite.sql.dialect.PostgresqlSqlDialect
import org.apache.calcite.sql.util.SqlShuttle
import org.tatrman.plan.v1.QualifiedName
import org.tatrman.plan.v1.SchemaCode
import org.tatrman.translator.dialects.Dialects
import org.tatrman.translator.dialects.DuckDbSqlDialect
import org.tatrman.translator.wire.KeptCast
import org.tatrman.translator.wire.KeptIn
import org.tatrman.translator.wire.UnwrittenCast

/**
 * Unparse a [RelNode] back to dialect-specific SQL.
 *
 * Calcite engagement rule #1: never reach for `MssqlSqlDialect.DEFAULT`
 * directly — go through the [Dialects] registry which constructs the dialect
 * with `databaseMajorVersion = 11` so OFFSET/FETCH stays enabled.
 *
 * Calcite engagement rule #8 (acceptable noise): for sort keys with explicit
 * `NULLS FIRST` / `NULLS LAST`, Calcite expands the directive into a
 * `CASE WHEN ... IS NULL THEN 0 ELSE 1 END, <key>` pair. The generated SQL
 * is correct and produces identical row ordering; v1 accepts the visual
 * noise rather than fighting Calcite for a stylistic difference.
 */
object RelToSqlUnparser {
    /**
     * Unparsed SQL plus the order its `?` placeholders appear in.
     *
     * [dynamicParamOrder] is `SqlString.getDynamicParameters()` — the `RexDynamicParam` indices in
     * left-to-right `?`-appearance order (the order a JDBC `PreparedStatement` binds positions).
     * Empty when the SQL carries no dynamic parameters. Feeds
     * [org.tatrman.translator.params.PositionalParameters.positional].
     */
    data class UnparsedSql(
        val sql: String,
        val dynamicParamOrder: List<Int>,
    )

    fun unparse(
        rel: RelNode,
        dialectCode: SqlDialectProto,
    ): String = unparse(rel, Dialects.byCode(dialectCode))

    fun unparse(
        rel: RelNode,
        dialect: SqlDialect,
    ): String = unparseWithParams(rel, dialect).sql

    fun unparseWithParams(
        rel: RelNode,
        dialectCode: SqlDialectProto,
    ): UnparsedSql = unparseWithParams(rel, Dialects.byCode(dialectCode))

    fun unparseWithParams(
        rel: RelNode,
        dialect: SqlDialect,
    ): UnparsedSql = render(rel, dialect) { null }

    /**
     * SB-C5 — [unparseWithParams] with each table's physical schema: [physicalSchemaOf] answers, for a
     * `db` table's qname (`schema_code`, `namespace`, `name`; no package), the SQL schema it lives in, or
     * `null` when its namespace is unbound; a blank answer is unbound too. The orchestrator reads it from its
     * model ([org.tatrman.translator.framework.ModelTable.physicalSchema]). The parameter order is unaffected.
     */
    fun unparseWithParams(
        rel: RelNode,
        dialectCode: SqlDialectProto,
        physicalSchemaOf: (QualifiedName) -> String?,
    ): UnparsedSql = unparseWithParams(rel, dialectCode, physicalSchemaOf, null)

    internal fun unparseWithParams(
        rel: RelNode,
        dialectCode: SqlDialectProto,
        physicalSchemaOf: (QualifiedName) -> String?,
        storeTarget: StoreTarget?,
    ): UnparsedSql = render(rel, Dialects.byCode(dialectCode), storeTarget, physicalSchemaOf)

    /**
     * The table that a Store writes: [identity] is the table's own name in the model, [physicalSchema] the schema
     * that the statement writes it in (`null`: its bare name).
     */
    internal data class StoreTarget(
        val identity: QualifiedName,
        val physicalSchema: String?,
    )

    private fun render(
        rel: RelNode,
        dialect: SqlDialect,
        storeTarget: StoreTarget? = null,
        physicalSchemaOf: (QualifiedName) -> String?,
    ): UnparsedSql {
        // An empty Values (a relation Calcite proved empty) keeps its column types; see the converter.
        val converter = TypedEmptyValuesRelToSqlConverter(dialect, physicalSchemaOf)
        // A Store target is part of the same PostgreSQL statement but is outside the read RelNode.
        if (storeTarget != null) {
            converter.registerPostgresTable(
                schema = storeTarget.physicalSchema,
                name = storeTarget.identity.name,
                identity = storeTarget.identity.namespace to storeTarget.identity.name,
            )
        }
        val restored = BetweenRestoration.apply(KeptCast.restore(KeptIn.restore(rel)))
        // SQL Server reads a VARCHAR cast without a length as VARCHAR(30) — drop the redundant ones Calcite
        // wraps around VARCHAR operands (COALESCE's CASE, implicit coercion); see VarcharCastElision.
        // PostgreSQL has to read a parameter's type from the statement; see CheckedParameterTyping.
        val prepared =
            when (dialect) {
                is MssqlSqlDialect -> VarcharCastElision.apply(restored)
                is DuckDbSqlDialect -> restored
                is PostgresqlSqlDialect -> UntypedNumberInCase.apply(CheckedParameterTyping.apply(restored))
                else -> restored
            }
        val sqlNode = UnwrittenCast.leaveOut(converter.visitRoot(prepared).asStatement())
        converter.postgresNameCollision?.let { throw it }
        // A table whose model binds a physical schema is written in it (SB-C5, `[Sales].[ITEM]`,
        // `"Sales"."ITEM"`). An unbound one keeps its handle for SQL Server and MySQL/MariaDB (`[dbo].[ITEM]`);
        // Postgres and DuckDB resolve unqualified names via search_path, so there the handle (the `dbo` default
        // token) is NOT emitted. DuckDB takes no schema at all: it reads copies that are made under bare names.
        // It is a subclass of the Postgres dialect, hence the test for it by its own type.
        val stripper =
            VirtualSchemaPrefixStripper(
                dropNamespace = dialect is PostgresqlSqlDialect,
                physicalSchemaOf = if (dialect is DuckDbSqlDialect) ({ null }) else physicalSchemaOf,
            )
        val stripped = sqlNode.accept(stripper) ?: sqlNode
        // SQL Server tells a condition from a value, and the plan does not; see ConditionsAndValues.
        val written = if (dialect is MssqlSqlDialect) ConditionsAndValues.apply(stripped) else stripped
        val sqlString = written.toSqlString { config -> config.withDialect(dialect) }
        return UnparsedSql(sqlString.sql, sqlString.dynamicParameters?.toList() ?: emptyList())
    }

    /**
     * Issue #57, Phase A — drop the leading `db` Calcite virtual schema-code segment from
     * every compound [SqlIdentifier] in the tree.
     *
     * After `MapToPhysical` rewrites `Scan(ER, …)` → `TableScan(DB, …)`, the SchemaPlus tree
     * resolves the table via `root.db.<namespace>.<table>` (the `db` segment is the
     * `SchemaCode` token, added by `TranslatorFramework.rootSchema`). Calcite would then
     * emit the full 3-part path, e.g. `[db].[<namespace>].[<table>]` — MSSQL would
     * interpret the leftmost segment as a database name and fail with
     * `Invalid object name 'db.<namespace>.<table>'`.
     *
     * `db` is a Calcite virtual prefix, never a real engine identifier. We rewrite the
     * `SqlNode` tree (not the rendered SQL string) so string literals containing the text
     * `[db].` survive untouched — only identifier nodes are affected.
     *
     * [dropNamespace] extends the strip for search-path dialects (Postgres/DuckDB): the v1 model's
     * logical namespace (the `dbo` default token) is not a physical Postgres schema, so it is
     * dropped as well — `[db].[dbo].[store_sales]` → `store_sales`, which resolves against the
     * connection's `search_path` (its default schema, e.g. `public`). MSSQL keeps `[dbo].[store_sales]`.
     * Only identifiers led by the virtual `db` code are touched, so alias-qualified column refs
     * (`d.d_year`) are never affected.
     *
     * SB-C5 — a table identifier `db.<ns>.<table>` for which [physicalSchemaOf] answers a schema is written
     * `<physicalSchema>.<table>` (`[db].[dbo].[item]` → `[Sales].[item]`), whatever [dropNamespace] says; an
     * unbound table is `<ns>.<table>`, or the bare name with [dropNamespace].
     */
    private class VirtualSchemaPrefixStripper(
        private val dropNamespace: Boolean,
        private val physicalSchemaOf: (QualifiedName) -> String?,
    ) : SqlShuttle() {
        override fun visit(id: SqlIdentifier): SqlNode {
            if (id.names.size <= 1 || id.names[0] != "db") return id
            // SB-C5 — a `db.<ns>.<table>` whose table is bound names its physical schema in place of the handle.
            val physical = if (id.names.size == 3) physicalSchemaOf.bound(id.names[1], id.names[2]) else null
            // getComponent(from, to) is [from, to).
            if (physical != null) return id.getComponent(1, id.names.size).setName(0, physical)
            // Drop just the `db` code (MSSQL), or `db` + namespace down to the bare table name (search-path dialects).
            return id.getComponent(if (dropNamespace) id.names.size - 1 else 1, id.names.size)
        }
    }
}

/**
 * The physical schema that this lookup answers for the table `db.<namespace>.<name>`, or `null` for an unbound one.
 * Blank is unbound too (a proto3 `db_schema` is `""` when unset); a value is taken verbatim.
 */
internal fun ((QualifiedName) -> String?).bound(
    namespace: String,
    name: String,
): String? =
    this(
        QualifiedName
            .newBuilder()
            .setSchemaCode(SchemaCode.DB)
            .setNamespace(namespace)
            .setName(name)
            .build(),
    )?.takeIf { it.isNotBlank() }

internal class PostgresTableNameCollision(
    message: String,
) : IllegalArgumentException(message)
