// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.conform

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.tatrman.plan.v1.ParameterBinding
import org.tatrman.plan.v1.QualifiedName
import org.tatrman.plan.v1.SchemaCode
import org.tatrman.plan.v1.Value
import org.tatrman.translate.v1.Language
import org.tatrman.translate.v1.SqlDialect
import org.tatrman.translator.framework.EntityMapping
import org.tatrman.translator.framework.InMemoryModelHandle
import org.tatrman.translator.framework.ModelAttribute
import org.tatrman.translator.framework.ModelColumn
import org.tatrman.translator.framework.ModelEntity
import org.tatrman.translator.framework.ModelTable
import org.tatrman.translator.framework.SurfaceType
import org.tatrman.translator.orchestrator.ParseResult
import org.tatrman.translator.orchestrator.Translator
import org.tatrman.translator.orchestrator.UnparseResult
import org.tatrman.translator.params.SqlParam
import org.tatrman.ttrp.emit.recipe.RecipeStatements
import java.math.BigDecimal
import java.time.LocalDateTime

/**
 * A recipe groups by a column that a parameter helps to compute. An engine binds every `?` by itself, so it cannot know
 * that two expressions are one value where each has a `?`: the column has to be computed once and grouped by its name.
 *
 * Each form runs on DuckDB and Polars, and on PostgreSQL both as the compiler writes it and as a query server writes it
 * again (`TTRP_CONFORM_PG=1`, see [RecipePlanted.pgEngine]).
 */
class RecipeGroupByParameterSpec :
    FunSpec({
        val q = "\"\"\""
        val line = "er.entity.return_request_line"
        val some = "WHERE l.request_number = 990"

        // ---- seven lines: 0.40 * 10 is 4, so three of them are 0 in the choice below and four are 1 ----

        val numbers =
            "INSERT INTO return_request_line " +
                "(rl_line_id, rl_request_number, rl_line_no, rl_item_sk, rl_quantity, rl_unit_price) VALUES " +
                "(9901, 990, 1, 101, 1, 2.50), (9902, 990, 1, 101, 4, NULL), (9903, 990, 1, 101, 4, 15.00), " +
                "(9904, 990, 1, 101, 5, 2.50), (9905, 990, 1, 101, 7, 14.50), (9906, 990, 1, 101, 8, NULL), " +
                "(9907, 990, 1, 101, 11, 3.00);\n" +
                // As many pieces as item 101 has a week later, so that the later of the two is the one to keep.
                "INSERT INTO inventory (inv_date_sk, inv_item_sk, inv_warehouse_sk, inv_quantity_on_hand) VALUES " +
                "((DATE '2026-10-26' - DATE '1900-01-02') + 2415022, 103, 1, 40);"
        val choice = "CASE WHEN l.quantity > :abuse_share * 10 THEN 1 ELSE 0 END"

        /** An earlier step with the column `s`, and then [next]. */
        fun step(
            s: String,
            next: String = "SELECT v.s AS k, count(v.line_id) AS x FROM v GROUP BY v.s",
        ) = "WITH v AS (SELECT l.line_id, l.request_number, l.quantity, $s AS s FROM $line l $some) $next"

        class Case(
            val name: String,
            val body: String,
            val rows: List<String>,
            val inOrder: Boolean = false,
            /** A query server needs a calendar for it, which the one below has not. */
            val served: Boolean = true,
        )

        fun sql(
            name: String,
            text: String,
            vararg rows: String,
            inOrder: Boolean = false,
        ) = Case(name, "${q}sql\n$text\n$q", rows.toList(), inOrder)

        fun steps(
            name: String,
            text: String,
            vararg rows: String,
            served: Boolean = true,
        ) = Case(name, "{\n$text\n}", rows.toList(), served = served)

        val lines = "load(er.entity.return_request_line) -> filter(request_number = 990)"
        val cases =
            listOf(
                sql("a choice", step(choice), "0|3", "1|4"),
                sql(
                    "a sum",
                    step("l.quantity + :abuse_share"),
                    "1.4|1",
                    "4.4|2",
                    "5.4|1",
                    "7.4|1",
                    "8.4|1",
                    "11.4|1",
                ),
                sql("the parameter alone", step(":abuse_share"), "0.4|7"),
                sql("a rounded product", step("round(l.quantity * :abuse_share)"), "0|1", "2|3", "3|2", "4|1"),
                sql(
                    "a value in place of none",
                    step("coalesce(l.unit_price, :small_value)"),
                    "2.5|2",
                    "3|1",
                    "14.5|1",
                    "15|3",
                ),
                sql(
                    "a cast",
                    step("cast(:abuse_share * l.quantity as decimal(19, 2))"),
                    "0.4|1",
                    "1.6|2",
                    "2|1",
                    "2.8|1",
                    "3.2|1",
                    "4.4|1",
                ),
                sql(
                    "a choice by the day of the run",
                    "WITH v AS (SELECT o.order_number, CASE WHEN o.delivered_date >= :as_of - :return_window " +
                        "THEN 1 ELSE 0 END AS s FROM er.entity.order o) " +
                        "SELECT v.s AS k, count(v.order_number) AS x FROM v GROUP BY v.s",
                    "0|10",
                    "1|2",
                ),
                sql(
                    "a plain key beside it",
                    step(
                        choice,
                        "SELECT v.s AS k, v.request_number AS r, count(v.line_id) AS x FROM v " +
                            "GROUP BY v.s, v.request_number",
                    ),
                    "0|990|3",
                    "1|990|4",
                ),
                sql(
                    "its column is a key too",
                    step(
                        choice,
                        "SELECT v.quantity AS k, v.s AS x, count(v.line_id) AS n FROM v GROUP BY v.quantity, v.s",
                    ),
                    "1|0|1",
                    "4|0|2",
                    "5|1|1",
                    "7|1|1",
                    "8|1|1",
                    "11|1|1",
                ),
                sql(
                    "a condition on the key after the grouping",
                    step(choice) + " HAVING v.s = 1",
                    "1|4",
                ),
                sql(
                    "a sum in such a condition",
                    step("l.quantity + :abuse_share") + " HAVING v.s > 8",
                    "8.4|1",
                    "11.4|1",
                ),
                sql(
                    "a condition on the key before the grouping",
                    step(choice, "SELECT v.s AS k, count(v.line_id) AS x FROM v WHERE v.s = 1 GROUP BY v.s"),
                    "1|4",
                ),
                sql(
                    "a value computed from the key",
                    step(choice, "SELECT v.s * 2 AS k, count(v.line_id) AS x FROM v GROUP BY v.s"),
                    "0|3",
                    "2|4",
                ),
                // A recipe's output has the key too, on every engine and without a parameter as well.
                sql(
                    "a key that the text does not select",
                    step(choice, "SELECT max(v.line_id) AS k, count(v.line_id) AS x FROM v GROUP BY v.s"),
                    "0|9903|3",
                    "1|9907|4",
                ),
                sql("a key without a total", step(choice, "SELECT v.s AS k, 1 AS x FROM v GROUP BY v.s"), "0|1", "1|1"),
                sql(
                    "grouped and then joined",
                    step(
                        choice,
                        ", g AS (SELECT v.s, count(v.line_id) AS c FROM v GROUP BY v.s) " +
                            "SELECT v.line_id AS k, g.c AS x FROM v JOIN g ON g.s = v.s",
                    ),
                    "9901|3",
                    "9902|3",
                    "9903|3",
                    "9904|4",
                    "9905|4",
                    "9906|4",
                    "9907|4",
                ),
                sql(
                    "joined and then grouped",
                    "WITH v AS (SELECT l.line_id, CASE WHEN l.quantity > :abuse_share * 10 THEN b.line_no ELSE 0 END " +
                        "AS s FROM $line l JOIN $line b ON b.line_id = l.line_id $some) " +
                        "SELECT v.s AS k, count(v.line_id) AS x FROM v GROUP BY v.s",
                    "0|3",
                    "1|4",
                ),
                sql(
                    "computed two steps before",
                    step(
                        choice,
                        ", u AS (SELECT v.line_id, v.s + 1 AS s FROM v) " +
                            "SELECT u.s AS k, count(u.line_id) AS x FROM u GROUP BY u.s",
                    ),
                    "1|3",
                    "2|4",
                ),
                sql("sorted by the key", step(choice) + " ORDER BY v.s", "0|3", "1|4", inOrder = true),
                sql(
                    "the last one by the key",
                    step(choice, "SELECT v.s AS k, count(v.line_id) AS x FROM v GROUP BY v.s ORDER BY k DESC LIMIT 1"),
                    "1|4",
                ),
                // The cut lies between two keys, so that a sort by the other column gives other rows.
                sql(
                    "sorted by the key, and another column has its name",
                    step(
                        "CASE WHEN l.quantity > :abuse_share * 10 THEN 0 ELSE 1 END",
                        "SELECT v.s AS late, v.quantity AS s, count(v.line_id) AS n FROM v " +
                            "GROUP BY v.s, v.quantity ORDER BY late DESC LIMIT 2",
                    ),
                    "1|1|1",
                    "1|4|2",
                ),
                sql(
                    "without a parameter and a grouping: two columns change their names",
                    "SELECT l.unit_price AS line_id, l.line_id AS unit_price FROM $line l $some " +
                        "AND l.unit_price IS NOT NULL ORDER BY line_id DESC LIMIT 2",
                    "15|9903",
                    "14.5|9905",
                    inOrder = true,
                ),
                sql(
                    "without a parameter: two keys change their names",
                    "SELECT l.unit_price AS quantity, l.quantity AS unit_price, count(l.line_id) AS n FROM $line l " +
                        "$some AND l.unit_price IS NOT NULL GROUP BY l.unit_price, l.quantity " +
                        "ORDER BY quantity DESC LIMIT 2",
                    "15|4|1",
                    "14.5|7|1",
                    inOrder = true,
                ),
                sql(
                    "without a parameter: two columns change their names, and the next step their order",
                    "WITH a AS (SELECT l.quantity AS line_id, l.line_id AS quantity, l.item FROM $line l $some " +
                        "ORDER BY line_id DESC, quantity LIMIT 3) SELECT a.item, a.quantity, a.line_id FROM a",
                    "101|9907|11",
                    "101|9906|8",
                    "101|9905|7",
                ),
                sql(
                    "without a parameter: two columns change their names, and the next step leaves one out",
                    "WITH a AS (SELECT l.item, l.quantity AS line_id, l.line_id AS quantity FROM $line l $some " +
                        "ORDER BY line_id DESC, quantity LIMIT 3) SELECT a.line_id, a.quantity FROM a",
                    "11|9907",
                    "8|9906",
                    "7|9905",
                ),
                // A query server reads the expression in the text, where the name is a column of the table.
                sql(
                    "without a parameter: a turned value keeps its name, sorted and cut",
                    "SELECT l.line_id, 0 - l.quantity AS quantity FROM $line l $some ORDER BY quantity, line_id LIMIT 2",
                    "9907|-11",
                    "9906|-8",
                    inOrder = true,
                ),
                sql(
                    "without a parameter: a total keeps its name, sorted and cut",
                    "SELECT l.unit_price, sum(l.quantity) AS quantity FROM $line l $some " +
                        "AND l.unit_price IS NOT NULL GROUP BY l.unit_price ORDER BY quantity DESC LIMIT 2",
                    "3|11",
                    "14.5|7",
                    inOrder = true,
                ),
                sql(
                    "sorted by a choice with the parameter, and its column's name is another value",
                    "SELECT l.line_id, 0 - l.quantity AS quantity, $choice AS late FROM $line l $some " +
                        "ORDER BY late DESC, quantity DESC LIMIT 2",
                    "9904|-5|1",
                    "9905|-7|1",
                    inOrder = true,
                ),
                sql(
                    "other parameters beside it, in a condition and in a total",
                    "WITH v AS (SELECT l.line_id, $choice AS s, " +
                        "CASE WHEN l.unit_price < :small_value THEN 1 ELSE 0 END AS small " +
                        "FROM $line l $some AND l.quantity < :small_value - 5) " +
                        "SELECT v.s AS k, sum(v.small) AS x, count(v.line_id) AS n FROM v GROUP BY v.s",
                    "0|1|3",
                    "1|2|3",
                ),
                sql(
                    "different rows of a sum",
                    "SELECT DISTINCT l.quantity + :abuse_share AS k, 1 AS x FROM $line l $some",
                    "1.4|1",
                    "4.4|1",
                    "5.4|1",
                    "7.4|1",
                    "8.4|1",
                    "11.4|1",
                ),
                sql(
                    "different rows of a choice",
                    "SELECT DISTINCT $choice AS k, 1 AS x FROM $line l $some",
                    "0|1",
                    "1|1",
                ),
                sql(
                    "different rows of the parameter alone",
                    "SELECT DISTINCT l.request_number AS k, :abuse_share AS x FROM $line l $some",
                    "990|0.4",
                ),
                sql(
                    "different rows, then grouped",
                    "WITH v AS (SELECT DISTINCT l.line_id, $choice AS s FROM $line l $some) " +
                        "SELECT v.s AS k, count(v.line_id) AS x FROM v GROUP BY v.s",
                    "0|3",
                    "1|4",
                ),
                sql(
                    "different rows of an earlier step",
                    step(choice, "SELECT DISTINCT v.s AS k, 1 AS x FROM v"),
                    "0|1",
                    "1|1",
                ),
                sql(
                    "a count of different values",
                    step(
                        choice,
                        "SELECT v.request_number AS k, count(DISTINCT v.s) AS x FROM v GROUP BY v.request_number",
                    ),
                    "990|2",
                ),
                steps(
                    "steps: aggregate",
                    "v = $lines -> calc(s = case when quantity > :abuse_share * 10 then 1 else 0 end)\n" +
                        "v -> aggregate { group by s  x = count(line_id) } -> rows",
                    "0|3",
                    "1|4",
                ),
                steps(
                    "steps: the latest row of each",
                    "v = load(er.entity.inventory) -> calc(s = quantity_on_hand + :abuse_share)\n" +
                        "v -> latest(by: as_of_date, per: s) -> select(item, s) -> rows",
                    "101|50.4",
                    "101|40.4",
                    "102|10.4",
                    "102|3.4",
                    "103|100.4",
                    "103|0.4",
                ),
                steps(
                    "steps: working days since it",
                    "v = load(er.entity.order) -> calc(s = coalesce(delivered_date, :as_of))\n" +
                        "v -> calc(late = working_days(between: s, and: :as_of)) -> select(order_number, late) -> rows",
                    "11|8",
                    "12|43",
                    "13|105",
                    "14|5",
                    *(1..8).map { "$it|0" }.toTypedArray(),
                    served = false,
                ),
                steps(
                    "steps: lines that have a partner",
                    "v = $lines -> calc(s = quantity + cast(:abuse_share * 10 as int))\nl = $lines\n" +
                        "l -> join(right: v, kind: semi, on: left.quantity = right.s) -> " +
                        "select(line_id, quantity) -> rows",
                    "9904|5",
                    "9906|8",
                    "9907|11",
                ),
                steps(
                    "steps: lines that have none",
                    "v = $lines -> calc(s = quantity + cast(:abuse_share * 10 as int))\nl = $lines\n" +
                        "l -> join(right: v, kind: anti, on: left.quantity = right.s) -> " +
                        "select(line_id, quantity) -> rows",
                    "9901|1",
                    "9902|4",
                    "9903|4",
                    "9905|7",
                ),
            )

        val recipe =
            """
            uses world "hartland.worlds.demo"
            import hartland.*
            import hartland.automation.*
            recipe {
                key: return_request_line.line_id
                parameters: [abuse_share, small_value, return_window]
                candidates found(out lines) target erp ${q}sql
                    SELECT l.line_id, l.quantity FROM $line l $some
                $q
                CONTEXTS
                decision verdict(in lines) { lines -> switch { go: true because: "ok" } }
            }
            """.trimIndent().replace(
                "CONTEXTS",
                cases.mapIndexed { i, case -> "context c$i(out rows) target erp ${case.body}" }.joinToString("\n"),
            )
        val plan by lazy { RecipePlanted.planSource(recipe, "grouping.ttrp") }

        // ---- the ways to an engine ----

        val scripts = RecipePlanted.scripts + numbers
        val duck = lazy { DuckDbRecipeEngine(scripts) }
        val pg = lazy { RecipePlanted.pgEngine("ttrp_grouping", scripts) }
        afterSpec { listOf(duck, pg).filter { it.isInitialized() }.forEach { it.value.close() } }

        // As a query server types a model: a whole number without its width, a decimal as a number with a point.
        val server =
            run {
                fun name(
                    schema: SchemaCode,
                    space: String,
                    name: String,
                ) = QualifiedName
                    .newBuilder()
                    .setSchemaCode(schema)
                    .setNamespace(space)
                    .setName(name)
                    .build()

                class Source(
                    entity: String,
                    table: String,
                    val columns: List<Triple<String, String, SurfaceType>>,
                ) {
                    val entity = name(SchemaCode.ER, "entity", entity)
                    val table = name(SchemaCode.DB, "dbo", table)
                }
                val sources =
                    listOf(
                        Source(
                            "return_request_line",
                            "return_request_line",
                            listOf(
                                Triple("line_id", "rl_line_id", SurfaceType.INT),
                                Triple("request_number", "rl_request_number", SurfaceType.INT),
                                Triple("line_no", "rl_line_no", SurfaceType.INT),
                                Triple("item", "rl_item_sk", SurfaceType.INT),
                                Triple("quantity", "rl_quantity", SurfaceType.INT),
                                Triple("unit_price", "rl_unit_price", SurfaceType.FLOAT),
                                Triple("reason", "rl_reason", SurfaceType.TEXT),
                                Triple("requested_resolution", "rl_requested_resolution", SurfaceType.TEXT),
                                Triple("requested_variant", "rl_requested_variant_sk", SurfaceType.INT),
                                Triple("state", "rl_state", SurfaceType.TEXT),
                                Triple("way", "rl_way", SurfaceType.TEXT),
                                Triple("customer", "rl_customer_sk", SurfaceType.INT),
                            ),
                        ),
                        Source(
                            "order",
                            "sales_order",
                            listOf(
                                Triple("order_number", "so_order_number", SurfaceType.INT),
                                Triple("delivered_date", "so_delivered_date", SurfaceType.DATETIME),
                            ),
                        ),
                        Source(
                            "inventory",
                            "inventory",
                            listOf(
                                Triple("as_of_date", "inv_date_sk", SurfaceType.INT),
                                Triple("item", "inv_item_sk", SurfaceType.INT),
                                Triple("warehouse", "inv_warehouse_sk", SurfaceType.INT),
                                Triple("quantity_on_hand", "inv_quantity_on_hand", SurfaceType.INT),
                            ),
                        ),
                    )
                Translator(
                    InMemoryModelHandle(
                        tables =
                            sources.map { s ->
                                ModelTable(s.table, s.columns.map { ModelColumn(it.second, it.third) })
                            },
                        entities =
                            sources.map { s ->
                                ModelEntity(s.entity, s.columns.map { ModelAttribute(it.first, it.third) })
                            },
                        entityMappings = sources.associate { it.entity to EntityMapping.ToTable(it.table) },
                        attributeRenames =
                            sources.associate { s -> s.entity to s.columns.associate { it.first to it.second } },
                    ),
                )
            }

        /** What a query server sends to PostgreSQL for [statement], with the names of its parameters in its order. */
        fun readAgain(
            statement: String,
            sent: Map<String, Any?>,
        ): String {
            val (marked, used) = JdbcStatements.positional(statement)
            val names = used.distinct()
            val params =
                names.map {
                    when (val value = sent.getValue(it)) {
                        is LocalDateTime -> SqlParam(it, "datetime", value.toString())
                        is Int -> SqlParam(it, "int", value)
                        else -> SqlParam(it, "float", value)
                    }
                }
            val text = used.fold(marked) { rest, name -> rest.replaceFirst("?", "{$name}") }
            val read =
                when (
                    val r =
                        server.parseToRelNode(text, Language.SQL, sourceSchema = SchemaCode.ER, parameters = params)
                ) {
                    is ParseResult.Success -> r.plan
                    is ParseResult.Failure -> error("${r.code}: ${r.message}\n$statement")
                }
            val bound =
                params.map {
                    val value = Value.newBuilder()
                    when (val v = it.value) {
                        is Int -> value.setIntValue(v.toLong())
                        is Double -> value.setFloatValue(v)
                        else -> value.setStringValue(v.toString())
                    }
                    ParameterBinding
                        .newBuilder()
                        .setName(it.name)
                        .setType(it.type)
                        .setValue(value)
                        .build()
                }
            return when (
                val w = server.unparseFromRelNode(read, Language.SQL, SqlDialect.POSTGRESQL, parameters = bound)
            ) {
                is UnparseResult.Success ->
                    w.parameters.fold(w.output) { rest, p -> rest.replaceFirst("?", ":${p.name}") }
                is UnparseResult.Failure -> error("${w.code}: ${w.message}\n$statement")
            }
        }

        fun served(): RecipeConform.EngineRun {
            // A server is sent a decimal as a float and binds it as one.
            val sent =
                RecipeBindings.of(requireNotNull(plan.recipe), RecipePlanted.AS_OF).mapValues { (_, value) ->
                    (value as? BigDecimal)?.toDouble() ?: value
                }
            val statements = RecipeStatements.plan(plan)
            val outputs = linkedMapOf<String, ConformTable>()
            val failures = linkedMapOf<String, String>()
            for (s in statements) {
                runCatching { JdbcStatements.query(pg.value.connection, readAgain(s.sql, sent), sent) }
                    .onSuccess { outputs["${s.island}.${s.port}"] = it }
                    .onFailure { failures["${s.island}.${s.port}"] = it.message.orEmpty() }
            }
            return RecipeConform.EngineRun("pg", statements, outputs, failures)
        }

        val ways =
            buildMap<String, Lazy<RecipeConform.EngineRun>> {
                put("duckdb", lazy { RecipeConform().runOn(duck.value, plan, RecipePlanted.AS_OF) })
                if (RecipePlanted.pgEnabled) {
                    put("pg", lazy { RecipeConform().runOn(pg.value, plan, RecipePlanted.AS_OF) })
                    put("pg, through a query server", lazy { served() })
                }
                if (RecipePolars.enabled) {
                    put("polars", lazy { RecipePolars.run(duck.value.connection, plan, RecipePlanted.AS_OF) })
                }
            }

        fun text(value: Any?) =
            if (value is Number) BigDecimal(value.toString()).stripTrailingZeros().toPlainString() else value.toString()

        for ((way, run) in ways) {
            cases.forEachIndexed { i, case ->
                if (case.served || "server" !in way) {
                    test("$way: ${case.name}") {
                        val done = run.value
                        // A script in Polars has all the contexts, and its reason stands at the end.
                        done.failures["execution"]?.let { throw AssertionError(it.trim().lines().last()) }
                        done.failures["c$i.rows"]?.let { throw AssertionError(it.trim().lines().first()) }
                        val table = done.outputs.getValue("c$i.rows")
                        val rows = table.rows.map { row -> row.joinToString("|", transform = ::text) }
                        if (case.inOrder) rows shouldBe case.rows else rows.sorted() shouldBe case.rows.sorted()
                    }
                }
            }
        }
    })
