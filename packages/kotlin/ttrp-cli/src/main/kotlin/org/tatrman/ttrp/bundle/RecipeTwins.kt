// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.bundle

import org.tatrman.ttr.md.resolve.MemberCatalog
import org.tatrman.ttrp.ast.RecipeDecl
import org.tatrman.ttrp.ast.SourceLocation
import org.tatrman.ttrp.diagnostics.TtrpDiagnostic
import org.tatrman.ttrp.emit.TtrpEmitException
import org.tatrman.ttrp.graph.TtrpPipeline
import org.tatrman.ttrp.graph.workflow.CheckedStep
import org.tatrman.ttrp.parser.TtrpParser
import org.tatrman.ttrp.project.TtrpManifest
import org.tatrman.ttrp.yaml.PieceFiles
import org.tatrman.ttrp.yaml.PieceForms
import java.nio.file.Path

/**
 * Whether several texts give one recipe. The measure is what the bundle is sealed by: its fingerprints, and the pieces it
 * uses with theirs. So a comment and the spaces of an SQL text, and an import that changes nothing, are no difference; a
 * name that an import gives another object is one. The package is in no fingerprint, but in the entity of the verdicts,
 * which other recipes read by its name.
 */
internal object RecipeTwins {
    fun isOne(
        one: RunManifest,
        other: RunManifest,
    ): Boolean =
        one.recipe?.fingerprints == other.recipe?.fingerprints &&
            one.uses == other.uses &&
            verdicts(one) == verdicts(other)

    /** The sum of the file that declares the entity of the verdicts, with its package. */
    private fun verdicts(manifest: RunManifest): String? =
        manifest.files["catalog/${manifest.recipe?.name}_verdict.ttrm"]

    /** What a message adds for two that differ in one thing alone: the package, or the reasons (a translator's do). */
    fun where(
        one: RunManifest,
        other: RunManifest,
    ): String {
        val (a, b) = one.recipe?.fingerprints to other.recipe?.fingerprints
        val isSameRest = a != null && b != null && a.copy(labels = b.labels) == b && one.uses == other.uses
        return when {
            !isSameRest -> ""
            a?.labels == b?.labels -> PACKAGE
            verdicts(one) == verdicts(other) -> REASONS
            else -> ""
        }
    }

    private const val PACKAGE = "; they differ only in the package that the line `package` names"

    private const val REASONS =
        "; they differ only in the reasons after `because:`, which are the same in every language"

    /** What [compile] makes, or null for a text with an error of its own. */
    fun compiled(compile: () -> BundleAssembler.BundleResult): RunManifest? =
        try {
            compile().manifest
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: IllegalStateException) {
            null
        } catch (_: TtrpEmitException) {
            null
        }

    /**
     * For the derived recipe of [plan], or the derived recipes that its workflows decide by: the others of the project that
     * have its name and are another recipe. One that is written alike is not compiled.
     */
    fun check(
        plan: TtrpPipeline.PlanResult,
        manifest: TtrpManifest,
        modelsRoot: Path,
        members: MemberCatalog? = null,
    ): List<TtrpDiagnostic> {
        if (!plan.ok) return emptyList()
        val own =
            if (plan.recipe == null) {
                emptyList()
            } else {
                val decls =
                    plan.frontendReport
                        ?.document
                        ?.statements
                        .orEmpty()
                        .filterIsInstance<RecipeDecl>()
                decls.take(1).map { plan.fileName to it.location }
            }
        val named =
            plan.workflows.flatMap { it.allSteps }.filterIsInstance<CheckedStep.Decide>().map {
                it.recipe.fileName to it.location
            }
        val pipeline by lazy { TtrpPipeline(manifest, modelsRoot, memberCatalog = members) }

        fun compile(file: Path) =
            compiled {
                BundleAssembler().build(
                    source = PieceFiles.read(file),
                    fileName = "$file",
                    pipelineManifest = manifest,
                    modelsRoot = modelsRoot,
                    outDir = file.parent,
                    recipeDir = file.parent,
                    memberCatalog = members,
                    writeArtifacts = false,
                    pipeline = pipeline,
                )
            }
        return (own + named).distinctBy { it.first }.flatMap { (file, at) ->
            differing(manifest.manifestDir, Path.of(file), at, ::compile)
        }
    }

    private fun differing(
        root: Path,
        file: Path,
        at: SourceLocation,
        compile: (Path) -> RunManifest?,
    ): List<TtrpDiagnostic> {
        val twins = PieceForms.derivedTwins(root, file)
        if (twins.isEmpty()) return emptyList()
        val document = TtrpParser.parseString(PieceFiles.read(file), "$file").document
        val others = twins.filterNot { PieceForms.isSameRecipe(document, it.document) }
        val own = if (others.isEmpty()) null else compile(file)
        if (own == null) return emptyList()
        return others.mapNotNull { other ->
            val theirs = compile(other.path)
            if (theirs == null || isOne(own, theirs)) {
                null
            } else {
                PieceForms.differ(file, other.path, own.recipe?.name.orEmpty(), at, where(own, theirs))
            }
        }
    }
}
