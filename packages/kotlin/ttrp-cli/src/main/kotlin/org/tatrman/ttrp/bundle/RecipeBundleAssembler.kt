// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.bundle

import org.tatrman.ttrp.ast.SourceLocation
import org.tatrman.ttrp.cases.CaseFile
import org.tatrman.ttrp.cases.CasePiece
import org.tatrman.ttrp.cases.CasePieceName
import org.tatrman.ttrp.diagnostics.Severity
import org.tatrman.ttrp.diagnostics.TtrpDiagnostic
import org.tatrman.ttrp.diagnostics.TtrpDiagnosticId
import org.tatrman.ttrp.emit.recipe.RecipeCatalogEmitter
import org.tatrman.ttrp.emit.recipe.RecipePieces
import org.tatrman.ttrp.emit.recipe.RecipeFingerprints
import org.tatrman.ttrp.emit.recipe.RecipeStatement
import org.tatrman.ttrp.emit.recipe.RecipeStatements
import org.tatrman.ttrp.graph.TtrpPipeline
import org.tatrman.ttrp.emit.recipe.ForeignRecipeCompiler
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.tatrman.ttrp.graph.capability.BoundWorld
import org.tatrman.ttr.metadata.model.Entity
import org.tatrman.ttrp.graph.model.TtrpGraph
import org.tatrman.ttrp.resolve.ColumnType
import org.tatrman.ttrp.resolve.TtrpChecker
import org.tatrman.ttrp.graph.recipe.ContextClass
import org.tatrman.ttrp.graph.recipe.RecipeModel
import org.tatrman.ttrp.graph.recipe.SwitchLowering
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

/**
 * Assembles a recipe's `<recipe>.bundle/` (AU-core-P2 · S2.3 T5; contracts §5.2) — what the Server's `/refresh` loads
 * and its runner executes, island by island, through the door:
 *
 * ```
 * manifest.json                       v3 (schemaVersion 3, ttrpVersion 2, the `recipe` object) — authoritative
 * islands/<island>.<port>.sql         one statement per output, SQL over E-R (`schema: er`) — the decision's routes
 *                                     `islands/<decision>.<route>.sql`, their detail `…<route>.<context>.sql`
 * catalog/<recipe>.ttrm               the generated `def recipe` (model automation)
 * catalog/<recipe>_verdict.ttrm       the verdict entity (model er)
 * ```
 *
 * No launcher (the Server runs it), no transfers (one engine, the door), no README before P3 (S3.2 renders it).
 * D-316 foreign recipes instead carry v4 with an explicit materialized execution DAG and body/schema evidence.
 * Every file's sha256 is in `files`; `manifest.json` is not (it cannot hold its own hash).
 */
class RecipeBundleAssembler(
    private val toolchainVersion: String = "0.0.0-dev",
    private val writeArtifacts: Boolean = true,
) {
    fun assemble(
        plan: TtrpPipeline.PlanResult,
        program: String,
        outDir: Path,
        statements: List<RecipeStatement> =
            if (ForeignRecipeCompiler.active(plan)
            ) {
                ForeignRecipeCompiler.compile(plan).statements
            } else {
                RecipeStatements.plan(plan)
            },
        recipeDir: Path? = null,
        readmeLabels: org.tatrman.ttrp.doc.ReadmeLabels =
            org.tatrman.ttrp.doc
                .ReadmeLabels(),
        documentTitle: String? = null,
        language: String = "en",
    ): BundleAssembler.BundleResult {
        val model = requireNotNull(plan.recipe) { "$program holds no recipe" }
        val foreign =
            if (ForeignRecipeCompiler.active(plan)
            ) {
                ForeignRecipeCompiler
                    .compile(plan)
            } else {
                null
            }
        val bound = requireNotNull(plan.bound)
        val graph = requireNotNull(plan.graph)
        val exec = requireNotNull(plan.exec)
        val bundleDir = outDir.resolve(model.name + ".bundle")
        if (writeArtifacts) {
            Files.createDirectories(bundleDir.resolve("islands"))
            Files.createDirectories(bundleDir.resolve("catalog"))
        }
        val files = sortedMapOf<String, String>()

        // --- statements, one per output, grouped by island ---
        val parts =
            statements
                .flatMap { it.parts }
                .groupBy { it.name }
                .map { (_, copies) ->
                    val p = copies.first()
                    require(
                        copies.all { it.storage == p.storage && it.sql == p.sql },
                    ) { "part hash collision: ${p.name}" }
                    write(bundleDir, p.file, p.sql + "\n", files)
                    RecipePartEntry(
                        p.name,
                        p.storage,
                        p.engine,
                        p.file,
                        files.getValue(p.file),
                        p.columns.map { OutputColumn(it.name, it.type) },
                        p.params,
                        model.keyColumns.all { k -> p.columns.any { it.name == k } } &&
                            statements.filter { s -> s.parts.any { it.name == p.name } }.all { keyed(model, it) },
                    )
                }.sortedBy { it.name }
        val sqlIslands =
            exec.islands.mapNotNull { island ->
                val own = statements.filter { it.island == island.name }
                if (own.isEmpty()) return@mapNotNull null
                val materializedSql =
                    foreign != null &&
                        (foreign.execution.getValue("steps") as JsonArray).any { step ->
                            val entry = step as JsonObject
                            (
                                entry.getValue(
                                    "name",
                                ) as JsonPrimitive
                            ).content == island.name &&
                                (entry.getValue("invocation") as JsonPrimitive).content ==
                                "materialized-sql"
                        }
                val outputs =
                    own.map { s ->
                        write(bundleDir, s.file, s.sql + "\n", files)
                        IslandOutput(
                            port = s.port,
                            file = s.file,
                            sha256 = files.getValue(s.file),
                            columns = s.columns.map { OutputColumn(it.name, it.type) },
                            params = s.params.ifEmpty { null },
                            keyed = keyed(model, s),
                            storage = s.storage.takeIf { !s.combined },
                            combine =
                                s.parts.takeIf { s.combined }?.let { ps ->
                                    RecipeCombine(
                                        s.file,
                                        files.getValue(s.file),
                                        ps.map { it.name }.distinct(),
                                        s.params,
                                        contexts = s.contexts.ifEmpty { null },
                                    )
                                },
                        )
                    }
                IslandEntry(
                    name = island.name,
                    engine = if (materializedSql || own.first().combined) "duckdb" else island.engine,
                    executor = NATIVE,
                    invocation =
                        if (materializedSql) {
                            "materialized-sql"
                        } else if (own.first().combined) {
                            "duckdb"
                        } else {
                            SQL_TEXT
                        },
                    file = own.first().file,
                    sha256 = files.getValue(own.first().file),
                    connections =
                        if (materializedSql) {
                            emptyList()
                        } else {
                            own
                                .flatMap { s ->
                                    if (!s.combined) {
                                        val engine =
                                            bound.storages.firstOrNull { it.qname.name == s.storage }?.via
                                                ?: island.engine
                                        listOf(connEnv(engine))
                                    } else {
                                        s.parts.map { connEnv(it.engine) }
                                    }
                                }.distinct()
                                .sorted()
                        },
                    params = outputs.flatMap { it.params.orEmpty() }.distinct().ifEmpty { null },
                    outputs = outputs,
                    schema = if (materializedSql || own.first().combined) "db" else ER,
                )
            }

        foreign?.artifacts?.forEach { (path, text) -> write(bundleDir, path, text, files) }
        val foreignIslands =
            foreign
                ?.execution
                ?.get("steps")
                ?.let { it as JsonArray }
                ?.mapNotNull { step ->
                    val entry = step as JsonObject

                    fun value(
                        o: JsonObject,
                        key: String,
                    ) = (o.getValue(key) as JsonPrimitive).content
                    if (value(entry, "kind") != "python") return@mapNotNull null
                    val output =
                        (
                            entry.getValue(
                                "outputs",
                            ) as JsonArray
                        ).single() as JsonObject
                    val path = value(output, "file")
                    IslandEntry(
                        value(entry, "name"),
                        "python",
                        "foreign",
                        "polars-frame-map/1",
                        path,
                        files.getValue(path),
                        schema = "frame",
                    )
                }.orEmpty()
        val islands = sqlIslands + foreignIslands

        // --- the recipe object: fingerprints, the verdict schema, the generated catalog ---
        val fingerprints = foreign?.fingerprints ?: RecipeFingerprints.of(plan, model, model.protocol, model.asOf)
        val pieces = RecipePieces.of(plan, model)
        val ruleValues =
            model.rules
                ?.ruleSet
                ?.values
                .orEmpty()
                .map { (name, type) -> OutputColumn(name, verdictType(name, type.column, program)) }
        val candidates = statements.firstOrNull { it.island == model.candidates }
        val keyColumns =
            model.keyColumns.map { k ->
                // Of a column the statement knows the type, of a computed key the checks do.
                val known = model.computedKeys[k]
                if (known == null && k in model.computedKeys) {
                    refuse(
                        "nobody knows the type of the key `$k`, so say it: `cast(… as text)`, or `as int`, `as date`",
                        program,
                    )
                }
                val written = candidates?.columns?.firstOrNull { it.name == k }?.type
                val type = known?.let { ColumnType.of(it) } ?: written?.let { ColumnType.parse(it) }
                OutputColumn(k, verdictType(k, type, program))
            }
        val verdictColumns = VERDICT_START + keyColumns + VERDICT_ROW + ruleValues + VERDICT_END
        val verdictOptional = VERDICT_OPTIONAL + ruleValues.map { it.name }
        val owned = (VERDICT_START + VERDICT_ROW + VERDICT_END).map { it.name }.toSet()

        fun refuseOwnedColumn(message: String): Nothing = refuse(message, program)

        /** The name the build writes beside the key that [column] has: it would hide the key, or stand there twice. */
        fun writtenBesideKey(column: String): String? {
            val name = column.lowercase()
            return when {
                name in owned || name == SwitchLowering.CONTEXT -> name
                model.rules != null && name == "because" -> name
                model.rules != null && name.startsWith("ttr_") -> "ttr_…"
                else -> null
            }
        }
        for (column in model.keyColumns) {
            writtenBesideKey(column)?.let {
                refuseOwnedColumn("key column `$column` has the name `$it`, which the build writes beside the key")
            }
        }
        ruleValues.firstOrNull { it.name in owned || it.name in model.keyColumns }?.let {
            refuseOwnedColumn("the rule set sets a value `${it.name}`, a name the verdict writer owns")
        }
        val catalog =
            RecipeCatalogEmitter.emit(
                model,
                verdictColumns,
                model.document,
                fingerprints,
                verdictOptional,
            )
        write(bundleDir, catalog.recipeFile, catalog.recipeText, files)
        write(bundleDir, catalog.verdictFile, catalog.verdictText, files)

        val diagnostics = mutableListOf<TtrpDiagnostic>()

        fun fixtureDiagnostic(
            message: String,
            severity: Severity,
        ) = TtrpDiagnostic(
            TtrpDiagnosticId.REC_080,
            severity,
            message,
            SourceLocation.UNKNOWN.copy(file = program),
        )
        val testsDir = recipeDir?.resolve("tests")
        if (recipeDir == null) {
            diagnostics +=
                fixtureDiagnostic("golden fixtures were not collected: recipe has no file location", Severity.INFO)
        }
        // What is in `tests/` and is no case of a piece: the cases of rule sets, and what the document keeps there.
        val others = sortedMapOf<String, Path>()
        val tests =
            if (testsDir != null && Files.isDirectory(testsDir)) {
                Files.list(testsDir).use { paths ->
                    paths
                        .filter {
                            val n = it.fileName.toString()
                            Files.isRegularFile(it) &&
                                !n.startsWith(".") &&
                                n.substringAfterLast('.', missingDelimiterValue = "") in setOf("yaml", "yml")
                        }.filter { PieceCases.text(it) == null }
                        .sorted()
                        .map { path ->
                            val text =
                                try {
                                    Charsets.UTF_8
                                        .newDecoder()
                                        .decode(ByteBuffer.wrap(Files.readAllBytes(path)))
                                        .toString()
                                } catch (_: CharacterCodingException) {
                                    throw BundleAssembler.BundleRefused(
                                        listOf(fixtureDiagnostic("golden fixture is not UTF-8: $path", Severity.ERROR)),
                                    )
                                }
                            val relative = "tests/${path.fileName}"
                            write(bundleDir, relative, text, files)
                            others[relative] = path
                            relative
                        }.toList()
                }
            } else {
                emptyList()
            }
        val cases =
            PieceCases.of(
                CasePieceName(CaseFile.RECIPE, model.name),
                recipeDir,
                model.llmCalls.map { it.call },
                requireNotNull(plan.frontendReport?.modelIndex),
                others,
            ) { CasePiece.of(plan) }
        if (cases.errors.isNotEmpty()) throw BundleAssembler.BundleRefused(cases.diagnostics)
        diagnostics += cases.diagnostics
        for ((path, text) in cases.files) write(bundleDir, path, text, files)
        val allTests = (tests + cases.files.keys).sorted()

        val recipe =
            RecipeManifest(
                name = model.name,
                key = model.keyAttributes,
                asOf = model.asOf,
                document = model.document,
                parameters = model.parameterDecls.map { RecipeParameter(it.name, it.type ?: "", it.value) },
                bindings =
                    listOf(RecipeBinding(RecipeStatements.AS_OF, "datetime", "run")) +
                        model.derivedParams.map {
                            RecipeBinding(
                                it.name,
                                "datetime",
                                "derived",
                                RecipeDerive(it.base, it.op, it.amount, it.unit),
                            )
                        },
                roles =
                    RecipeRoles(
                        candidates = model.candidates,
                        contexts =
                            model.contexts.map {
                                RecipeContext(it.name, it.contextClass.spelling, it.kind, pieces.shared[it.name])
                            },
                        decision = model.decision,
                        routes = model.routes.map { RecipeRoute(it.name, it.because, it.detail, it.turnFed) },
                        switchMode = model.switchMode,
                        elseRoute = model.routes.firstOrNull { it.isElse }?.name ?: "none".takeIf { model.elseNone },
                    ),
                kinds = model.kinds,
                mode = model.mode.spelling,
                windows =
                    model.contexts.mapNotNull { c ->
                        c.window?.let { w -> RecipeWindow(c.name, w.by.map { it.text }, over(w)) }
                    },
                verdictSchema = VerdictSchema(entity = "${model.name}_verdict", columns = verdictColumns),
                objectsRead = objectsRead(graph, model, requireNotNull(plan.frontendReport)),
                fingerprints = fingerprints,
                protocol = model.protocol,
                parts = parts.ifEmpty { null },
                tests = allTests.ifEmpty { null },
                foreignEvidence = foreign?.evidence,
                decision = pieces.decision,
                llmCalls = pieces.llmCalls.ifEmpty { null },
                writeMayFollowTyping = true.takeIf { model.writeMayFollowTyping },
                given = pieces.given.ifEmpty { null },
            )

        var readme =
            org.tatrman.ttrp.doc.ReadmeRenderer
                .render(recipe, readmeLabels, documentTitle, language)
        write(bundleDir, "README.md", readme, files)
        var manifest =
            RunManifest(
                schemaVersion = 5,
                ttrpVersion = 2,
                toolchain = "org.tatrman:ttrp:$toolchainVersion",
                program = program.substringAfterLast('/'),
                world = WorldRef(worldQname(bound), WorldFingerprint.of(bound.world)),
                islands = islands,
                transfers = emptyList(),
                waves =
                    if (foreign !=
                        null
                    ) {
                        (foreign.execution.getValue("steps") as JsonArray).map { step ->
                            listOf(
                                (
                                    (step as JsonObject).getValue(
                                        "name",
                                    ) as JsonPrimitive
                                ).content,
                            )
                        }
                    } else {
                        exec.waves
                            .map { wave ->
                                wave.mapNotNull { id -> exec.islands.firstOrNull { it.id == id }?.name }
                            }.filter { it.isNotEmpty() }
                    },
                connections = islands.flatMap { it.connections }.distinct().sorted(),
                displays = emptyList(),
                recipe = recipe,
                files = files.toMap(),
                execution = foreign?.execution,
                kind = "recipe",
                name = model.name,
                fingerprints = fingerprints,
                uses = pieces.uses,
                tests = allTests,
            )
        if (foreign != null) {
            manifest = ForeignRecipeCompiler.seal(manifest)
            val sealedRecipe = requireNotNull(manifest.recipe)
            val sealedCatalog =
                RecipeCatalogEmitter.emit(
                    model,
                    verdictColumns,
                    model.document,
                    sealedRecipe.fingerprints,
                    verdictOptional,
                )
            write(bundleDir, sealedCatalog.recipeFile, sealedCatalog.recipeText, files)
            write(bundleDir, sealedCatalog.verdictFile, sealedCatalog.verdictText, files)
            readme =
                org.tatrman.ttrp.doc.ReadmeRenderer
                    .render(sealedRecipe, readmeLabels, documentTitle, language)
            write(bundleDir, "README.md", readme, files)
            manifest = manifest.copy(files = files.toMap())
        }
        if (writeArtifacts) Files.writeString(bundleDir.resolve("manifest.json"), manifest.toJson())
        diagnostics += cases.olderThan(requireNotNull(manifest.fingerprints).text)
        // no launcher: the Server runs the statements
        return BundleAssembler.BundleResult(bundleDir, manifest, null, diagnostics, readme)
    }

    /**
     * A recipe output carries the key (AU-C-3: the runner filters it on the run's key) when its rows are per candidate
     * — the candidates', a per-candidate context's, every route and every detail — and it has every key column by
     * name (the checker refuses a per-candidate output without them, REC-004). A lookup or a set-level context's
     * rows are not keyed.
     */
    private fun keyed(
        model: RecipeModel,
        s: RecipeStatement,
    ): Boolean {
        val carries = model.keyColumns.all { k -> s.columns.any { it.name == k } }
        val context = model.contexts.firstOrNull { it.name == s.island }
        return carries && (context == null || context.contextClass == ContextClass.PER_CANDIDATE)
    }

    private fun refuse(
        message: String,
        program: String,
    ): Nothing =
        throw BundleAssembler.BundleRefused(
            listOf(
                TtrpDiagnostic(
                    TtrpDiagnosticId.REC_000,
                    Severity.ERROR,
                    message,
                    SourceLocation.UNKNOWN.copy(file = program),
                ),
            ),
        )

    /**
     * The type of a verdict's [column], for which the service makes a table: one that holds every value of [type]. A
     * whole number of 64 bits is a `bigint`, any other an `int`. A `decimal` says no digits: it rounds nothing.
     */
    private fun verdictType(
        column: String,
        type: ColumnType?,
        program: String,
    ): String =
        when (type?.kind) {
            ColumnType.Kind.BIGINT -> "bigint"
            ColumnType.Kind.INT, ColumnType.Kind.SMALLINT, ColumnType.Kind.TINYINT -> "int"
            ColumnType.Kind.DECIMAL, ColumnType.Kind.FLOAT, ColumnType.Kind.REAL -> "decimal"
            ColumnType.Kind.TEXT -> "text"
            ColumnType.Kind.BOOL -> "bool"
            ColumnType.Kind.DATE -> "date"
            ColumnType.Kind.DATETIME, ColumnType.Kind.TIMESTAMP -> "timestamp"
            ColumnType.Kind.TIME, null ->
                refuse("the column `$column` of the verdict has no type that a table can be made with", program)
        }

    /**
     * The model objects the recipe reads: every load, an entity as `er.entity.<name>`, a table by its qname, and what an
     * entity over a query reads itself.
     */
    private fun objectsRead(
        graph: TtrpGraph,
        model: RecipeModel,
        report: TtrpChecker.Report,
    ): List<String> {
        val index = requireNotNull(report.modelIndex)
        val unread = RecipeReadCheck.check(graph, model, index, report.world)
        if (unread.isNotEmpty()) throw BundleAssembler.BundleRefused(unread)
        val direct = ForeignRecipeCompiler.directReads(graph)
        val reads = RecipeReads(index)
        val behind =
            direct.filter { it.startsWith("er.entity.") }.flatMap { name ->
                index.objectsByQname.values
                    .filterIsInstance<Entity>()
                    .filter { it.qname.name == name.substringAfterLast('.') }
                    .flatMap { entity ->
                        reads.behind(entity)
                    }
            }
        return (direct + behind).distinct().sorted()
    }

    private fun over(w: org.tatrman.ttrp.ast.Window): String =
        when (val o = w.over) {
            null -> ""
            is org.tatrman.ttrp.ast.WindowOver.Calendar -> o.unit
            is org.tatrman.ttrp.ast.WindowOver.Rows -> "rows ${o.count}"
            is org.tatrman.ttrp.ast.WindowOver.Gap -> "gap ${o.duration.amount} ${o.duration.unit.spelling}"
        }

    private fun write(
        dir: Path,
        rel: String,
        text: String,
        files: MutableMap<String, String>,
    ) {
        val p = dir.resolve(rel)
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (writeArtifacts) {
            Files.createDirectories(p.parent)
            Files.write(p, bytes)
        }
        files[rel] =
            "sha256:" + MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }

    private fun connEnv(engine: String): String = "TTR_CONN_" + engine.uppercase().replace(Regex("[^A-Z0-9]"), "_")

    private fun worldQname(bound: BoundWorld): String =
        bound.world.qname.let { q ->
            val prefix = q.`package`.ifBlank { q.namespace }
            if (prefix.isBlank()) q.name else "$prefix.${q.name}"
        }

    private companion object {
        /** `<recipe>_verdict`: these, the recipe's key, [VERDICT_ROW], the values its rule sets name, [VERDICT_END]. */
        val VERDICT_START = listOf(OutputColumn("run", "text"), OutputColumn("step", "text"))
        val VERDICT_ROW =
            listOf(
                OutputColumn("ordinal", "int"),
                OutputColumn(SwitchLowering.ROUTE, "text"),
                OutputColumn("refused", "text"),
                OutputColumn("as_of", "timestamp"),
                OutputColumn(SwitchLowering.VERDICT_REASON, "text"),
            )
        val VERDICT_END =
            listOf(
                OutputColumn("parameters_fp", "text"),
                OutputColumn("run_as", "text"),
                OutputColumn("written_at", "timestamp"),
            )
        val VERDICT_OPTIONAL = setOf(SwitchLowering.ROUTE, "refused", SwitchLowering.VERDICT_REASON)
        const val NATIVE = "native"
        const val SQL_TEXT = "sql-text"
        const val ER = "er"
    }
}
