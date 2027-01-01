// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translator.wire

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import org.tatrman.translate.v1.SqlDialect
import org.tatrman.translator.framework.HartlandJoinModel
import org.tatrman.translator.params.SqlParam

/** A test for TRUE goes through a plan, once and twice, whether the author wrote it or Calcite did. */
class TruthTestWireSpec :
    StringSpec({
        val parity = ReentryParity(HartlandJoinModel.handle())
        val p = listOf(SqlParam("p", "int", 5))

        for ((condition, texts) in listOf(
            // An author's, and what they become on SQL Server, which has none of them.
            "(store_id > 5) IS TRUE" to
                ("store_id > 5" to "store_id > 5"),
            "(store_id > 5) IS NOT TRUE" to
                ("store_id > 5 IS NOT TRUE" to "CASE WHEN store_id > 5 THEN 0 ELSE 1 END = 1"),
            "(store_id > 5) IS FALSE" to
                ("store_id <= 5" to "store_id <= 5"),
            "(store_id > 5) IS NOT FALSE" to
                ("store_id <= 5 IS NOT TRUE" to "CASE WHEN store_id <= 5 THEN 0 ELSE 1 END = 1"),
            // Calcite's, for a CASE with conditions in its branches.
            "CASE WHEN store_id > 5 THEN promo_id = 7 ELSE promo_id = 8 END" to
                (
                    "store_id > 5 AND promo_id = 7 OR promo_id = 8 AND store_id > 5 IS NOT TRUE" to
                        "store_id > 5 AND promo_id = 7 OR promo_id = 8 AND CASE WHEN store_id > 5 THEN 0 ELSE 1 END = 1"
                ),
        )) {
            condition {
                val sql = parity.sameSql("SELECT sale_month FROM sale WHERE $condition")
                withClue(sql) {
                    written(sql.getValue(SqlDialect.POSTGRESQL)) shouldBe texts.first
                    written(sql.getValue(SqlDialect.MSSQL)) shouldBe texts.second
                }
            }
        }

        for (statement in listOf(
            "SELECT sale_month FROM sale WHERE store_id IS DISTINCT FROM promo_id",
            "SELECT sale_month FROM sale WHERE store_id IS NOT DISTINCT FROM {p}",
            "SELECT store_id, (promo_id > 5) IS NOT TRUE AS r FROM sale",
            "SELECT store_id FROM sale GROUP BY store_id HAVING CASE WHEN MAX(promo_id) > 3 THEN COUNT(*) > 1 ELSE COUNT(*) > 0 END",
            "SELECT s.sale_month FROM sale s JOIN product p ON CASE WHEN s.promo_id > 5 THEN p.product_id = 3 ELSE p.product_id = 9 END",
            "SELECT sale_month FROM sale WHERE store_id IN (SELECT household_id FROM household WHERE (household_id > 5) IS NOT TRUE)",
        )) {
            "once and twice the same text: $statement" {
                parity.sameSql(statement, if ("{p}" in statement) p else emptyList())
            }
        }
    })

/** The condition alone, with the plain names of the columns. */
private fun written(sql: String): String =
    sql
        .replace(Regex("\\s+"), " ")
        .substringAfter(" WHERE ")
        .replace(Regex("[\"\\[\\]]"), "")
        .replace("ss_store_sk", "store_id")
        .replace("ss_promo_sk", "promo_id")
