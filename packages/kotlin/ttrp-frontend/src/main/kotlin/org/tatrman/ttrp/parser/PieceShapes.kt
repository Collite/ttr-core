// SPDX-License-Identifier: Apache-2.0

package org.tatrman.ttrp.parser

import org.tatrman.ttrp.ast.AsOf
import org.tatrman.ttrp.ast.CellTest
import org.tatrman.ttrp.ast.DecisionDecl
import org.tatrman.ttrp.ast.DottedRef
import org.tatrman.ttrp.ast.ElseRoute
import org.tatrman.ttrp.ast.FragmentBody
import org.tatrman.ttrp.ast.IslandForm
import org.tatrman.ttrp.ast.Name
import org.tatrman.ttrp.ast.PortDecl
import org.tatrman.ttrp.ast.PortKind
import org.tatrman.ttrp.ast.RecipeProtocol
import org.tatrman.ttrp.ast.RecipeRole
import org.tatrman.ttrp.ast.Route
import org.tatrman.ttrp.ast.RuleCell
import org.tatrman.ttrp.ast.RuleOutcome
import org.tatrman.ttrp.ast.RuleRow
import org.tatrman.ttrp.ast.SourceLocation
import org.tatrman.ttrp.ast.SwitchMode
import org.tatrman.ttrp.ast.SwitchStmt
import org.tatrman.ttrp.diagnostics.Severity
import org.tatrman.ttrp.diagnostics.TtrpDiagnostic
import org.tatrman.ttrp.diagnostics.TtrpDiagnosticId
import org.tatrman.ttrp.dialect.b.TtrB
import org.tatrman.ttrp.dialect.b.TtrbSkin
import org.tatrman.ttrp.dialect.sql.TtrSqlLoc
import org.tatrman.ttrp.expr.Expression
import org.tatrman.ttrp.expr.Literal
import org.tatrman.ttrp.expr.LiteralValue

/**
 * What a recipe and a rule set must look like beyond the grammar, checked while the tree is built. The `.ttrp` walker
 * and the YAML reader both build through here, so that a piece is refused for the same reasons in either form.
 */
internal class PieceShapes(
    private val diagnostics: MutableList<TtrpDiagnostic>,
) {
    fun shape(
        message: String,
        at: SourceLocation,
    ) = report(TtrpDiagnosticId.PRS_007, message, at)

    fun badValue(
        message: String,
        at: SourceLocation,
    ) = report(TtrpDiagnosticId.PRS_006, message, at)

    private fun report(
        id: TtrpDiagnosticId,
        message: String,
        at: SourceLocation,
    ) {
        diagnostics += TtrpDiagnostic(id, Severity.ERROR, message, at, id.suggestedAlternative)
    }

    // ---- the recipe ----------------------------------------------------------------------

    fun asOf(
        word: String,
        at: SourceLocation,
    ): AsOf {
        if (word != "now") badValue("`as of:` is `now` or a literal instant, not `$word`", at)
        return AsOf.Now
    }

    fun parameters(names: List<Name>): List<Name> {
        names.filter { it.text == "as_of" }.forEach {
            shape("`as_of` is reserved — `:as_of` is the run's instant, never a parameter", it.location)
        }
        return names
    }

    fun protocol(
        word: String,
        at: SourceLocation,
    ): RecipeProtocol? =
        RecipeProtocol.of(word).also {
            if (it == null) badValue("`protocol:` is `always` or `on_route`, not `$word`", at)
        }

    /** A `target` role has a body; the other forms may have one. */
    fun roleBody(
        role: RecipeRole,
        name: String,
        form: IslandForm,
        hasBody: Boolean,
        at: SourceLocation,
    ) {
        if (form is IslandForm.Target && !hasBody) {
            shape("${role.keyword} `$name` runs on `target ${form.target.text}` but has no body", at)
        }
    }

    fun decisionPorts(ports: List<PortDecl>): List<PortDecl> {
        ports.filter { it.kind != PortKind.IN }.forEach {
            shape("a decision declares `in` ports only — its outputs are the switch's routes", it.location)
        }
        return ports
    }

    /** A decision written as a tagged text: TTR-B sentences, one of them at least a route. */
    fun taggedDecision(
        name: Name,
        ports: List<PortDecl>,
        body: FragmentBody,
        parameterAliases: Map<String, String>,
        at: SourceLocation,
        loc: TtrSqlLoc,
    ): DecisionDecl {
        val decomposition =
            TtrbSkin.forTag(body.tag)?.let {
                TtrB.decompose(
                    body.sourceText,
                    body.interiorLocation,
                    null,
                    it,
                    ports.map { p -> p.name }.toSet(),
                    emptySet(),
                    decision = true,
                    parameterAliases = parameterAliases,
                    loc = loc,
                )
            }
        if (decomposition == null) {
            diagnostics +=
                TtrpDiagnostic(
                    TtrpDiagnosticId.REC_070,
                    Severity.ERROR,
                    "a decision fragment must be ttrb or ttrb-cs",
                    body.location,
                )
        }
        decomposition?.let { diagnostics += it.diagnostics }
        val switch =
            decomposition?.recipeSwitch
                ?: SwitchStmt(
                    DottedRef(listOf(ports.firstOrNull()?.name ?: "_missing"), at),
                    null,
                    emptyList(),
                    null,
                    at,
                )
        if (decomposition != null && switch.routes.isEmpty() && decomposition.diagnostics.isEmpty()) {
            shape("a decision needs at least one Decide route sentence", body.location)
        }
        return DecisionDecl(name.text, ports, decomposition?.statements.orEmpty(), switch, at, name.location, body)
    }

    fun mode(
        word: String,
        at: SourceLocation,
    ): SwitchMode? =
        SwitchMode.of(word).also {
            if (it == null) badValue("`mode:` is `exclusive` or `overlapping`, not `$word`", at)
        }

    fun switch(
        input: DottedRef,
        mode: SwitchMode?,
        routes: List<Route>,
        elseRoute: ElseRoute?,
        at: SourceLocation,
        /** Routes as written; one the parser could not finish is not in [routes], and it has been reported. */
        written: Int = routes.size,
    ): SwitchStmt {
        if (written == 0) shape("a switch needs at least one route (contracts §1 `route+`)", at)
        return SwitchStmt(input, mode, routes, elseRoute, at)
    }

    fun route(
        name: Name,
        condition: Expression,
        because: String?,
        detail: List<Name>,
        at: SourceLocation,
    ): Route {
        // The route attributes are soft keywords, so a malformed one (`because: 42`, `mode:` after the
        // first route) parses as a ROUTE of that name — name the mistake instead.
        if (name.text in RESERVED_ROUTE_NAMES) {
            shape("a route cannot be named `${name.text}` — `.all` is every routed row, `none` is no route", at)
        } else if (name.text in ROUTE_ATTRIBUTE_WORDS) {
            shape(
                "`${name.text}:` reads as a route named `${name.text}` — `because:` takes a string, `detail:` " +
                    "context names, and `mode:` comes first in the switch",
                at,
            )
        } else if (condition is Literal && condition.value is LiteralValue.Str) {
            // `reason: "…"` (the pre-D-108 spelling) parses as a ROUTE named `reason` whose condition is a
            // string — name it here rather than let it reach the checker as a nonsense route.
            shape(
                "route `${name.text}` has a string for a condition" +
                    if (name.text == "reason") " — a route's explanation is `because:` (D-108)" else "",
                at,
            )
        }
        return Route(name.text, condition, because, detail, at, name.location)
    }

    fun elseRoute(
        name: String,
        because: String?,
        detail: List<Name>,
        at: SourceLocation,
    ): ElseRoute = ElseRoute(name.takeUnless { it == "none" }, because, detail, at)

    // ---- the rule set --------------------------------------------------------------------

    /** One cell as written; [column] is null for a cell that takes the next column. */
    class Cell(
        val column: DottedRef?,
        val at: SourceLocation,
        val tests: () -> List<CellTest>,
    ) {
        /** With its tests built, for a cell whose text is read by itself. */
        fun read(): Cell = tests().let { built -> Cell(column, at) { built } }
    }

    /** One `case` as written: its [outcome], or the cases inside it. */
    class Case(
        val cells: List<Cell>,
        val at: SourceLocation,
        val outcome: (() -> RuleOutcome)?,
        /** Null where no block is written. */
        val inner: List<Case>?,
        val innerElse: SourceLocation? = null,
    )

    /**
     * The flat rows of one `case`. An unnamed cell takes the next column nobody has set, going on from where the
     * enclosing `case` stopped; a named one takes its own column. What is left out is `-`.
     */
    fun rows(
        case: Case,
        columns: List<DottedRef>,
        outer: Map<Int, RuleCell> = emptyMap(),
    ): List<RuleRow> {
        val cells = outer.toMutableMap()
        var next = (outer.keys.maxOrNull() ?: -1) + 1
        for (c in case.cells) {
            val named = c.column
            val index = if (named == null) next else columns.indexOfFirst { it.parts == named.parts }
            when {
                named != null && index < 0 ->
                    rowShape("`${named.parts.joinToString(".")}` is not a column of this table", c.at)
                index >= columns.size ->
                    rowShape("the row has more cells than the table has columns (${columns.size})", c.at)
                index in cells ->
                    rowShape("the row tests the column `${columns[index].parts.joinToString(".")}` twice", c.at)
                else -> cells[index] = RuleCell(c.tests(), c.at)
            }
            if (named == null || index >= 0) next = index + 1
        }
        case.innerElse?.let {
            rowShape("a nested `case` has no `else` of its own — write a row, or use the table's `else`", it)
        }
        case.outcome?.let { outcome ->
            val row = columns.indices.map { cells[it] ?: RuleCell(emptyList(), case.at) }
            return listOf(RuleRow(row, outcome(), case.at))
        }
        if (case.inner?.isEmpty() == true) rowShape("a nested `case` needs at least one row", case.at)
        return case.inner.orEmpty().flatMap { rows(it, columns, cells) }
    }

    fun rowShape(
        message: String,
        at: SourceLocation,
    ) {
        diagnostics += TtrpDiagnostic(TtrpDiagnosticId.RUL_015, Severity.ERROR, message, at)
    }

    private companion object {
        val ROUTE_ATTRIBUTE_WORDS = setOf("because", "detail", "mode")
        val RESERVED_ROUTE_NAMES = setOf("all", "none")
    }
}
