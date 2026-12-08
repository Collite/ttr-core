// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.emit.recipe

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.tatrman.ttrp.bundle.RunManifest
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

/** Offline verifier seam. A matching inventory is never a substitute for the independently approved text/3. */
object ForeignRecipeVerifier {
    fun verify(
        directory: Path,
        approvedText: String,
        verifyWriterMetadata: ((JsonObject) -> Boolean)? = null,
    ) {
        val root = directory.toAbsolutePath().normalize()
        require(!Files.isSymbolicLink(root)) { "symlink bundle root" }
        val manifest = RunManifest.fromJson(Files.readString(root.resolve("manifest.json")))
        require(manifest.schemaVersion == 4) { "expected foreign v4" }
        val recipe = requireNotNull(manifest.recipe)
        val evidence = requireNotNull(recipe.foreignEvidence)
        require(evidence.getValue("version").jsonPrimitive.int == 1) { "unknown foreign evidence version" }
        val execution = requireNotNull(manifest.execution)
        require(
            execution.getValue("version").jsonPrimitive.int == 1 &&
                execution.getValue("abi").jsonPrimitive.content == "polars-frame-map/1",
        ) { "unknown foreign ABI" }
        require(execution == evidence.getValue("execution")) { "execution evidence mismatch" }
        val inner = evidence.getValue("innerLogic").jsonObject
        require(inner.getValue("execution") == execution) { "inner execution mismatch" }
        require(inner.getValue("manifestSemantics") == ForeignRecipeCompiler.semanticProjection(manifest)) {
            "actual manifest semantics differ from the approved projection"
        }
        val base =
            ForeignRecipeCompiler.hash(
                "ttrp-recipe-foreign-base/1\n" + ForeignRecipeCompiler.canonical(inner) + "\n",
            )
        require(evidence.getValue("innerBase").jsonPrimitive.content == base) { "inner digest mismatch" }
        val writer = evidence.getValue("writer")
        val covered =
            if (writer is JsonNull) {
                base
            } else {
                require(
                    writer.jsonObject
                        .getValue("version")
                        .jsonPrimitive.int == 2,
                ) { "unknown writer evidence version" }
                require(
                    writer.jsonObject
                        .getValue("textBase")
                        .jsonPrimitive.content == base,
                ) { "writer base mismatch" }
                require(
                    verifyWriterMetadata?.invoke(writer.jsonObject) == true,
                ) { "writer metadata must be independently verified" }
                ForeignRecipeCompiler.hash(
                    "ttrp-recipe-foreign-writer/1\n" + ForeignRecipeCompiler.canonical(writer) + "\n",
                )
            }
        require(evidence.getValue("coveredInner").jsonPrimitive.content == covered) { "writer digest mismatch" }
        val text = ForeignRecipeCompiler.hash("ttrp-recipe-text/3\n" + ForeignRecipeCompiler.canonical(evidence) + "\n")
        require(text == recipe.fingerprints.text && text == approvedText) { "foreign text approval mismatch" }

        fun read(path: String): String {
            val relative = Path.of(path)
            require(
                !relative.isAbsolute &&
                    relative.none {
                        it.toString() in setOf("..", ".")
                    } &&
                    '\\' !in path,
            ) { "unsafe artifact path" }
            val target = root.resolve(relative).normalize()
            require(target.startsWith(root) && target != root) { "artifact escapes bundle" }
            var parent = root
            relative.forEach { part ->
                parent = parent.resolve(part)
                require(!Files.isSymbolicLink(parent)) { "symlink artifact" }
            }
            require(Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) { "missing artifact $path" }
            val contents = Files.readString(target)
            require(ForeignRecipeCompiler.hash(contents) == manifest.files[path]) { "tampered artifact $path" }
            return contents
        }
        manifest.files.keys.forEach(::read)
        val steps = execution.getValue("steps").jsonArray
        require(
            manifest.islands.map { it.name }.toSet() ==
                steps
                    .map {
                        it.jsonObject
                            .getValue("name")
                            .jsonPrimitive.content
                    }.toSet() &&
                manifest.islands.size == steps.size,
        ) { "unmatched or extra island binding" }
        val completed = mutableMapOf<Pair<String, String>, JsonObject>()
        for (element in execution.getValue("steps").jsonArray) {
            val step = element.jsonObject
            val name = step.getValue("name").jsonPrimitive.content
            val actual = manifest.islands.single { it.name == name }
            require(
                actual.engine == step.getValue("engine").jsonPrimitive.content &&
                    actual.invocation == step.getValue("invocation").jsonPrimitive.content &&
                    actual.schema == step.getValue("schema").jsonPrimitive.content,
            ) {
                "manifest execution binding differs from evidence"
            }
            for (input in step.getValue("inputs").jsonArray) {
                val i = input.jsonObject
                val source = i.getValue("source").jsonObject
                val producer =
                    completed[
                        source.getValue("island").jsonPrimitive.content to
                            source.getValue("port").jsonPrimitive.content,
                    ]
                require(producer != null) { "missing or unordered source" }
                for (field in listOf("relation", "schema", "schemaSha256")) {
                    require(
                        i.getValue(field) == producer.getValue(field),
                    ) { "input contract mismatch" }
                }
            }
            val declaredOutputs = step.getValue("outputs").jsonArray
            if (step.getValue("kind").jsonPrimitive.content != "python") {
                require(
                    actual.outputs.orEmpty().size == declaredOutputs.size &&
                        actual.outputs
                            .orEmpty()
                            .map { it.port }
                            .toSet() ==
                        declaredOutputs
                            .map {
                                it.jsonObject
                                    .getValue("name")
                                    .jsonPrimitive.content
                            }.toSet(),
                ) { "unmatched or extra output binding" }
            }
            for (output in declaredOutputs) {
                val o = output.jsonObject
                val path = o.getValue("file").jsonPrimitive.content
                val schema = o.getValue("schema").jsonPrimitive.content
                require(
                    o.getValue("sha256").jsonPrimitive.content == manifest.files[path],
                ) { "body/SQL digest mismatch" }
                require(
                    o.getValue("schemaSha256").jsonPrimitive.content == manifest.files[schema],
                ) { "schema digest mismatch" }
                read(path)
                read(schema)
                require(
                    completed.put(name to o.getValue("name").jsonPrimitive.content, o) == null,
                ) { "duplicate output" }
                val island = manifest.islands.single { it.name == name }
                if (step.getValue("kind").jsonPrimitive.content == "python") {
                    require(
                        island.file == path && island.sha256 == manifest.files[path],
                    ) { "invoked body differs from evidence" }
                } else {
                    val port = o.getValue("name").jsonPrimitive.content
                    val bound = island.outputs.orEmpty().single { it.port == port }
                    require(
                        bound.file == path && bound.sha256 == manifest.files[path],
                    ) { "invoked SQL output differs from evidence" }
                    val fields =
                        kotlinx.serialization.json.Json
                            .parseToJsonElement(read(schema))
                            .jsonArray
                    require(
                        bound.columns.map {
                            it.name to
                                org.tatrman.ttrp.expr.TtrpType
                                    .parse(it.type)
                                    .canonical
                        } ==
                            fields.map {
                                it.jsonObject
                                    .getValue("name")
                                    .jsonPrimitive.content to
                                    org.tatrman.ttrp.expr.TtrpType
                                        .parse(
                                            it.jsonObject
                                                .getValue("type")
                                                .jsonPrimitive.content,
                                        ).canonical
                            },
                    ) { "output schema differs from manifest" }
                }
            }
        }
    }
}
