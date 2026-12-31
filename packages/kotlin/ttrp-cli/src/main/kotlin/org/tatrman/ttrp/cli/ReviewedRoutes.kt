// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.cli

import org.tatrman.ttr.metadata.source.LoadedFile
import org.tatrman.ttr.parser.model.AutoValue
import org.tatrman.ttr.parser.model.WorldAutoMember
import org.tatrman.ttr.parser.model.WorldDef
import org.tatrman.ttrp.bundle.WorkflowStepEntry
import org.tatrman.ttrp.diagnostics.Severity

/**
 * The routes under `review:` of a deployment, which have to be routes that the deployed recipe or workflow can decide:
 * of any other route nothing is ever reviewed. A workflow decides by the recipes that it asks and by those of the
 * workflows that it runs, so this is known only when the whole project is compiled.
 */
internal class ReviewedRoutes(
    pieces: List<ModelRepository.Piece>,
) {
    /** Each piece that did compile, by its kind and its name; of two with one name none is the one that is meant. */
    private val byName =
        pieces
            .groupBy { it.kind to it.name }
            .filterValues { it.size == 1 }
            .mapValues { it.value.single() }

    /** An error for each route in a deployment of [files] that is not decided. */
    fun check(files: Collection<LoadedFile>): List<Finding> =
        files
            .flatMap { it.definitions }
            .filterIsInstance<WorldDef>()
            .flatMap { it.deployments }
            .flatMap { wrong(it) }

    private fun wrong(deployment: WorldAutoMember): List<Finding> {
        val body = deployment.body
        val review = body["review"] as? AutoValue.Obj ?: return emptyList()
        val kind = listOf(WORKFLOW, RECIPE).singleOrNull { body[it] != null } ?: return emptyList()
        val name = (body[kind] as? AutoValue.Id)?.ref?.path ?: return emptyList()
        val routes = sortedSetOf<String>()
        if (!collect(kind, name, routes, mutableSetOf())) return emptyList()
        val can =
            if (routes.isEmpty()) {
                "the $kind '$name' decides nothing"
            } else {
                "the $kind '$name' can decide only ${routes.joinToString(", ") { "`$it`" }}"
            }
        return review.entries.filter { it.key !in routes }.map {
            Finding(
                "ttr/automation-unknown-reference",
                Severity.ERROR,
                "deployment '${deployment.name}': `review.${it.key}:` names a route that is never taken: $can",
                it.source.file,
                it.source.line,
                it.source.column,
            )
        }
    }

    /**
     * Puts the routes of the piece [name], and of what it asks and runs, into [routes]. False when one of them did not
     * compile or is not there: that has an error of its own, and what the piece can decide is not known.
     */
    private fun collect(
        kind: String,
        name: String,
        routes: MutableSet<String>,
        seen: MutableSet<Pair<String, String>>,
    ): Boolean {
        if (!seen.add(kind to name)) return true
        val manifest = byName[kind to name]?.bundle?.manifest ?: return false
        manifest.recipe?.let { recipe -> routes += recipe.roles.routes.map { it.name } }
        return whole(manifest.workflow?.steps.orEmpty()).all { step ->
            val asked = step.recipe
            val run = step.workflow
            (asked == null || collect(RECIPE, asked.name, routes, seen)) &&
                (run == null || collect(WORKFLOW, run.name, routes, seen))
        }
    }

    /** [steps] with those in their branches and loops. */
    private fun whole(steps: List<WorkflowStepEntry>): List<WorkflowStepEntry> =
        steps.flatMap { step ->
            listOf(step) + whole(step.branches.orEmpty().flatMap { it.steps }) + whole(step.steps.orEmpty())
        }

    private companion object {
        const val WORKFLOW = "workflow"
        const val RECIPE = "recipe"
    }
}
