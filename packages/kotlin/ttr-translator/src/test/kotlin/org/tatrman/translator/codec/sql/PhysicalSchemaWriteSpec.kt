// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translator.codec.sql

import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import org.tatrman.plan.v1.MergeMode
import org.tatrman.plan.v1.QualifiedName
import org.tatrman.plan.v1.SpreadStrategy
import org.tatrman.plan.v1.WriteMode
import org.tatrman.translator.codec.sql.PhysicalSchemaPlans.delete
import org.tatrman.translator.codec.sql.PhysicalSchemaPlans.insert
import org.tatrman.translator.codec.sql.PhysicalSchemaPlans.qname
import org.tatrman.translator.codec.sql.PhysicalSchemaPlans.read
import org.tatrman.translator.codec.sql.PhysicalSchemaPlans.sql
import org.tatrman.translator.codec.sql.PhysicalSchemaPlans.store
import org.tatrman.translator.codec.sql.PhysicalSchemaPlans.table
import org.tatrman.translator.codec.sql.PhysicalSchemaPlans.underASecondHandle
import org.tatrman.translator.codec.sql.PhysicalSchemaPlans.unparse
import org.tatrman.translator.codec.sql.PhysicalSchemaPlans.update
import org.tatrman.translator.framework.InMemoryModelHandle
import org.tatrman.translator.orchestrator.UnparseResult

/**
 * The schema of a table that is written, for PostgreSQL: a row write (with its locked read before) and a store's
 * target name the physical schema of a bound table as the reads do ([PhysicalSchemaSpec]), and an unbound table
 * keeps its bare name. `PhysicalSchemaLiveSpec` runs the same statements.
 */
class PhysicalSchemaWriteSpec :
    StringSpec({
        fun item(
            physicalSchema: String?,
            packageName: String = "",
        ) = InMemoryModelHandle(listOf(table("dbo", "ITEM", physicalSchema, packageName)))

        val item = qname("dbo", "ITEM")

        fun writes(target: QualifiedName) =
            mapOf(
                "insert" to (insert(target) to 1),
                "update" to (update(target, readBefore = false) to 1),
                "update with the read before" to (update(target, readBefore = true) to 2),
                "delete" to (delete(target, readBefore = false) to 1),
                "delete with the read before" to (delete(target, readBefore = true) to 2),
            )

        "a row write names the schema of a bound table" {
            sql(item("Sales"), insert(item)).output shouldBe
                "WITH w AS (INSERT INTO \"Sales\".\"ITEM\" (\"ID\", \"NAME\") VALUES (?, ?) RETURNING 1) " +
                "SELECT (SELECT count(*) FROM w) AS rows_affected, NULL::text AS prior"
        }

        "a row write of an unbound table keeps the bare name, and so does a blank schema" {
            for (unbound in listOf(null, "", "  ")) {
                sql(item(unbound), insert(item)).output shouldBe
                    "WITH w AS (INSERT INTO \"ITEM\" (\"ID\", \"NAME\") VALUES (?, ?) RETURNING 1) " +
                    "SELECT (SELECT count(*) FROM w) AS rows_affected, NULL::text AS prior"
            }
        }

        "in every row write the schema stands wherever the table is named, and nothing else changes" {
            for ((name, case) in writes(item)) {
                val (plan, places) = case
                val unbound = sql(item(null), plan)
                val bound = sql(item("Sales"), plan)
                withClue("$name\n${bound.output}") {
                    Regex("\"ITEM\"").findAll(unbound.output).count() shouldBe places
                    bound.output shouldBe unbound.output.replace("\"ITEM\"", "\"Sales\".\"ITEM\"")
                    bound.parameters shouldBe unbound.parameters
                }
            }
        }

        "a schema's name that needs quotes gets them" {
            sql(item("Sales \"EU\""), insert(item)).output shouldContain
                "INSERT INTO \"Sales \"\"EU\"\"\".\"ITEM\" ("
        }

        // The reads find a table by handle and name. A write that compared the package too would miss it, and an
        // INSERT, which needs no key from the model, would go on under the bare name without a word.
        "an insert finds the binding by handle and name, whichever side has a package" {
            sql(item("Sales", packageName = "shop"), insert(item)).output shouldContain
                "INSERT INTO \"Sales\".\"ITEM\" ("
            sql(item("Sales"), insert(qname("dbo", "ITEM", "shop"))).output shouldContain
                "INSERT INTO \"Sales\".\"ITEM\" ("
        }

        // A store writes its target without quotes, so only the schema gets them.
        fun plan(physicalSchema: String?) =
            InMemoryModelHandle(
                listOf(
                    table("dbo", "plan", physicalSchema, idColumn = "k", nameColumn = "v"),
                    table("dbo", "delta", null, idColumn = "k", nameColumn = "v"),
                ),
            )

        val target = qname("dbo", "plan")

        "in every store the schema stands wherever the target is named, and nothing else changes" {
            val input = read(plan(null), "SELECT k, v FROM delta")
            val stores =
                mapOf(
                    "replace" to (store(input, target, WriteMode.REPLACE) to 2),
                    "diff +=" to (store(input, target, WriteMode.DIFF, MergeMode.ACCUMULATE) to 1),
                    "diff =" to (store(input, target, WriteMode.DIFF) to 2),
                    "overwrite =" to (store(input, target, WriteMode.OVERWRITE) to 2),
                    "overwrite +=" to (store(input, target, WriteMode.OVERWRITE, MergeMode.ACCUMULATE) to 5),
                    "invalidate" to (store(input, target, WriteMode.INVALIDATE) { validColumn = "v" } to 2),
                    "delete" to (store(input, target, WriteMode.OVERWRITE) { deleteKeys = true } to 1),
                    "delete, invalidate" to
                        (
                            store(input, target, WriteMode.INVALIDATE) {
                                deleteKeys = true
                                validColumn = "v"
                            } to 1
                        ),
                    "proportional" to
                        (
                            store(input, target, WriteMode.OVERWRITE) {
                                spread = SpreadStrategy.SPREAD_PROPORTIONAL
                            } to 2
                        ),
                )
            for ((name, case) in stores) {
                val (node, places) = case
                val unbound = sql(plan(null), node).output
                val bound = sql(plan("Sales"), node).output
                withClue("$name\n$bound") {
                    Regex("""\bplan\b""").findAll(unbound).count() shouldBe places
                    bound shouldBe unbound.replace(Regex("""\bplan\b"""), "\"Sales\".plan")
                    sql(plan(" "), node).output shouldBe unbound
                }
            }
        }

        "a store finds the binding by handle and name, whichever side has a package" {
            val input = read(plan(null), "SELECT k, v FROM delta")
            sql(plan("Sales"), store(input, qname("dbo", "plan", "shop"), WriteMode.REPLACE)).output shouldContain
                "INSERT INTO \"Sales\".plan ("
        }

        "of two packages with a table of one handle and name, each is written in its own schema" {
            val input = read(plan(null), "SELECT k, v FROM delta")

            fun model(packages: List<Pair<String, String?>>) =
                InMemoryModelHandle(
                    packages.flatMap { (name, schema) ->
                        listOf(table("dbo", "ITEM", schema, name), table("dbo", "plan", schema, name, "k", "v"))
                    } + table("dbo", "delta", null, idColumn = "k", nameColumn = "v"),
                )
            assertSoftly {
                for ((shop, office) in listOf("Sales" to "Stock", null to "Stock", "Sales" to null)) {
                    val packages = listOf("shop" to shop, "office" to office)
                    // Whichever the model names last.
                    for (order in listOf(packages, packages.reversed())) {
                        for ((name, schema) in packages) {
                            val front = schema?.let { "\"$it\"." }.orEmpty()
                            val row = qname("dbo", "ITEM", name)
                            val store = store(input, qname("dbo", "plan", name), WriteMode.REPLACE)
                            withClue("the table of $name, the model has $order") {
                                val model = model(order)
                                sql(model, insert(row)).output shouldContain "INSERT INTO $front\"ITEM\" ("
                                sql(model, update(row, false)).output shouldContain "UPDATE $front\"ITEM\" "
                                sql(model, delete(row, false)).output shouldContain "DELETE FROM $front\"ITEM\" "
                                sql(model, store).output shouldContain "INSERT INTO ${front}plan ("
                            }
                        }
                    }
                }
            }
        }

        fun twoPlans(
            source: String?,
            target: String?,
        ) = InMemoryModelHandle(
            listOf(
                table("a", "plan", source, idColumn = "k", nameColumn = "v"),
                table("b", "plan", target, idColumn = "k", nameColumn = "v"),
            ),
        )

        "a store may read a table with its target's name in another schema" {
            for ((source, bound) in listOf("Sales" to "Stock", null to "Stock", "Sales" to null)) {
                val model = twoPlans(source, bound)
                val node = store(read(model, "SELECT k, v FROM db.a.plan"), qname("b", "plan"), WriteMode.REPLACE)
                val output = sql(model, node).output
                withClue(output) {
                    output shouldContain "FROM ${source?.let { "\"$it\"." }.orEmpty()}\"plan\")"
                    output shouldContain "INSERT INTO ${bound?.let { "\"$it\"." }.orEmpty()}plan ("
                }
            }
        }

        "a store is refused while its target and another table that it reads would be written alike" {
            for ((schema, written) in listOf(null to "unqualified table \"plan\"", "Sales" to "\"Sales\".\"plan\"")) {
                val model = twoPlans(schema, schema)
                val node = store(read(model, "SELECT k, v FROM db.a.plan"), qname("b", "plan"), WriteMode.REPLACE)
                val refusal = unparse(model, node).shouldBeInstanceOf<UnparseResult.Failure>()
                refusal.code shouldBe "sql_unparse_failed"
                refusal.message shouldContain "b.plan and a.plan"
                refusal.message shouldContain written
            }
        }

        "a store reads its own target under a second handle" {
            val model = underASecondHandle("old", table("dbo", "plan", "Sales", idColumn = "k", nameColumn = "v"))
            val node = store(read(model, "SELECT k, v FROM db.dbo.plan"), qname("old", "plan"), WriteMode.REPLACE)
            val output = sql(model, node).output
            output shouldContain "FROM \"Sales\".\"plan\")"
            output shouldContain "INSERT INTO \"Sales\".plan ("
        }
    })
