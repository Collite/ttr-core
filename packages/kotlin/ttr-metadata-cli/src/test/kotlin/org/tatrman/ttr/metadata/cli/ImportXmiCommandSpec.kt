// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttr.metadata.cli

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.isRegularFile
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * MW-P5 S5.3 T4 — `import-xmi --from <file> --profile ttr-mdg/1|ea-erd/1 --package <name> --out <tmp>`: the committed
 * expectations (`tests/conformance/readers/xmi/model`, `erd`) byte-equal; usage errors exit 2; `--dry-run` writes nothing.
 */
class ImportXmiCommandSpec :
    FunSpec({
        val fixture = Path.of("../../../tests/conformance/readers/xmi").toAbsolutePath().normalize()

        val physicalXmi =
            """
            <xmi:XMI xmlns:xmi="http://schema.omg.org/spec/XMI/2.1" xmlns:uml="http://schema.omg.org/spec/UML/2.1"
                     xmlns:ttr-mdg="http://tatrman.org/ns/ttr-mdg/1" xmi:version="2.1">
              <uml:Model xmi:id="world" name="invented">
                <packagedElement xmi:type="uml:Package" xmi:id="stores" name="stores">
                  <packagedElement xmi:type="uml:Class" xmi:id="A" name="items">
                    <ownedAttribute xmi:type="uml:Property" xmi:id="C1" name="bin_id" type="P"/>
                  </packagedElement>
                  <packagedElement xmi:type="uml:Class" xmi:id="B" name="bins">
                    <ownedAttribute xmi:type="uml:Property" xmi:id="C2" name="id"><type xmi:idref="P"/></ownedAttribute>
                  </packagedElement>
                  <packagedElement xmi:type="uml:Association" xmi:id="pair" name="stored_in">
                    <ownedEnd xmi:type="uml:Property" xmi:id="E1" type="A"/>
                    <ownedEnd xmi:type="uml:Property" xmi:id="E2" type="B"/>
                  </packagedElement>
                </packagedElement>
                <packagedElement xmi:type="uml:PrimitiveType" xmi:id="P" name="int"/>
              </uml:Model>
              <ttr-mdg:table base_Class="A" schema="stock" qname="db.stock.items"/>
              <ttr-mdg:table base_Class="B" schema="stock" qname="db.stock.bins"/>
              <ttr-mdg:column base_Property="C1"/>
              <ttr-mdg:column base_Property="C2"/>
            </xmi:XMI>
            """.trimIndent()

        fun files(directory: Path): Map<String, String> =
            Files.walk(directory).use { paths -> paths.filter { it.isRegularFile() }.toList() }.associate {
                directory.relativize(it).joinToString("/") to it.readText()
            }

        fun workspace(): Path =
            Files.createTempDirectory("s53-cli").also { root ->
                files(fixture.resolve("sources")).forEach { (path, text) ->
                    root.resolve("sources/$path").also { it.parent.createDirectories() }.writeText(text)
                }
            }

        fun import(
            root: Path,
            input: String,
            profile: String,
            pkg: String,
            out: String,
            vararg extra: String,
        ) = runMetadataCommand(
            listOf(
                "import-xmi",
                "--from",
                "${root.resolve("sources/$input")}",
                "--profile",
                profile,
                "--package",
                pkg,
                "--out",
                "${root.resolve(out)}",
            ) + extra,
        )

        fun lintStrict(path: Path) {
            val result = runMetadataCommand(listOf("lint", "--strict", "--root", path.toString()))
            withClue(result.stderr + result.stdout) { result.exitCode shouldBe 0 }
        }

        test("ttr-mdg/1 and ea-erd/1 write the committed expectations byte-equal") {
            val root = workspace()
            val mdg = import(root, "shop.xmi", "ttr-mdg/1", "shop", "model")
            withClue(mdg.stderr) { mdg.exitCode shouldBe 0 }
            mdg.stdout shouldStartWith "### Import report — `ttr-mdg/1` (xmi front-end)"
            files(root.resolve("model")) shouldBe files(fixture.resolve("model"))

            val erd = import(root, "orders-erd.xmi", "ea-erd/1", "orders", "erd", "--format", "json")
            withClue(erd.stderr) { erd.exitCode shouldBe 0 }
            erd.stdout shouldBe fixture.resolve("erd/report.json").readText()
            files(root.resolve("erd")) shouldBe files(fixture.resolve("erd"))
        }

        test("a missing input or an unknown profile is a usage error (exit 2); --dry-run writes nothing") {
            val root = workspace()
            import(root, "missing.xmi", "ttr-mdg/1", "shop", "model").also {
                it.exitCode shouldBe 2
                it.stderr shouldContain "no input file"
            }
            import(root, "shop.xmi", "no-such/1", "shop", "model").also {
                it.exitCode shouldBe 2
                it.stderr shouldContain "neither a shipped profile nor a file"
            }
            import(root, "shop.xmi", "ttr-mdg/1", "shop", "dry", "--dry-run").also {
                withClue(it.stderr) { it.exitCode shouldBe 0 }
                it.stdout shouldContain "shop/cn.ttrm"
            }
            root.resolve("dry").exists() shouldBe false
        }

        test("import-xmi writes a schema-qualified physical model and an unordered table association") {
            val root = workspace()
            root.resolve("sources/physical.xmi").writeText(physicalXmi)
            val output = import(root, "physical.xmi", "ttr-mdg/1", "archive", "model", "--format", "json")
            withClue(output.stderr) { output.exitCode shouldBe 0 }
            val report = root.resolve("model/report.json").readText()
            output.stdout shouldBe report
            val association =
                Json
                    .parseToJsonElement(report)
                    .jsonObject
                    .getValue("physicalAssociations")
                    .jsonArray
                    .single()
                    .jsonObject
            association.getValue("xmiId").jsonPrimitive.content shouldBe "pair"
            association.getValue("ends").jsonArray.map { end ->
                val data = end.jsonObject
                data["direction"] shouldBe null
                data.getValue("qname").jsonPrimitive.content
            } shouldBe listOf("archive.db.stock.items", "archive.db.stock.bins")
            val model = files(root.resolve("model"))
            model.keys shouldBe setOf("archive/db.ttrm", "archive.sources.json", "report.json")
            model.getValue("archive/db.ttrm").shouldContain("model db schema stock")
            model.getValue("archive/db.ttrm").shouldContain("def column bin_id { type: int")
            model.getValue("archive/db.ttrm").shouldContain("def column id { type: int")
        }

        test("import-xmi agrees on qualified physical identities and recovers a view alongside tables") {
            val root = workspace()
            val bare =
                physicalXmi
                    .replace(
                        """<packagedElement xmi:type="uml:Association" xmi:id="pair" name="stored_in">""",
                        """
                        <packagedElement xmi:type="uml:Class" xmi:id="V" name="recent_items">
                          <ownedAttribute xmi:type="uml:Property" xmi:id="VC" name="item_id" type="P"/>
                        </packagedElement>
                        <packagedElement xmi:type="uml:Association" xmi:id="pair" name="stored_in">
                        """.trimIndent(),
                    ).replace(
                        "</xmi:XMI>",
                        """
                        <ttr-mdg:view base_Class="V" qname="db.stock.recent_items"/>
                        <ttr-mdg:column base_Property="VC" qname="db.stock.recent_items.item_id"/>
                        </xmi:XMI>
                        """.trimIndent(),
                    )
            val dotted = bare.replace("""name="items"""", """name="current.items"""")
            val qualified = dotted.replace("""name="current.items"""", """name="db.stock.current.items"""")
            val ea =
                qualified.replace(
                    "</xmi:XMI>",
                    """
                    <xmi:Extension><connectors><connector xmi:idref="pair">
                      <source xmi:idref="B"/><target xmi:idref="A"/>
                    </connector></connectors></xmi:Extension>
                    </xmi:XMI>
                    """.trimIndent(),
                )
            for ((input, xml) in mapOf("bare" to dotted, "qualified" to qualified, "ea" to ea)) {
                root.resolve("sources/$input.xmi").writeText(xml)
                val result = import(root, "$input.xmi", "ttr-mdg/1", "archive", input, "--format", "json")
                withClue(result.stderr) { result.exitCode shouldBe 0 }
                val report = Json.parseToJsonElement(result.stdout).jsonObject
                val ends =
                    report
                        .getValue(
                            "physicalAssociations",
                        ).jsonArray
                        .single()
                        .jsonObject
                        .getValue("ends")
                        .jsonArray
                val byId =
                    ends.associate { end ->
                        end.jsonObject
                            .getValue("xmiId")
                            .jsonPrimitive.content to
                            end.jsonObject
                                .getValue("qname")
                                .jsonPrimitive.content
                    }
                byId shouldBe mapOf("A" to "archive.db.stock.current.items", "B" to "archive.db.stock.bins")
                val directions = ends.map { it.jsonObject["direction"]?.jsonPrimitive?.content }
                if (input == "ea") {
                    byId.keys.toList() shouldBe listOf("B", "A")
                    directions shouldBe listOf("source", "target")
                } else {
                    directions shouldBe listOf(null, null)
                }
                val sources = Json.parseToJsonElement(root.resolve("$input/archive.sources.json").readText()).jsonObject
                val provenance =
                    sources.getValue("entries").jsonArray.associate { entry ->
                        entry.jsonObject
                            .getValue("sourceName")
                            .jsonPrimitive.content to
                            entry.jsonObject
                                .getValue("qname")
                                .jsonPrimitive.content
                    }
                provenance.filterKeys { it in byId } shouldBe byId
                provenance["C1"] shouldBe "archive.db.stock.current.items.bin_id"
                provenance["V"] shouldBe "archive.db.stock.recent_items"
                provenance["VC"] shouldBe "archive.db.stock.recent_items.item_id"
                val model = root.resolve("$input/archive/db.ttrm").readText()
                model shouldContain "model db schema stock"
                model shouldContain "def table current.items"
                model shouldContain "def view recent_items"
                model shouldContain "def column item_id { type: int"
                model shouldNotContain "definitionSql"
                model shouldNotContain "def fk"
                root.resolve("$input/archive/er.ttrm").exists() shouldBe false
                lintStrict(root.resolve(input))
            }

            val collision = qualified.replace("""name="bins"""", """name="current.items"""")
            root.resolve("sources/collision.xmi").writeText(collision)
            val refused = import(root, "collision.xmi", "ttr-mdg/1", "archive", "collision")
            refused.exitCode shouldBe 1
            refused.stderr shouldContain "ys/profile-conflict /elements/B"
            refused.stderr shouldContain "collision.xmi"

            val conflict = qualified.replace("db.stock.recent_items", "db.other.recent_items")
            root.resolve("sources/conflict.xmi").writeText(conflict)
            val schema = import(root, "conflict.xmi", "ttr-mdg/1", "archive", "conflict")
            schema.exitCode shouldBe 1
            schema.stderr shouldContain "ys/profile-invalid /elements/V/@tags/schema"
            schema.stderr shouldContain "Conflicting XMI table/view schemas 'stock' and 'other'"

            val viewCollision = qualified.replace("recent_items", "current.items")
            root.resolve("sources/view-collision.xmi").writeText(viewCollision)
            val viewRefused = import(root, "view-collision.xmi", "ttr-mdg/1", "archive", "view-collision")
            viewRefused.exitCode shouldBe 1
            viewRefused.stderr shouldContain "ys/profile-conflict"
            viewRefused.stderr shouldContain "Table and view share an XMI DB name"
        }

        test("import-xmi recovers the schema and column of a view-only package from the MDG writer tags") {
            val root = workspace()
            val input =
                """
                <xmi:XMI xmlns:xmi="http://schema.omg.org/spec/XMI/2.1" xmlns:uml="http://schema.omg.org/spec/UML/2.1"
                         xmlns:ttr-mdg="http://tatrman.org/ns/ttr-mdg/1" xmi:version="2.1">
                  <uml:Model xmi:id="world" name="invented">
                    <packagedElement xmi:type="uml:Package" xmi:id="stores" name="stores">
                      <packagedElement xmi:type="uml:Class" xmi:id="V" name="db.audit.current.recent">
                        <ownedAttribute xmi:type="uml:Property" xmi:id="VC" name="seen">
                          <type xmi:idref="P"/>
                        </ownedAttribute>
                      </packagedElement>
                    </packagedElement>
                    <packagedElement xmi:type="uml:PrimitiveType" xmi:id="P" name="datetime"/>
                  </uml:Model>
                  <ttr-mdg:view base_Class="V" qname="db.audit.db.audit.current.recent"/>
                  <ttr-mdg:column base_Property="VC" qname="db.audit.db.audit.current.recent.seen"/>
                </xmi:XMI>
                """.trimIndent()
            val matchingQname = input.replace("db.audit.db.audit.current.recent", "db.audit.current.recent")
            val bare = matchingQname.replace(""" name="db.audit.current.recent"""", """ name="current.recent"""")
            val variants = mapOf("bare" to bare, "matching" to matchingQname, "writer" to input)
            val entries =
                variants.map { (label, xml) ->
                    root.resolve("sources/$label.xmi").writeText(xml)
                    val result = import(root, "$label.xmi", "ttr-mdg/1", "archive", label)
                    withClue(result.stderr) { result.exitCode shouldBe 0 }
                    val model = root.resolve("$label/archive/db.ttrm").readText()
                    model shouldContain "model db schema audit"
                    model shouldContain "def view current.recent"
                    model shouldContain "def column seen { type: datetime"
                    model shouldNotContain "definitionSql"
                    lintStrict(root.resolve(label))
                    val sidecar = root.resolve("$label/archive.sources.json").readText()
                    val records =
                        Json
                            .parseToJsonElement(sidecar)
                            .jsonObject
                            .getValue("entries")
                            .jsonArray
                    records.associate { entry ->
                        val record = entry.jsonObject
                        record.getValue("sourceName").jsonPrimitive.content to
                            record.getValue("qname").jsonPrimitive.content
                    } shouldBe
                        mapOf("V" to "archive.db.audit.current.recent", "VC" to "archive.db.audit.current.recent.seen")
                    records.forEach {
                        it.jsonObject
                            .getValue("foreignId")
                            .jsonPrimitive.content
                            .isNotBlank() shouldBe
                            true
                    }
                    records
                }
            entries.distinct().size shouldBe 1

            root
                .resolve(
                    "sources/unknown.xmi",
                ).writeText(input.replace("""name="seen"""", """name="seen" surprise="x""""))
            val refused = import(root, "unknown.xmi", "ttr-mdg/1", "archive", "unknown")
            refused.exitCode shouldBe 1
            refused.stderr shouldContain "ys/unknown-key"
            refused.stderr shouldContain "/surprise"
        }

        test("MDG participants resolve the role identified by the connector rather than a local namesake") {
            val root = workspace()
            val source = root.resolve("sources/role.xmi")
            source.writeText(
                """
                <xmi:XMI xmlns:xmi="http://schema.omg.org/spec/XMI/2.1" xmlns:uml="http://schema.omg.org/spec/UML/2.1"
                         xmlns:ttr-mdg="http://tatrman.org/ns/ttr-mdg/1" xmi:version="2.1">
                  <uml:Model xmi:id="world" name="invented">
                    <packagedElement xmi:type="uml:Package" xmi:id="yard" name="yard">
                      <packagedElement xmi:type="uml:Class" xmi:id="E" name="Dispatch"/>
                      <packagedElement xmi:type="uml:Class" xmi:id="K" name="Operator"/>
                      <packagedElement xmi:type="uml:Association" xmi:id="A" name="handler">
                        <ownedEnd xmi:id="S" type="E"/>
                        <ownedEnd xmi:id="T" type="R"/>
                      </packagedElement>
                    </packagedElement>
                    <packagedElement xmi:type="uml:Package" xmi:id="staff" name="cn.staff">
                      <packagedElement xmi:type="uml:Class" xmi:id="R" name="Operator"/>
                      <packagedElement xmi:type="uml:Class" xmi:id="B" name="Person"/>
                    </packagedElement>
                  </uml:Model>
                  <ttr-mdg:concept base_Class="E" cnKind="event"/>
                  <ttr-mdg:concept base_Class="K" cnKind="kind" abstract="true"/>
                  <ttr-mdg:concept base_Class="R" cnKind="role"/>
                  <ttr-mdg:concept base_Class="B" cnKind="kind" abstract="true"/>
                  <ttr-mdg:involves base_Association="A" label="handler"/>
                  <xmi:Extension>
                    <connectors><connector xmi:idref="A"><source xmi:idref="E"/><target xmi:idref="R"/></connector></connectors>
                  </xmi:Extension>
                </xmi:XMI>
                """.trimIndent(),
            )

            fun importRole(
                output: Path,
                vararg extra: String,
            ) {
                val result =
                    runMetadataCommand(
                        listOf("import-xmi", "--from", "$source", "--profile", "ttr-mdg/1", "--out", "$output") + extra,
                    )
                withClue(result.stderr) { result.exitCode shouldBe 0 }
            }

            val raw = root.resolve("raw")
            importRole(raw)
            val role = raw.resolve("cn/staff/cn.ttrm").readText()
            role shouldContain "def role Operator"
            role shouldNotContain "event:"
            role shouldNotContain "of:"
            raw.resolve("cn/staff/cnc.ttrm").exists() shouldBe false
            val lint = runMetadataCommand(listOf("lint", "--strict", "--root", "$raw"))
            lint.exitCode shouldBe 1
            lint.stdout shouldContain "cn/role-no-event"

            val sidecar = Json.parseToJsonElement(raw.resolve("cn.staff.sources.json").readText()).jsonObject
            val record =
                sidecar
                    .getValue("entries")
                    .jsonArray
                    .map { it.jsonObject }
                    .single { it.getValue("sourceName").jsonPrimitive.content == "R" }
            record.getValue("qname").jsonPrimitive.content shouldBe "cn.staff.cn.role.Operator"
            record.getValue("kind").jsonPrimitive.content shouldBe "role"
            record.getValue("foreignId").jsonPrimitive.content shouldBe "0c35fb42-5dd4-5cc4-9377-4a2be8a7c10e"

            val overlay = root.resolve("overlay.yaml")
            overlay.writeText("R: {of: Person, event: cn.yard.Dispatch}\n")
            root.resolve("modeler.toml").writeText("")
            val model = root.resolve("model")
            importRole(model, "--overlay", "$overlay")
            model.resolve("cn/staff/cnc.ttrm").writeText("package cn.staff\nmodel cnc\ndef role Operator {}\n")
            lintStrict(root)

            val dump = root.resolve("graph")
            val export = runMetadataCommand(listOf("export", "--format", "graph.json", "--out", "$dump", "$root"))
            withClue(export.stderr) { export.exitCode shouldBe 0 }
            val graph = Json.parseToJsonElement(dump.resolve("graph.json").readText()).jsonObject
            val edge =
                graph.getValue("edges").jsonArray.map { it.jsonObject }.single {
                    it.getValue("kind").jsonPrimitive.content == "involves"
                }
            edge.getValue("from").jsonPrimitive.content shouldBe "cn.event.Dispatch"
            edge.getValue("label").jsonPrimitive.content shouldBe "handler"
            edge.getValue("to").jsonPrimitive.content shouldBe "cn.role.Operator"
            val nodes = graph.getValue("nodes").jsonArray.map { it.jsonObject }
            nodes
                .single { it.getValue("id") == edge.getValue("to") }
                .getValue("pkg")
                .jsonPrimitive.content shouldBe
                "cn.staff"
            val defsOutput = root.resolve("defs")
            val definitions =
                runMetadataCommand(listOf("export", "--format", "defs.json", "--out", "$defsOutput", "$root"))
            withClue(definitions.stderr) { definitions.exitCode shouldBe 0 }
            val defs = Json.parseToJsonElement(defsOutput.resolve("defs.json").readText()).jsonObject
            defs
                .getValue("definitions")
                .jsonObject
                .getValue("cnc.role.Operator")
                .jsonObject
                .getValue("model")
                .jsonPrimitive.content shouldBe "cnc"
        }

        test("the MDG import reports the location and encoding of an unsupported MD synonym") {
            val root = workspace()
            val xmi =
                """
                <xmi:XMI xmlns:xmi="http://schema.omg.org/spec/XMI/2.1" xmlns:uml="http://schema.omg.org/spec/UML/2.1"
                         xmlns:ttr-mdg="http://tatrman.org/ns/ttr-mdg/1" xmi:version="2.1">
                  <uml:Model xmi:id="world" name="invented">
                    <packagedElement xmi:type="uml:Package" xmi:id="yard" name="yard">
                      <packagedElement xmi:type="uml:Class" xmi:id="D" name="Clock"/>
                    </packagedElement>
                  </uml:Model>
                  <ttr-mdg:dimension base_Class="D" qname="md.dimension.Clock" synonyms="en:timepiece;fr:horloge"/>
                </xmi:XMI>
                """.trimIndent()
            root.resolve("sources/synonym.xmi").writeText(xmi)
            val result = import(root, "synonym.xmi", "ttr-mdg/1", "yard", "out", "--format", "json")
            withClue(result.stderr) { result.exitCode shouldBe 0 }
            val report = Json.parseToJsonElement(result.stdout).jsonObject
            val skip =
                report.getValue("ignored").jsonArray.map { it.jsonObject }.single {
                    it.getValue("path").jsonPrimitive.content == "/elements/D/@tags/synonyms"
                }
            skip.getValue("file").jsonPrimitive.content shouldBe "synonym.xmi"
            skip.getValue("line").jsonPrimitive.content shouldBe "5"
            (
                skip
                    .getValue("column")
                    .jsonPrimitive.content
                    .toInt() > 0
            ) shouldBe true
            skip.getValue("reason").jsonPrimitive.content shouldBe
                "synonyms: the MDG writes \"<locale>:<form>;…\", which the lexicon rule cannot read"
            files(root.resolve("out")).keys shouldBe setOf("yard/md.ttrm", "yard.sources.json", "report.json")
            lintStrict(root.resolve("out"))
        }
    })
