// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.dialect

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import org.tatrman.ttrp.ast.Assignment
import org.tatrman.ttrp.ast.Chain
import org.tatrman.ttrp.ast.ChainStmt
import org.tatrman.ttrp.ast.ContainerDecl
import org.tatrman.ttrp.ast.ExprArg
import org.tatrman.ttrp.ast.FragmentBody
import org.tatrman.ttrp.ast.OpCall
import org.tatrman.ttrp.ast.Statement
import org.tatrman.ttrp.expr.CatalogId
import org.tatrman.ttrp.expr.Expression
import org.tatrman.ttrp.expr.FunctionCall
import org.tatrman.ttrp.parser.TtrpParser

/** `x NOT BETWEEN a AND b` is the opposite of `x BETWEEN a AND b`, in each dialect that has the words. */
class NotBetweenSpec :
    StringSpec({
        fun chain(s: Statement): Chain? = (s as? Assignment)?.chain ?: (s as? ChainStmt)?.chain

        /** The condition of the only filter in the fragment [text] of the dialect [tag]. */
        fun condition(
            tag: String,
            text: String,
        ): Expression {
            val source = "container c(in sales, out rows) target erp_pg \"\"\"$tag\n$text\n\"\"\"\n"
            val body =
                TtrpParser
                    .parseString(source, "q.ttrp")
                    .document
                    .statements
                    .filterIsInstance<ContainerDecl>()
                    .single()
                    .body as FragmentBody
            val filter =
                body.decomposition!!
                    .statements
                    .flatMap { chain(it)?.elements.orEmpty() }
                    .filterIsInstance<OpCall>()
                    .single { it.name == "filter" }
            return (filter.args.single().value as ExprArg).expr
        }

        fun call(e: Expression) = e as FunctionCall

        val texts =
            mapOf<String, (String) -> String>(
                "sql" to { "SELECT amount FROM sales WHERE amount $it 1 AND 5" },
                "pandas" to { "sales.filter(amount $it 1 and 5)" },
            )
        for ((tag, text) in texts) {
            "$tag keeps the NOT" {
                val within = call(condition(tag, text("between")))
                within.function shouldBe CatalogId.AND
                val outside = call(condition(tag, text("not between")))
                outside.function shouldBe CatalogId.NOT
                val inner = call(outside.args.single())
                inner.function shouldBe within.function
                inner.args.map { call(it).function } shouldBe listOf(CatalogId.GTE, CatalogId.LTE)
            }
        }
    })
