// SPDX-License-Identifier: Apache-2.0

package org.tatrman.ttrp.bundle

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import org.tatrman.ttrp.parser.TtrpParser
import org.tatrman.ttrp.project.TtrpManifest
import org.tatrman.ttrp.yaml.PieceFiles
import org.tatrman.ttrp.yaml.PiecePrinter
import java.nio.file.Files
import java.nio.file.Path

/** The hero project with every piece in YAML: `hero-yaml` holds the pieces alone, the rest comes from `hero`. */
class YamlProjectSpec :
    StringSpec({
        fun locate(rel: String): Path =
            generateSequence(Path.of("").toAbsolutePath()) { it.parent }.map { it.resolve(rel) }.first(Files::exists)
        val fixtures = locate("packages/kotlin/ttrp-graph/src/test/resources/fixtures/recipes")
        val hero = fixtures.resolve("hero")
        val yaml = fixtures.resolve("hero-yaml")

        fun files(
            dir: Path,
            ending: String,
        ) = Files.walk(dir).use { all ->
            all
                .filter {
                    it.toString().endsWith(ending)
                }.map { dir.relativize(it).toString().removeSuffix(ending) }
                .sorted()
                .toList()
        }
        val pieces = files(hero, PieceFiles.TTR)

        /** The project in YAML alone, or in TTR alone. */
        fun project(ending: String): Path {
            val dir = Files.createTempDirectory("hero")
            hero.toFile().copyRecursively(dir.toFile(), overwrite = true)
            Files.writeString(dir.resolve("modeler.toml"), "[ttrp]\nworld = \"hartland.worlds.hero\"\n")
            if (ending == PieceFiles.YAML) {
                pieces.forEach { Files.delete(dir.resolve(it + PieceFiles.TTR)) }
                yaml.toFile().copyRecursively(dir.toFile(), overwrite = true)
            }
            return dir
        }

        fun build(
            dir: Path,
            file: String,
        ): BundleAssembler.BundleResult {
            val source = dir.resolve(file)
            return BundleAssembler("1.0.0").build(
                source = Files.readString(source),
                fileName = source.toString(),
                recipeDir = source.parent,
                pipelineManifest = TtrpManifest(world = "hartland.worlds.hero", manifestDir = dir),
                modelsRoot = dir,
                outDir = Files.createTempDirectory("yaml-bundle"),
            )
        }

        fun findings(
            dir: Path,
            file: String,
        ): List<String> =
            try {
                build(dir, file)
                emptyList()
            } catch (e: BundleAssembler.BundleRefused) {
                e.diagnostics.map {
                    "${it.location.file.substringAfterLast('/')}:${it.location.line}:${it.location.column} ${it.id.id}"
                }
            }

        fun change(
            dir: Path,
            file: String,
            before: String,
            after: String,
        ) {
            val text = Files.readString(dir.resolve(file))
            check(text.split(before).size == 2) { "$before is not once in $file" }
            Files.writeString(dir.resolve(file), text.replace(before, after))
        }

        fun bytes(dir: Path) =
            Files.walk(dir).use { all ->
                all.filter(Files::isRegularFile).toList().associate {
                    dir.relativize(it).toString() to
                        Files.readString(it)
                }
            }

        "every piece of the project has its YAML, and that is what print writes" {
            pieces.size shouldBe 11
            for (piece in pieces) {
                val printed = PiecePrinter.yaml(TtrpParser.parseFile(hero.resolve(piece + PieceFiles.TTR)).document)
                val file = yaml.resolve(piece + PieceFiles.YAML)
                val expected = "# SPDX-License-Identifier: Apache-2.0\n" + printed
                if (System.getProperty("updateGolden") == "true") {
                    Files.createDirectories(file.parent)
                    Files.writeString(file, expected)
                }
                withClue(piece) { Files.readString(file) shouldBe expected }
            }
            files(yaml, PieceFiles.YAML) shouldBe pieces
        }

        for (piece in pieces.filter { "rules" !in it }) {
            "$piece: the bundle from YAML is the bundle from TTR, file by file" {
                val ttr = build(project(PieceFiles.TTR), piece + PieceFiles.TTR).dir
                val twin = build(project(PieceFiles.YAML), piece + PieceFiles.YAML).dir
                twin.fileName shouldBe ttr.fileName
                val name = piece.substringAfterLast('/')
                // The manifest names the file it was built from; nothing else tells the two apart.
                bytes(twin).mapValues { (file, text) ->
                    if (file !=
                        "manifest.json"
                    ) {
                        text
                    } else {
                        text.replace("\"$name${PieceFiles.YAML}\"", "\"$name${PieceFiles.TTR}\"")
                    }
                } shouldBe bytes(ttr)
            }
        }

        // ---- findings, by their place in the YAML ----------------------------------------

        val blocked = "hartland/workflows/release_blocked_order.ttrp.yaml"
        val stock = "hartland/recipes/release_stock_block.ttrp.yaml"
        val goods = "hartland/rules/goods_not_in_stock.ttrp.yaml"

        fun wrong(
            name: String,
            file: String,
            before: String,
            after: String,
            vararg expected: String,
        ) = name {
            val dir = project(PieceFiles.YAML)
            findings(dir, file).shouldBeEmpty()
            change(dir, file, before, after)
            findings(dir, file) shouldBe expected.toList()
        }

        wrong(
            "a text that does not parse",
            blocked,
            "route = \"release\"",
            "route == \"release\"",
            "release_blocked_order.ttrp.yaml:37:17 TTRP-EQ-001",
        )
        wrong(
            "a check of the tree: a name nothing gives",
            blocked,
            "coalesce(comment.route,",
            "coalesce(remark.route,",
            "release_blocked_order.ttrp.yaml:35:26 TTRP-WF-011",
        )
        wrong(
            "a rule of the compiler: a recipe that is not there",
            blocked,
            "decide release_stock_block",
            "decide release_stock",
            "release_blocked_order.ttrp.yaml:33:21 TTRP-WF-006",
        )
        wrong(
            "a tagged text: a table the model does not have",
            stock,
            "er.entity.order_block b JOIN",
            "er.entity.order_blocks b JOIN",
            "release_stock_block.ttrp.yaml:14:21 TTRP-RES-001",
        )

        "a recipe names the place where it uses a rule set with an error" {
            val dir = project(PieceFiles.YAML)
            change(dir, goods, "count(missing)", "count(missed)")
            findings(dir, stock) shouldBe listOf("release_stock_block.ttrp.yaml:28:10 TTRP-REC-100")
        }

        "a file that YAML refuses is named to whoever uses what it holds" {
            listOf(
                Triple("workflows/release_blocked_order", "workflows/format_release", "TTRP-WF-007"),
                Triple("workflows/release_blocked_order", "recipes/release_stock_block", "TTRP-WF-006"),
                Triple("recipes/release_stock_block", "rules/goods_not_in_stock", "TTRP-REC-100"),
            ).forEach { (user, used, id) ->
                val dir = project(PieceFiles.YAML)
                val broken = dir.resolve("hartland/$used${PieceFiles.YAML}")
                Files.writeString(broken, Files.readString(broken) + "---\nmore: 1\n")
                val refused =
                    io.kotest.assertions.throwables.shouldThrow<BundleAssembler.BundleRefused> {
                        build(dir, "hartland/$user${PieceFiles.YAML}")
                    }
                withClue(used) {
                    val message = refused.diagnostics.single { it.id.id == id }.message
                    message.substringAfter("; ") shouldBe "`$broken` cannot be read, and may hold it"
                }
            }
        }

        // ---- both forms of one name ------------------------------------------------------

        fun both(
            name: String,
            piece: String,
            elsewhere: String?,
            vararg expected: String,
        ) = name {
            val dir = project(PieceFiles.YAML)
            val second = dir.resolve(elsewhere ?: (piece + PieceFiles.TTR))
            Files.createDirectories(second.parent)
            Files.copy(hero.resolve(piece + PieceFiles.TTR), second)
            findings(dir, piece + PieceFiles.YAML) shouldBe expected.toList()
        }
        both(
            "a recipe beside its other form",
            "hartland/recipes/still_blocked",
            null,
            "still_blocked.ttrp.yaml:7:0 TTRP-PRS-010",
        )
        both(
            "a recipe whose other form lies elsewhere",
            "hartland/recipes/still_blocked",
            "hartland/old/still_blocked.ttrp",
            "still_blocked.ttrp.yaml:7:0 TTRP-PRS-010",
        )
        both(
            "a workflow beside its other form",
            "hartland/workflows/format_release",
            null,
            "format_release.ttrp.yaml:6:9 TTRP-PRS-010",
        )
        both(
            "a workflow whose other form lies elsewhere",
            "hartland/workflows/format_release",
            "hartland/old/format.ttrp",
            "format_release.ttrp.yaml:6:9 TTRP-WF-001",
        )
        both("a recipe of another name beside it", "hartland/recipes/still_blocked", "hartland/recipes/still_open.ttrp")
    })
