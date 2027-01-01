// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.conform

import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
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
import org.tatrman.ttrp.emit.sql.SqlTier
import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode
import java.nio.file.Files
import java.nio.file.Path

/**
 * `round`, a cast to a whole number or to fewer digits, and `avg` mean one thing in a recipe, whichever engine runs it:
 * a half goes away from zero, and the average of whole numbers is no whole number. The numbers stand in a table, so
 * that nothing before the engine works them out, and [RoundingMode.HALF_UP] says what each of them becomes.
 */
class RecipeRoundingSpec :
    FunSpec({
        val q = "\"\"\""
        val line = "er.entity.return_request_line"

        // ---- the numbers of each line: a price, and a quantity whose share of 20 000 has five digits ----

        val prices =
            mapOf(
                9901 to "2.50",
                9902 to "3.50",
                9903 to "-2.50",
                9904 to "0.50",
                9905 to "2675.00",
                9906 to "123456789.50",
                9907 to "0.10",
                9908 to null,
                9909 to "14.50",
                9910 to "1005.00",
            )
        val quantities = prices.keys.zip(listOf(2001, 3, 1, 7, 25001, 4, 5, 8, 9, 11)).toMap()
        val groups =
            mapOf(
                9911 to listOf(3 to "1.00", 4 to "1.01"),
                9912 to listOf(1 to "2.50", 2 to "2.50", 2 to "2.50"),
                9913 to listOf(-3 to "-1.00", -4 to "-1.01"),
                9914 to listOf(2 to "2.00", 3 to "3.00"),
            )
        // A price times a rate that ends on half a cent, and as a float a little below it: 2358.3049999999994.
        val products = listOf("2050.70", "2120.70", "-2155.70", "19546.50", "19847.50", "49220.20", "49430.20")
        val rates = listOf("1.15", "0.21", "0.075")
        val numbers =
            "INSERT INTO return_request_line " +
                "(rl_line_id, rl_request_number, rl_line_no, rl_item_sk, rl_quantity, rl_unit_price) VALUES " +
                (
                    prices.map { (id, price) -> "($id, 990, 1, 101, ${quantities[id]}, $price)" } +
                        products.mapIndexed { i, price -> "(${8700 + i}, 870, 1, 101, 1, $price)" } +
                        groups.flatMap { (id, rows) ->
                            rows.mapIndexed { i, (n, price) -> "(${id * 10 + i}, $id, 1, 101, $n, $price)" }
                        }
                ).joinToString(", ") + ";"

        fun plain(value: Any?) = value?.let { BigDecimal(it.toString()).stripTrailingZeros().toPlainString() }

        fun rounded(
            exact: BigDecimal?,
            digits: Int,
        ) = plain(exact?.setScale(digits, RoundingMode.HALF_UP)?.toPlainString())

        fun price(divisor: String = "1") =
            prices.mapValues { (_, price) -> price?.let { BigDecimal(it).divide(BigDecimal(divisor)) } }

        fun mean(of: (Pair<Int, String>) -> BigDecimal) =
            groups.mapValues { (_, rows) ->
                rows.map(of).reduce(BigDecimal::add).divide(BigDecimal(rows.size), MathContext.DECIMAL128)
            }

        // ---- the recipes: a context for each value, so that a refused statement leaves the others alone ----

        fun recipe(
            contexts: List<String>,
            decision: String = "decision verdict(in lines) { lines -> switch { go: true because: \"ok\" } }",
            parameters: String = "",
        ): String =
            """
            uses world "hartland.worlds.demo"
            import hartland.*
            import hartland.automation.*
            recipe {
                key: return_request_line.line_id
                PARAMETERS
                candidates found(out lines) target erp ${q}sql
                    SELECT l.line_id, l.quantity FROM $line l WHERE l.request_number = 990
                $q
                CONTEXTS
                DECISION
            }
            """.trimIndent()
                .replace("CONTEXTS", contexts.joinToString("\n"))
                .replace("DECISION", decision)
                .replace("PARAMETERS", parameters)

        fun context(
            i: Int,
            body: String,
        ) = "context c$i(out rows) target erp $body"

        fun sql(texts: List<String>) = recipe(texts.mapIndexed { i, text -> context(i, "${q}sql\n$text\n$q") })

        /** The same with the one parameter, 0.40. */
        fun withShare(texts: List<String>) =
            recipe(
                texts.mapIndexed { i, text -> context(i, "${q}sql\n$text\n$q") },
                parameters = "parameters: [abuse_share]",
            )

        fun ofLines(value: String) = "SELECT l.line_id AS k, $value AS x FROM $line l WHERE l.request_number = 990"

        fun ofGroups(value: String) =
            "SELECT l.request_number AS k, $value AS x FROM $line l " +
                "WHERE l.request_number > 9910 AND l.request_number < 9915 GROUP BY l.request_number"

        fun ofAnEarlierStep(
            share: String,
            value: (String) -> String,
        ) = "WITH v AS (SELECT l.line_id, $share AS share FROM $line l WHERE l.request_number = 990) " +
            "SELECT v.line_id AS k, ${value("v.share")} AS x FROM v"

        fun ofAnAverageBefore(value: (String) -> String) =
            "WITH v AS (SELECT l.request_number, avg(l.quantity) AS mean FROM $line l " +
                "WHERE l.request_number > 9910 AND l.request_number < 9915 GROUP BY l.request_number) " +
                "SELECT v.request_number AS k, ${value("v.mean")} AS x FROM v"

        // ---- the ways to an engine ----

        val scripts = RecipePlanted.scripts + numbers
        val duck = lazy { DuckDbRecipeEngine(scripts) }
        val pg = lazy { RecipePlanted.pgEngine("ttrp_rounding", scripts) }
        val floatColumn = "ALTER TABLE return_request_line ALTER COLUMN rl_unit_price TYPE double precision;"
        val pgFloats = lazy { RecipePlanted.pgEngine("ttrp_rounding_floats", scripts + floatColumn) }
        afterSpec { listOf(duck, pg, pgFloats).filter { it.isInitialized() }.forEach { it.value.close() } }

        // As a query server types a model: a whole number without its width, a decimal as a number with a point.
        val server =
            run {
                fun name(
                    schema: SchemaCode,
                    space: String,
                ) = QualifiedName
                    .newBuilder()
                    .setSchemaCode(schema)
                    .setNamespace(space)
                    .setName("return_request_line")
                    .build()
                val table = name(SchemaCode.DB, "dbo")
                val entity = name(SchemaCode.ER, "entity")
                val types =
                    mapOf(
                        "line_id" to SurfaceType.INT,
                        "request_number" to SurfaceType.INT,
                        "quantity" to SurfaceType.INT,
                        "unit_price" to SurfaceType.FLOAT,
                    )
                Translator(
                    InMemoryModelHandle(
                        tables = listOf(ModelTable(table, types.map { (n, t) -> ModelColumn("rl_$n", t) })),
                        entities = listOf(ModelEntity(entity, types.map { (n, t) -> ModelAttribute(n, t) })),
                        entityMappings = mapOf(entity to EntityMapping.ToTable(table)),
                        attributeRenames = mapOf(entity to types.keys.associateWith { "rl_$it" }),
                    ),
                )
            }

        /**
         * A query server reads each statement again before it goes to the engine, and may take steps out of it. The one
         * parameter goes there by its name in braces, a decimal as a float, and comes back as a question mark.
         */
        fun readAgain(
            statement: String,
            dialect: SqlDialect,
        ): String {
            val share = SqlParam("abuse_share", "float", 0.4)
            val read =
                server.parseToRelNode(
                    statement.replace(":${share.name}", "{${share.name}}"),
                    Language.SQL,
                    sourceSchema = SchemaCode.ER,
                    parameters = listOf(share),
                )
            val plan =
                when (read) {
                    is ParseResult.Success -> read.plan
                    is ParseResult.Failure -> error("${read.code}: ${read.message}\n$statement")
                }
            val value = Value.newBuilder().setFloatValue(0.4)
            val bound =
                ParameterBinding
                    .newBuilder()
                    .setName(share.name)
                    .setType(share.type)
                    .setValue(value)
            return when (
                val written =
                    server.unparseFromRelNode(plan, Language.SQL, dialect, parameters = listOf(bound.build()))
            ) {
                is UnparseResult.Success -> written.output.replace("?", ":${share.name}")
                is UnparseResult.Failure -> error("${written.code}: ${written.message}\n$statement")
            }
        }

        fun served(
            engine: RecipeEngine,
            source: String,
            change: (String) -> String = { it },
        ): RecipeConform.EngineRun {
            val plan = RecipePlanted.planSource(source, "rounding.ttrp")
            val bound = RecipeBindings.of(requireNotNull(plan.recipe), RecipePlanted.AS_OF)
            // A server is sent a decimal as a float and binds it as one.
            val sent = bound.mapValues { (_, value) -> (value as? BigDecimal)?.toDouble() ?: value }
            val statements = RecipeStatements.plan(plan)
            val outputs = linkedMapOf<String, ConformTable>()
            val failures = linkedMapOf<String, String>()
            for (s in statements) {
                runCatching {
                    val again = readAgain(change(s.sql), SqlDialect.POSTGRESQL)
                    JdbcStatements.query(engine.connection, again, sent)
                }.onSuccess { outputs["${s.island}.${s.port}"] = it }
                    .onFailure { failures["${s.island}.${s.port}"] = it.message.orEmpty() }
            }
            return RecipeConform.EngineRun("pg", statements, outputs, failures)
        }

        fun direct(
            engine: RecipeEngine,
            source: String,
        ) = RecipeConform().runOn(engine, RecipePlanted.planSource(source, "rounding.ttrp"), RecipePlanted.AS_OF)

        val ways =
            buildMap<String, (String) -> RecipeConform.EngineRun> {
                put("duckdb") { direct(duck.value, it) }
                if (RecipePlanted.pgEnabled) {
                    put("pg") { direct(pg.value, it) }
                    put("pg, through a query server") { served(pg.value, it) }
                }
                if (RecipePolars.enabled) {
                    put("polars") {
                        val plan = RecipePlanted.planSource(it, "rounding.ttrp")
                        RecipePolars.run(duck.value.connection, plan, RecipePlanted.AS_OF)
                    }
                }
            }

        /** What [run] has for each key in the context [i], or why it has nothing. */
        fun found(
            run: RecipeConform.EngineRun,
            i: Int,
        ): Result<Map<Int, String?>> {
            run.failures["c$i.rows"]?.let { return Result.failure(AssertionError(it.lineSequence().first())) }
            // A script in Polars has all the contexts, and its reason stands at the end.
            run.failures["execution"]?.let { return Result.failure(AssertionError(it.trim().lines().last())) }
            val table = run.outputs.getValue("c$i.rows")
            val names = table.columns.map { it.name }
            val (k, x) = names.indexOf("k") to names.indexOf("x")
            return runCatching { table.rows.associate { plain(it[k])!!.toInt() to plain(it[x]) } }
        }

        /** Every value that is not what it has to be, all at once. [wanted] is one map of values for each context. */
        fun differences(
            run: RecipeConform.EngineRun,
            names: List<String>,
            wanted: List<Map<Int, String?>>,
        ): List<String> =
            names.flatMapIndexed { i, name ->
                found(run, i).fold(
                    { got ->
                        wanted[i].filter { (k, v) -> !got.containsKey(k) || got[k] != v }.map { (k, v) ->
                            "$name, line $k: ${got[k]}, not $v"
                        }
                    },
                    { listOf("$name: ${it.message}") },
                )
            }

        // ---- every form of every kind of number ----

        /** A way to write a rounding to [digits], after one to the digits [before] where it has two. */
        class Form(
            val digits: Int,
            val before: Int? = null,
            val of: (String) -> String,
        ) {
            fun value(exact: BigDecimal?) =
                rounded(before?.let { exact?.setScale(it, RoundingMode.HALF_UP) } ?: exact, digits)
        }

        class Kind(
            val name: String,
            val exact: Map<Int, BigDecimal?>,
            val statement: (Form) -> String,
        )
        val forms =
            listOf(
                Form(0) { "round($it)" },
                Form(1) { "round($it, 1)" },
                Form(2) { "round($it, 2)" },
                Form(-1) { "round($it, -1)" },
                Form(0) { "cast($it as int)" },
                Form(0) { "cast($it as bigint)" },
                Form(1) { "cast($it as decimal(19, 1))" },
                Form(0) { "cast(round($it) as int)" },
                Form(0, before = 1) { "cast(round($it, 1) as bigint)" },
                Form(0) { "cast($it as decimal(19, 0))" },
                Form(0) { "cast(cast($it as decimal(19, 0)) as bigint)" },
            )
        val float = "cast(l.unit_price as float)"
        val decimal = "cast(l.unit_price as decimal(19, 2))"
        val kinds =
            listOf(
                Kind("a decimal", price()) { ofLines(it.of("l.unit_price")) },
                Kind("a float", price()) { ofLines(it.of(float)) },
                // The compiler takes a cast of a decimal out again; a float that is computed stays one.
                Kind("a computed float", price()) { ofLines(it.of("$float * 2 / 2")) },
                Kind("a float with more digits", price("1000")) { ofLines(it.of("$float / 1000")) },
                Kind("a float near zero", price("1000000")) { ofLines(it.of("$float / 1000000")) },
                Kind("a large float", price("1000").mapValues { (_, x) -> x?.add(BigDecimal(98765432)) }) {
                    ofLines(it.of("$float / 1000 + 98765432"))
                },
                Kind("a quotient", price()) { ofLines(it.of("cast(l.unit_price * 2 as decimal(19, 2)) / 2")) },
                Kind("a quotient with more digits", price("1000")) { ofLines(it.of("$decimal / 1000")) },
                Kind("a quotient of an earlier step", price()) {
                    ofAnEarlierStep("cast(l.unit_price * 2 as decimal(19, 2)) / 2", it.of)
                },
                Kind("a computed float of an earlier step", price()) { ofAnEarlierStep("$float * 2 / 2", it.of) },
                Kind("an average of whole numbers", mean { BigDecimal(it.first) }) {
                    ofGroups(it.of("avg(l.quantity)"))
                },
                Kind("an average of whole numbers or nothing", mean { BigDecimal(it.first) }) {
                    ofGroups(it.of("coalesce(avg(l.quantity), 0)"))
                },
                Kind("an average of whole numbers made decimals, or nothing", mean { BigDecimal(it.first) }) {
                    ofGroups(it.of("coalesce(avg(cast(l.quantity as decimal(19, 4))), 0)"))
                },
                Kind("an average of whole numbers of an earlier step", mean { BigDecimal(it.first) }) {
                    ofAnAverageBefore(it.of)
                },
                Kind("an average of decimals", mean { BigDecimal(it.second) }) { ofGroups(it.of("avg(l.unit_price)")) },
                Kind("an average of floats", mean { BigDecimal(it.second) }) { ofGroups(it.of("avg($float)")) },
            )

        fun differencesOf(
            kind: Kind,
            forms: List<Form>,
            runOn: (String) -> RecipeConform.EngineRun,
        ) = differences(
            runOn(sql(forms.map(kind.statement))),
            forms.map { it.of("x") },
            forms.map { form -> kind.exact.mapValues { (_, exact) -> form.value(exact) } },
        )

        // A server knows a number with a point and not its width, so a column of the database may be a float as well.
        for (kind in kinds.filter { "float" in it.name }) {
            test("pg, through a query server: ${kind.name} from a column that is one rounds a half away from zero")
                .config(enabled = RecipePlanted.pgEnabled) {
                    differencesOf(kind, forms) { served(pgFloats.value, it) } shouldBe emptyList()
                }
        }

        for ((way, runOn) in ways) {
            // Polars rounds to no tens; a recipe that asks for it is refused there.
            val written = if (way == "polars") forms.filter { it.digits >= 0 } else forms
            for (kind in kinds) {
                // A query server makes a whole number of `coalesce(avg(quantity), 0)` before anything rounds it.
                val whole = "server" in way && kind.name == "an average of whole numbers or nothing"
                test("$way: ${kind.name} rounds a half away from zero in every form") {
                    differencesOf(kind, written.filter { !whole || it.digits <= 0 }, runOn) shouldBe emptyList()
                }
            }

            test("$way: an average of whole numbers is no whole number") {
                val exact = mean { BigDecimal(it.first) * BigDecimal(1000) }
                differences(
                    runOn(sql(listOf(ofGroups("round(avg(l.quantity) * 1000)")))),
                    listOf("round(avg(x) * 1000)"),
                    listOf(exact.mapValues { (_, mean) -> rounded(mean, 0) }),
                ) shouldBe emptyList()
            }

            test("$way: a rounded number means the same in a condition, a key, a total and a choice") {
                val some = "l.request_number = 990 AND l.line_id < 9905"
                val texts =
                    mapOf(
                        "SELECT l.line_id AS k, l.quantity AS x FROM $line l WHERE $some AND round($float) = 3" to
                            mapOf(9901 to "2001"),
                        "WITH v AS (SELECT l.line_id, round($float) AS r FROM $line l WHERE $some) " +
                            "SELECT v.r AS k, count(v.line_id) AS x FROM v GROUP BY v.r" to
                            mapOf(3 to "1", 4 to "1", -3 to "1", 1 to "1"),
                        "SELECT l.request_number AS k, sum(round($float)) AS x FROM $line l WHERE $some " +
                            "GROUP BY l.request_number" to mapOf(990 to "5"),
                        "SELECT l.line_id AS k, CASE WHEN cast($float as int) = 3 THEN 1 ELSE 0 END AS x " +
                            "FROM $line l WHERE $some" to mapOf(9901 to "1", 9902 to "0", 9903 to "0", 9904 to "0"),
                    )
                val done = runOn(sql(texts.keys.toList()))
                assertSoftly {
                    texts.values.forEachIndexed { i, wanted ->
                        withClue(texts.keys.elementAt(i)) { found(done, i).getOrThrow() shouldBe wanted }
                    }
                }
            }

            val one = "FROM $line l WHERE l.request_number = 9911"
            val joined = "FROM $line a JOIN $line b ON b.line_id = a.line_id AND a.unit_price * b.unit_price = 1.0201"
            val exact =
                mapOf(
                    "a product of two decimals" to
                        "SELECT l.line_id AS k, l.unit_price * l.unit_price AS x $one" to
                        mapOf(99110 to "1", 99111 to "1.0201"),
                    "a product of three rounded numbers" to
                        "SELECT l.line_id AS k, round(l.unit_price * 100, 2) * round(l.unit_price * 100, 2) * " +
                        "round(l.unit_price * 100, 2) AS x $one" to
                        mapOf(99110 to "1000000", 99111 to "1030301"),
                    "a product of a rounded quotient and a rounded number" to
                        "SELECT l.line_id AS k, round(l.unit_price / 8, 3) * round(l.unit_price, 2) AS x $one" to
                        mapOf(99110 to "0.125", 99111 to "0.12726"),
                    "a sum of a product" to
                        "SELECT l.request_number AS k, sum(l.unit_price * l.unit_price) AS x $one " +
                        "GROUP BY l.request_number" to
                        mapOf(9911 to "2.0201"),
                    "a join on a product" to
                        "SELECT a.line_id AS k, a.unit_price AS x $joined WHERE a.request_number = 9911" to
                        mapOf(99111 to "1.01"),
                    "a list with more digits than the column" to
                        "SELECT l.line_id AS k, l.unit_price AS x $one AND l.unit_price IN (1.011, 1)" to
                        mapOf(99110 to "1"),
                )
            for ((named, wanted) in exact) {
                val (name, text) = named
                test("$way: $name keeps every digit") {
                    found(runOn(sql(listOf(text))), 0).getOrThrow() shouldBe wanted
                }
            }

            test("$way: a product with a decimal parameter keeps every digit") {
                val text = "SELECT l.line_id AS k, l.unit_price * :abuse_share AS x $one"
                val source = recipe(listOf(context(0, "${q}sql\n$text\n$q")), parameters = "parameters: [abuse_share]")
                found(runOn(source), 0).getOrThrow() shouldBe mapOf(99110 to "0.4", 99111 to "0.404")
            }

            test("$way: a quotient that a reason shows is rounded in the same way") {
                val portion =
                    "context portion(in lines, out rows) target erp ${q}sql\n" +
                        "SELECT f.line_id, cast(f.quantity as decimal(19, 2)) / 20000 AS share FROM lines f\n$q"
                val decision =
                    """
                    decision verdict(in lines, in portion) {
                        v = lines -> join(right: portion, kind: left, on: left.line_id = right.line_id)
                        v -> switch { go: true because: "share {share}" }
                    }
                    """.trimIndent()
                RecipePlanted
                    .rows(runOn(recipe(listOf(portion), decision)))
                    .getValue("verdict.go")
                    .associate { (it["line_id"] as Number).toInt() to it["verdict_reason"] } shouldBe
                    quantities.mapValues { (_, n) ->
                        val share = BigDecimal(n).divide(BigDecimal(20000)).setScale(4, RoundingMode.HALF_UP)
                        "share ${share.toPlainString()}"
                    }
            }
        }

        for ((way, runOn) in ways) {
            test("$way: a computed float is read by its 15 digits before it is rounded") {
                val texts =
                    rates.flatMap { rate ->
                        listOf("$float * $rate", "$float * 2 * $rate / 2").flatMap { value ->
                            listOf("round($value, 2)", "cast($value as decimal(19, 2))")
                        }
                    }
                val wanted =
                    rates.flatMap { rate ->
                        val exact = products.map { BigDecimal(it) * BigDecimal(rate) }
                        List(4) { exact.mapIndexed { i, x -> 8700 + i to rounded(x, 2) }.toMap() }
                    }
                val statements = texts.map { ofLines(it).replace("= 990", "= 870") }
                differences(runOn(sql(statements)), texts, wanted) shouldBe emptyList()
            }

            test("$way: a number with a decimal parameter in it rounds a half away from zero in every form") {
                val written = if (way == "polars") forms.filter { it.digits >= 0 } else forms
                val exact = quantities.mapValues { (_, n) -> BigDecimal(n) * BigDecimal("0.5") }
                val product = ":abuse_share * l.quantity * 1.25"
                val texts =
                    mapOf<String, (Form) -> String>(
                        "p * n" to { form -> ofLines(form.of(product)) },
                        "p * n of an earlier step" to { form -> ofAnEarlierStep(product, form.of) },
                        "p * n, or 0" to { form -> ofLines(form.of("coalesce($product, 0)")) },
                    )
                texts.flatMap { (name, text) ->
                    differences(
                        runOn(withShare(written.map(text))),
                        written.map { "$name: ${it.of("x")}" },
                        written.map { form -> exact.mapValues { (_, x) -> form.value(x) } },
                    )
                } shouldBe emptyList()
            }

            test("$way: a decimal parameter alone is rounded, and so is a total that it is in") {
                val wanted =
                    mapOf(
                        "round(:abuse_share * 1.25)" to "1",
                        "round(:abuse_share, 1)" to "0.4",
                        "cast(:abuse_share as decimal(19, 1))" to "0.4",
                    )
                val alone = wanted.values.map { value -> quantities.mapValues { value } }
                val total = "sum(:abuse_share * l.quantity * 1.25)"
                val totals =
                    groups.mapValues { (_, rows) ->
                        rounded(BigDecimal(rows.sumOf { it.first }) * BigDecimal("0.5"), 0)
                    }
                val texts = listOf("round($total)", "cast($total as int)")
                differences(
                    runOn(withShare(wanted.keys.map(::ofLines) + texts.map(::ofGroups))),
                    wanted.keys.toList() + texts,
                    alone + texts.map { totals },
                ) shouldBe emptyList()
            }

            test("$way: a decimal parameter that is given its digits keeps all the digits of the number") {
                // The largest is 12346172728391.0494: to two digits it has 16 in all, and a float is read by 15.
                val exact =
                    quantities.mapValues { (_, n) -> BigDecimal(n) * BigDecimal("0.4") * BigDecimal("1234567890.1235") }
                val value = "cast(:abuse_share as decimal(19, 4)) * l.quantity * 1234567890.1235"
                val texts =
                    buildList {
                        // Polars takes a number with digits that the text has for a float, but not inside a cast.
                        if (way != "polars") add("round($value, 2)")
                        add("cast($value as decimal(19, 2))")
                    }
                differences(
                    runOn(withShare(texts.map(::ofLines))),
                    texts,
                    texts.map { exact.mapValues { (_, x) -> rounded(x, 2) } },
                ) shouldBe emptyList()
            }
        }

        // ---- a float that a whole number is made of: a half that is missed by a bit, and more than 15 digits ----

        val nearest =
            mapOf(
                "0.5" to "1",
                "1.5" to "2",
                "2.5" to "3",
                "-2.5" to "-3",
                "-3.5" to "-4",
                "2.4999" to "2",
                "0.49999999999999994" to "1",
                "2.4999999999999996" to "3",
                "3.4999999999999996" to "4",
                "14.499999999999998" to "15",
                "-14.499999999999998" to "-15",
                "861085.4999999999" to "861086",
                "-7923.499999999999" to "-7924",
                "9999999999999.46" to "9999999999999",
                // From here on 15 digits have no room for a cent, so the number is taken as it is.
                "12345678901234.46" to "12345678901234",
                "12345678901234.498" to "12345678901234",
                "-12345678901234.498" to "-12345678901234",
                "12345678901234.5" to "12345678901235",
                "-12345678901234.5" to "-12345678901235",
                "833365643836144.5" to "833365643836145",
                "1000000000000000.5" to "1000000000000001",
                "-1000000000000000.5" to "-1000000000000001",
                "1234567890123456" to "1234567890123456",
                "4503599627370495.5" to "4503599627370496",
                "-4503599627370497" to "-4503599627370497",
                "9007199254740991" to "9007199254740991",
                "-9007199254740991" to "-9007199254740991",
                "94374979251683024" to "94374979251683024",
                "1000000000000000000" to "1000000000000000000",
                null to null,
            ).entries.toList()
        val floatLines =
            floatColumn + "INSERT INTO return_request_line " +
                "(rl_line_id, rl_request_number, rl_line_no, rl_item_sk, rl_quantity, rl_unit_price) VALUES " +
                nearest
                    .mapIndexed { i, (x, _) ->
                        "(${8800 + i}, 880, 1, 101, 1, ${x?.let { "CAST('$it' AS double precision)" }})"
                    }.joinToString(", ") + ";"
        val wholes =
            mapOf<String, (String) -> RecipeConform.EngineRun>(
                "duckdb" to { source -> DuckDbRecipeEngine(scripts + floatLines).use { direct(it, source) } },
                "pg" to { source ->
                    RecipePlanted.pgEngine("ttrp_rounding_wholes", scripts + floatLines).use { direct(it, source) }
                },
                "pg, through a query server" to { source ->
                    RecipePlanted.pgEngine("ttrp_rounding_wholes", scripts + floatLines).use { served(it, source) }
                },
                "polars" to { source ->
                    DuckDbRecipeEngine(scripts + floatLines).use {
                        val plan = RecipePlanted.planSource(source, "rounding.ttrp")
                        RecipePolars.run(it.connection, plan, RecipePlanted.AS_OF)
                    }
                },
            )
        for ((way, runOn) in wholes.filterKeys { it in ways }) {
            test("$way: a float becomes the whole number that is nearest, also past 15 digits") {
                val decimals = "cast($float as decimal(19, 0))"
                val texts =
                    listOf("round($float)", "cast($float as bigint)", "cast(round($float) as bigint)") +
                        listOf(decimals, "cast($decimals as bigint)")
                val statements = texts.map { ofLines(it).replace("= 990", "= 880") }
                val wanted = nearest.mapIndexed { i, (_, whole) -> 8800 + i to whole }.toMap()
                differences(runOn(sql(statements)), texts, texts.map { wanted }) shouldBe emptyList()
            }

            // PostgreSQL's cast reads 15 digits of every float. The others keep all of them from 10^15 on.
            test("$way: a float has 15 digits where some are kept after the point") {
                val all = "pg" !in way
                val kept =
                    mapOf(
                        "9999999999999.46" to "9999999999999.46",
                        "12345678901234.46" to "12345678901234.5",
                        "1234567890123456" to if (all) "1234567890123456" else "1234567890123460",
                    )
                val wanted = kept.mapKeys { (x, _) -> 8800 + nearest.indexOfFirst { it.key == x } }
                val texts = listOf("round($float, 2)", "cast($float as decimal(19, 2))")
                val lines = "= 880 AND l.line_id IN (${wanted.keys.joinToString(", ")})"
                val statements = texts.map { ofLines(it).replace("= 990", lines) }
                differences(runOn(sql(statements)), texts, texts.map { wanted }) shouldBe emptyList()
            }
        }

        test("pg: a float that is larger than a bigint ends with an error where a whole number is made of it")
            .config(enabled = RecipePlanted.pgEnabled) {
                val large =
                    floatColumn + "INSERT INTO return_request_line " +
                        "(rl_line_id, rl_request_number, rl_line_no, rl_item_sk, rl_quantity, rl_unit_price) VALUES " +
                        "(8900, 880, 1, 101, 1, CAST('9.5e18' AS double precision));"
                val texts = listOf("round($float)", "cast($float as bigint)", "cast($float as decimal(19, 0))")
                val run =
                    RecipePlanted.pgEngine("ttrp_rounding_large", scripts + large).use {
                        direct(it, sql(texts.map { text -> ofLines(text).replace("= 990", "= 880") }))
                    }
                run.failures.values.map { "bigint out of range" in it } shouldBe texts.map { true }
            }

        // A column that the model calls only a number can be a decimal, and then each of its digits counts.
        val exactly =
            mapOf(
                "12345678901234.5" to "12345678901235",
                "-12345678901234.5" to "-12345678901235",
                "12345678901234.4999" to "12345678901234",
                "-12345678901234.4999" to "-12345678901234",
                "9999999999999.4999" to "9999999999999",
                "9999999999999.5" to "10000000000000",
                "1000000000000000.5" to "1000000000000001",
                "9007199254740993" to "9007199254740993",
                "-9007199254740993.5" to "-9007199254740994",
                "2.5" to "3",
                "-2.5" to "-3",
                "2.4999" to "2",
                null to null,
            )

        fun fromADecimalColumn(
            numbers: Map<String?, String?>,
            change: (String) -> String,
        ): List<String> {
            val column = "ALTER TABLE return_request_line ALTER COLUMN rl_unit_price TYPE decimal(24, 4);"
            val rows = numbers.keys.mapIndexed { i, x -> "(${8600 + i}, 860, 1, 101, 1, $x)" }
            val lines =
                "$column INSERT INTO return_request_line " +
                    "(rl_line_id, rl_request_number, rl_line_no, rl_item_sk, rl_quantity, rl_unit_price) VALUES " +
                    rows.joinToString(", ") + ";"
            val texts = listOf("round($float)", "cast($float as bigint)", "cast(round($float) as bigint)")
            val statements = texts.map { ofLines(it).replace("= 990", "= 860") }
            val wanted = numbers.values.mapIndexed { i, whole -> 8600 + i to whole }.toMap()
            return RecipePlanted.pgEngine("ttrp_rounding_exactly", scripts + lines).use {
                differences(served(it, sql(statements), change), texts, texts.map { wanted })
            }
        }
        val withoutCast = { sql: String -> sql.replace("CAST(\"unit_price\" AS DOUBLE PRECISION)", "\"unit_price\"") }
        test("pg, through a query server: 12345678901234.5 of a decimal column becomes 12345678901235")
            .config(enabled = RecipePlanted.pgEnabled) {
                val one = exactly.filterKeys { it == "12345678901234.5" }
                fromADecimalColumn(one, withoutCast) shouldBe emptyList()
                fromADecimalColumn(one) { it } shouldBe emptyList()
            }
        test("pg, through a query server: a decimal column becomes the whole number that is nearest, at any size")
            .config(enabled = RecipePlanted.pgEnabled) {
                fromADecimalColumn(exactly, withoutCast) shouldBe emptyList()
            }
        test("pg, through a query server: a decimal that the recipe casts to a float is rounded as that float")
            .config(enabled = RecipePlanted.pgEnabled) {
                val floats = exactly.mapValues { (x, _) -> x?.let { rounded(BigDecimal(it.toDouble()), 0) } }
                fromADecimalColumn(floats) { it } shouldBe emptyList()
                floats["12345678901234.4999"] shouldBe "12345678901235"
            }

        // ---- each language ----

        val share = "round(quantity * 1.0 / 20000, 4)"
        val shares = quantities.mapValues { (_, n) -> rounded(BigDecimal(n).divide(BigDecimal(20000)), 4) }
        val floats = price().mapValues { rounded(it.value, 0) }
        val computed = "round(cast(unit_price as float) * 2 / 2)"

        fun arrow(value: String) = "{ load($line) -> calc(k = line_id, x = $value) -> rows }"

        fun pandas(value: String) = "${q}pandas\nload(return_request_line).calc(k: line_id, x: $value)\n$q"

        // A sentence of TTR-B takes no cast.
        val sentences =
            "${q}ttrb\nLoad $line.\nCompute line_id as k.\nCompute $share as x.\nSend that to output rows.\n$q"
        val languages =
            mapOf(
                "TTR" to mapOf(arrow(share) to shares, arrow(computed) to floats),
                "TTR-pandas" to mapOf(pandas(share) to shares, pandas(computed) to floats),
                "TTR-B" to mapOf(sentences to shares),
            )
        for ((way, runOn) in ways.filterKeys { "server" !in it }) {
            for ((language, bodies) in languages) {
                test("$way: $language rounds a half away from zero") {
                    val source = recipe(bodies.keys.mapIndexed { i, body -> context(i, body) })
                    // An entity is loaded by its bare name in TTR-pandas, so the tables are left out of the scope.
                    val scoped = if ("pandas" in language) source.replace("hartland.*", "hartland.er.*") else source
                    differences(runOn(scoped), bodies.keys.toList(), bodies.values.toList()) shouldBe emptyList()
                }
            }
        }

        // ---- a statement over two storages: DuckDB joins them, and a condition on one of them runs where it is ----

        val fixtures = Path.of("src/test/resources/recipes/hartland")
        for (engine in ways.keys.filter { "server" !in it && it != "polars" }) {
            test("$engine: a statement that joins two storages rounds in the same way") {
                fun open(
                    storage: String,
                    script: String,
                ): RecipeEngine {
                    val tables = Files.readString(fixtures.resolve("$script.sql"))
                    val loaded = if (script == "erp") "$tables\n$numbers" else tables
                    return if (engine == "pg") {
                        RecipePlanted.pgEngine("ttrp_rounding_$script", listOf(loaded))
                    } else {
                        DuckDbRecipeEngine(listOf(loaded), storage)
                    }
                }

                fun joined(
                    value: String,
                    condition: String = "",
                ) = "SELECT l.line_id AS k, $value AS x FROM $line l " +
                    "LEFT JOIN er.entity.obligation b ON b.key = l.line_id WHERE l.request_number = 990$condition"
                val values = listOf("$float * 2 / 2", "cast(l.unit_price * 2 as decimal(19, 2)) / 2")
                val texts = values.flatMap { value -> forms.map { joined(it.of(value)) } }
                val wanted =
                    values.flatMap { forms.map { form -> price().mapValues { rounded(it.value, form.digits) } } }
                val here = joined("l.quantity", " AND round($float) = 3")
                open("erp_db", "erp").use { erp ->
                    open("automation_db", "automation").use { automation ->
                        val plan = RecipePlanted.planSource(sql(texts + here), "rounding.ttrp")
                        val storages = mapOf("erp_db" to erp, "automation_db" to automation)
                        val run = RecipeConform().runAcross(storages, plan, RecipePlanted.AS_OF)
                        val first = run.statements.single { it.island == "c0" }
                        first.combined shouldBe true
                        val names = texts.map { it.substringAfter("AS k, ").substringBefore(" AS x") }
                        assertSoftly {
                            differences(run, names, wanted) shouldBe emptyList()
                            found(run, texts.size).getOrThrow() shouldBe mapOf(9901 to "2001")
                        }
                    }
                }
            }
        }

        // ---- the texts ----

        fun values(
            dialect: SqlDialect,
            tier: SqlTier,
            texts: List<String>,
            source: String = sql(texts),
            after: (String) -> String = { it },
        ): List<String> {
            val plan = RecipePlanted.planSource(source, "rounding.ttrp")
            val statements = RecipeStatements.plan(plan, tier, dialect).associate { it.island to it.sql }
            // A column has its own name or the attribute's, by the form of the statement; here they are the same.
            return texts.indices.map {
                after(statements.getValue("c$it")).replace(Regex("\\s+"), " ").replace(Regex("(?<=[\"\\[])rl_"), "")
            }
        }

        test("a number that an engine rounds rightly by itself keeps its text") {
            val kept =
                mapOf(
                    ofLines("round(l.unit_price, 1)") to "ROUND(\"unit_price\", 1) AS \"x\"",
                    ofLines("cast(l.unit_price as int)") to "CAST(\"unit_price\" AS INTEGER) AS \"x\"",
                    ofLines("cast(l.unit_price as decimal(19, 1))") to
                        "CAST(\"unit_price\" AS DECIMAL(19, 1)) AS \"x\"",
                    ofGroups("avg(l.quantity)") to "AVG(\"quantity\") AS \"x\"",
                    ofGroups("cast(sum(l.quantity) as bigint)") to "CAST(SUM(\"quantity\") AS BIGINT) AS \"x\"",
                )
            for (dialect in listOf(SqlDialect.POSTGRESQL, SqlDialect.DUCKDB)) {
                values(dialect, SqlTier.DB, kept.keys.toList()).zip(kept.values).forEach { (text, wanted) ->
                    text shouldContain wanted
                }
            }
        }

        test("an average of whole numbers keeps its text on PostgreSQL, and a cast around it is told to round") {
            val mean = "AVG(\"quantity\")"
            val wanted =
                mapOf(
                    ofGroups("round(avg(l.quantity), 1)") to "ROUND($mean, 1)",
                    ofGroups("cast(avg(l.quantity) as decimal(19, 1))") to "CAST($mean AS DECIMAL(19, 1))",
                    ofGroups("cast(avg(l.quantity) as bigint)") to "CAST(ROUND($mean) AS BIGINT)",
                    ofGroups("cast(round(avg(l.quantity), 1) as bigint)") to "CAST(ROUND(ROUND($mean, 1)) AS BIGINT)",
                    ofGroups("cast(round(avg(l.quantity)) as bigint)") to "CAST(ROUND($mean) AS BIGINT)",
                )
            val texts = values(SqlDialect.POSTGRESQL, SqlTier.ER, wanted.keys.toList())
            val missing = texts.zip(wanted.values).filterNot { (text, value) -> "$value AS \"x\"" in text }
            missing.map { (text, value) -> "$value is not in $text" } shouldBe emptyList()
        }

        test("a float is read by its 15 digits on PostgreSQL, and a large one becomes a whole number by all of them") {
            val column = "\"unit_price\""
            val price = "CAST($column AS DOUBLE PRECISION)"
            val size = "ABS($price)"
            val whole =
                "CASE WHEN $size < 9999999999999 THEN CAST($column AS DECIMAL(19, 0)) " +
                    "ELSE CAST(SIGN($price) * (FLOOR(2 * $size) - FLOOR($size)) AS BIGINT) END"
            val wanted =
                mapOf(
                    ofLines("round($float, 2)") to "CAST($column AS DECIMAL(19, 2))",
                    ofLines("round($float)") to "CAST($whole AS DECIMAL(19, 0))",
                    ofLines("cast($float as bigint)") to "CAST($whole AS BIGINT)",
                    ofLines("cast($float as decimal(19, 0))") to "CAST($whole AS DECIMAL(19, 0))",
                )
            val texts = values(SqlDialect.POSTGRESQL, SqlTier.DB, wanted.keys.toList())
            val missing = texts.zip(wanted.values).filterNot { (text, value) -> "$value AS \"x\"" in text }
            missing.map { (text, value) -> "$value is not in $text" } shouldBe emptyList()
        }

        test("a decimal parameter makes a float of a number on PostgreSQL alone, until it is given its digits") {
            val rate = ":abuse_share"
            val exact = "cast($rate as decimal(19, 4))"
            val texts =
                listOf("$rate * l.quantity", "round($rate * l.quantity, 2)", "round($exact * l.quantity, 2)")
                    .map(::ofLines)
            val given = "CAST($rate AS DECIMAL(19, 4))"
            val wanted =
                mapOf(
                    SqlDialect.POSTGRESQL to
                        listOf(
                            "$rate * \"quantity\"",
                            "CAST($rate * \"quantity\" AS DECIMAL(19, 2))",
                            "ROUND($given * \"quantity\", 2)",
                        ),
                    SqlDialect.MSSQL to
                        listOf(
                            "$rate * \"quantity\"",
                            "ROUND($rate * \"quantity\", 2)",
                            "ROUND($given * \"quantity\", 2)",
                        ),
                )
            for ((dialect, ends) in wanted) {
                val found = values(dialect, SqlTier.ER, texts, withShare(texts))
                found.zip(ends).filterNot { (text, end) -> "$end AS \"x\"" in text } shouldBe emptyList()
            }
        }

        // No SQL Server runs here: what it is given is compared, after a query server has read it again.
        test("SQL Server is told to round where it would cut off, and to average with digits") {
            val price = "[unit_price]"
            val mean = "AVG(CAST([quantity] AS DECIMAL(19, 0)))"
            val wanted =
                mapOf(
                    ofLines("round(l.unit_price, 1)") to "ROUND($price, 1)",
                    ofLines("cast(l.unit_price as decimal(19, 1))") to "CAST($price AS DECIMAL(19, 1))",
                    ofLines("cast(l.unit_price as int)") to "CAST(ROUND(CAST($price AS DECIMAL(19, 2)), 0) AS INTEGER)",
                    ofLines("cast(l.unit_price as bigint)") to
                        "CAST(ROUND(CAST($price AS DECIMAL(19, 2)), 0) AS BIGINT)",
                    ofLines("cast($decimal / 1000 as int)") to
                        "CAST(ROUND(CAST($price AS DECIMAL(19, 2)) / 1000, 0) AS INTEGER)",
                    ofLines("round($float, 2)") to "ROUND(CAST($price AS DECIMAL(19, 8)), 2)",
                    ofLines("cast($float as int)") to "CAST(ROUND(CAST($price AS DECIMAL(19, 6)), 0) AS INTEGER)",
                    ofGroups("avg(l.quantity)") to mean,
                    ofGroups("round(avg(l.quantity), 1)") to "ROUND($mean, 1)",
                    ofGroups("cast(avg(l.quantity) as int)") to "CAST(ROUND($mean, 0) AS INTEGER)",
                    ofGroups("cast(cast(avg(l.quantity) as decimal(19, 0)) as bigint)") to
                        "CAST(ROUND($mean, 0) AS BIGINT)",
                )
            val texts =
                values(SqlDialect.MSSQL, SqlTier.ER, wanted.keys.toList()) { readAgain(it, SqlDialect.MSSQL) }
            val missing = texts.zip(wanted.values).filterNot { (text, value) -> "$value AS [x]" in text }
            missing.map { (text, value) -> "$value is not in $text" } shouldBe emptyList()
        }

        // ---- the refusal ----

        test("the digits of a round are a number in the text where the number itself may be a float") {
            for (value in listOf(float, "$decimal / 1000")) {
                withClue(value) {
                    shouldThrow<AssertionError> {
                        RecipePlanted.planSource(sql(listOf(ofLines("round($value, l.quantity)"))), "rounding.ttrp")
                    }.message.orEmpty() shouldContain "EXP_009"
                }
            }
            RecipePlanted.planSource(sql(listOf(ofLines("round(l.unit_price, l.quantity)"))), "rounding.ttrp")
        }
    })
