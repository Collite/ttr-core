// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translator.framework

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.apache.calcite.plan.RelOptUtil
import org.apache.calcite.tools.Frameworks
import org.apache.calcite.tools.Planner

/**
 * [ColumnFirstPlanner] writes two steps of Calcite's planner again, to hand in a validator of our own. Where no name in
 * `ORDER BY` can be read in two ways, the plans of the two have to be the same. A difference after an upgrade of Calcite
 * means: compare `PlannerImpl.validate`, `rel` and `createSqlValidator` with ours.
 */
class ColumnFirstPlannerSpec :
    StringSpec({
        fun framework() = TranslatorFramework(FixtureModel.tfHandle())

        fun plan(
            planner: Planner,
            sql: String,
        ): String = RelOptUtil.toString(planner.rel(planner.validate(planner.parse(sql))).project())

        fun ours(sql: String) = plan(framework().newPlanner(), sql)

        fun calcites(sql: String) = plan(Frameworks.getPlanner(framework().frameworkConfig), sql)

        listOf(
            "a sort that says nothing of empty values" to "SELECT ID, NAME FROM A ORDER BY NAME DESC, ID",
            "a sort by an expression" to "SELECT ID FROM A ORDER BY char_length(NAME), ID",
            "a sort by an output column" to "SELECT ID AS x FROM A ORDER BY x",
            "a name in another case" to "SELECT id FROM a ORDER BY Id",
            "a grouping" to "SELECT NAME, count(*) AS n FROM A GROUP BY NAME HAVING count(*) > 1 ORDER BY n DESC",
            "different rows" to "SELECT DISTINCT NAME FROM A ORDER BY NAME",
            "two tables" to "SELECT x.ID FROM A x JOIN A y ON x.ID = y.ID WHERE y.NAME = 'a' ORDER BY x.ID",
            "an inner query that names the outer one" to
                "SELECT x.ID FROM A x WHERE EXISTS (SELECT 1 FROM A y WHERE y.NAME = x.NAME AND y.ID > x.ID)",
            "a step before it" to "WITH v AS (SELECT ID, NAME FROM A) SELECT * FROM v WHERE ID > ? ORDER BY ID",
            "a union" to "SELECT ID FROM A UNION ALL SELECT ID FROM A ORDER BY ID",
            "a window" to "SELECT ID, rank() OVER (PARTITION BY NAME ORDER BY ID) AS r FROM A",
        ).forEach { (form, sql) ->
            "the plan is Calcite's own: $form" { ours(sql) shouldBe calcites(sql) }
        }

        "the plans differ where an expression has a name that is an output column too" {
            val sql = "SELECT 0 - ID AS ID FROM A ORDER BY 0 - ID"
            ours(sql) shouldNotBe calcites(sql)
        }
    })
