// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.resolve

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import org.tatrman.ttrp.project.TtrpManifest

/** The name of a display becomes a file's name and stands in the scripts of every engine, so its signs are named. */
class DisplayNameSpec :
    StringSpec({
        val manifest =
            TtrpManifest(
                world = "shop.worlds.host",
                extraModelRoots = listOf("generated"),
                manifestDir = DisplaySchemaCheckSpec.locate("display"),
            )

        /** Each finding on the display of a program as its id and the text at its place. */
        fun refused(display: String): List<Pair<String, String>> {
            val source =
                """
                uses world "shop.worlds.host"
                import shop.orders.*

                container own(out found) target erp {
                    o     = load(orders)
                    found = o -> select(order_id)
                }

                own.found -> $display
                """.trimIndent() + "\n"
            return TtrpChecker(manifest).check(source, "names.ttrp").diagnostics.map {
                it.id.id to source.substring(it.location.offsetStart, it.location.offsetEnd)
            }
        }

        "display() has no name, and is refused" {
            refused("display()") shouldContainExactly
                listOf("TTRP-DSP-006" to "display()")
        }

        val names =
            listOf(
                "shown",
                "5",
                "\"Sales (net), 2026\"",
                "\"top-10_v1.2\"",
                "\"tržby po měsících\"",
                "'n\u030C'",
                "\"売上\"",
                "\"नमस्ते\"",
            )
        for (name in names) {
            "display($name) goes on" { refused("display($name)").shouldBeEmpty() }
        }

        val others =
            listOf(
                "$",
                "{",
                "}",
                "`",
                "'",
                "/",
                "\\",
                "~",
                "#",
                "*",
                ":",
                ";",
                "&",
                "|",
                "<",
                "!",
                "%",
                "@",
                "=",
                "+",
                "\t",
                "\u00A0",
            )
        for (name in others.map { "\"a${it}b\"" } + listOf("'a\"b'", "\"\"", "\" \"", "\".a\"", "\"a..b\"")) {
            val display = "display($name)"
            val title = "$display is refused".replace('\t', '~').replace('\u00A0', '~')
            title {
                refused(display) shouldContainExactly listOf("TTRP-DSP-006" to display)
            }
        }
    })
