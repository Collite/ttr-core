// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translator.orchestrator

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import org.tatrman.plan.v1.SchemaCode
import org.tatrman.translate.v1.Language
import org.tatrman.translator.framework.HartlandJoinModel
import org.tatrman.translator.params.SqlParam

/**
 * A plan has a number for a limit and for an offset, and no place for a parameter. An `OFFSET {p}` would always give the
 * first page, and a `LIMIT {p}` in an inner query would let every row of it through: the answer would be wrong, without
 * a word. So both are refused, and the message names the clause and the parameter.
 */
class LimitByNameRefusalSpec :
    StringSpec({
        val translator = Translator(HartlandJoinModel.handle())

        fun parse(
            sql: String,
            schema: SchemaCode,
            target: SchemaCode = schema,
        ): ParseResult =
            translator.parseToRelNode(
                sql,
                Language.SQL,
                target,
                sourceSchema = schema,
                parameters = listOf("n", "skip").filter { "{$it}" in sql }.map { SqlParam(it, "int", null) },
            )

        fun refused(
            what: String,
            clause: String,
            parameter: String,
            vararg statements: String,
            schema: SchemaCode = SchemaCode.DB,
            target: SchemaCode = schema,
        ) = statements.forEach { sql ->
            "$what is refused, $schema to $target: $sql" {
                val failure = parse(sql, schema, target).shouldBeInstanceOf<ParseResult.Failure>()
                failure.code shouldBe "limit_by_name"
                failure.message shouldContain clause
                failure.message shouldContain "{$parameter}"
            }
        }

        fun taken(
            what: String,
            vararg statements: String,
            schema: SchemaCode = SchemaCode.DB,
        ) = statements.forEach { sql ->
            "$what is taken, $schema: $sql" { parse(sql, schema).shouldBeInstanceOf<ParseResult.Success>() }
        }

        val sorted = "SELECT product_id FROM item ORDER BY product_id"

        refused(
            "an OFFSET by name",
            "OFFSET",
            "skip",
            "$sorted OFFSET {skip}",
            "$sorted OFFSET {skip} ROWS",
            "$sorted LIMIT 10 OFFSET {skip}",
            "$sorted OFFSET {skip} ROWS FETCH NEXT {n} ROWS ONLY",
            "$sorted LIMIT {n} OFFSET {skip}",
            // one page of a sorted list
            "$sorted DESC OFFSET {skip} ROWS FETCH NEXT 25 ROWS ONLY;",
            "SELECT x.product_id FROM ($sorted LIMIT 10 OFFSET {skip}) x",
            "WITH x AS ($sorted LIMIT 10 OFFSET {skip}) SELECT product_id FROM x",
        )

        refused(
            "an inner limit by name",
            "LIMIT",
            "n",
            "SELECT x.product_id FROM ($sorted LIMIT {n}) x",
            "SELECT x.product_id FROM ($sorted FETCH NEXT {n} ROWS ONLY) x",
            "SELECT x.product_id FROM ($sorted LIMIT {n}) x ORDER BY x.product_id LIMIT 3",
            "SELECT x.product_id FROM ($sorted LIMIT {n}) x ORDER BY x.product_id LIMIT {n}",
            "WITH x AS ($sorted LIMIT {n}) SELECT product_id FROM x",
            "WITH x AS (SELECT * FROM item), y AS (SELECT product_id FROM x LIMIT {n}) SELECT * FROM y",
            "SELECT product_id FROM item WHERE product_id IN ($sorted LIMIT {n})",
            "SELECT product_id FROM item WHERE EXISTS ($sorted LIMIT {n})",
            "SELECT product_id, ($sorted LIMIT {n}) AS first_id FROM item",
            "($sorted LIMIT {n}) UNION ALL SELECT product_id FROM item",
            "SELECT product_id FROM item UNION ALL ($sorted LIMIT {n})",
            "($sorted LIMIT {n}) LIMIT 3",
            "WITH x AS (WITH y AS ($sorted LIMIT {n}) SELECT * FROM y) SELECT * FROM x",
            // another parameter stands before it
            "SELECT product_id FROM item WHERE product_id > {skip} AND product_id IN ($sorted LIMIT {n})",
        )

        fun refusedWithoutName(
            what: String,
            clause: String,
            vararg statements: String,
        ) = statements.forEach { sql ->
            "$what is refused, and no parameter is named: $sql" {
                val failure = parse(sql, SchemaCode.DB).shouldBeInstanceOf<ParseResult.Failure>()
                failure.code shouldBe "limit_by_name"
                failure.message shouldContain clause
                failure.message shouldNotContain "{"
            }
        }

        refusedWithoutName(
            "an OFFSET that is a bare ?",
            "OFFSET ?",
            "$sorted OFFSET ?",
            "$sorted LIMIT ? OFFSET ?",
            "SELECT x.product_id FROM ($sorted LIMIT 10 OFFSET ?) x",
        )
        refusedWithoutName(
            "an inner limit that is a bare ?",
            "LIMIT ?",
            "SELECT x.product_id FROM ($sorted LIMIT ?) x",
            "WITH x AS ($sorted FETCH NEXT ? ROWS ONLY) SELECT product_id FROM x",
            "SELECT product_id FROM item UNION ALL ($sorted LIMIT ?)",
        )
        // With names and a bare ? in one text nobody can say which of them the limit is.
        refusedWithoutName(
            "an inner limit beside another parameter",
            "LIMIT",
            "SELECT x.product_id FROM ($sorted LIMIT ?) x WHERE x.product_id > {n}",
            "SELECT x.product_id FROM ($sorted LIMIT {n}) x WHERE x.product_id > ?",
        )
        refusedWithoutName(
            "an OFFSET beside another parameter",
            "OFFSET",
            "SELECT product_id FROM item WHERE product_id > {n} ORDER BY product_id OFFSET ?",
        )

        // A question over entities goes in two halves; the first one has the text, and has to say it.
        val products = "SELECT product_id FROM product ORDER BY product_id"
        for (target in listOf(SchemaCode.ER, SchemaCode.DB)) {
            refused(
                "an OFFSET by name",
                "OFFSET",
                "skip",
                "$products OFFSET {skip}",
                schema = SchemaCode.ER,
                target = target,
            )
            refused(
                "an inner limit by name",
                "LIMIT",
                "n",
                "SELECT x.product_id FROM ($products LIMIT {n}) x",
                schema = SchemaCode.ER,
                target = target,
            )
        }

        taken(
            "the outer limit by name",
            "$sorted LIMIT {n}",
            "$sorted FETCH NEXT {n} ROWS ONLY",
            "$sorted OFFSET 5 ROWS FETCH NEXT {n} ROWS ONLY",
            "WITH x AS (SELECT product_id FROM item) SELECT product_id FROM x ORDER BY product_id LIMIT {n}",
            "WITH x AS ($sorted LIMIT 5) SELECT product_id FROM x LIMIT {n}",
            "SELECT product_id FROM item UNION ALL SELECT product_id FROM item ORDER BY product_id LIMIT {n}",
        )
        taken("the outer limit by name", "$products LIMIT {n}", schema = SchemaCode.ER)

        taken(
            "a number, or a parameter that is no limit,",
            "$sorted LIMIT 10 OFFSET 5",
            "SELECT x.product_id FROM ($sorted LIMIT 10 OFFSET 5) x",
            "SELECT x.product_id FROM (SELECT product_id FROM item WHERE product_id > {n} LIMIT 10) x",
            "$sorted LIMIT 10 -- OFFSET {skip}",
            "$sorted LIMIT ?",
            "SELECT product_id FROM item WHERE product_id > ? ORDER BY product_id LIMIT 10 OFFSET 5",
            "SELECT x.product_id, '?' AS mark FROM ($sorted LIMIT 10) x",
        )
    })
