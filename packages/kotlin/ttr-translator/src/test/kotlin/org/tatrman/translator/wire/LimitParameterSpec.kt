// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translator.wire

import com.google.protobuf.Message
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import org.tatrman.plan.v1.LimitOffsetNode
import org.tatrman.plan.v1.ParameterBinding
import org.tatrman.plan.v1.ParameterRef
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.SchemaCode
import org.tatrman.plan.v1.Value
import org.tatrman.translate.v1.Language
import org.tatrman.translate.v1.SqlDialect
import org.tatrman.translator.framework.HartlandJoinModel
import org.tatrman.translator.orchestrator.ParseResult
import org.tatrman.translator.orchestrator.Translator
import org.tatrman.translator.orchestrator.UnparseResult
import org.tatrman.translator.params.PositionalParameters
import org.tatrman.translator.params.SqlParam

/**
 * A `LIMIT {n}` and an `OFFSET {skip}` stand in the plan as parameters. Whoever has the values puts the numbers in; then
 * the SQL is the same as from a text with the numbers. A plan that still has one of them gives no SQL.
 */
class LimitParameterSpec :
    StringSpec({
        val translator = Translator(HartlandJoinModel.handle())
        val numbers = mapOf("n" to 7L, "skip" to 3L)

        fun parse(
            source: String,
            schema: SchemaCode = SchemaCode.DB,
            target: SchemaCode = schema,
            language: Language = Language.SQL,
        ): ParseResult =
            translator.parseToRelNode(
                source,
                language,
                target,
                sourceSchema = schema,
                parameters =
                    if (language == Language.SQL) {
                        listOf("n" to "int", "skip" to "int", "t" to "text", "low" to "int")
                            .filter { (name, _) -> "{$name}" in source }
                            .map { (name, type) -> SqlParam(name, type, null) }
                    } else {
                        emptyList()
                    },
            )

        fun planOf(
            source: String,
            schema: SchemaCode = SchemaCode.DB,
            target: SchemaCode = schema,
        ): PlanNode = parse(source, schema, target).shouldBeInstanceOf<ParseResult.Success>().plan

        fun again(
            plan: PlanNode,
            from: SchemaCode,
        ): PlanNode =
            parse(String(plan.toByteArray(), Charsets.ISO_8859_1), from, SchemaCode.DB, Language.REL_NODE)
                .shouldBeInstanceOf<ParseResult.Success>()
                .plan

        fun limits(message: Message): List<LimitOffsetNode> =
            listOfNotNull(message as? LimitOffsetNode) +
                message.allFields.values
                    .flatMap { it as? List<*> ?: listOf(it) }
                    .filterIsInstance<Message>()
                    .flatMap(::limits)

        /** `limit {n}`, `offset 5` and so on, from the outermost clause inwards. */
        fun clauses(plan: PlanNode): List<String> =
            limits(plan).flatMap {
                listOfNotNull(
                    "limit ${it.limit}".takeIf { _ -> it.hasLimit() },
                    "limit {${it.limitParameter.name}}".takeIf { _ -> it.hasLimitParameter() },
                    "offset ${it.offset}".takeIf { _ -> it.hasOffset() },
                    "offset {${it.offsetParameter.name}}".takeIf { _ -> it.hasOffsetParameter() },
                )
            }

        /** What a service does that has the values. */
        fun filled(message: Message): Message {
            val builder = message.toBuilder()
            message.allFields.forEach { (field, value) ->
                when (value) {
                    is Message -> builder.setField(field, filled(value))
                    is List<*> -> builder.setField(field, value.map { if (it is Message) filled(it) else it })
                }
            }
            if (builder is LimitOffsetNode.Builder) {
                if (builder.hasLimitParameter()) {
                    builder.setLimit(numbers.getValue(builder.limitParameter.name)).clearLimitParameter()
                }
                if (builder.hasOffsetParameter()) {
                    builder.setOffset(numbers.getValue(builder.offsetParameter.name)).clearOffsetParameter()
                }
            }
            return builder.build()
        }

        fun value(
            name: String,
            value: Value,
        ): ParameterBinding =
            ParameterBinding
                .newBuilder()
                .setName(name)
                .setValue(value)
                .build()

        val bindings =
            listOf(
                value("t", Value.newBuilder().setStringValue("a").build()),
                value("low", Value.newBuilder().setIntValue(1).build()),
            )

        fun write(
            plan: PlanNode,
            dialect: SqlDialect = SqlDialect.POSTGRESQL,
            language: Language = Language.SQL,
        ): UnparseResult = translator.unparseFromRelNode(plan, language, dialect, parameters = bindings)

        fun withNumbers(source: String): String =
            numbers.entries.fold(source) { text, (name, number) -> text.replace("{$name}", "$number") }

        val sorted = "SELECT product_id FROM item ORDER BY product_id"
        val forms =
            listOf(
                "$sorted LIMIT {n}" to listOf("limit {n}"),
                "$sorted FETCH NEXT {n} ROWS ONLY" to listOf("limit {n}"),
                "SELECT product_id FROM item LIMIT {n}" to listOf("limit {n}"),
                "$sorted OFFSET {skip} ROWS" to listOf("offset {skip}"),
                "$sorted OFFSET {skip} ROWS FETCH NEXT 25 ROWS ONLY" to listOf("limit 25", "offset {skip}"),
                "$sorted OFFSET 5 ROWS FETCH NEXT {n} ROWS ONLY" to listOf("limit {n}", "offset 5"),
                "$sorted LIMIT {n} OFFSET {skip}" to listOf("limit {n}", "offset {skip}"),
                "SELECT x.product_id FROM ($sorted LIMIT {n}) x" to listOf("limit {n}"),
                "SELECT x.product_id FROM ($sorted LIMIT {n}) x ORDER BY x.product_id LIMIT 3" to
                    listOf("limit 3", "limit {n}"),
                "SELECT x.product_id FROM ($sorted LIMIT {n}) x ORDER BY x.product_id LIMIT {n}" to
                    listOf("limit {n}", "limit {n}"),
                "WITH x AS ($sorted LIMIT 10 OFFSET {skip}) SELECT product_id FROM x" to
                    listOf("limit 10", "offset {skip}"),
                "WITH x AS (SELECT product_id FROM item) ($sorted LIMIT {n})" to listOf("limit {n}"),
                "SELECT product_id FROM item UNION ALL ($sorted LIMIT {n})" to listOf("limit {n}"),
                "SELECT product_id FROM item UNION ALL SELECT product_id FROM item ORDER BY product_id LIMIT {n}" to
                    listOf("limit {n}"),
                // one page of a sorted list
                "$sorted DESC OFFSET {skip} ROWS FETCH NEXT 25 ROWS ONLY;" to listOf("limit 25", "offset {skip}"),
                "SELECT x.product_id FROM ($sorted LIMIT 10 OFFSET {skip}) x" to listOf("limit 10", "offset {skip}"),
                "WITH x AS (SELECT * FROM item), y AS (SELECT product_id FROM x LIMIT {n}) SELECT * FROM y" to
                    listOf("limit {n}"),
                "WITH x AS (WITH y AS ($sorted LIMIT {n}) SELECT * FROM y) SELECT * FROM x" to listOf("limit {n}"),
                "WITH x AS ($sorted LIMIT 5) SELECT product_id FROM x LIMIT {n}" to listOf("limit {n}", "limit 5"),
                "($sorted LIMIT {n}) UNION ALL SELECT product_id FROM item" to listOf("limit {n}"),
                // other parameters before it, beside it and after it; the second one needs its type
                "SELECT product_id FROM item WHERE product_id > {low} ORDER BY product_id LIMIT {n}" to
                    listOf("limit {n}"),
                "SELECT product_id FROM item WHERE product_name LIKE {t} || '%' ORDER BY product_id LIMIT {n}" to
                    listOf("limit {n}"),
                "SELECT x.product_id FROM ($sorted LIMIT {n}) x WHERE x.product_id > {low}" to listOf("limit {n}"),
            )

        forms.forEach { (sql, clauses) ->
            "the plan carries it: $sql" { clauses(planOf(sql)) shouldContainExactly clauses }

            "a plan that comes back keeps it: $sql" {
                clauses(again(planOf(sql), SchemaCode.DB)) shouldContainExactly clauses
            }

            "with the numbers put in, the SQL is that of the text with the numbers: $sql" {
                val plan = planOf(sql)
                clauses(plan) shouldContainExactly clauses
                listOf(SqlDialect.POSTGRESQL, SqlDialect.MSSQL, SqlDialect.DUCKDB).forEach { dialect ->
                    val one = write(filled(plan) as PlanNode, dialect).shouldBeInstanceOf<UnparseResult.Success>()
                    val other = write(planOf(withNumbers(sql)), dialect).shouldBeInstanceOf<UnparseResult.Success>()
                    one.output shouldBe other.output
                    one.parameters.map { it.name } shouldBe other.parameters.map { it.name }
                }
            }

            "no SQL is written from a plan that still has it: $sql" {
                listOf(SqlDialect.POSTGRESQL, SqlDialect.MSSQL, SqlDialect.DUCKDB).forEach { dialect ->
                    val failure = write(planOf(sql), dialect).shouldBeInstanceOf<UnparseResult.Failure>()
                    failure.code shouldBe "limit_by_name"
                    val first = if ("{skip}" in sql) "OFFSET {skip}" else "LIMIT {n}"
                    failure.message shouldContain first
                }
            }
        }

        "a question over entities keeps it through both halves" {
            listOf(
                "SELECT product_id FROM product ORDER BY product_id LIMIT {n} OFFSET {skip}" to
                    listOf("limit {n}", "offset {skip}"),
                "SELECT x.product_id FROM (SELECT product_id FROM product ORDER BY product_id LIMIT {n}) x" to
                    listOf("limit {n}"),
            ).forEach { (sql, clauses) ->
                val first = planOf(sql, SchemaCode.ER)
                clauses(first) shouldContainExactly clauses
                clauses(again(first, SchemaCode.ER)) shouldContainExactly clauses
                clauses(planOf(sql, SchemaCode.ER, SchemaCode.DB)) shouldContainExactly clauses
            }
        }

        "a limit in a condition is carried or refused, and never lost" {
            listOf(
                "SELECT product_id FROM item WHERE product_id IN ($sorted LIMIT {n})",
                "SELECT product_id FROM item WHERE EXISTS ($sorted LIMIT {n})",
                "SELECT product_id, ($sorted LIMIT {n}) AS first_id FROM item",
            ).forEach { sql ->
                when (val result = parse(sql)) {
                    is ParseResult.Success -> clauses(result.plan) shouldContainExactly listOf("limit {n}")
                    is ParseResult.Failure -> result.code shouldBe "limit_by_name"
                }
            }
        }

        "a `?` without a name has nothing to be carried by, and is refused at the end of the statement too" {
            listOf("$sorted LIMIT ?", "$sorted OFFSET ?", "SELECT x.product_id FROM ($sorted LIMIT ?) x").forEach {
                parse(it).shouldBeInstanceOf<ParseResult.Failure>().code shouldBe "limit_by_name"
            }
        }

        "its name is found by its place, like that of any parameter" {
            val plan = planOf("SELECT product_id FROM item WHERE product_id > {low} ORDER BY product_id LIMIT {n}")
            PositionalParameters.namesByIndex(plan).values shouldContain "n"
        }

        val scan = planOf("SELECT product_id FROM item")

        fun limited(edit: LimitOffsetNode.Builder.() -> Unit): PlanNode =
            PlanNode
                .newBuilder()
                .setLimitOffset(LimitOffsetNode.newBuilder().setInput(scan).apply(edit))
                .build()
        val n = ParameterRef.newBuilder().setName("n").build()

        "a number and a parameter for the same clause are refused, by who reads the plan and by who writes SQL" {
            listOf(
                limited { setLimit(5).setLimitParameter(n) },
                limited { setOffset(5).setOffsetParameter(n) },
            ).forEach { plan ->
                val source = String(plan.toByteArray(), Charsets.ISO_8859_1)
                val read = parse(source, language = Language.REL_NODE).shouldBeInstanceOf<ParseResult.Failure>()
                read.code shouldBe "limit_by_name"
                write(plan).shouldBeInstanceOf<UnparseResult.Failure>().code shouldBe "limit_by_name"
            }
        }

        "the other languages that are written from a plan refuse it too" {
            listOf(Language.DATAFRAME_DSL, Language.TRANSFORMATION_DSL).forEach { language ->
                val failure = write(limited { setLimitParameter(n) }, language = language)
                failure.shouldBeInstanceOf<UnparseResult.Failure>().code shouldBe "limit_by_name"
            }
        }

        "a plan written as a plan keeps it" {
            val plan = limited { setLimitParameter(n) }
            val out = write(plan, language = Language.REL_NODE).shouldBeInstanceOf<UnparseResult.Success>()
            PlanNode.parseFrom(out.output.toByteArray(Charsets.ISO_8859_1)) shouldBe plan
        }
    })
