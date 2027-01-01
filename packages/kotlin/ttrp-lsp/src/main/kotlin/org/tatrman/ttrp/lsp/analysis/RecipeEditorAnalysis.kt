// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.lsp.analysis

import org.tatrman.ttrp.ast.RecipeDecl
import org.tatrman.ttrp.ast.SourceLocation
import org.tatrman.ttrp.ast.TtrpDocument
import org.tatrman.ttrp.ast.WorkflowDecl
import org.tatrman.ttrp.bundle.RecipeBundleCheck
import org.tatrman.ttrp.bundle.UntypedQuotients
import org.tatrman.ttrp.diagnostics.Severity
import org.tatrman.ttrp.diagnostics.TtrpDiagnostic
import org.tatrman.ttrp.diagnostics.TtrpDiagnosticId
import org.tatrman.ttrp.doc.DocExtractor
import org.tatrman.ttrp.doc.ExtractedRecipe
import org.tatrman.ttrp.doc.utf16Offset
import org.tatrman.ttrp.graph.TtrpPipeline
import org.tatrman.ttrp.lsp.docs.OpenDocument
import org.tatrman.ttrp.lsp.nav.FragmentLinks
import org.tatrman.ttrp.lsp.project.ProjectContext
import org.tatrman.ttrp.resolve.TtrpChecker

/** A checked recipe and, for literate sources, its derived positional mapping. No sidecar is read or written. */
data class EditorRecipe(
    val extracted: ExtractedRecipe?,
    val plan: TtrpPipeline.PlanResult,
)

object RecipeEditorAnalysis {
    fun markdown(doc: OpenDocument) = doc.languageId == "markdown" || doc.uri.endsWith(".md")

    fun location(
        text: String,
        uri: String,
        span: List<Int>,
    ): SourceLocation {
        fun point(offset: Int): Pair<Int, Int> {
            val at = offset.coerceIn(0, text.length)
            val before = text.substring(0, at)
            return (before.count { it == '\n' } + 1) to (at - (before.lastIndexOf('\n') + 1))
        }
        val start = point(span[0])
        val end = point(span[1])
        return SourceLocation(uri, start.first, start.second, end.first, end.second, span[0], span[1])
    }

    fun checked(
        doc: OpenDocument,
        ctx: ProjectContext,
        report: TtrpChecker.Report,
        pipeline: TtrpPipeline,
    ): Analysis {
        val statements = report.document.statements
        val program = statements.none { it is RecipeDecl || it is WorkflowDecl }
        if (program && '/' !in doc.text) return Analysis(doc.uri, doc.version, report)
        val plan = pipeline.plan(doc.text, doc.uri, frontendReport = report)
        if (program) {
            val found = report.diagnostics + UntypedQuotients.of(plan)
            return Analysis(doc.uri, doc.version, report.copy(diagnostics = found))
        }
        if (statements.any { it is WorkflowDecl }) {
            val found = (ctx.manifestDiagnostics + diagnostics(plan)).distinct()
            return Analysis(doc.uri, doc.version, report.copy(diagnostics = found))
        }
        return Analysis(
            doc.uri,
            doc.version,
            report.copy(diagnostics = (ctx.manifestDiagnostics + diagnostics(plan)).distinct()),
            recipes = listOf(EditorRecipe(null, plan)),
        )
    }

    private fun diagnostics(plan: TtrpPipeline.PlanResult) =
        plan.diagnostics + if (plan.ok) RecipeBundleCheck.check(plan) else emptyList()

    private fun emptyReport(doc: OpenDocument) =
        TtrpChecker.Report(
            TtrpDocument(emptyList(), location(doc.text, doc.uri, listOf(0, 0))),
            emptyList(),
            null,
            emptyList(),
        )

    fun literate(
        doc: OpenDocument,
        ctx: ProjectContext,
        pipeline: TtrpPipeline,
    ): Analysis {
        val extraction = DocExtractor.extract(doc.text, doc.uri.substringAfterLast('/'))
        val roleHeader = Regex("^(?:candidates|context|decision)\\s+[\\p{L}_]")
        val recipeDocument =
            extraction.model.blocks.any { block ->
                (
                    block.tag == "ttrp" &&
                        (block.info == "preamble" || Regex("\\brecipe\\s*(?:\\{|:)").containsMatchIn(block.body))
                ) ||
                    roleHeader.containsMatchIn(block.info) ||
                    roleHeader.containsMatchIn(block.body.trimStart())
            }
        // Markdown activation also sees ordinary README/tutorial code fences. Recipe diagnostics belong only
        // to documents that opt into literate recipe authoring; the extractor remains strict when invoked directly.
        if (!recipeDocument) return Analysis(doc.uri, doc.version, emptyReport(doc))
        val recipes = extraction.recipes.map { EditorRecipe(it, pipeline.plan(it.text, it.path)) }

        // One rule places every finding in this document. One at an offset of a recipe's extracted text goes to the
        // markdown its sidecar node maps (else the skeleton). One made in another file (a model file's TTRP-CUT-nnn,
        // the manifest's TTRP-CFG) or with no position of its own sits on the skeleton, prefixed with where it was
        // made: every literate finding leaves here at this document, so the scheduler's re-anchoring (header
        // positions of the EXTRACTED text) never applies to it.
        fun place(
            d: TtrpDiagnostic,
            recipe: ExtractedRecipe?,
        ): TtrpDiagnostic {
            val skeleton = location(doc.text, doc.uri, recipe?.skeletonSpan ?: listOf(0, 0))
            if (recipe == null || d.location.file != recipe.path || d.location.line < 1) {
                return FragmentLinks.elsewhere(d, d.location.file, skeleton)
            }
            val mapped =
                recipe.sidecar.nodes.values.firstOrNull {
                    utf16Offset(recipe.text, d.location.offsetStart) in it.generatedSpan[0] until it.generatedSpan[1]
                }
            return d.copy(location = location(doc.text, doc.uri, mapped?.span ?: recipe.skeletonSpan))
        }
        val findings =
            extraction.diagnostics.map { d ->
                TtrpDiagnostic(
                    TtrpDiagnosticId.entries.single {
                        it.id == d.id
                    },
                    Severity.ERROR,
                    d.message,
                    location(doc.text, doc.uri, d.span),
                    d.suggestedAlternative,
                )
            } +
                recipes.flatMap { entry -> diagnostics(entry.plan).map { place(it, requireNotNull(entry.extracted)) } }
        // the manifest's findings on the first recipe's skeleton, else the document start
        val manifest = ctx.manifestDiagnostics.map { place(it, recipes.firstOrNull()?.extracted) }
        // Features still need imported metadata, but navigation never consumes canonical positions (R1).
        val report = recipes.firstOrNull()?.plan?.frontendReport ?: emptyReport(doc)
        return Analysis(
            doc.uri,
            doc.version,
            report.copy(diagnostics = (manifest + findings).distinct()),
            extraction,
            recipes,
        )
    }
}
