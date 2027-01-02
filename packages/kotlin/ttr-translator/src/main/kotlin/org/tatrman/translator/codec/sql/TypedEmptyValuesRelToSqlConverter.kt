// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translator.codec.sql

import org.apache.calcite.rel.RelNode
import org.apache.calcite.rel.core.Aggregate
import org.apache.calcite.rel.core.Project
import org.apache.calcite.rel.core.Sort
import org.apache.calcite.rel.core.TableScan
import org.apache.calcite.rel.core.Values
import org.apache.calcite.rel.rel2sql.RelToSqlConverter
import org.apache.calcite.rel.rel2sql.SqlImplementor
import org.apache.calcite.rel.type.RelDataType
import org.apache.calcite.sql.SqlCall
import org.apache.calcite.sql.SqlDialect
import org.apache.calcite.sql.SqlDynamicParam
import org.apache.calcite.sql.SqlIdentifier
import org.apache.calcite.sql.SqlKind
import org.apache.calcite.sql.SqlLiteral
import org.apache.calcite.sql.SqlNode
import org.apache.calcite.sql.SqlNodeList
import org.apache.calcite.sql.SqlSelect
import org.apache.calcite.sql.SqlSetOperator
import org.apache.calcite.sql.SqlUtil
import org.apache.calcite.sql.dialect.MysqlSqlDialect
import org.apache.calcite.sql.dialect.PostgresqlSqlDialect
import org.apache.calcite.sql.`fun`.SqlInternalOperators
import org.apache.calcite.sql.`fun`.SqlStdOperatorTable
import org.apache.calcite.sql.parser.SqlParserPos
import org.apache.calcite.sql.type.SqlTypeName
import org.apache.calcite.sql.util.SqlBasicVisitor
import org.apache.calcite.sql.util.SqlShuttle
import org.apache.calcite.sql.validate.SqlValidatorUtil
import org.tatrman.plan.v1.QualifiedName
import org.tatrman.translator.dialects.DuckDbSqlDialect
import org.tatrman.translator.schema.PhysicalCalciteTable
import java.util.IdentityHashMap

/**
 * Calcite's [RelToSqlConverter], except that an empty `Values` keeps its column types (ttr-core#148), and that a
 * grouping computes a key with a parameter in it only once.
 *
 * An empty `Values` is how Calcite writes a relation it has proved empty (`RelBuilder.filter` folds an
 * always-false filter such as `a = 'x' AND a = 'y'` into one). The stock converter renders it as
 *
 *     SELECT * FROM (VALUES (NULL, NULL)) AS t (a, b) WHERE 1 = 0
 *
 * and those bare NULLs carry no type, so the engine picks one: PostgreSQL reads them as `text` (a `SUM`
 * above fails with `function sum(text) does not exist`, a join on the column with `operator does not
 * exist: bigint = text`), DuckDB and SQL Server as an integer. Each NULL here is cast to its column's
 * type in the target dialect's spelling, the way the stock converter already treats a NULL in a SELECT
 * list (its `castNullType`):
 *
 *     SELECT * FROM (VALUES (CAST(NULL AS BIGINT), CAST(NULL AS VARCHAR))) AS t (a, b) WHERE 1 = 0
 *
 * The shape is otherwise the stock one, including the `SELECT CAST(NULL AS …) AS a, …` form for a dialect
 * without `VALUES` in FROM (MySQL). Non-empty `Values` are left to the stock converter.
 *
 * The stock converter skips the `AS t (a, b)` rename under a `TableModify`; the translator never unparses
 * one (DML is assembled around a SELECT by [StoreDmlUnparser]), so the rename always applies here.
 *
 * **A key with a parameter.** The stock converter writes a projection and the grouping above it as one `SELECT`, with
 * the key's expression in the list and again in `GROUP BY`. With a parameter in it each has a `?` of its own. An engine
 * binds each by itself, cannot know that the two are one value, and refuses the statement:
 *
 *     SELECT CASE WHEN a > ? THEN 1 ELSE 0 END AS s, COUNT(*) FROM t GROUP BY CASE WHEN a > ? THEN 1 ELSE 0 END
 *
 * So such a projection stays a statement of its own, and the grouping names its column:
 *
 *     SELECT s, COUNT(*) FROM (SELECT CASE WHEN a > ? THEN 1 ELSE 0 END AS s FROM t) AS t1 GROUP BY s
 *
 * `SELECT DISTINCT` is a grouping too. A grouping without a parameter in a key is written as before.
 *
 * **A sort by a name that two columns have.** In `ORDER BY`, an engine takes a bare name for an output column first:
 *
 *     SELECT a AS b, b AS a FROM t ORDER BY b
 *
 * sorts by the column `a`, while the stock converter means the table's own `b`. So the key gets its table there,
 * `ORDER BY t.b`. The number of the column, which the stock converter writes where a dialect's conformance says
 * `isSortByAlias`, would not do. A key that is not selected has a number past the last column, and a projection that is
 * merged into the sorted statement gives the columns another order while the number stays. MySQL's statements keep the
 * number: its conformance sorts by numbers, so the stock converter does not merge there.
 *
 * **The same inside an expression.** `SELECT a - b AS a … ORDER BY abs(a)` is written with `abs(t.a)`. PostgreSQL and
 * DuckDB take the table's column there without it. MySQL takes the output column, and so did our own reader before
 * [ColumnFirstValidator][org.tatrman.translator.framework.ColumnFirstValidator]: a query server of that age reads the
 * text right only with the table in it.
 *
 * Two names that differ in capitals alone are one here. DuckDB, SQL Server and a query server that reads the text do not
 * tell them apart; PostgreSQL does, and its rows are the same with the table written.
 */
class TypedEmptyValuesRelToSqlConverter internal constructor(
    dialect: SqlDialect,
    /** The lookup that the unparse writes its tables with; [visit] compares the names as they will be written. */
    private val physicalSchemaOf: (QualifiedName) -> String?,
) : RelToSqlConverter(dialect) {
    constructor(dialect: SqlDialect) : this(dialect, { null })

    private val checksPostgresNames = dialect is PostgresqlSqlDialect && dialect !is DuckDbSqlDialect

    /** Per written name (schema or `null`, table) the table that has it: its own namespace and name in the model. */
    private val postgresNames = mutableMapOf<Pair<String?, String>, Pair<String, String>>()
    internal var postgresNameCollision: PostgresTableNameCollision? = null
        private set

    override fun visit(e: TableScan): SqlImplementor.Result {
        if (!checksPostgresNames) return super.visit(e)
        val table = e.table
        val path = table?.qualifiedName.orEmpty()
        if (path.size == 3 && path[0] == "db") {
            // A table reached under a second handle is one table, so it is known by its own name.
            val own = table?.unwrap(PhysicalCalciteTable::class.java)?.qname()
            registerPostgresTable(
                schema = physicalSchemaOf.bound(path[1], path[2]),
                name = path[2],
                identity = (own?.namespace ?: path[1]) to (own?.name ?: path[2]),
            )
        }
        return super.visit(e)
    }

    /** A table of the statement, written as [schema] (`null`: none) and [name]; two of them written alike collide. */
    internal fun registerPostgresTable(
        schema: String?,
        name: String,
        identity: Pair<String, String>,
    ) {
        if (!checksPostgresNames || postgresNameCollision != null) return
        val previous = postgresNames.putIfAbsent(schema to name, identity)
        if (previous != null && previous != identity) {
            val written = if (schema == null) "unqualified table \"$name\"" else "table \"$schema\".\"$name\""
            postgresNameCollision =
                PostgresTableNameCollision(
                    "PostgreSQL cannot distinguish ${previous.first}.${previous.second} and " +
                        "${identity.first}.${identity.second} in one statement because both render as the $written",
                )
        }
    }

    /**
     * Three parts of a `UNION` are two and one, and the two stand in brackets in `FROM`. SQL Server wants a name there;
     * the stock converter gives one only where a dialect asks it for every table, also for one with a hint.
     */
    override fun setOpToSql(
        operator: SqlSetOperator,
        rel: RelNode,
    ): SqlImplementor.Result {
        val written = super.setOpToSql(operator, rel)
        // Not `asStatement`: that takes the names `EXPR$0` out of the parts themselves, and a query outside reads them.
        var part: SqlNode? = SqlUtil.stripAs(written.asFrom())
        while (part is SqlCall && part.operator is SqlSetOperator) {
            part.operandList.filterIsInstance<SqlSelect>().forEach { select ->
                val from = select.from
                if (from is SqlCall && from.operator is SqlSetOperator) select.setFrom(`as`(from, "t"))
            }
            part = part.operand(0)
        }
        return written
    }

    /** A projection right below a grouping, and the columns of it that are the keys. */
    private val groupedBy = IdentityHashMap<Project, List<Int>>()

    override fun visit(e: Aggregate): SqlImplementor.Result {
        (e.input as? Project)?.let { groupedBy[it] = e.groupSet.asList() }
        return super.visit(e)
    }

    override fun visit(e: Project): SqlImplementor.Result {
        val written = super.visit(e).also(::nameSortKeys)
        val keys = groupedBy.remove(e) ?: return written
        // The text decides, not the plan: a key that only names a column is written as what that column is below it.
        val columns = written.asSelect().selectList
        if (columns.size != e.rowType.fieldCount || keys.none { hasParameter(columns[it]) }) return written
        // "S" and "s" are one name for DuckDB, for SQL Server and for a query server that reads the text.
        val names = SqlValidatorUtil.uniquify(e.rowType.fieldNames, false)
        written.asSelect().setSelectList(SqlNodeList(columns.zip(names, ::named), columns.parserPosition))
        val type = e.cluster.typeFactory.createStructType(e.rowType.fieldList.map { it.type }, names)
        val inner = e.copy(e.traitSet, e.input, e.projects, type)
        val apart = written.subSelect()
        val alias = requireNotNull(SqlValidatorUtil.alias(requireNotNull(apart.from)))
        return result(apart, listOf(SqlImplementor.Clause.FROM), inner, mapOf(alias to type))
    }

    /** [column] of a list with the name [name]; it stays as it is where that is its name already. */
    private fun named(
        column: SqlNode?,
        name: String,
    ): SqlNode? {
        if (column == null || SqlValidatorUtil.alias(column) == name) return column
        val value = if (column.kind == SqlKind.AS) (column as SqlCall).operand<SqlNode>(0) else column
        return SqlStdOperatorTable.AS.createCall(POS, value, SqlIdentifier(name, POS))
    }

    override fun visit(e: Sort): SqlImplementor.Result = super.visit(e).also(::nameSortKeys)

    /** See "A sort by a name that two columns have" above. A projection over a sort has a say too: it names the output. */
    private fun nameSortKeys(written: SqlImplementor.Result) {
        val select = written.asSelect()
        val keys = select.orderList ?: return
        val table = select.from?.let(SqlValidatorUtil::alias) ?: return
        val others =
            select.selectList
                .filter { it.kind == SqlKind.AS }
                .map { it as SqlCall }
                .filterNot { it.operand<SqlNode>(0).bareName().equals(it.operand<SqlNode>(1).bareName(), true) }
                .mapNotNull { it.operand<SqlNode>(1).bareName()?.lowercase() }
                .toSet()
        if (others.isEmpty()) return
        val ofTable =
            object : SqlShuttle() {
                // An inner query has names of its own.
                override fun visit(call: SqlCall): SqlNode? =
                    if (call.kind.belongsTo(SqlKind.QUERY)) call else super.visit(call)

                override fun visit(id: SqlIdentifier): SqlNode =
                    if (id.bareName()?.lowercase() in others) {
                        SqlIdentifier(listOf(table, id.simple), id.parserPosition)
                    } else {
                        id
                    }
            }
        val named =
            keys.map {
                val staysBare = dialect is MysqlSqlDialect && it.sortedBy().bareName() != null
                if (staysBare) it else it?.accept(ofTable)
            }
        select.setOrderBy(SqlNodeList(named, keys.parserPosition))
    }

    /** The key itself, without its direction and the place of its empty values. */
    private fun SqlNode?.sortedBy(): SqlNode? =
        if (this != null && kind in DIRECTIONS) (this as SqlCall).operand<SqlNode>(0).sortedBy() else this

    private fun SqlNode?.bareName(): String? = (this as? SqlIdentifier)?.takeIf { it.isSimple }?.simple

    private fun hasParameter(written: SqlNode): Boolean {
        var found = false
        written.accept(
            object : SqlBasicVisitor<Unit>() {
                override fun visit(param: SqlDynamicParam) {
                    found = true
                }
            },
        )
        return found
    }

    override fun visit(e: Values): SqlImplementor.Result {
        if (!Values.isEmpty(e)) return super.visit(e)
        val names = e.rowType.fieldNames
        val nulls = e.rowType.fieldList.map { typedNull(it.type) }
        val query =
            if (dialect.supportsAliasedValues()) {
                // SELECT * FROM (VALUES (CAST(NULL AS t1), …)) AS t (c1, …) WHERE 1 = 0
                val row = SqlInternalOperators.ANONYMOUS_ROW.createCall(POS, nulls)
                val values = SqlStdOperatorTable.VALUES.createCall(POS, row)
                select(SqlNodeList.SINGLETON_STAR, `as`(values, "t", *names.toTypedArray()), alwaysFalse())
            } else {
                val columns = SqlNodeList(nulls.zip(names) { value, name -> `as`(value, name) }, POS)
                val dual = dialect.singleRowTableName?.let { SqlIdentifier(it, POS) }
                if (dual != null) {
                    // SELECT CAST(NULL AS t1) AS c1, … FROM DUAL WHERE 1 = 0
                    select(columns, dual, alwaysFalse())
                } else {
                    // SELECT * FROM (SELECT CAST(NULL AS t1) AS c1, …) AS t WHERE 1 = 0
                    select(SqlNodeList.SINGLETON_STAR, `as`(select(columns, null, null), "t"), alwaysFalse())
                }
            }
        return result(query, listOf(SqlImplementor.Clause.SELECT), e, null)
    }

    /** `CAST(NULL AS <type>)` in this dialect's spelling, or a bare NULL where the dialect has no cast to [type]. */
    private fun typedNull(type: RelDataType): SqlNode {
        val nullLiteral = SqlLiteral.createNull(POS)
        if (type.sqlTypeName !in CASTABLE) return nullLiteral
        // MySQL has no CAST target for BOOLEAN (a BOOLEAN there is a TINYINT(1), and TINYINT is no CAST target).
        if (dialect is MysqlSqlDialect && type.sqlTypeName == SqlTypeName.BOOLEAN) return nullLiteral
        val spec = dialect.getCastSpec(type) ?: return nullLiteral
        return SqlStdOperatorTable.CAST.createCall(POS, nullLiteral, spec)
    }

    private fun select(
        selectList: SqlNodeList,
        from: SqlNode?,
        where: SqlNode?,
    ): SqlSelect = SqlSelect(POS, null, selectList, from, where, null, null, null, null, null, null, null, null)

    private companion object {
        val POS: SqlParserPos = SqlParserPos.ZERO

        /** What stands around a key in `ORDER BY`. */
        val DIRECTIONS = setOf(SqlKind.DESCENDING, SqlKind.NULLS_FIRST, SqlKind.NULLS_LAST)

        /** `1 = 0` rather than `FALSE`, which SQL Server does not accept (the stock converter's choice too). */
        fun alwaysFalse(): SqlNode =
            SqlStdOperatorTable.EQUALS.createCall(
                POS,
                SqlLiteral.createExactNumeric("1", POS),
                SqlLiteral.createExactNumeric("0", POS),
            )

        /** The column types a `plan.v1` relation carries; anything else (ANY, NULL, …) has no cast and stays bare. */
        val CASTABLE: Set<SqlTypeName> =
            setOf(
                SqlTypeName.CHAR,
                SqlTypeName.VARCHAR,
                SqlTypeName.TINYINT,
                SqlTypeName.SMALLINT,
                SqlTypeName.INTEGER,
                SqlTypeName.BIGINT,
                SqlTypeName.DECIMAL,
                SqlTypeName.FLOAT,
                SqlTypeName.REAL,
                SqlTypeName.DOUBLE,
                SqlTypeName.BOOLEAN,
                SqlTypeName.DATE,
                SqlTypeName.TIME,
                SqlTypeName.TIMESTAMP,
            )
    }
}
