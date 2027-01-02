// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.resolve

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import org.tatrman.ttrp.project.TtrpManifest

/** A text that is no date, where a step needs one: the run would end there, so the check says it before. */
class TextBesideDateSpec :
    StringSpec({
        val rows = "{ id: integer, f: float, d: date, e: date, at: timestamp, s: string, odd: heaps }"

        fun said(
            steps: String,
            target: String,
        ) = ResolutionFixtures
            .checker()
            .check(
                "container few(out rows) target $target {\n    x = load(files.raw, schema: $rows)\n" +
                    "    $steps\n}\nfew.rows -> display(rows)\n",
                "dates.ttrp",
            ).errors
            .filter { it.id.id == "TTRP-TYP-004" || it.id.id == "TTRP-TYP-002" }
            .map { "${it.id.id.takeLast(3)} ${it.message}" }

        fun condition(
            condition: String,
            target: String = "polars",
        ) = said("rows = x -> filter($condition)", target)

        fun value(
            value: String,
            target: String = "polars",
        ) = said("rows = x -> calc { z = $value }", target)

        "a text that is no date is refused beside one on Polars, and a database reads it by its own rules" {
            for (condition in listOf(
                "d = \"abc\"",
                "\"\" < d",
                "d >= \"1.2.2026\"",
                "d <> \"today\"",
                "d = \"2026-02-30\"",
                "d < \"2026-01-02 10:00\"",
                "at < \"2026-01-02 10:00+02:00\"",
                "d in (\"2026-01-02\", \"x\")",
                "d between \"2026-01-01\" and \"2026-31-01\"",
                "coalesce(d, e) = \"x\"",
                "cast(s as date) = \"x\"",
                "cast(\"x\" as date) = d",
                "cast(\"2026-01-02 10:00\" as date) = d",
                "cast(\"24:00\" as timestamp) = at",
            )) {
                withClue(condition) {
                    condition(condition).size shouldBe 1
                    condition(condition, "erp_pg").shouldBeEmpty()
                }
            }
        }

        "the message names the text and its place" {
            condition("d = \"1.2.2026\"") shouldContainExactly
                listOf("004 \"1.2.2026\" in `d = \"1.2.2026\"` is no date that a step on Polars reads")
            value("cast(\"2026-01-02 10:00\" as date)") shouldContainExactly
                listOf(
                    "004 \"2026-01-02 10:00\" in `cast(\"2026-01-02 10:00\" as date)` has a time of day, " +
                        "and a date has none",
                )
            condition("d = s") shouldContainExactly
                listOf("004 a text stands beside a date in `d = s`, and a text is not a date")
        }

        "a text that the rows bring is refused beside a date on each engine" {
            for (engine in listOf("polars", "erp_pg")) {
                for (condition in listOf("d = s", "s > at", "d in (e, s)", "d = upper(s)", "max(d) = s")) {
                    withClue("$engine: $condition") { condition(condition, engine).size shouldBe 1 }
                }
            }
        }

        "SQL Server casts a column of texts beside a date by itself, and a number beside a date is refused there too" {
            val project = tempdir()
            val world = project.resolve("models/shop/worlds/host.ttrm")
            world.parentFile.mkdirs()
            world.writeText(
                "package shop.worlds\nmodel world\n\ndef world host {\n" +
                    "    def engine erp { type: mssql, version: \"2019\" }\n    def executor sh { type: bash }\n" +
                    "    def storage files { type: local_dir, path: \"/data/files\" }\n}\n",
            )
            val manifest = TtrpManifest(world = "shop.worlds.host", manifestDir = project.toPath())
            val checker = TtrpChecker(manifest, project.resolve("models").toPath())

            fun onSqlServer(condition: String) =
                checker
                    .check(
                        "container few(out rows) target erp {\n    x = load(files.raw, schema: $rows)\n" +
                            "    rows = x -> filter($condition)\n}\nfew.rows -> display(rows)\n",
                        "dates.ttrp",
                    ).errors
                    .map { it.id.id }
                    .filter { it.startsWith("TTRP-TYP") }
            // The types are known there, or the empty answers below would say nothing.
            onSqlServer("d = 1") shouldContainExactly listOf("TTRP-TYP-003")
            for (condition in listOf("d = s", "s > at", "d in (e, s)", "d = upper(s)")) {
                withClue(condition) { onSqlServer(condition).shouldBeEmpty() }
            }
            onSqlServer("cast(d as int) = 1") shouldContainExactly listOf("TTRP-TYP-002")
        }

        "a date beside a timestamp makes a timestamp, which has a time of day" {
            val together =
                listOf(
                    "coalesce(d, at)",
                    "coalesce(at, d)",
                    "coalesce(d, null, e, at)",
                    "coalesce(d, cast(s as timestamp))",
                    "case when id > 1 then d else at end",
                    "case when id > 1 then d when id > 2 then null else coalesce(e, at) end",
                )
            for (value in together) {
                withClue(value) {
                    condition("$value >= \"2025-12-31 12:00\"").shouldBeEmpty()
                    said("k = x -> calc { z = $value }\n    rows = k -> filter(z >= \"2025-12-31 12:00\")", "polars")
                        .shouldBeEmpty()
                    condition("$value >= \"31.12.2025\"").size shouldBe 1
                }
            }
            condition("coalesce(d, e) >= \"2025-12-31 12:00\"").size shouldBe 1
        }

        "a cast between a number and a date is refused on each engine, whatever the number comes from" {
            for (engine in listOf("polars", "erp_pg")) {
                value("cast(id as date)", engine) shouldContainExactly listOf("002 no cast rule integer → date")
                value("cast(d as int)", engine) shouldContainExactly listOf("002 no cast rule date → integer")
                value("cast(f as timestamp)", engine).size shouldBe 1
                value("cast(1 as date)", engine) shouldContainExactly listOf("002 no cast rule integer → date")
            }
        }

        "what a step on Polars reads stays" {
            for (condition in listOf(
                "d = \"2026-01-02\"",
                "\" 2026-1-2 \" <= d",
                "at > \"2026-01-02T10:00:30.5Z\"",
                "at = \"2026-01-02\"",
                "d in (\"2026-01-02\", null)",
                "s = \"abc\"",
                "s = \"2026-01-02\"",
                "odd = \"abc\"",
                "d = odd",
                "cast(s as date) = d",
                "cast(d as string) = s",
                "cast(odd as date) = d",
                "cast(null as date) is null",
            )) {
                withClue(condition) { condition(condition).shouldBeEmpty() }
            }
            value("coalesce(d, \"none\")").shouldBeEmpty()
            value("case when id > 1 then d else s end").shouldBeEmpty()
        }
    })
