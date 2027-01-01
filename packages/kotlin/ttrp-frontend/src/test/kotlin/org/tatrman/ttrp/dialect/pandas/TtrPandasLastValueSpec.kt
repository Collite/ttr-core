// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.dialect.pandas

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.tatrman.ttrp.diagnostics.Severity
import org.tatrman.ttrp.parser.TtrpParser

/**
 * The last value of a text is the value of the container's only output. It never takes the place of a value that an
 * output has by name, and of several outputs each has one.
 */
class TtrPandasLastValueSpec :
    StringSpec({
        val north = "accounts.filter(region == \"north\")"
        val south = "accounts.filter(region == \"south\")"

        fun said(
            outputs: String,
            vararg lines: String,
        ) = TtrpParser
            .parseString(
                "container few(in accounts, $outputs) target polars \"\"\"pandas\n" +
                    lines.joinToString("") { "$it\n" } + "\"\"\"\n",
                "few.ttrp",
            ).diagnostics
            .filter { it.severity == Severity.ERROR }

        fun refused(
            outputs: String,
            vararg lines: String,
            because: String,
        ) = withClue("$outputs\n" + lines.joinToString("\n")) {
            val only = said(outputs, *lines).single()
            only.id.id shouldBe "TTRP-PD-008"
            only.message shouldContain because
            // One line stands above the text, and its last one is at fault.
            only.location.line shouldBe lines.size + 1
        }

        fun passes(
            outputs: String,
            vararg lines: String,
        ) = withClue("$outputs\n" + lines.joinToString("\n")) { said(outputs, *lines).shouldBeEmpty() }

        "a last value in the place of an output that has one by name is refused" {
            refused("out rows", "rows = $north", south, because = "`rows` has a value by name")
            refused("out rows, err rejects", "rows = $north", south, because = "`rows` has a value by name")
            refused("out rows", "rows = $north", "other = $south", "other", because = "`rows` has a value by name")
        }

        "a last value that is made from the output of that name passes" {
            passes("out rows", "rows = $north", "rows")
            passes("out rows", "rows = $north", "rows.sort(by: account_id)")
            passes("out rows", "rows = $north", "other = rows.sort(by: account_id)", "other.select(account_id)")
            passes("out rows", "rows = $north", "$south.union(rows)")
            passes("out rows", "rows = $north", "accounts.join(right: rows, on: left.account_id == right.account_id)")
        }

        "of several outputs each has its value by name, and the text ends with one of the names" {
            passes("out north, out south", "north = $north", "south = $south", "south")
            passes("out north, out south", "north = $north", "south = $south", "north")
            for (last in listOf(south, "accounts", "south.select(region)", "other")) {
                refused(
                    "out north, out south",
                    "north = $north",
                    "south = $south",
                    "other = $south",
                    last,
                    because = "give each of `north`, `south` its value by name",
                )
            }
            refused("out north, out south", "south = $south", north, because = "its value by name")
            refused("out north, out south", "north = $north", "south", because = "its value by name")
        }

        "the only output takes the last value, with other names before it or none" {
            passes("out rows", south)
            passes("out rows", "some = $north", "some.sort(by: account_id)")
            passes("out rows, err rejects", "rejects = $north", south)
        }
    })
