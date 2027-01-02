// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translator.wire

import com.google.protobuf.Message
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.apache.calcite.plan.RelOptUtil
import org.apache.calcite.rel.RelNode
import org.tatrman.plan.v1.FunctionCall
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.SchemaCode
import org.tatrman.translate.v1.Language
import org.tatrman.translate.v1.SqlDialect
import org.tatrman.translator.framework.HartlandJoinModel
import org.tatrman.translator.framework.TranslatorFramework

/** The operator [KeptIn] stands over an `IN` while a plan is worked on, and nobody outside gets to see it. */
class KeptInSpec :
    StringSpec({
        val model = HartlandJoinModel.handle()
        val parity = ReentryParity(model)
        val asked = "(household_id IN (SELECT promo_id FROM sale)) IS NOT TRUE"
        val statements =
            listOf(
                asked,
                "household_id NOT IN (SELECT promo_id FROM sale)",
                "household_id IN (SELECT promo_id FROM sale WHERE (promo_id IN (SELECT store_id FROM sale)) IS NOT TRUE)",
                "CASE WHEN household_id IN (SELECT promo_id FROM sale) THEN 1 ELSE 2 END = 2",
            ).map { "SELECT household_id FROM household WHERE $it" }

        fun decoded(plan: PlanNode): RelNode = PlanNodeDecoder.decode(plan, TranslatorFramework(model))

        for (statement in statements) {
            "the text is the same once and twice through a plan, and holds the IN: $statement" {
                for ((dialect, sql) in parity.sameSql(statement)) {
                    withClue("$dialect $sql") {
                        sql shouldContain " IN (SELECT"
                        sql shouldNotContain "\"\"("
                        sql shouldNotContain "[]("
                    }
                }
            }

            "a plan that is read and written again has the wire's own words: $statement" {
                withClue(statement) { parity.twoHalves(statement).operations() shouldNotContain "" }
            }

            "what a message can show of the plan is the IN: $statement" {
                val shown = RelOptUtil.toString(decoded(parity.single(statement)))
                withClue(shown) {
                    shown shouldContain "IN("
                    shown shouldNotContain "Kept"
                }
            }
        }

        "a list that holds no NULL goes without the operator" {
            val rel = decoded(parity.single("SELECT store_id FROM sale WHERE store_id IN (SELECT promo_id FROM promo)"))
            (KeptIn.restore(rel) === rel) shouldBe true
        }

        "a stored plan says IS NOT TRUE as a CASE, before and now, and is read right" {
            val plan = parity.single("SELECT household_id FROM household WHERE $asked")
            plan.operations() shouldContain "case"
            val bytes = String(plan.toByteArray(), Charsets.ISO_8859_1)
            val read = parity.parse(bytes, Language.REL_NODE, SchemaCode.DB, emptyList())
            parity.unparse(read, SqlDialect.POSTGRESQL) shouldContain "IS NOT TRUE"
        }
    })

/** The names of all functions of a plan, at any depth. */
private fun Message.operations(): List<String> =
    (if (this is FunctionCall) listOf(operation) else emptyList()) +
        allFields.values
            .flatMap { if (it is List<*>) it else listOf(it) }
            .filterIsInstance<Message>()
            .flatMap { it.operations() }
