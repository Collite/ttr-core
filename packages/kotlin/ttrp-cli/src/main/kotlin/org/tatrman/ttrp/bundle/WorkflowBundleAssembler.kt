// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.bundle

import org.tatrman.ttr.metadata.world.AutomationFingerprints
import org.tatrman.ttr.metadata.world.ModelReads
import org.tatrman.ttrp.cases.CaseFile
import org.tatrman.ttrp.cases.CasePiece
import org.tatrman.ttrp.cases.CasePieceName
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
import java.security.MessageDigest

/** A workflow as a bundle: a folder of its name with the manifest, `kind: workflow`, its process and its golden cases. */
class WorkflowBundleAssembler(
    private val toolchainVersion: String = "0.0.0-dev",
    private val writeArtifacts: Boolean = true,
) {
    fun assemble(
        plan: TtrpPipeline.PlanResult,
        outDir: Path,
        /** The directory of its document. */
        directory: Path? = null,
    ): BundleAssembler.BundleResult {
        val found = check(plan)
        if (found.isNotEmpty()) throw BundleAssembler.BundleRefused(plan.diagnostics + found)
        val workflow = plan.workflows.single()
        val report = requireNotNull(plan.frontendReport)
        val world = requireNotNull(report.world) { "a workflow compiles against a world" }
        val index = requireNotNull(report.modelIndex)
        val pieces = WorkflowPieces(index, EmitPluginLoader.builtin(ENGINE), ::fingerprint)
        val process = pieces.process(workflow)
        val named = CasePieceName(CaseFile.WORKFLOW, workflow.name)
        val cases = PieceCases.of(named, directory, pieces.llmCalls(workflow), index) { CasePiece.of(workflow) }
        if (cases.errors.isNotEmpty()) throw BundleAssembler.BundleRefused(plan.diagnostics + cases.diagnostics)
        val fingerprints = pieces.fingerprints(workflow)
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
                files = mapOf(process.path to process.sha256) + cases.files.mapValues { (_, text) -> sum(text) },
                kind = RunManifest.WORKFLOW,
                name = workflow.name,
                fingerprints = fingerprints,
                uses = pieces.uses(workflow),
                tests = cases.files.keys.toList(),
                workflow = pieces.manifest(workflow),
            )
        val dir = outDir.resolve("${workflow.name}.bundle")
        if (writeArtifacts) {
            Files.createDirectories(dir.resolve(process.path).parent)
            Files.writeString(dir.resolve(process.path), process.file)
            for ((path, text) in cases.files) {
                Files.createDirectories(dir.resolve(path).parent)
                Files.writeString(dir.resolve(path), text)
            }
            Files.writeString(dir.resolve("manifest.json"), manifest.toJson())
        }
        val said = plan.diagnostics + cases.diagnostics + cases.olderThan(fingerprints.text)
        return BundleAssembler.BundleResult(dir, manifest, null, said)
    }

    private fun sum(text: String): String =
        "sha256:" +
            MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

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
            val index = plan.frontendReport?.modelIndex ?: return emptyList()
            val model = index.snapshot.model
            val bound = BoundReads(index, plan.frontendReport?.world)
            return w.allSteps.filterIsInstance<CheckedStep.Call>().distinctBy { it.operation.qname }.flatMap { s ->
                fun error(
                    id: TtrpDiagnosticId,
                    message: String,
                ) = TtrpDiagnostic(id, Severity.ERROR, message, s.location)

                val problem = runCatching { AutomationFingerprints.operation(s.operation, model) }.exceptionOrNull()
                if (problem != null) {
                    listOf(error(TtrpDiagnosticId.WF_005, "the ${problem.message}"))
                } else {
                    AutomationFingerprints
                        .queries(s.operation, model)
                        .flatMap { bound.wrong(ModelReads(model).readers(it)) }
                        .map { error(TtrpDiagnosticId.RES_005, it) }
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
