// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.conform

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.doubles.plusOrMinus
import io.kotest.matchers.shouldBe
import org.tatrman.ttrp.graph.TtrpPipeline

/**
 * Joined tables that have a column of one name with different values: a statement groups, sorts and joins by the column
 * of the table that its text names. Compared by the rows, not by the text of the statement.
 */
class JoinedNamesSpec :
    FunSpec({
        // The customer of a return line, of its request and of its order: one and the same in the sample, three here.
        val ofLines = "UPDATE return_request_line SET rl_customer_sk = CASE WHEN rl_line_id >= 905 THEN 20 ELSE 50 END;"
        val apart =
            """
            $ofLines
            UPDATE sales_order SET so_customer_sk =
                CASE so_order_number WHEN 11 THEN 50 WHEN 12 THEN 20 WHEN 14 THEN 10 ELSE so_customer_sk END;
            """.trimIndent()
        val lines = 901..907
        val customers: Map<Char, Map<Int, Int?>> =
            mapOf(
                'l' to lines.zip(listOf(50, 50, 50, 50, 20, 20, 20)).toMap(),
                'r' to lines.zip(listOf(10, 10, 10, 10, 10, 20, 10)).toMap(),
                // the order of line 903's request does not exist
                'o' to lines.zip(listOf(50, 20, null, 50, 50, 10, 50)).toMap(),
            )

        val order = "LEFT JOIN er.entity.order o ON o.order_number = r.order_number"
        val froms =
            listOf(
                "er.entity.return_request_line l JOIN er.entity.return_request r " +
                    "ON r.request_number = l.request_number $order",
                "er.entity.return_request r JOIN er.entity.return_request_line l " +
                    "ON l.request_number = r.request_number $order",
            )

        fun recipe(
            body: String,
            ports: String = "out rows",
            candidates: String = "o.order_number",
        ): String =
            """
            uses world "hartland.worlds.demo"
            import hartland.*
            import hartland.automation.*
            recipe {
                key: order.order_number
                candidates orders(out rows) target erp ${"\"\"\""}sql
                    SELECT $candidates FROM er.entity.order o
                ${"\"\"\""}
                context found($ports) target erp BODY
                decision verdict(in orders) { orders -> switch { release: true } }
            }
            """.trimIndent().replace("BODY", body)

        fun sql(
            text: String,
            ports: String = "out rows",
            candidates: String = "o.order_number",
        ) = recipe("\"\"\"sql\n$text\n\"\"\"", ports, candidates)

        val engines =
            buildList {
                add("duckdb")
                if (RecipePolars.enabled) add("polars")
                if (RecipePlanted.pgEnabled) add("pg")
            }

        fun database(
            engine: String,
            scripts: List<String>,
        ): RecipeEngine =
            if (engine == "pg") {
                RecipePlanted.pgEngine("ttrp_joined_names", scripts)
            } else {
                DuckDbRecipeEngine(scripts)
            }

        fun rows(
            engine: String,
            database: RecipeEngine,
            plan: TtrpPipeline.PlanResult,
        ): Map<String, List<Map<String, Any?>>> =
            RecipePlanted.rows(
                if (engine == "polars") {
                    RecipePolars.run(database.connection, plan, RecipePlanted.AS_OF)
                } else {
                    RecipeConform().runOn(database, plan, RecipePlanted.AS_OF)
                },
            )

        /** [check] with the rows that a recipe's context gives on [engine], over the customers that are apart. */
        fun on(
            engine: String,
            check: (rowsOf: (String) -> List<Map<String, Any?>>) -> Unit,
        ) {
            database(engine, RecipePlanted.scripts + apart).use {
                check { source ->
                    rows(engine, it, RecipePlanted.planSource(source, "joined_names.ttrp")).getValue("found.rows")
                }
            }
        }

        fun Map<String, Any?>.int(column: String): Int? = (getValue(column) as Number?)?.toInt()

        fun mail(customer: Int?) = customer?.let { "customer-$it@customers.hartland.example" }

        fun customer(
            table: Char,
            line: Int,
        ) = customers.getValue(table)[line]

        /** Each of the [values] with how often it is there. */
        fun <T> counts(values: Collection<T>): List<Pair<T, Int>> = values.groupingBy { it }.eachCount().toList()

        for (engine in engines) {
            val count = RecipePlanted.count(engine, "l.line_id")

            test("$engine: rows are grouped by the column that is named") {
                on(engine) { rowsOf ->
                    for (from in froms) {
                        for ((table, of) in customers) {
                            withClue("$table.customer from $from") {
                                val rows =
                                    rowsOf(
                                        sql(
                                            "SELECT $table.customer, $count AS n\nFROM $from\n" +
                                                "WHERE l.state = 'received'\nGROUP BY $table.customer",
                                        ),
                                    )
                                rows.map { it.int("customer") to it.int("n") } shouldContainExactlyInAnyOrder
                                    counts(of.values)
                            }
                        }
                    }
                }
            }

            test("$engine: a return is decided and answered by its request's customer, whoever its line has") {
                val written = mapOf("decide_return" to "received.lines", "monitor_inbound" to "awaiting.lines")
                database(engine, RecipePlanted.scripts + ofLines).use {
                    for ((recipe, found) in written) {
                        val rows = rows(engine, it, RecipePlanted.plan("$recipe.ttrp"))
                        RecipePlanted.check("$recipe.ttrp", rows)
                        for (row in rows.getValue(found)) {
                            withClue(row) { row["customer_email"] shouldBe mail(row.int("customer")) }
                        }
                        // What customers 10 and 20 asked to return in a year, over what they bought in it.
                        for (row in rows["return_share.rows"].orEmpty()) {
                            val share = if (row.int("line_id") == 906) 20.0 / 29 else 780.0 / 2197
                            withClue(row) { (row["share"] as Number).toDouble() shouldBe (share plusOrMinus 0.001) }
                        }
                    }
                }
            }

            test("$engine: IN and NOT IN ask for the column that is named") {
                on(engine) { rowsOf ->
                    for (from in froms) {
                        for ((table, of) in customers) {
                            fun found(asks: String): List<Int?> {
                                val low = "(SELECT c.sk FROM er.entity.customer c WHERE c.sk <= 10)"
                                val v = "WITH v AS (SELECT l.line_id, $table.customer FROM $from)"
                                val rows = rowsOf(sql("$v\nSELECT v.line_id FROM v WHERE v.customer $asks $low"))
                                return rows.map { it.int("line_id") }.filter { it in lines }
                            }
                            withClue("$table.customer from $from") {
                                // The line without an order has no customer there, so neither of the two is true.
                                val (low, others) = lines.filter { of[it] != null }.partition { of[it] == 10 }
                                found("IN") shouldContainExactlyInAnyOrder low
                                found("NOT IN") shouldContainExactlyInAnyOrder others
                            }
                        }
                    }
                }
            }

            test("$engine: two grouped columns of one name have the names that the text gives them") {
                on(engine) { rowsOf ->
                    for (from in froms) {
                        withClue(from) {
                            val rows =
                                rowsOf(
                                    sql(
                                        "SELECT l.customer AS of_line, r.customer AS of_request, $count AS n\n" +
                                            "FROM $from\nWHERE l.state = 'received'\nGROUP BY l.customer, r.customer",
                                    ),
                                )
                            val counted = rows.map { listOf(it.int("of_line"), it.int("of_request"), it.int("n")) }
                            counted shouldContainExactlyInAnyOrder
                                listOf(listOf(50, 10, 4), listOf(20, 10, 2), listOf(20, 20, 1))
                        }
                    }
                }
            }

            test("$engine: a condition on a group, a sum and a column with another name are those of the named table") {
                on(engine) { rowsOf ->
                    for (from in froms) {
                        withClue(from) {
                            rowsOf(
                                sql(
                                    "SELECT r.customer, $count AS n\nFROM $from\nWHERE l.state = 'received'\n" +
                                        "GROUP BY r.customer HAVING r.customer > 10",
                                ),
                            ).map { it.int("customer") to it.int("n") } shouldContainExactlyInAnyOrder listOf(20 to 1)
                            // By the line's own column the sums would be 200 and 60.
                            rowsOf(
                                sql(
                                    "SELECT l.customer, SUM(r.customer) AS total\nFROM $from\n" +
                                        "WHERE l.state = 'received'\nGROUP BY l.customer",
                                ),
                            ).map { it.int("customer") to it.int("total") } shouldContainExactlyInAnyOrder
                                listOf(50 to 40, 20 to 40)
                            rowsOf(
                                sql(
                                    "WITH a AS (SELECT l.customer, r.customer AS buyer FROM $from\n" +
                                        "WHERE l.state = 'received')\n" +
                                        "SELECT a.buyer, ${RecipePlanted.count(engine, "a.customer")} AS n\n" +
                                        "FROM a JOIN er.entity.customer c ON c.sk = a.customer\nGROUP BY a.buyer",
                                ),
                            ).map { it.int("buyer") to it.int("n") } shouldContainExactlyInAnyOrder
                                listOf(10 to 6, 20 to 1)
                        }
                    }
                }
            }

            // Each limit ends where the next customer begins, so the first rows are the same in every engine.
            test("$engine: rows are sorted by the column that is named, and it is one of those selected") {
                val first =
                    mapOf(
                        'l' to listOf(905, 906, 907),
                        'r' to listOf(901, 902, 903, 904, 905, 907),
                        'o' to listOf(906, 902),
                    )
                on(engine) { rowsOf ->
                    for (from in froms) {
                        for ((by, expected) in first) {
                            for (selected in customers.keys) {
                                val other = if (selected == by) "" else ", $selected.customer AS other"
                                withClue("by $by.customer$other from $from") {
                                    val rows =
                                        rowsOf(
                                            sql(
                                                "SELECT l.line_id, $by.customer AS sorted$other\nFROM $from\n" +
                                                    "WHERE l.state = 'received'\n" +
                                                    "ORDER BY $by.customer LIMIT ${expected.size}",
                                            ),
                                        )
                                    rows.map { it.int("line_id") to it.int("sorted") } shouldContainExactlyInAnyOrder
                                        expected.map { it to customer(by, it) }
                                    if (other.isNotEmpty()) {
                                        rows.map { it.int("other") } shouldContainExactlyInAnyOrder
                                            expected.map { customer(selected, it) }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            test("$engine: a later join reads the column that is named, on either side of the equals sign") {
                on(engine) { rowsOf ->
                    for (from in froms) {
                        for ((table, of) in customers) {
                            for (condition in listOf("c.sk = $table.customer", "$table.customer = c.sk")) {
                                withClue("$condition from $from") {
                                    val rows =
                                        rowsOf(
                                            sql(
                                                "SELECT l.line_id, c.email\nFROM $from\n" +
                                                    "LEFT JOIN er.entity.customer c ON $condition\n" +
                                                    "WHERE l.state = 'received'",
                                            ),
                                        )
                                    rows.map { it.int("line_id") to it["email"] } shouldContainExactlyInAnyOrder
                                        of.map { it.key to mail(it.value) }
                                }
                            }
                        }
                    }
                }
            }

            test("$engine: one table that is joined twice is two tables") {
                on(engine) { rowsOf ->
                    for (from in froms) {
                        val twice =
                            "$from\nLEFT JOIN er.entity.customer a ON a.sk = l.customer\n" +
                                "LEFT JOIN er.entity.customer b ON b.sk = r.customer\nWHERE l.state = 'received'"
                        withClue(twice) {
                            val both = rowsOf(sql("SELECT l.line_id, a.email AS x, b.email AS y\nFROM $twice"))
                            both.map { listOf(it.int("line_id"), it["x"], it["y"]) } shouldContainExactlyInAnyOrder
                                lines.map { listOf(it, mail(customer('l', it)), mail(customer('r', it))) }
                            for ((alias, table) in mapOf("a" to 'l', "b" to 'r')) {
                                val rows =
                                    rowsOf(
                                        sql("SELECT $alias.email, $count AS n\nFROM $twice\nGROUP BY $alias.email"),
                                    )
                                rows.map { it["email"] to it.int("n") } shouldContainExactlyInAnyOrder
                                    counts(customers.getValue(table).values.map { mail(it) })
                            }
                        }
                    }
                }
            }

            test("$engine: a WITH beside the relation that it is made from is a table of its own") {
                val made =
                    "WITH v AS (SELECT l.line_id, l.customer FROM er.entity.return_request_line l\n" +
                        "WHERE l.state = 'received'),\n" +
                        "late AS (SELECT v.line_id, v.customer FROM v WHERE v.line_id >= 905)\n"
                on(engine) { rowsOf ->
                    for (from in listOf(
                        "v LEFT JOIN late ON late.line_id = v.line_id",
                        "late RIGHT JOIN v ON v.line_id = late.line_id",
                    )) {
                        withClue(from) {
                            val both =
                                rowsOf(
                                    sql(
                                        "${made}SELECT v.line_id, v.customer, late.line_id AS late_line,\n" +
                                            "late.customer AS late_customer FROM $from",
                                    ),
                                )
                            both.map { row ->
                                listOf("line_id", "customer", "late_line", "late_customer").map { row.int(it) }
                            } shouldContainExactlyInAnyOrder
                                lines.map {
                                    val late = it >= 905
                                    val customer = customer('l', it)
                                    listOf(it, customer, it.takeIf { late }, customer.takeIf { late })
                                }
                            rowsOf(sql("${made}SELECT v.line_id FROM $from WHERE v.customer = 50"))
                                .map { it.int("line_id") } shouldContainExactlyInAnyOrder
                                lines.filter { customer('l', it) == 50 }
                            rowsOf(sql("${made}SELECT v.line_id FROM $from WHERE late.line_id IS NULL"))
                                .map { it.int("line_id") } shouldContainExactlyInAnyOrder lines.filter { it < 905 }
                        }
                    }
                }
            }

            test("$engine: a table that is loaded beside a WITH made from it keeps its columns") {
                on(engine) { rowsOf ->
                    rowsOf(
                        sql(
                            "WITH late AS (SELECT l.line_id, l.customer FROM er.entity.return_request_line l\n" +
                                "WHERE l.line_id >= 905)\n" +
                                "SELECT l.line_id, l.customer, late.customer AS late_customer\n" +
                                "FROM er.entity.return_request_line l LEFT JOIN late ON late.line_id = l.line_id\n" +
                                "WHERE l.state = 'received'",
                        ),
                    ).map { row -> listOf("line_id", "customer", "late_customer").map { row.int(it) } }
                        .shouldContainExactlyInAnyOrder(
                            lines.map { listOf(it, customer('l', it), customer('l', it).takeIf { _ -> it >= 905 }) },
                        )
                }
            }

            test("$engine: an input beside a WITH made from it keeps its columns") {
                on(engine) { rowsOf ->
                    rowsOf(
                        sql(
                            "WITH late AS (SELECT o.order_number, o.customer FROM orders o\n" +
                                "WHERE o.order_number >= 12)\n" +
                                "SELECT o.order_number, o.customer, late.customer AS late_customer\n" +
                                "FROM orders o LEFT JOIN late ON late.order_number = o.order_number\n" +
                                "WHERE o.order_number IN (11, 12, 14)",
                            ports = "in orders, out rows",
                            candidates = "o.order_number, o.customer",
                        ),
                    ).map { row -> listOf("order_number", "customer", "late_customer").map { row.int(it) } }
                        .shouldContainExactlyInAnyOrder(
                            listOf(listOf(11, 50, null), listOf(12, 20, 20), listOf(14, 10, 10)),
                        )
                }
            }

            test("$engine: one WITH that is joined twice is two tables") {
                val v =
                    "WITH v AS (SELECT l.line_id, l.customer FROM er.entity.return_request_line l\n" +
                        "WHERE l.state = 'received')\n"
                val pairs =
                    lines.flatMap { x -> lines.filter { customer('l', it) == customer('l', x) }.map { x to it } }
                on(engine) { rowsOf ->
                    for (text in listOf(
                        "SELECT p.line_id AS x, s.line_id AS y FROM v p JOIN v s ON s.customer = p.customer",
                        "SELECT v.line_id AS x, s.line_id AS y FROM v JOIN v s ON s.customer = v.customer",
                        "SELECT p.line_id AS x, t.line_id AS y FROM v p JOIN v s ON s.customer = p.customer\n" +
                            "JOIN v t ON t.line_id = s.line_id",
                    )) {
                        withClue(text) {
                            rowsOf(sql(v + text)).map { it.int("x") to it.int("y") } shouldContainExactlyInAnyOrder
                                pairs
                        }
                    }
                }
            }

            test("$engine: a column with a name of its own in a WITH is grouped, sorted and joined by that name") {
                on(engine) { rowsOf ->
                    for (from in froms) {
                        val named =
                            "WITH j AS (SELECT l.line_id, l.customer, r.customer AS buyer FROM $from\n" +
                                "WHERE l.state = 'received')\n"
                        val buyers = customers.getValue('r')
                        withClue(from) {
                            val n = RecipePlanted.count(engine, "line_id")
                            rowsOf(sql("${named}SELECT buyer, $n AS n FROM j GROUP BY buyer ORDER BY buyer LIMIT 1"))
                                .map { it.int("buyer") to it.int("n") } shouldBe
                                counts(buyers.values).sortedBy { it.first }.take(1)
                            rowsOf(sql("${named}SELECT line_id, buyer FROM j ORDER BY buyer, line_id LIMIT 6"))
                                .map { it.int("line_id") } shouldContainExactlyInAnyOrder
                                buyers.entries
                                    .sortedWith(compareBy({ it.value }, { it.key }))
                                    .take(6)
                                    .map { it.key }
                            rowsOf(
                                sql(
                                    "${named}SELECT j.line_id, c.email\n" +
                                        "FROM j JOIN er.entity.customer c ON c.sk = j.buyer",
                                ),
                            ).map { it.int("line_id") to it["email"] } shouldContainExactlyInAnyOrder
                                buyers.map { it.key to mail(it.value) }
                        }
                    }
                }
            }

            test("$engine: without SQL a side is kept by `sort` and by `select`") {
                on(engine) { rowsOf ->
                    fun joined(then: String) =
                        rowsOf(
                            recipe(
                                "{\n lines = load(er.entity.return_request_line) -> filter(state = \"received\")\n" +
                                    " lines -> join(right: load(er.entity.return_request), kind: inner, " +
                                    "on: left.request_number = right.request_number) -> $then -> rows\n}",
                            ),
                        )

                    fun sorted(
                        by: String,
                        limit: Int,
                    ) = joined("sort($by) -> limit($limit) -> select(line_id)").map { it.int("line_id") }

                    sorted("right.customer", 6) shouldContainExactlyInAnyOrder listOf(901, 902, 903, 904, 905, 907)
                    sorted("left.customer", 3) shouldContainExactlyInAnyOrder listOf(905, 906, 907)

                    for ((column, table) in mapOf("right.customer" to 'r', "left.customer" to 'l')) {
                        withClue("select($column)") {
                            val rows = joined("select(line_id, $column)")
                            rows.map { it.int("line_id") to it.int("customer") } shouldContainExactlyInAnyOrder
                                customers.getValue(table).toList()
                        }
                    }
                }
            }

            test("$engine: a variable that is joined with one made from it keeps its own columns") {
                on(engine) { rowsOf ->
                    fun joined(then: String) =
                        rowsOf(
                            recipe(
                                "{\n v = load(er.entity.return_request_line) -> filter(state = \"received\")\n" +
                                    " late = v -> filter(line_id >= 905)\n" +
                                    " v -> join(right: late, kind: left, on: left.line_id = right.line_id) " +
                                    "-> $then -> rows\n}",
                            ),
                        )
                    val own = customers.getValue('l')
                    val ofLate = own.mapValues { (line, customer) -> customer.takeIf { line >= 905 } }
                    for ((table, expected) in mapOf("v" to own, "late" to ofLate)) {
                        withClue("select($table.customer)") {
                            joined("select(line_id, $table.customer)")
                                .map { it.int("line_id") to it.int("customer") } shouldContainExactlyInAnyOrder
                                expected.toList()
                        }
                        withClue("filter($table.customer > 0)") {
                            joined("filter($table.customer > 0) -> select(line_id)")
                                .map { it.int("line_id") } shouldContainExactlyInAnyOrder
                                expected.filterValues { it != null }.keys
                        }
                        withClue("calc(chosen = $table.customer)") {
                            joined("calc(chosen = $table.customer) -> select(line_id, chosen)")
                                .map { it.int("line_id") to it.int("chosen") } shouldContainExactlyInAnyOrder
                                expected.toList()
                        }
                    }
                    // The key of the right side is empty where a line has no partner, by its side as by its variable.
                    for (key in listOf("right.line_id", "late.line_id")) {
                        withClue(key) {
                            joined("filter($key is null) -> select(line_id)")
                                .map { it.int("line_id") } shouldContainExactlyInAnyOrder own.keys.filter { it < 905 }
                            joined("calc(chosen = $key) -> select(line_id, chosen)")
                                .map { it.int("line_id") to it.int("chosen") } shouldContainExactlyInAnyOrder
                                own.keys.map { line -> line to line.takeIf { it >= 905 } }
                            joined("sort($key) -> limit(3) -> select(line_id)")
                                .map { it.int("line_id") } shouldContainExactlyInAnyOrder listOf(905, 906, 907)
                        }
                    }
                    joined("sort(v.line_id) -> limit(3) -> select(line_id)")
                        .map { it.int("line_id") } shouldContainExactlyInAnyOrder listOf(901, 902, 903)
                    joined(
                        "join(right: load(er.entity.customer), kind: left, on: v.customer = right.sk) " +
                            "-> calc(mail = right.email) -> select(line_id, v.customer, mail)",
                    ).map { Triple(it.int("line_id"), it.int("customer"), it["mail"]) }
                        .shouldContainExactlyInAnyOrder(
                            own.map { (line, customer) -> Triple(line, customer, mail(customer)) },
                        )
                }
            }

            test("$engine: a key of the right side is there by its side, whatever the join and the other key's name") {
                on(engine) { rowsOf ->
                    fun chosen(
                        join: String,
                        first: String,
                        second: String,
                    ) = rowsOf(
                        recipe(
                            "{\n v = load(er.entity.return_request_line) -> filter(state = \"received\")\n" +
                                " late = v -> filter(line_id >= 905)\n $join -> calc(a = $first, b = $second) " +
                                "-> select(a, b) -> rows\n}",
                        ),
                    ).map { it.int("a") to it.int("b") }

                    chosen(
                        "late -> join(right: v, kind: right, on: left.line_id = right.line_id)",
                        "right.line_id",
                        "left.line_id",
                    ) shouldContainExactlyInAnyOrder lines.map { line -> line to line.takeIf { it >= 905 } }
                    chosen(
                        "v -> join(right: load(er.entity.customer), kind: inner, on: left.customer = right.sk)",
                        "line_id",
                        "right.sk",
                    ) shouldContainExactlyInAnyOrder customers.getValue('l').toList()
                }
            }

            test("$engine: a variable that is joined twice is the last one, and a value kept before is the first one") {
                on(engine) { rowsOf ->
                    rowsOf(
                        recipe(
                            "{\n lines = load(er.entity.return_request_line) -> filter(state = \"received\")\n" +
                                " requests = load(er.entity.return_request)\n who = load(er.entity.customer)\n" +
                                " lines -> join(right: requests, kind: inner, " +
                                "on: left.request_number = right.request_number)\n" +
                                "  -> join(right: who, kind: left, on: lines.customer = right.sk)\n" +
                                "  -> calc(of_line = who.email)\n" +
                                "  -> join(right: who, kind: left, on: requests.customer = right.sk)\n" +
                                "  -> calc(of_request = who.email)\n" +
                                "  -> select(line_id, of_line, of_request) -> rows\n}",
                        ),
                    ).map { Triple(it.int("line_id"), it["of_line"], it["of_request"]) } shouldContainExactlyInAnyOrder
                        lines.map { Triple(it, mail(customer('l', it)), mail(customer('r', it))) }
                }
            }

            test("$engine: a side is kept by a `latest` after the join") {
                on(engine) { rowsOf ->
                    for ((side, table) in mapOf("left" to 'l', "right" to 'r')) {
                        withClue(side) {
                            rowsOf(
                                recipe(
                                    "{\n lines = load(er.entity.return_request_line) " +
                                        "-> filter(state = \"received\")\n" +
                                        " lines -> join(right: load(er.entity.return_request), kind: inner, " +
                                        "on: left.request_number = right.request_number)\n" +
                                        "  -> latest(by: requested_date, per: line_id)\n" +
                                        "  -> calc(chosen = $side.customer) -> select(line_id, chosen) -> rows\n}",
                                ),
                            ).map { it.int("line_id") to it.int("chosen") } shouldContainExactlyInAnyOrder
                                customers.getValue(table).toList()
                        }
                    }
                }
            }

            // The day of a snapshot is a key of the calendar, and a side is one of the two snapshots of a pair.
            test("$engine: a side is kept by a `within` after the join, whichever snapshot has the day") {
                val before = mapOf((101 to 1) to 50, (102 to 1) to 10)
                val today = mapOf((101 to 1) to 40, (102 to 1) to 3, (103 to 2) to 100, (103 to 1) to 0)
                val pairs = today.flatMap { (place, count) -> listOfNotNull(before[place], count).map { it to count } }
                on(engine) { rowsOf ->
                    for ((day, side) in listOf(
                        "day" to "right",
                        "right.day" to "right",
                        "as_of_date" to "left",
                        "left.as_of_date" to "left",
                    )) {
                        withClue(day) {
                            rowsOf(
                                recipe(
                                    "{\n stock = load(er.entity.inventory)\n other = load(er.entity.inventory) " +
                                        "-> select(item, warehouse, quantity_on_hand, day = as_of_date)\n" +
                                        " stock -> join(right: other, kind: inner, " +
                                        "on: left.item = right.item and left.warehouse = right.warehouse)\n" +
                                        "  -> within($day, last: days(3))\n" +
                                        "  -> calc(l = left.quantity_on_hand, r = right.quantity_on_hand) " +
                                        "-> select(item, l, r) -> rows\n}",
                                ),
                            ).map { it.int("l") to it.int("r") } shouldContainExactlyInAnyOrder
                                if (side == "right") pairs else pairs.map { (l, r) -> r to l }
                        }
                    }
                }
            }

            test("$engine: a grouped key keeps its table, also on the right side of a later join") {
                on(engine) { rowsOf ->
                    rowsOf(
                        recipe(
                            "{\n lines = load(er.entity.return_request_line) -> filter(state = \"received\")\n" +
                                " counted = lines -> aggregate { group_by: request_number, customer  " +
                                "n = count(line_id) }\n" +
                                " load(er.entity.return_request) -> join(right: counted, kind: inner, " +
                                "on: left.request_number = right.request_number)\n" +
                                "  -> calc(chosen = lines.customer) -> select(request_number, chosen) -> rows\n}",
                        ),
                    ).map { it.int("request_number") to it.int("chosen") } shouldContainExactlyInAnyOrder
                        // The request of line 901 is 801, and so on.
                        customers.getValue('l').map { (line, customer) -> line - 100 to customer }
                }
            }

            test("$engine: TTR-pandas groups by the side that is named and sorts downwards") {
                on(engine) { rowsOf ->
                    rowsOf(
                        recipe(
                            "\"\"\"pandas\nlines = load(return_request_line).filter(line_id <= 907)\n" +
                                "requests = load(return_request)\n" +
                                "both = lines.join(right: requests, type: inner, " +
                                "on: left.request_number == right.request_number)\n" +
                                "both.aggregate(by: right.customer, n: count(line_id))" +
                                ".sort(by: n, dir: desc).limit(1)\n\"\"\"",
                            // An entity is loaded by its bare name there, so the tables are left out of the scope.
                        ).replace("import hartland.*", "import hartland.er.*"),
                    ).map { it.int("customer") to it.int("n") } shouldBe listOf(10 to 6)
                }
            }
        }
    })
