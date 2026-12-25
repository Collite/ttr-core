// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.cli

import com.github.ajalt.clikt.testing.CliktCommandTestResult
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import java.nio.file.Files

/** A name stands for one piece: the texts of two languages derive one recipe, and a command given one text says so too. */
class OnePieceSpec :
    StringSpec({
        fun CliktCommandTestResult.ends(code: Int) = withClue(output) { statusCode shouldBe code }

        val recipe = "hartland/recipes/still_blocked.ttrp"

        /** The recipe as a Markdown text: its lines before `recipe` are the preamble. */
        fun markdown(
            canonical: String,
            title: String,
        ): String {
            val at = Regex("(?m)^recipe\\b").find(canonical)!!.range.first
            return "# $title\n\n```ttrp preamble\n${canonical.substring(0, at)}\n```\n\n$title.\n\n" +
                "```ttrp\nrecipe: still_blocked\n${canonical.substring(at)}\n```\n"
        }

        /** The project without its recipe, which two texts in [folder] derive instead. */
        fun languages(
            folder: String = "text",
            action: ModelProject.(String) -> Unit,
        ) = ModelProject.with {
            val text = Files.readString(root.resolve(recipe))
            Files.delete(root.resolve(recipe))
            write("$folder/blocked.md", markdown(text, "Still blocked"))
            write("$folder/blocked.cs.md", markdown(text, "Stale blokovano"))
            action(text)
        }

        /** The same recipe with another decision. */
        fun other(text: String): String {
            val changed = text.replace("er.entity.order_block b", "er.entity.order_block b WHERE b.block_id > 0")
            check(changed != text) { text }
            return changed
        }

        "two texts that derive one recipe: each is built and checked" {
            languages {
                for (i in 1..2) {
                    for (file in listOf("blocked.md", "blocked.cs.md")) run("build", "$root/text/$file").ends(0)
                }
                run("build", "$root/text/blocked.cs.md", "--check").ends(0)
                run("check", "$root").ends(0)
            }
        }

        "two texts that derive different recipes: no command that reads one of them takes it" {
            languages { text ->
                run("build", "$root/text/blocked.md").ends(0)
                val derived = root.resolve("text/still_blocked/still_blocked.ttrp")
                val before = Files.readString(derived)
                write("text/blocked.cs.md", markdown(other(text), "Stale blokovano"))
                for (args in listOf(
                    listOf("build", "$root/text/blocked.cs.md"),
                    listOf("build", "$root/text/blocked.cs.md", "--json"),
                    listOf("build", "$root/text/blocked.cs.md", "--derive-only"),
                    listOf("build", "$root/text/blocked.md"),
                    listOf("build", "$root/text/blocked.md", "--check"),
                )) {
                    val r = run(*args.toTypedArray())
                    r.ends(1)
                    r.output shouldContain "blocked.md"
                    r.output shouldContain "blocked.cs.md"
                    r.output shouldContain "different recipes"
                    Files.readString(derived) shouldBe before
                }
            }
        }

        "both texts changed alike, the first one built: it is taken, and the second after it" {
            for (out in listOf(emptyList(), listOf("--derive-only", "--out"))) {
                languages { text ->
                    fun place(name: String) = (if (out.isEmpty()) out else out + "$root/derived/$name").toTypedArray()

                    fun build(name: String) = run("build", "$root/text/$name", *place(name))
                    build("blocked.md").ends(0)
                    build("blocked.cs.md").ends(0)
                    write("text/blocked.md", markdown(other(text), "Still blocked"))
                    write("text/blocked.cs.md", markdown(other(text), "Stale blokovano"))
                    build("blocked.md").ends(0)
                    build("blocked.cs.md").ends(0)
                    build("blocked.md").ends(0)
                    run("check", "$root").ends(0)
                }
            }
        }

        "each text has a place of its own for its recipe and its bundle: changed alike, both are built in any order" {
            languages { text ->
                fun build(name: String) = run("build", "$root/text/$name", "--out", "$root/derived/$name")
                build("blocked.md").ends(0)
                build("blocked.cs.md").ends(0)
                write("text/blocked.md", markdown(other(text), "Still blocked"))
                write("text/blocked.cs.md", markdown(other(text), "Stale blokovano"))
                build("blocked.cs.md").ends(0)
                build("blocked.md").ends(0)
                build("blocked.cs.md").ends(0)
            }
        }

        "a copy of the text elsewhere, from which nothing was derived, does not stand in the way" {
            languages { text ->
                run("build", "$root/text/blocked.md").ends(0)
                write("templates/blocked.md", markdown(text, "A copy"))
                Files.delete(root.resolve("text/blocked.cs.md"))
                write("text/blocked.md", markdown(other(text), "Still blocked"))
                run("build", "$root/text/blocked.md").ends(0)
            }
        }

        "the texts in two folders with one place for what they derive" {
            ModelProject.with {
                val text = Files.readString(root.resolve(recipe))
                Files.delete(root.resolve(recipe))
                write("text/en/blocked.md", markdown(text, "Still blocked"))
                write("text/cs/blocked.md", markdown(other(text), "Stale blokovano"))
                run("build", "$root/text/en/blocked.md", "--out", "$root/derived").ends(0)
                val r = run("build", "$root/text/cs/blocked.md", "--out", "$root/derived")
                r.ends(1)
                r.output shouldContain "en/blocked.md"
                r.output shouldContain "different recipes"
            }
        }

        "a text that derives no recipe, or another one, is no text of this recipe" {
            languages { text ->
                write("text/notes.md", "# Notes\n\nNothing here.\n")
                write("text/broken.md", markdown(text, "Broken").replace("key:", "kez:"))
                write("text/blocked.cs.md", markdown(other(text), "Other").replace("still_blocked", "not_blocked"))
                run("build", "$root/text/blocked.md").ends(0)
            }
        }

        "derived recipes that differ and stand each in a place of its own" {
            languages { text ->
                for (name in listOf("blocked.md", "blocked.cs.md")) {
                    run("build", "$root/text/$name", "--derive-only", "--out", "$root/derived/$name").ends(0)
                }
                run("check", "$root").ends(0)
                val file = "derived/blocked.cs.md/still_blocked/still_blocked.ttrp"
                write(file, other(Files.readString(root.resolve(file))))
                val en = "derived/blocked.md/still_blocked/still_blocked.ttrp"
                for (path in listOf("", "/$file", "/$en")) {
                    val r = run("check", "$root$path")
                    r.ends(1)
                    r.output shouldContain file
                    r.output shouldContain en
                    r.output shouldContain "different recipes"
                }
                run("build", "$root/$en", "--out", "$bundles").ends(1)
            }
        }

        /** The recipe with its decision in sentences. */
        fun sentences(
            text: String,
            tag: String,
            sentences: String,
        ): String {
            val from = text.indexOf("    decision verdict")
            return text.substring(0, from) +
                "    decision verdict(in blocks) \"\"\"$tag\n        $sentences\n    \"\"\"\n}\n"
        }
        val english = "Decide release when block_id > 5. Decide exclusively. Otherwise, nothing."
        val czech = "Rozhodni release, když block_id > 5. Rozhoduj výlučně. Jinak nic."

        "sentences in two languages are compared by what they compile to" {
            for ((words, code) in listOf(czech to 0, czech.replace("5", "6") to 1)) {
                languages { text ->
                    write("text/blocked.md", markdown(sentences(text, "ttrb", english), "Still blocked"))
                    write("text/blocked.cs.md", markdown(sentences(text, "ttrb-cs", words), "Stale blokovano"))
                    run("build", "$root/text/blocked.md").also { it.ends(code) }.output shouldNotContain "Exception"
                    val r = run("build", "$root/text/blocked.cs.md")
                    r.ends(code)
                    if (code == 1) r.output shouldContain "different recipes"
                }
                languages { text ->
                    for ((name, said) in listOf(
                        "en" to sentences(text, "ttrb", english),
                        "cs" to sentences(text, "ttrb-cs", words),
                    )) {
                        write("text/$name/still_blocked.ttrp", said)
                        write("text/$name/still_blocked.ttrd", "{}")
                    }
                    val r = run("check", "$root")
                    r.ends(code)
                    if (code == 1) {
                        r.output shouldContain "text/en/still_blocked.ttrp"
                        r.output shouldContain "text/cs/still_blocked.ttrp"
                    }
                }
            }
        }

        "a workflow over a recipe that two texts derive" {
            for (same in listOf(true, false)) {
                ModelProject.with {
                    val text = Files.readString(root.resolve(ModelProject.PAYMENT))
                    Files.delete(root.resolve(ModelProject.PAYMENT))
                    val changed =
                        text.replaceFirst(
                            "er.entity.order_block b",
                            "er.entity.order_block b, er.entity.stock s",
                        )
                    check(changed != text) { text }
                    write("text/en/release_payment_block.ttrp", text)
                    write("text/cs/release_payment_block.ttrp", if (same) text else changed)
                    for (language in listOf("en", "cs")) write("text/$language/release_payment_block.ttrd", "{}")
                    val r = run("check", "$root/hartland/workflows/release_blocked_order.ttrp")
                    r.ends(if (same) 0 else 1)
                    val alone = run("check", "$root/text/en/release_payment_block.ttrp")
                    alone.ends(if (same) 0 else 1)
                    if (!same) {
                        alone.output shouldContain "are different recipes"
                        r.output shouldContain "text/en/release_payment_block.ttrp"
                        r.output shouldContain "text/cs/release_payment_block.ttrp"
                    }
                }
            }
        }

        "a recipe written by hand is told of a derived one, alone and in the project" {
            languages { text ->
                run("build", "$root/text/blocked.md").ends(0)
                write(recipe, text)
                for (args in listOf(
                    listOf("check", "$root/$recipe"),
                    listOf("build", "$root/$recipe", "--out", "$bundles"),
                    listOf("check", "$root"),
                )) {
                    val r = run(*args.toTypedArray())
                    r.ends(1)
                    r.output shouldContain "TTRP-PRS-010"
                    r.output shouldContain "text/still_blocked/still_blocked.ttrp"
                }
            }
        }

        "a shared context's query written twice: a recipe that names it is refused when it is built alone" {
            for (place in listOf("hartland/model/er.ttrm", "hartland/model/more.ttrm")) {
                ModelProject.with {
                    val model = Files.readString(root.resolve(ModelProject.MODEL))
                    val from = model.indexOf("def query open_invoices")
                    val again =
                        model
                            .substring(from, model.indexOf("def entity", from))
                            .replace("open_invoices {", "open_invoices { tags: [\"again\"],")
                    val head = if (place == ModelProject.MODEL) model else "package hartland.model\nmodel er\n"
                    write(place, "$head\n$again")
                    for (args in listOf(
                        listOf("check", "$root/${ModelProject.PAYMENT}"),
                        listOf("build", "$root/${ModelProject.PAYMENT}", "--out", "$bundles"),
                    )) {
                        val r = run(*args.toTypedArray())
                        r.ends(1)
                        r.output shouldContain "TTRP-REC-105"
                        r.output shouldContain "`open_invoices` is written 2 times"
                    }
                    built().shouldBeEmpty()
                    // A recipe that does not name it is built as before.
                    run("check", "$root/$recipe").ends(0)
                }
            }
        }
    })
