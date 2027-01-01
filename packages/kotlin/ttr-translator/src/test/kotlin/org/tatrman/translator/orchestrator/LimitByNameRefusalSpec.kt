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
 * Where a limit or an offset that is a parameter cannot be carried by the plan (LimitParameterSpec has where it can): in
 * a condition or a value, which Calcite does not take, and as a `?` without a name. Left out, the answer would be wrong
 * without a word, so it is refused, and the message names the clause and the parameter.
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
            "a limit by name in a condition or a value",
            "LIMIT",
            "n",
            "SELECT product_id FROM item WHERE product_id IN ($sorted LIMIT {n})",
            "SELECT product_id FROM item WHERE EXISTS ($sorted LIMIT {n})",
            "SELECT product_id, ($sorted LIMIT {n}) AS first_id FROM item",
            // another parameter stands before it
            "SELECT product_id FROM item WHERE product_id > {skip} AND product_id IN ($sorted LIMIT {n})",
        )
        refused(
            "an OFFSET by name in a condition",
            "OFFSET",
            "skip",
            "SELECT product_id FROM item WHERE product_id IN ($sorted LIMIT 5 OFFSET {skip})",
        )
        refused(
            "a limit by name in a condition",
            "LIMIT",
            "n",
            "SELECT product_id FROM product WHERE product_id IN (SELECT product_id FROM product LIMIT {n})",
            schema = SchemaCode.ER,
            target = SchemaCode.DB,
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
            "a limit that is a bare ?",
            "LIMIT ?",
            "$sorted LIMIT ?",
            "SELECT x.product_id FROM ($sorted LIMIT ?) x",
            "WITH x AS ($sorted FETCH NEXT ? ROWS ONLY) SELECT product_id FROM x",
            "SELECT product_id FROM item UNION ALL ($sorted LIMIT ?)",
        )
        // With names and a bare ? in one text nobody can say which of them the limit is.
        refusedWithoutName(
            "a limit beside another parameter",
            "LIMIT",
            "SELECT x.product_id FROM ($sorted LIMIT ?) x WHERE x.product_id > {n}",
            "SELECT x.product_id FROM ($sorted LIMIT {n}) x WHERE x.product_id > ?",
        )
        refusedWithoutName(
            "an OFFSET beside another parameter",
            "OFFSET",
            "SELECT product_id FROM item WHERE product_id > {n} ORDER BY product_id OFFSET ?",
        )

        taken(
            "a number, or a parameter that is no limit,",
            "$sorted LIMIT 10 OFFSET 5",
            "SELECT x.product_id FROM ($sorted LIMIT 10 OFFSET 5) x",
            "SELECT x.product_id FROM (SELECT product_id FROM item WHERE product_id > {n} LIMIT 10) x",
            "$sorted LIMIT 10 -- OFFSET {skip}",
            "SELECT product_id FROM item WHERE product_id > ? ORDER BY product_id LIMIT 10 OFFSET 5",
            "SELECT x.product_id, '?' AS mark FROM ($sorted LIMIT 10) x",
        )
    })
