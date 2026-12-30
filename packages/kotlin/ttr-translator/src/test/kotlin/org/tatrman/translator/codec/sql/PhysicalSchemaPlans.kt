// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translator.codec.sql

import io.kotest.matchers.types.shouldBeInstanceOf
import org.tatrman.plan.v1.ColumnRef
import org.tatrman.plan.v1.ColumnValue
import org.tatrman.plan.v1.Expression
import org.tatrman.plan.v1.FunctionCall
import org.tatrman.plan.v1.Literal
import org.tatrman.plan.v1.MergeMode
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.QualifiedName
import org.tatrman.plan.v1.RowWrite
import org.tatrman.plan.v1.RowWriteOp
import org.tatrman.plan.v1.RowWrites
import org.tatrman.plan.v1.SchemaCode
import org.tatrman.plan.v1.StoreNode
import org.tatrman.plan.v1.WriteMode
import org.tatrman.translate.v1.Language
import org.tatrman.translate.v1.SqlDialect
import org.tatrman.translator.framework.InMemoryModelHandle
import org.tatrman.translator.framework.ModelColumn
import org.tatrman.translator.framework.ModelHandle
import org.tatrman.translator.framework.ModelTable
import org.tatrman.translator.framework.SurfaceType
import org.tatrman.translator.orchestrator.ParseResult
import org.tatrman.translator.orchestrator.Translator
import org.tatrman.translator.orchestrator.UnparseResult

/** The tables and plans that the `PhysicalSchema…Spec`s share: every table is `(ID int, NAME text)`, its key `ID`. */
internal object PhysicalSchemaPlans {
    fun qname(
        namespace: String,
        name: String,
        packageName: String = "",
    ): QualifiedName =
        QualifiedName
            .newBuilder()
            .setPackage(packageName)
            .setSchemaCode(SchemaCode.DB)
            .setNamespace(namespace)
            .setName(name)
            .build()

    fun table(
        namespace: String,
        name: String,
        physicalSchema: String?,
        packageName: String = "",
        idColumn: String = "ID",
        nameColumn: String = "NAME",
    ) = ModelTable(
        qname = qname(namespace, name, packageName),
        columns = listOf(ModelColumn(idColumn, SurfaceType.INT), ModelColumn(nameColumn, SurfaceType.TEXT)),
        primaryKey = listOf(idColumn),
        physicalSchema = physicalSchema,
    )

    /** [table] under a second handle too: the key is the handle's name, the table keeps its own. */
    fun underASecondHandle(
        namespace: String,
        table: ModelTable,
    ): ModelHandle {
        val base = InMemoryModelHandle(listOf(table))
        val alias = qname(namespace, table.qname.name)
        return object : ModelHandle by base {
            override fun tables(
                schemaCode: SchemaCode,
                namespace: String,
            ): Map<QualifiedName, ModelTable> =
                if (schemaCode == SchemaCode.DB && namespace == alias.namespace) {
                    mapOf(alias to table)
                } else {
                    base.tables(schemaCode, namespace)
                }

            override fun columns(tableQname: QualifiedName): List<ModelColumn> =
                if (tableQname == alias) table.columns else base.columns(tableQname)

            override fun namespaces(schemaCode: SchemaCode): Set<String> =
                base.namespaces(schemaCode) + (if (schemaCode == SchemaCode.DB) setOf(alias.namespace) else emptySet())
        }
    }

    fun read(
        model: ModelHandle,
        sql: String,
    ): PlanNode =
        Translator(model)
            .parseToRelNode(sql, Language.SQL)
            .shouldBeInstanceOf<ParseResult.Success>()
            .plan

    fun unparse(
        model: ModelHandle,
        plan: PlanNode,
        dialect: SqlDialect = SqlDialect.POSTGRESQL,
    ): UnparseResult =
        when (val result = Translator(model).unparseFromRelNode(plan, Language.SQL, dialect)) {
            is UnparseResult.Success -> result.copy(output = result.output.replace(Regex("""\s+"""), " ").trim())
            else -> result
        }

    fun sql(
        model: ModelHandle,
        plan: PlanNode,
        dialect: SqlDialect = SqlDialect.POSTGRESQL,
    ): UnparseResult.Success = unparse(model, plan, dialect).shouldBeInstanceOf<UnparseResult.Success>()

    private fun number(value: Long): Expression =
        Expression.newBuilder().setLiteral(Literal.newBuilder().setIntValue(value).setType("int")).build()

    private fun text(value: String): Expression =
        Expression.newBuilder().setLiteral(Literal.newBuilder().setStringValue(value).setType("text")).build()

    private fun column(name: String): Expression =
        Expression.newBuilder().setColumnRef(ColumnRef.newBuilder().setName(name)).build()

    private fun RowWrite.Builder.value(
        column: String,
        value: Expression,
    ) = addValues(ColumnValue.newBuilder().setName(column).setValue(value))

    private fun RowWrite.Builder.whereId(id: Long) =
        setWhere(
            Expression.newBuilder().setFunction(
                FunctionCall
                    .newBuilder()
                    .setOperation("eq")
                    .addOperands(column("ID"))
                    .addOperands(number(id)),
            ),
        )

    private fun plan(row: RowWrite.Builder): PlanNode =
        PlanNode.newBuilder().setRowWrites(RowWrites.newBuilder().addRows(row)).build()

    fun insert(
        target: QualifiedName,
        id: Long = 1,
        name: String = "new",
    ): PlanNode =
        plan(
            RowWrite
                .newBuilder()
                .setTarget(target)
                .setOp(RowWriteOp.INSERT)
                .value("ID", number(id))
                .value("NAME", text(name)),
        )

    fun update(
        target: QualifiedName,
        readBefore: Boolean,
        id: Long = 1,
        name: String = "changed",
    ): PlanNode =
        plan(
            RowWrite
                .newBuilder()
                .setTarget(target)
                .setOp(RowWriteOp.UPDATE)
                .value("NAME", text(name))
                .whereId(id)
                .also { if (readBefore) it.addReadBefore("NAME") },
        )

    fun delete(
        target: QualifiedName,
        readBefore: Boolean,
        id: Long = 1,
    ): PlanNode =
        plan(
            RowWrite
                .newBuilder()
                .setTarget(target)
                .setOp(RowWriteOp.DELETE)
                .whereId(id)
                .also { if (readBefore) it.addReadBefore("NAME") },
        )

    fun store(
        input: PlanNode,
        target: QualifiedName,
        mode: WriteMode,
        merge: MergeMode = MergeMode.ASSIGN,
        key: String = "k",
        measure: String = "v",
        change: StoreNode.Builder.() -> Unit = {},
    ): PlanNode =
        PlanNode
            .newBuilder()
            .setStore(
                StoreNode
                    .newBuilder()
                    .setInput(input)
                    .setTarget(target)
                    .setMode(mode)
                    .setMerge(merge)
                    .addGrainKeyColumns(key)
                    .setMeasureColumn(measure)
                    .apply(change),
            ).build()
}
