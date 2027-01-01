// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.emit.sql

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.tatrman.translate.v1.SqlDialect
import org.tatrman.ttrp.ast.SourceLocation
import org.tatrman.ttrp.expr.AggregateCall
import org.tatrman.ttrp.expr.CaseWhen
import org.tatrman.ttrp.expr.Cast
import org.tatrman.ttrp.expr.CatalogId
import org.tatrman.ttrp.expr.ColumnRef
import org.tatrman.ttrp.expr.Expression
import org.tatrman.ttrp.expr.FunctionCall
import org.tatrman.ttrp.expr.Literal
import org.tatrman.ttrp.expr.LiteralValue
import org.tatrman.ttrp.expr.ParamRef
import org.tatrman.ttrp.expr.TtrpType
import org.tatrman.ttrp.graph.model.Aggregate
import org.tatrman.ttrp.graph.model.Aggregation
import org.tatrman.ttrp.graph.model.Filter
import org.tatrman.ttrp.graph.model.Join
import org.tatrman.ttrp.graph.model.JoinType
import org.tatrman.ttrp.graph.model.Node
import org.tatrman.ttrp.graph.model.Project

/** A query server binds a decimal parameter as a float, and what is computed of it is one, from step to step. */
class ParameterFloatsSpec :
    StringSpec({
        val loc = SourceLocation.UNKNOWN
        val params = mapOf("rate" to PlanParam(0, "decimal"), "days" to PlanParam(1, "int"))
        val engines = listOf(SqlDialect.POSTGRESQL, SqlDialect.MSSQL)

        fun column(
            name: String,
            side: String? = null,
        ) = ColumnRef(side, name, loc)

        fun call(
            name: String,
            vararg args: Expression,
        ) = FunctionCall(CatalogId(name), args.toList(), loc)

        fun number(raw: String) = Literal(LiteralValue.Num(raw), loc)

        val rate = ParamRef("rate", loc)
        val product = FunctionCall(CatalogId.MUL, listOf(rate, column("amount")), loc)
        val row = listOf(EmitColumn("amount", "decimal"), EmitColumn("share", "decimal", isFloat = true))

        fun floats(
            engine: SqlDialect,
            node: Node,
            inputs: List<List<EmitColumn>>,
            names: List<String>,
        ) = ParameterFloats(engine, params)
            .mark(node, inputs, names.map { EmitColumn(it, "decimal") }, emptySet())
            .filter { it.isFloat }
            .map { it.name }

        "a number is a float where a decimal parameter or such a column is in it" {
            val yes =
                listOf(
                    rate,
                    product,
                    column("share"),
                    call("fn.abs", product),
                    call("fn.coalesce", column("amount"), rate),
                    call("fn.nullif", column("share"), number("0")),
                    AggregateCall(CatalogId("fn.sum"), listOf(column("share")), false, loc),
                    CaseWhen(listOf(column("flag") to number("1")), product, loc),
                )
            val no =
                listOf(
                    column("amount"),
                    ParamRef("days", loc),
                    Cast(rate, TtrpType.Decimal(19, 4), loc),
                    call("op.mul", Cast(rate, TtrpType.Decimal(19, 4), loc), column("amount")),
                    call("fn.nullif", column("amount"), rate),
                    AggregateCall(CatalogId("fn.count"), listOf(column("share")), false, loc),
                    CaseWhen(listOf(call("op.gt", column("amount"), rate) to number("1")), number("0"), loc),
                )
            for (engine in engines) {
                val floats = ParameterFloats(engine, params)
                yes.filterNot { floats.holds(it, listOf(row)) } shouldBe emptyList()
                no.filter { floats.holds(it, listOf(row)) } shouldBe emptyList()
            }
            // DuckDB is given the parameter itself: only a column that is kept from another statement counts there.
            val inDuckDb = ParameterFloats(SqlDialect.DUCKDB, params)
            inDuckDb.holds(product, listOf(row)) shouldBe false
            inDuckDb.holds(column("share"), listOf(row)) shouldBe true
        }

        "it goes from step to step with the column" {
            val pg = SqlDialect.POSTGRESQL
            val project =
                Project("p", "p", loc, listOf(product, column("share"), column("amount")), listOf("x", "again", null))
            floats(pg, project, listOf(row), listOf("x", "again", "amount")) shouldBe listOf("x", "again")
            val over = Project("p", "p", loc, listOf(column("amount")), listOf("share"), passthrough = true)
            floats(pg, over, listOf(row), listOf("amount", "share")) shouldBe emptyList()
            val beside = Project("p", "p", loc, listOf(product), listOf("x"), passthrough = true)
            floats(pg, beside, listOf(row), listOf("amount", "share", "x")) shouldBe listOf("share", "x")

            val filter = Filter("f", "f", loc, column("share"))
            floats(pg, filter, listOf(row), listOf("amount", "share")) shouldBe listOf("share")

            val sums =
                listOf("share", "amount").map { name ->
                    Aggregation("of_$name", AggregateCall(CatalogId("fn.sum"), listOf(column(name)), false, loc))
                }
            val groups = Aggregate("a", "a", loc, listOf("share"), sums)
            floats(pg, groups, listOf(row), listOf("share", "of_share", "of_amount")) shouldBe
                listOf("share", "of_share")
        }

        "a join keeps it with the column of the right side" {
            val pg = SqlDialect.POSTGRESQL
            val on = FunctionCall(CatalogId.EQ, listOf(column("k", "left"), column("k", "right")), loc)
            val plain = listOf(EmitColumn("k", "int"), EmitColumn("share", "decimal"))
            val float = listOf(EmitColumn("k", "int"), EmitColumn("share", "decimal", isFloat = true))

            fun join(type: JoinType) = Join("j", "j", loc, type, on)
            val names = JoinDedup.survivors(plain.map { it.name }, float.map { it.name }, setOf("k")).map { it.second }
            floats(pg, join(JoinType.INNER), listOf(plain, float), names) shouldBe listOf(names.last())
            floats(pg, join(JoinType.INNER), listOf(float, plain), names) shouldBe listOf("share")
            floats(pg, join(JoinType.SEMI), listOf(plain, float), listOf("k", "share")) shouldBe emptyList()
            floats(pg, join(JoinType.ANTI), listOf(float, plain), listOf("k", "share")) shouldBe listOf("share")

            val sides = ParameterFloats(pg, params)
            sides.holds(column("share", "left"), listOf(plain, float)) shouldBe false
            sides.holds(column("share", "right"), listOf(plain, float)) shouldBe true
        }

        "a kept column is rounded as a float in DuckDB, also where the type says its digits" {
            val typed = ColumnRef(null, "share", loc, TtrpType.Decimal(scale = 4))
            val rounded = FunctionCall(CatalogId("fn.round"), listOf(typed, number("2")), loc)

            fun written(
                engine: SqlDialect,
                isFloat: Boolean,
            ): Expression {
                val kept = listOf(EmitColumn("share", "decimal", isFloat = isFloat))
                return EngineRounding(engine, params, listOf(kept)).of(rounded)
            }
            for (engine in listOf(SqlDialect.DUCKDB, SqlDialect.POSTGRESQL)) {
                written(engine, isFloat = true) shouldNotBe rounded
                written(engine, isFloat = false) shouldBe rounded
            }
            // SQL Server keeps the text that it has for the type.
            written(SqlDialect.MSSQL, isFloat = true) shouldBe rounded
        }
    })
