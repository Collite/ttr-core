// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.dialect

import org.tatrman.ttrp.ast.ContainerDecl
import org.tatrman.ttrp.ast.FragmentBody
import org.tatrman.ttrp.ast.FragmentDecomposition
import org.tatrman.ttrp.ast.PortKind
import org.tatrman.ttrp.ast.RecipeDecl
import org.tatrman.ttrp.ast.RoleContainer
import org.tatrman.ttrp.ast.SourceLocation
import org.tatrman.ttrp.ast.TtrpDocument
import org.tatrman.ttrp.diagnostics.TtrpDiagnostic
import org.tatrman.ttrp.dialect.b.TtrB
import org.tatrman.ttrp.dialect.pandas.TtrPandas
import org.tatrman.ttrp.dialect.sql.TtrSql
import org.tatrman.ttrp.dialect.sql.TtrSqlLoc

/**
 * Runs after the canonical walk (C2-a-β): for every `"""sql`/`"""pandas` container it
 * lowers the fragment interior to canonical AST and attaches it to the [FragmentBody]
 * ([FragmentBody.decomposition]), so `TtrpChecker` and `GraphBuilder` reuse their
 * FlowBody paths; `ttrb` / `ttrb-cs` go through [TtrB] with the tag's keyword skin. The interior
 * `sourceText` is untouched (C2-f).
 */
object FragmentDecomposer {
    data class Result(
        val document: TtrpDocument,
        val diagnostics: List<TtrpDiagnostic>,
    )

    fun run(
        doc: TtrpDocument,
        parameterAliases: Map<String, String> = emptyMap(),
    ): Result = run(doc, parameterAliases) { TtrSqlLoc(it) }

    /** [locate]: the places of a fragment's tokens, by the place of its interior. */
    internal fun run(
        doc: TtrpDocument,
        parameterAliases: Map<String, String>,
        locate: (SourceLocation) -> TtrSqlLoc,
    ): Result {
        val diags = mutableListOf<TtrpDiagnostic>()
        val statements =
            doc.statements.map { stmt ->
                if (stmt is RecipeDecl) {
                    // AU-core-P0: a recipe's role containers carry fragments like any container's.
                    stmt.copy(
                        members =
                            stmt.members.map { m ->
                                (m as? RoleContainer)?.let { decomposeRole(it, diags, parameterAliases, locate) }
                                    ?: m
                            },
                    )
                } else if (stmt is ContainerDecl && stmt.body is FragmentBody && stmt.body.decomposition == null) {
                    val body = stmt.body as FragmentBody
                    val decomp = decompose(stmt, body, parameterAliases, locate, compiled = false)
                    if (decomp != null) {
                        diags += decomp.diagnostics
                        val steps = decompose(stmt, body, parameterAliases, locate, compiled = true, ofProgram = true)
                        stmt.copy(body = body.copy(decomposition = decomp.copy(asSteps = steps?.beside(decomp))))
                    } else {
                        stmt
                    }
                } else {
                    stmt
                }
            }
        return Result(doc.copy(statements = statements), diags)
    }

    /** A role container's fragment body, decomposed through the container it is (a `target` form only). */
    private fun decomposeRole(
        role: RoleContainer,
        diags: MutableList<TtrpDiagnostic>,
        parameterAliases: Map<String, String>,
        locate: (SourceLocation) -> TtrSqlLoc,
    ): RoleContainer {
        val body = role.body as? FragmentBody ?: return role
        if (body.decomposition != null) return role
        val decl = role.asContainer() ?: return role
        val decomp = decompose(decl, body, parameterAliases, locate, compiled = true) ?: return role
        diags += decomp.diagnostics
        return role.copy(body = body.copy(decomposition = decomp))
    }

    /**
     * This reading of a program's text, with the diagnostics that [plain] has not. The table of forms tells an author
     * what a recipe cannot do; the same is true of a Polars script, and an author of one is told so.
     */
    private fun FragmentDecomposition.beside(plain: FragmentDecomposition): FragmentDecomposition? {
        if (!compiled) return null
        val own = diagnostics.filter { it !in plain.diagnostics }
        return copy(
            diagnostics =
                own.map {
                    it.copy(
                        message = it.message.replace(RECIPE, SCRIPT),
                        suggestedAlternative = it.suggestedAlternative?.replace(RECIPE, SCRIPT),
                    )
                },
        )
    }

    private const val RECIPE = "a recipe"
    private const val SCRIPT = "a Polars program"

    /** [compiled] and [ofProgram]: see [TtrSql.decompose]. */
    private fun decompose(
        decl: ContainerDecl,
        body: FragmentBody,
        parameterAliases: Map<String, String>,
        locate: (SourceLocation) -> TtrSqlLoc,
        compiled: Boolean,
        ofProgram: Boolean = false,
    ): FragmentDecomposition? {
        val outPort = decl.ports.firstOrNull { it.kind == PortKind.OUT }?.name
        val loc = locate(body.interiorLocation)
        return when (body.tag) {
            "sql" ->
                TtrSql.decompose(
                    body.sourceText,
                    body.interiorLocation,
                    outPort,
                    loc = loc,
                    compiled = compiled,
                    ofProgram = ofProgram,
                )
            "pandas" ->
                TtrPandas.decompose(
                    body.sourceText,
                    body.interiorLocation,
                    outPort,
                    loc,
                    compiled,
                    outPorts = decl.ports.filter { it.kind == PortKind.OUT }.map { it.name },
                )
            else ->
                // `ttrb` (English) / `ttrb-cs` (Czech): the tag picks the keyword skin (AG B2).
                org.tatrman.ttrp.dialect.b.TtrbSkin.forTag(body.tag)?.let { skin ->
                    TtrB.decompose(
                        body.sourceText,
                        body.interiorLocation,
                        outPort,
                        skin,
                        // The container's ports (B7): IN ports are names; OUT ports bound by output sentences.
                        inPorts =
                            decl.ports
                                .filter { it.kind == PortKind.IN }
                                .map { it.name }
                                .toSet(),
                        parameterAliases = parameterAliases,
                        outPorts =
                            decl.ports
                                .filter { it.kind == PortKind.OUT }
                                .map { it.name }
                                .toSet(),
                        loc = loc,
                    )
                } // unknown tag → null (FRG-001 handled upstream)
        }
    }
}
