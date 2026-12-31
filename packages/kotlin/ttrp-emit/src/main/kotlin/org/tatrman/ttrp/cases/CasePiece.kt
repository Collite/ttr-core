// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.cases

import org.tatrman.ttrp.emit.recipe.ForeignRecipeCompiler
import org.tatrman.ttrp.emit.recipe.RecipeStatements
import org.tatrman.ttrp.graph.TtrpPipeline
import org.tatrman.ttrp.graph.workflow.CheckedStep
import org.tatrman.ttrp.graph.workflow.CheckedWorkflow

/** What a case says of a step: it holds an answer to each step that asked something outside. */
sealed interface CaseStep {
    /** Rows with these columns. */
    data class Read(
        val columns: Set<String>,
    ) : CaseStep

    /** An outcome. */
    data object Write : CaseStep

    /** The rows of its reads, and those that LLM calls answered it, each relation by its name with its columns. */
    data class Decide(
        val reads: Map<String, Set<String>>,
        val answers: Map<String, Set<String>>,
    ) : CaseStep

    /** A workflow that is run in the place of the step. */
    data class Do(
        val steps: Map<String, CaseStep>,
    ) : CaseStep

    data class Loop(
        val steps: Map<String, CaseStep>,
    ) : CaseStep

    /** It asks nobody: a value, a branch, or an end that has no name of its own. */
    data object Quiet : CaseStep
}

/** A recipe or a workflow, as far as its cases have to fit it. */
class CasePiece(
    val name: CasePieceName,
    private val steps: Map<String, CaseStep>,
) {
    /**
     * The step at [path], such as `per_block[0]/released/release`: the round of a loop in brackets, from 0, and what a `do`
     * runs behind a stroke. A loop is also found without a round. Null when there is no such step.
     */
    fun step(path: String): CaseStep? {
        var here = steps
        val parts = path.split('/')
        parts.forEachIndexed { i, part ->
            val (name, round) = (SEGMENT.matchEntire(part) ?: return null).destructured
            val last = i == parts.lastIndex
            val unnamed = last && round.isEmpty() && name.startsWith(UNNAMED)
            val step = here[name] ?: return CaseStep.Quiet.takeIf { unnamed }
            if (round.isNotEmpty() && step !is CaseStep.Loop) return null
            if (last) return step
            here =
                when (step) {
                    is CaseStep.Do -> step.steps
                    is CaseStep.Loop -> if (round.isEmpty()) return null else step.steps
                    else -> return null
                }
        }
        return null
    }

    companion object {
        /** The only step of a recipe that is run by itself. */
        const val DECIDE = "decide"

        /** How the names begin that the compiler gives a `return` and a `fail`. */
        private const val UNNAMED = "ttr_"
        private val SEGMENT = Regex("([^\\[\\]/]+)(?:\\[(0|[1-9][0-9]*)])?")

        fun of(workflow: CheckedWorkflow): CasePiece =
            CasePiece(CasePieceName(CaseFile.WORKFLOW, workflow.name), steps(workflow.steps))

        fun of(recipe: TtrpPipeline.PlanResult): CasePiece =
            CasePiece(
                CasePieceName(CaseFile.RECIPE, requireNotNull(recipe.recipe) { "it holds no recipe" }.name),
                mapOf(DECIDE to decide(recipe)),
            )

        private fun decide(recipe: TtrpPipeline.PlanResult): CaseStep.Decide {
            val model = requireNotNull(recipe.recipe)
            val statements =
                if (ForeignRecipeCompiler.active(recipe)) {
                    ForeignRecipeCompiler.compile(recipe).statements
                } else {
                    RecipeStatements.plan(recipe)
                }
            return CaseStep.Decide(
                statements.flatMap { it.parts }.associate { p -> p.name to p.columns.map { it.name }.toSet() },
                model.llmCalls.associate { it.island to model.keyColumns.toSet() + it.fields.keys },
            )
        }

        /** The steps by their names. The branches of a choice have no place in a path, so theirs stand among the others. */
        private fun steps(all: List<CheckedStep>): Map<String, CaseStep> =
            all
                .flatMap { s ->
                    when (s) {
                        is CheckedStep.Call ->
                            listOf(s.name to if (s.writes) CaseStep.Write else CaseStep.Read(s.columns()))
                        is CheckedStep.Decide -> listOf(s.name to decide(s.recipe))
                        is CheckedStep.Do -> listOf(s.name to CaseStep.Do(steps(s.workflow.steps)))
                        is CheckedStep.ForEach -> listOf(s.name to CaseStep.Loop(steps(s.steps)))
                        is CheckedStep.Choice ->
                            listOf(s.name to CaseStep.Quiet) + s.branches.flatMap { steps(it.steps).toList() }
                        is CheckedStep.Let -> listOf(s.name to CaseStep.Quiet)
                        is CheckedStep.Return, is CheckedStep.Fail -> emptyList()
                    }
                }.toMap()

        private fun CheckedStep.Call.columns() = out.columns.map { it.name }.toSet()
    }
}
