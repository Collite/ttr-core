// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.bundle

import org.tatrman.ttr.metadata.world.AutomationFingerprints
import org.tatrman.ttrp.diagnostics.Severity
import org.tatrman.ttrp.diagnostics.TtrpDiagnostic
import org.tatrman.ttrp.diagnostics.TtrpDiagnosticId
import org.tatrman.ttrp.emit.workflow.WorkflowPieces
import org.tatrman.ttrp.emit.workflow.WorkflowProcess
import org.tatrman.ttrp.graph.TtrpPipeline
import org.tatrman.ttrp.graph.workflow.CheckedStep
import org.tatrman.ttrp.graph.workflow.CheckedWorkflow
import java.nio.file.Files
import java.nio.file.Path

/** A workflow as a bundle: a folder of its name with the manifest, `kind: workflow`, and its process. */
class WorkflowBundleAssembler(
    private val toolchainVersion: String = "0.0.0-dev",
    private val writeArtifacts: Boolean = true,
) {
    fun assemble(
        plan: TtrpPipeline.PlanResult,
        outDir: Path,
    ): BundleAssembler.BundleResult {
        val found = check(plan)
        if (found.isNotEmpty()) throw BundleAssembler.BundleRefused(plan.diagnostics + found)
        val workflow = plan.workflows.single()
        val report = requireNotNull(plan.frontendReport)
        val world = requireNotNull(report.world) { "a workflow compiles against a world" }
        val pieces = WorkflowPieces(requireNotNull(report.modelIndex), EmitPluginLoader.builtin(ENGINE), ::fingerprint)
        val process = pieces.process(workflow)
        val prefix = world.qname.`package`.ifBlank { world.qname.namespace }
        val manifest =
            RunManifest(
                schemaVersion = 5,
                ttrpVersion = 2,
                toolchain = "org.tatrman:ttrp:$toolchainVersion",
                program = "",
                world =
                    WorldRef(
                        if (prefix.isBlank()) world.qname.name else "$prefix.${world.qname.name}",
                        WorldFingerprint.of(world),
                    ),
                islands = emptyList(),
                transfers = emptyList(),
                waves = emptyList(),
                connections = emptyList(),
                displays = emptyList(),
                files = mapOf(process.path to process.sha256),
                kind = RunManifest.WORKFLOW,
                name = workflow.name,
                fingerprints = pieces.fingerprints(workflow),
                uses = pieces.uses(workflow),
                tests = emptyList(),
                workflow = pieces.manifest(workflow),
            )
        val dir = outDir.resolve("${workflow.name}.bundle")
        if (writeArtifacts) {
            Files.createDirectories(dir.resolve(process.path).parent)
            Files.writeString(dir.resolve(process.path), process.file)
            Files.writeString(dir.resolve("manifest.json"), manifest.toJson())
        }
        return BundleAssembler.BundleResult(dir, manifest, null, plan.diagnostics)
    }

    /** The fingerprint the recipe's own bundle has, whatever its islands are. */
    private fun fingerprint(recipe: TtrpPipeline.PlanResult): String =
        requireNotNull(
            RecipeBundleAssembler(toolchainVersion, writeArtifacts = false)
                .assemble(recipe, recipe.fileName, Path.of(""))
                .manifest.fingerprints,
        ).text

    companion object {
        /** The target whose plugin writes the process. */
        private const val ENGINE = "workflow_engine"

        /**
         * What the checks allow and a bundle cannot hold: several workflows, a name the process has, a recipe without SQL,
         * an operation that names what the model does not have.
         */
        fun check(plan: TtrpPipeline.PlanResult): List<TtrpDiagnostic> =
            plan.workflows.drop(1).map { w ->
                TtrpDiagnostic(
                    TtrpDiagnosticId.WF_001,
                    Severity.ERROR,
                    "a document builds one workflow; give `${w.name}` a document of its own",
                    w.decl.nameLocation,
                )
            } + plan.workflows.flatMap { keys(it) + recipes(it) + operations(it, plan) }

        /** What a step may be called is the checker's; the length of a key is the process's. */
        private fun keys(w: CheckedWorkflow): List<TtrpDiagnostic> =
            WorkflowProcess.tooLong(w).map { (loop, length) ->
                TtrpDiagnostic(
                    TtrpDiagnosticId.WF_004,
                    Severity.ERROR,
                    "the process of `${loop?.name ?: w.name}` would have a key of $length characters; " +
                        "${WorkflowProcess.LONGEST_KEY} is the most",
                    loop?.location ?: w.decl.nameLocation,
                )
            }

        private fun operations(
            w: CheckedWorkflow,
            plan: TtrpPipeline.PlanResult,
        ): List<TtrpDiagnostic> {
            val model =
                plan.frontendReport
                    ?.modelIndex
                    ?.snapshot
                    ?.model ?: return emptyList()
            return w.allSteps.filterIsInstance<CheckedStep.Call>().distinctBy { it.operation.qname }.mapNotNull { s ->
                val problem = runCatching { AutomationFingerprints.operation(s.operation, model) }.exceptionOrNull()
                problem?.let {
                    TtrpDiagnostic(
                        TtrpDiagnosticId.WF_005,
                        Severity.ERROR,
                        "the ${it.message}",
                        s.location,
                    )
                }
            }
        }

        private fun recipes(w: CheckedWorkflow): List<TtrpDiagnostic> =
            w.allSteps.filterIsInstance<CheckedStep.Decide>().distinctBy { it.recipe.fileName }.flatMap { s ->
                RecipeBundleCheck.check(s.recipe).filter { it.severity == Severity.ERROR }.map {
                    it.copy(
                        id = TtrpDiagnosticId.WF_006,
                        message = "the recipe `${s.recipe.recipe?.name}` does not compile: ${it.message}",
                        location = s.location,
                    )
                }
            }
    }
}
