// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.resolve

import org.tatrman.ttr.metadata.world.ResolvedWorld
import org.tatrman.ttrp.ast.Arg
import org.tatrman.ttrp.ast.Assignment
import org.tatrman.ttrp.ast.ChainElem
import org.tatrman.ttrp.ast.ChainStmt
import org.tatrman.ttrp.ast.ContainerDecl
import org.tatrman.ttrp.ast.DottedRef
import org.tatrman.ttrp.ast.ExprArg
import org.tatrman.ttrp.ast.FragmentBody
import org.tatrman.ttrp.ast.OpCall
import org.tatrman.ttrp.ast.RecipeDecl
import org.tatrman.ttrp.ast.SourceLocation
import org.tatrman.ttrp.ast.Statement
import org.tatrman.ttrp.ast.TtrpDocument
import org.tatrman.ttrp.diagnostics.Severity
import org.tatrman.ttrp.diagnostics.TtrpDiagnostic
import org.tatrman.ttrp.diagnostics.TtrpDiagnosticId
import org.tatrman.ttrp.dialect.b.TtrbSkin
import org.tatrman.ttrp.expr.ColumnRef
import org.tatrman.ttrp.recipe.LdForms
import org.tatrman.ttrp.recipe.RecipeContainers

/**
 * Where a union, an intersect and an except can stand in a program. No statement for a database is made from such a
 * step, but a database runs an SQL text that has them. The build would end in an error, so the check says it, with the
 * place. The recipe's own check says it of a recipe.
 *
 * A step after an arrow has the table before the arrow too. So a union does not name that one again, and a join does
 * not name another one on its left: the rows before the arrow would be read by nobody. A `load` and a `values` read
 * none.
 */
internal object SetOperations {
    /** Each operation with what SQL calls it. */
    private val OPERATIONS = mapOf("union" to "UNION ALL", "intersect" to "INTERSECT", "except" to "EXCEPT")
    private val TWO_SIDED = setOf("join", "intersect", "except")
    private const val PANDAS = "pandas"

    fun check(
        doc: TtrpDocument,
        world: ResolvedWorld?,
    ): List<TtrpDiagnostic> =
        doc.statements.flatMap { statement ->
            when (statement) {
                is ContainerDecl -> onDatabase(statement, world) + namedTwice(statement) + unread(statement)
                is RecipeDecl -> RecipeContainers.of(statement).flatMap { namedTwice(it) + unread(it) }
                else -> namedTwice(listOf(statement), isPandas = false) + unread(listOf(statement))
            }
        }

    private fun onDatabase(
        container: ContainerDecl,
        world: ResolvedWorld?,
    ): List<TtrpDiagnostic> {
        val engine = EngineReading.engineOf(container, world)?.takeUnless { EngineReading.runsSteps(it) }
        if (engine == null) return emptyList()
        return operations(container).map { op ->
            // Polars has no intersect and no except.
            val elsewhere = if (op.name == "union") ", or give it an engine of Polars" else ""
            error(
                TtrpDiagnosticId.CAP_006,
                "`${op.name}` does not run on `${engine.qname.name}`",
                op.location,
                "write this container in SQL with `${OPERATIONS[op.name]}`$elsewhere",
            )
        }
    }

    private fun operations(container: ContainerDecl): List<OpCall> =
        TableNames
            .stepsOf(container)
            .flatMap { steps(it) }
            .filterIsInstance<OpCall>()
            .filter { it.name in OPERATIONS }

    /** A sentence names both tables of a union, so there the same name twice is meant. */
    private fun namedTwice(container: ContainerDecl): List<TtrpDiagnostic> {
        val tag = (container.body as? FragmentBody)?.tag
        if (tag != null && TtrbSkin.forTag(tag) != null) return emptyList()
        return namedTwice(TableNames.stepsOf(container), isPandas = tag == PANDAS)
    }

    private fun namedTwice(
        statements: List<Statement>,
        isPandas: Boolean,
    ): List<TtrpDiagnostic> =
        statements.flatMap { statement ->
            steps(statement).zipWithNext().mapNotNull { (before, op) ->
                val name = (before as? DottedRef)?.parts?.joinToString(".") ?: return@mapNotNull null
                if (op !is OpCall || op.name != "union") return@mapNotNull null
                val again = op.args.firstOrNull { TableNames.nameOf(it) == name } ?: return@mapNotNull null
                val others = op.args.filter { it !== again }.mapNotNull { written(it) }
                error(
                    TtrpDiagnosticId.PRS_004,
                    "`$name` is in this union already",
                    again.location,
                    if (isPandas) inPandas(name, others) else inFlow(name, others),
                )
            }
        }

    private fun unread(container: ContainerDecl): List<TtrpDiagnostic> = unread(TableNames.stepsOf(container))

    /** The steps after an arrow that do not read the rows before it. */
    private fun unread(statements: List<Statement>): List<TtrpDiagnostic> =
        statements.flatMap { statement ->
            steps(statement).zipWithNext().mapNotNull { (before, op) ->
                if (op !is OpCall) return@mapNotNull null
                val first = (before as? DottedRef)?.parts?.joinToString(".")
                when (op.name) {
                    "load", "values" -> sourceAfter(op, first)
                    in TWO_SIDED -> otherLeft(op, first)
                    else -> null
                }
            }
        }

    private fun sourceAfter(
        op: OpCall,
        first: String?,
    ): TtrpDiagnostic =
        error(
            TtrpDiagnosticId.PRS_003,
            "`${op.name}` does not read ${rows(first)}",
            op.location,
            "begin a chain with the `${op.name}`" +
                if (op.name == "load") {
                    "; for the rows of both tables put it in the brackets of a `join` or a `union`"
                } else {
                    ""
                },
        )

    /** The name before the arrow may stand on the left again: that is the same table. */
    private fun otherLeft(
        op: OpCall,
        first: String?,
    ): TtrpDiagnostic? {
        val left = op.args.firstOrNull { it.name == "left" } ?: return null
        val named = TableNames.nameOf(left)
        if (first != null && first == named) return null
        val right = op.args.firstOrNull { it.name == "right" }?.let { written(it) } ?: "…"
        return error(
            TtrpDiagnosticId.PRS_003,
            "`${op.name}` has a left table already: ${rows(first)}",
            left.location,
            "write `${first ?: "…"} -> ${op.name}(right: $right)`, or without the arrow " +
                "`${op.name}(left: ${written(left) ?: "…"}, right: $right)`",
        )
    }

    /** The table as its author wrote it. A `load` in the brackets is a variable by now. */
    private fun written(arg: Arg): String? {
        val ref = (arg.value as? ExprArg)?.expr as? ColumnRef
        return if (ref != null && LdForms.isHoisted(ref)) "load(…)" else TableNames.nameOf(arg)
    }

    private fun rows(first: String?): String = first?.let { "`$it`" } ?: "the rows before the arrow"

    private fun inFlow(
        name: String,
        others: List<String>,
    ): String {
        val all = (listOf(name) + others).joinToString()
        val once = if (others.isEmpty()) "" else "write `$name -> union(${others.joinToString()})` or `union($all)`; "
        return "${once}for its rows twice, `union($name, $all)`"
    }

    private fun inPandas(
        name: String,
        others: List<String>,
    ): String {
        val once = if (others.isEmpty()) "" else "write `$name.union(${others.joinToString()})`; "
        return "${once}for its rows twice, give it a second name: `again = $name`"
    }

    private fun steps(statement: Statement): List<ChainElem> =
        when (statement) {
            is Assignment -> statement.chain.elements
            is ChainStmt -> statement.chain.elements
            else -> emptyList()
        }

    private fun error(
        id: TtrpDiagnosticId,
        message: String,
        at: SourceLocation,
        way: String,
    ) = TtrpDiagnostic(id, Severity.ERROR, message, at, way)
}
