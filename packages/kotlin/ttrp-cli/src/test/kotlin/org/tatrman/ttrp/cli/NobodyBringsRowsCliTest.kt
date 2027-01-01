// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.cli

import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.testing.test
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.tatrman.ttr.metadata.fixtures.MetadataFixtures
import java.nio.file.Files
import java.nio.file.Path

/** `ttrp check` and `ttrp build` say at its place which rows nobody brings, and the bundle is written all the same. */
class NobodyBringsRowsCliTest :
    FunSpec({
        val warning =
            "p.ttrp:3:14 TTRP-MOV-007 no arrow leads to `few.accounts`: nobody writes its rows, " +
                "and the run on `polars` ends with an error"

        /** The shared project with the file [name]. */
        fun project(
            name: String,
            text: String,
            bareTarget: String = "erp_pg",
        ): Path {
            val dir = tempdir().toPath()
            MetadataFixtures.erpProjectRoot().toFile().copyRecursively(dir.toFile(), overwrite = true)
            val manifest = dir.resolve("modeler.toml")
            val target = "bare-target     = "
            Files.writeString(
                manifest,
                Files.readString(manifest).replace("$target\"erp_pg\"", "$target\"$bareTarget\""),
            )
            return Files.writeString(dir.resolve(name), text)
        }

        val program =
            "uses world \"acme.worlds.dev\"\n\n" +
                "container few(in accounts, out rows) target polars {\n" +
                "    rows = filter(accounts, region = \"north\")\n}\nfew.rows -> display(shown)\n"

        fun ttrp(vararg arguments: String) =
            TtrpCommand().subcommands(BuildCommand(), CheckCommand()).test(arguments.toList())

        test("the check says it and ends well") {
            val said = ttrp("check", "${project("p.ttrp", program)}")
            withClue(said.output) { said.statusCode shouldBe 0 }
            said.output shouldContain warning
        }

        test("the build says it beside the place of the bundle, and in its JSON") {
            val file = project("p.ttrp", program)
            val out = file.resolveSibling("out")
            val built = ttrp("build", "$file", "--out", "$out")
            withClue(built.output) { built.statusCode shouldBe 0 }
            built.stderr shouldContain warning
            built.stdout.trim() shouldBe "${out.resolve("p.bundle")}"
            val json = ttrp("build", "$file", "--out", "$out", "--json")
            json.stdout shouldContain "TTRP-MOV-007"
            json.stderr shouldNotContain "TTRP-MOV-007"
        }

        // Its inputs are the tables that its text names, and nobody wrote an arrow to them.
        test("a file with a text alone gets no warning") {
            for ((name, target) in listOf("p.ttr.sql" to "erp_pg", "p.ttr.sql" to "polars")) {
                val said = ttrp("check", "${project(name, "select region from accounts\n", target)}")
                withClue(said.output) { said.statusCode shouldBe 0 }
                said.output shouldNotContain "TTRP-MOV-007"
            }
        }
    })
