// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.bundle

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldBeUnique
import io.kotest.matchers.collections.shouldContainAll
import java.nio.file.Files

/**
 * A script gives a name to each step, and adds steps of its own for rejected rows. None of these names is the one of an
 * input or of a table that the script reads too: else the later one would take the place of the other without a word.
 * Each name that a script makes is tried as the name of an input, or of a file.
 */
class NamesInScriptsSpec :
    FunSpec({
        fun script(program: String): String =
            Files.readString(HandOverPrograms.build(program).dir.resolve("islands/few.py"))

        /** The variables of a script on Polars, each as often as it is given a value. */
        fun variables(program: String): List<String> =
            Regex("(?m)^(\\w+) = ")
                .findAll(script(program))
                .map { it.groupValues[1] }
                .toList()

        /** The parts of the statements on PostgreSQL, and the tables that the script makes for its files. */
        fun parts(text: String) = Regex("\"(\\w+)\" AS \\(\\n").findAll(text).map { it.groupValues[1] }.toSet()

        fun tables(text: String) = Regex("adbc_ingest\\(\"(\\w+)\"").findAll(text).map { it.groupValues[1] }.toSet()

        val added = listOf("k_guard", "k_reject", "j_none", "j_reject")

        test("polars: no input has the name of a step") {
            val made = variables(HandOverPrograms.inputBesideSteps("other")) - setOf("t", "other")
            made shouldContainAll added + listOf("k_1", "j_1")
            for (name in made) {
                withClue(name) { variables(HandOverPrograms.inputBesideSteps(name)).shouldBeUnique() }
            }
        }

        test("PostgreSQL: no file has the name of a part of a statement") {
            val made = parts(script(HandOverPrograms.fileBesideSteps("sales_2026")))
            made shouldContainAll added + "j_1"
            for (name in made) {
                val text = script(HandOverPrograms.fileBesideSteps(name))
                withClue(name) { (parts(text) intersect tables(text)).shouldBeEmpty() }
            }
        }
    })
