// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translator.wire

import com.google.protobuf.Message
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldNotContain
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
            types: Map<String, String> = mapOf("n" to "int", "skip" to "int", "t" to "text", "low" to "int"),
        ): ParseResult =
            translator.parseToRelNode(
                source,
                language,
                target,
                sourceSchema = schema,
                parameters =
                    if (language == Language.SQL) {
                        types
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

        /** What a service does that has the values; an empty one is no limit. */
        fun filled(
            message: Message,
            numbers: Map<String, Long?>,
        ): Message {
            val builder = message.toBuilder()
            message.allFields.forEach { (field, value) ->
                when (value) {
                    is Message -> builder.setField(field, filled(value, numbers))
                    is List<*> -> builder.setField(field, value.map { if (it is Message) filled(it, numbers) else it })
                }
            }
            if (builder is LimitOffsetNode.Builder) {
                if (builder.hasLimitParameter()) {
                    numbers.getValue(builder.limitParameter.name)?.let(builder::setLimit)
                    builder.clearLimitParameter()
                }
                if (builder.hasOffsetParameter()) {
                    numbers.getValue(builder.offsetParameter.name)?.let(builder::setOffset)
                    builder.clearOffsetParameter()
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
                value("p", Value.newBuilder().setFloatValue(2.5).build()),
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
                // where SQL Server needs brackets with a name, and a total without a frame
                "($sorted LIMIT {n}) UNION ALL SELECT product_id FROM item UNION ALL SELECT product_id FROM item" to
                    listOf("limit {n}"),
                "SELECT product_id FROM item UNION SELECT 1 AS product_id UNION ($sorted LIMIT 10 OFFSET {skip})" to
                    listOf("limit 10", "offset {skip}"),
                "SELECT x.product_id, SUM(x.product_id) OVER () AS s FROM ($sorted LIMIT {n}) x" to listOf("limit {n}"),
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
                    val one =
                        write(
                            filled(plan, numbers) as PlanNode,
                            dialect,
                        ).shouldBeInstanceOf<UnparseResult.Success>()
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

        // The first page, and an empty limit: the clause is gone, and SQL Server takes no ORDER BY in a derived table then.
        val idle =
            listOf(
                "$sorted OFFSET {skip} ROWS" to mapOf("skip" to 0L),
                "$sorted OFFSET {skip} ROWS" to mapOf("skip" to null),
                "$sorted LIMIT {n}" to mapOf("n" to null),
                "$sorted LIMIT {n} OFFSET {skip}" to mapOf("n" to null, "skip" to 0L),
                "SELECT product_id FROM item ORDER BY product_name LIMIT {n}" to mapOf("n" to null),
            )
        val dialects = listOf(SqlDialect.POSTGRESQL, SqlDialect.MSSQL, SqlDialect.DUCKDB)

        fun sqlOf(
            plan: PlanNode,
            dialect: SqlDialect,
        ) = write(plan, dialect).shouldBeInstanceOf<UnparseResult.Success>().output

        idle.forEach { (inner, given) ->
            val plain = inner.substringBefore(" ORDER BY")
            listOf(
                "SELECT x.product_id FROM (%s) x ORDER BY x.product_id DESC LIMIT 3",
                "SELECT x.product_id FROM (%s) x WHERE x.product_id > 1",
                "SELECT COUNT(*) AS c FROM (%s) x",
                "SELECT DISTINCT x.product_id FROM (%s) x",
                "SELECT i.product_name FROM item i JOIN (%s) x ON i.product_id = x.product_id",
                "SELECT i.product_name FROM (%s) x LEFT JOIN item i ON i.product_id = x.product_id",
                "WITH x AS (%s) SELECT product_id FROM x WHERE product_id > 1",
                "SELECT product_id FROM item UNION ALL (%s)",
                "(%s) UNION ALL SELECT product_id FROM item UNION ALL SELECT product_id FROM item",
                "SELECT x.product_id, SUM(x.product_id) OVER () AS s FROM (%s) x WHERE x.product_id > 1",
                "SELECT y.p FROM (SELECT x.product_id AS p FROM (%s) x) y WHERE y.p > 1",
            ).forEach { around ->
                "an inner order goes with its clause: ${around.format(inner)} with $given" {
                    dialects.forEach { dialect ->
                        sqlOf(filled(planOf(around.format(inner)), given) as PlanNode, dialect) shouldBe
                            sqlOf(planOf(around.format(plain)), dialect)
                    }
                }
            }

            "over entities too, in either half: $inner with $given" {
                val around = "SELECT x.product_id FROM (%s) x WHERE x.product_id > 1"
                val first = planOf(around.format(inner.replace("item", "product")), SchemaCode.ER)
                val expected =
                    again(planOf(around.format(plain.replace("item", "product")), SchemaCode.ER), SchemaCode.ER)
                listOf(
                    again(filled(first, given) as PlanNode, SchemaCode.ER),
                    filled(again(first, SchemaCode.ER), given) as PlanNode,
                ).forEach { sqlOf(it, SqlDialect.MSSQL) shouldBe sqlOf(expected, SqlDialect.MSSQL) }
            }

            "the answer's own order stays: $inner with $given" {
                val ordered = inner.substringBefore(" LIMIT").substringBefore(" OFFSET")
                dialects.forEach { dialect ->
                    val answer = filled(planOf(inner), given) as PlanNode
                    sqlOf(answer, dialect) shouldBe sqlOf(planOf(ordered), dialect)

                    // a service can set a window of its own on it
                    fun window(plan: PlanNode) =
                        PlanNode
                            .newBuilder()
                            .setLimitOffset(
                                LimitOffsetNode.newBuilder().setInput(plan).setLimit(3),
                            ).build()
                    sqlOf(window(answer), dialect) shouldBe sqlOf(window(planOf(ordered)), dialect)
                }
            }

            "nothing but projections around it is good SQL Server text: $inner with $given" {
                listOf(
                    "SELECT x.product_id FROM (%s) x",
                    "SELECT x.product_id + 1 AS p FROM (%s) x",
                    "SELECT x.product_id + 1 AS p FROM (%s) x LIMIT 3",
                    "SELECT x.product_id, ROW_NUMBER() OVER (ORDER BY x.product_id) AS r FROM (%s) x",
                ).forEach { around ->
                    val sql = sqlOf(filled(planOf(around.format(inner)), given) as PlanNode, SqlDialect.MSSQL)
                    withClue(sql) { orderInDerivedTable(sql) shouldBe false }
                }
            }
        }

        val wholeNumber = Regex("""CAST\(\? AS (BIGINT|INTEGER|INT)\)""")

        // Both write the statement anew before the validation: the pair as single comparisons, the limit as a bare `?`.
        listOf("", "float").forEach { type ->
            listOf(
                "(product_id, product_name) = ({p}, 'a')",
                "(product_id, product_name) <> ({p}, 'a')",
                "(product_id, product_name) IN (({p}, 'a'), (7, 'b'))",
                "(product_id, product_name) NOT IN (({p}, 'a'), (7, 'b'))",
            ).forEach { pair ->
                "a pair with a parameter beside a limit with one, sent as '$type': $pair" {
                    val source =
                        "SELECT product_id FROM item WHERE $pair ORDER BY product_id LIMIT {n} OFFSET {skip}"
                    val types = mapOf("n" to "int", "skip" to "int", "p" to type)
                    val plan = parse(source, types = types).shouldBeInstanceOf<ParseResult.Success>().plan
                    clauses(plan) shouldContainExactly listOf("limit {n}", "offset {skip}")
                    val numbered =
                        parse(withNumbers(source), types = types).shouldBeInstanceOf<ParseResult.Success>().plan
                    dialects.forEach { dialect ->
                        val sql = sqlOf(filled(plan, numbers) as PlanNode, dialect)
                        sql shouldBe sqlOf(numbered, dialect)
                        withClue(sql) { wholeNumber.containsMatchIn(sql) shouldBe false }
                    }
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

        // Beside a limit by name, a parameter that is sent without a type: where it stands tells the type. So the
        // measure is the same statement with the type declared. A cast to the column's type would make 2 of 2.5.
        val page = "ORDER BY product_id LIMIT {n} OFFSET {skip}"
        val both = listOf("limit {n}", "offset {skip}")
        listOf(
            "SELECT product_id, product_id + {p} AS r FROM item $page" to both,
            "SELECT product_id, CAST(product_id + {p} AS FLOAT) AS r FROM item $page" to both,
            "SELECT product_id, product_name || {t} AS t FROM item WHERE product_id < {p} $page" to both,
            "SELECT product_id, product_name || {t} AS t FROM item WHERE COALESCE({p}, 0) > product_id $page" to both,
            "SELECT product_id, product_id * {p} AS r, product_name || {t} AS t FROM item $page" to both,
            "SELECT x.product_id FROM (SELECT product_id, product_id + {p} AS r FROM item $page) x WHERE x.r > {q}" to
                both,
            "SELECT x.product_id + {p} AS r FROM (SELECT product_id FROM item $page) x WHERE x.product_id + {q} > 8" to
                both,
            "WITH x AS (SELECT product_id FROM item WHERE product_id + {p} > 8 $page) " +
                "SELECT product_id + {q} AS r FROM x" to both,
            "(SELECT product_id FROM item WHERE product_id + {p} > 8 ORDER BY product_id LIMIT {n}) UNION ALL " +
                "SELECT product_id FROM item WHERE product_id + {q} > 8" to listOf("limit {n}"),
            // one parameter in both places
            "SELECT product_id + {n} AS r FROM item ORDER BY product_id LIMIT {n}" to listOf("limit {n}"),
        ).forEach { (sql, clauses) ->
            fun types(
                beside: String,
                limit: String,
            ) = mapOf("p" to beside, "q" to beside, "t" to "text", "n" to limit, "skip" to limit)

            fun read(
                source: String,
                beside: String,
                limit: String,
            ) = withClue("'$beside', '$limit': $source") {
                parse(source, types = types(beside, limit)).shouldBeInstanceOf<ParseResult.Success>().plan
            }

            "beside a parameter without a type: $sql" {
                val declared = read(sql, "int", "int")
                clauses(declared) shouldContainExactly clauses
                listOf("int", "").forEach { limit ->
                    val plan = read(sql, "", limit)
                    clauses(plan) shouldContainExactly clauses
                    dialects.forEach { dialect ->
                        listOf(
                            Value.newBuilder().setFloatValue(2.5).build(),
                            Value.newBuilder().setIntValue(2).build(),
                        ).forEach { given ->
                            val values =
                                listOf(
                                    value("p", given),
                                    value("q", given),
                                    value("n", Value.newBuilder().setIntValue(7).build()),
                                    value("t", Value.newBuilder().setStringValue("a").build()),
                                )

                            fun text(plan: PlanNode) =
                                translator
                                    .unparseFromRelNode(plan, Language.SQL, dialect, parameters = values)
                                    .shouldBeInstanceOf<UnparseResult.Success>()
                            val one = text(filled(plan, numbers) as PlanNode)
                            val other = text(filled(declared, numbers) as PlanNode)
                            // PostgreSQL gets the type at a check for an empty value, where one is declared
                            one.output shouldBe other.output.replace("CAST(? AS BIGINT) IS NOT NULL", "? IS NOT NULL")
                            one.parameters.map { it.name } shouldBe other.parameters.map { it.name }
                            if ("{n} AS" !in sql) {
                                one.output shouldBe text(read(withNumbers(sql), "", limit)).output
                                one.parameters.map { it.name } shouldNotContain "n"
                            }
                        }
                    }
                }
            }
        }

        "over entities, in both halves, beside a parameter without a type" {
            val sql = "SELECT product_id, CAST(product_id + {p} AS FLOAT) AS r FROM product $page"
            val (plain, declared) =
                listOf("", "int").map { type ->
                    val types = mapOf("p" to type, "n" to type, "skip" to type)
                    val first = parse(sql, SchemaCode.ER, types = types).shouldBeInstanceOf<ParseResult.Success>().plan
                    again(first, SchemaCode.ER).also { clauses(it) shouldContainExactly both }
                }
            dialects.forEach {
                sqlOf(filled(plain, numbers) as PlanNode, it) shouldBe sqlOf(filled(declared, numbers) as PlanNode, it)
            }
        }

        "a parameter that an inner query with a limit selects keeps its decimals" {
            val inner = "(SELECT {p} AS lim FROM item ORDER BY product_id LIMIT {n})"
            val types = mapOf("p" to "", "n" to "")

            fun text(condition: String): String {
                val sql = "SELECT s.product_id FROM store_sales s, $inner a WHERE $condition"
                val plan = withClue(sql) { parse(sql, types = types).shouldBeInstanceOf<ParseResult.Success>().plan }
                clauses(plan) shouldContainExactly listOf("limit {n}")
                return sqlOf(filled(plan, numbers) as PlanNode, SqlDialect.POSTGRESQL)
            }
            text("s.product_id < a.lim") shouldContain "AS DECIMAL(38, 19))"
            text("s.revenue < a.lim") shouldContain "AS DOUBLE PRECISION)"
        }

        "where nothing tells its type, the type is asked for, and not the limit refused" {
            listOf(
                "SELECT {p} + {q} AS r FROM item ORDER BY product_id LIMIT {n}",
                "SELECT x.r FROM (SELECT {p} + {q} AS r FROM item ORDER BY product_id LIMIT {n}) x",
                "SELECT x.r + 1 AS r FROM (SELECT {p} AS r FROM item ORDER BY product_id LIMIT {n}) x",
            ).forEach { sql ->
                val result = parse(sql, types = mapOf("p" to "", "q" to "", "n" to ""))
                val refused = withClue(sql) { result.shouldBeInstanceOf<ParseResult.Failure>() }
                refused.code shouldBe "validation_failed"
                refused.message shouldContain "'{p}' was sent without a type"
            }
        }

        "a limit in a condition is named, also where a parameter before it needs its type" {
            val inCondition = "product_id IN ($sorted LIMIT {n})"
            listOf(
                "SELECT product_id FROM item WHERE $inCondition",
                "SELECT product_id FROM item WHERE product_id + {p} > 8 AND $inCondition",
                "SELECT product_id FROM item WHERE product_name LIKE {t} || '%' AND $inCondition",
                "SELECT product_id FROM item WHERE $inCondition AND product_id + {p} > 8",
            ).forEach { sql ->
                withClue(sql) {
                    val result = parse(sql, types = mapOf("p" to "", "t" to "text", "n" to "int"))
                    val refused = result.shouldBeInstanceOf<ParseResult.Failure>()
                    refused.code shouldBe "limit_by_name"
                    refused.message shouldContain "LIMIT {n}"
                }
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

/** An ORDER BY inside brackets whose SELECT has neither TOP nor OFFSET: error 1033 of SQL Server. */
private fun orderInDerivedTable(sql: String): Boolean {
    val open = ArrayDeque<StringBuilder>()
    for (c in sql) {
        when (c) {
            '(' -> {
                open.lastOrNull()?.append(c)
                open.addLast(StringBuilder())
            }
            ')' -> {
                val own = open.removeLast().toString()
                if (own.trim().startsWith("SELECT") &&
                    "ORDER BY" in own &&
                    "TOP (" !in own &&
                    "OFFSET" !in own
                ) {
                    return true
                }
            }
            else -> open.lastOrNull()?.append(c)
        }
    }
    return false
}
